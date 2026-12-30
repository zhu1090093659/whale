package main

import (
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/quic-go/quic-go/http3"
)

func token() string {
	b := make([]byte, 32)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func TestQUICCarriesBothDirections(t *testing.T) {
	e := newEdge(token(), true)
	tcp := httptest.NewTLSServer(e)
	defer tcp.Close()
	roots := x509.NewCertPool()
	roots.AddCert(tcp.Certificate())
	clientTLS := &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS13}
	dial := websocket.Dialer{TLSClientConfig: clientTLS.Clone(), Subprotocols: []string{registerProtocol}}
	ws, _, err := dial.Dial("wss"+tcp.URL[5:]+path, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ws.Close()
	a := registration{e.secret, token(), token(), token()}
	if err = ws.WriteJSON(a); err != nil {
		t.Fatal(err)
	}
	_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, b, err := ws.ReadMessage(); err != nil || string(b) != "ready" {
		t.Fatal("host registration failed", err)
	}
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	srv := http3.Server{TLSConfig: tcp.TLS.Clone(), Handler: e}
	defer srv.Close()
	go func() { _ = srv.Serve(udp) }()
	tr := &http3.Transport{TLSClientConfig: clientTLS}
	defer tr.Close()
	client := &http.Client{Transport: tr, Timeout: 3 * time.Second}
	transfer := func(method, id, body string, status int) string {
		t.Helper()
		req, _ := http.NewRequest(method, "https://"+udp.LocalAddr().String()+path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+id)
		r, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		if r.ProtoMajor != 3 || r.TLS == nil || r.TLS.Version != tls.VersionTLS13 || r.TLS.NegotiatedProtocol != "h3" || r.StatusCode != status {
			t.Fatal(r.Proto, r.Status)
		}
		b, err := io.ReadAll(r.Body)
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	transfer("GET", token(), "", 404)
	transfer("POST", a.Slot, "not-a-bond-frame", 400)
	request := "W1.d.1." + token() + "." + token()
	transfer("POST", a.Slot, request, 204)
	if _, b, err := ws.ReadMessage(); err != nil || string(b) != request {
		t.Fatal("incorrect QUIC upstream", err)
	}
	reply := "W1.d.1." + token() + "." + strings.Repeat("a", 64000)
	if err := ws.WriteMessage(websocket.TextMessage, []byte(reply)); err != nil {
		t.Fatal(err)
	}
	if transfer("GET", a.Slot, "", 200) != reply {
		t.Fatal("incorrect QUIC downstream")
	}
}

func TestUDPRequiresProofAndFreshSeparateTickets(t *testing.T) {
	e := newEdge(token(), true)
	m := meeting{until: time.Now().Add(2 * time.Second)}
	h, p := token(), token()
	e.tickets[handle(h)] = participant{&m, 0, h}
	e.tickets[handle(p)] = participant{&m, 1, p}
	a, b := netip.MustParseAddrPort("127.0.0.1:30101"), netip.MustParseAddrPort("127.0.0.1:30102")
	check := func(addr netip.AddrPort, key string) string {
		s := "WM1." + handle(key)
		challenge := e.udpRequest(addr, s)
		if !strings.HasPrefix(challenge, "WC1.") {
			t.Fatal("no challenge")
		}
		return s + challenge[3:]
	}
	ah, bp := check(a, h), check(b, p)
	if e.udpRequest(b, ah) != "" || e.udpRequest(a, "WM1."+token()) != "" || e.udpRequest(b, bp) != "" {
		t.Fatal("spoofed, unregistered or unmatched")
	}
	if e.udpRequest(a, ah) != addressProof(h, "udp", b.String()) || e.udpRequest(b, bp) != addressProof(p, "udp", a.String()) {
		t.Fatal("matched wrong endpoint")
	}
	m.until = time.Now()
	if e.udpRequest(a, ah) != "" {
		t.Fatal("expired")
	}
	e.local = false
	for _, ip := range []string{"10.0.0.1:10000", "127.0.0.1:3300", "100.64.0.1:5000", "169.254.169.254:8080", "8.8.8.8:53"} {
		if e.allowed(netip.MustParseAddrPort(ip)) {
			t.Fatal(ip)
		}
	}
}

func TestSimultaneousOpenObservesBothSourcePorts(t *testing.T) {
	e := newEdge(token(), true)
	m := meeting{until: time.Now().Add(10 * time.Second)}
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	var clients [2]net.Conn
	tickets := [2]string{token(), token()}
	for i, s := range tickets {
		e.tickets[handle(s)] = participant{&m, i, s}
	}
	for i, s := range tickets {
		c, err := net.DialTimeout("tcp4", ln.Addr().String(), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		clients[i] = c
		server, err := ln.AcceptTCP()
		if err != nil {
			t.Fatal(err)
		}
		go e.observe(server)
		_ = c.SetDeadline(time.Now().Add(3 * time.Second))
		if _, err = io.WriteString(c, "WM1."+handle(s)+"\n"); err != nil {
			t.Fatal(err)
		}
	}
	for i, c := range clients {
		b, err := io.ReadAll(c)
		addr := clients[1-i].LocalAddr().String()
		if err != nil || string(b) != addressProof(tickets[i], "tcp", addr)+"\n" || strings.Contains(string(b), tickets[i]) {
			t.Fatal("bad observation", err)
		}
	}
}
