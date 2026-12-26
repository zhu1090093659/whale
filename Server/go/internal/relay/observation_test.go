package relay

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"testing"
	"time"
)

func rawObservedGET(t *testing.T, serverAddr string, extraHeader string, method string) (int, ObservedEndpoint) {
	t.Helper()
	c, err := net.DialTimeout("tcp", serverAddr, 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(2 * time.Second))
	req := fmt.Sprintf("%s %s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n%s\r\n", method, ObservedPath, extraHeader)
	if _, err := c.Write([]byte(req)); err != nil {
		t.Fatal(err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(c), &http.Request{Method: method})
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var body ObservedEndpoint
	if resp.StatusCode == http.StatusOK {
		if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
	}
	return resp.StatusCode, body
}

func TestObservedHTTPUsesRealRemoteAddrAndRejectsProxy(t *testing.T) {
	h := newHarness(t, nil)
	defer h.server.Close()
	c, err := net.Dial("tcp", h.server.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	localPort := c.LocalAddr().(*net.TCPAddr).Port
	_ = c.Close()
	// Dial and request on one socket via a fresh keepalive-disabled transport check.
	_ = localPort
	tr := &http.Transport{DisableKeepAlives: true}
	client := &http.Client{Transport: tr, Timeout: 2 * time.Second}
	req, _ := http.NewRequest(http.MethodGet, h.server.URL+ObservedPath, nil)
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var ep ObservedEndpoint
	if err := json.NewDecoder(resp.Body).Decode(&ep); err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || ep.Transport != "tcp" || net.ParseIP(ep.Observed.IP) == nil || ep.Observed.Port <= 0 {
		t.Fatalf("bad observation response: %+v code=%d", ep, resp.StatusCode)
	}

	code, _ := rawObservedGET(t, h.server.Listener.Addr().String(), "X-Forwarded-For: 203.0.113.9\r\n", http.MethodGet)
	if code != http.StatusForbidden {
		t.Fatalf("XFF accepted with status %d", code)
	}
	code, _ = rawObservedGET(t, h.server.Listener.Addr().String(), "CF-Connecting-IP: 203.0.113.9\r\n", http.MethodGet)
	if code != http.StatusForbidden {
		t.Fatalf("CF-Connecting-IP accepted with status %d", code)
	}
	code, _ = rawObservedGET(t, h.server.Listener.Addr().String(), "", http.MethodPost)
	if code != http.StatusMethodNotAllowed {
		t.Fatalf("POST status = %d", code)
	}

	if err := h.app.SetObservationHTTPMode(ObservationHTTPOff); err != nil {
		t.Fatal(err)
	}
	code, _ = rawObservedGET(t, h.server.Listener.Addr().String(), "", http.MethodGet)
	if code != http.StatusForbidden {
		t.Fatalf("disabled HTTP observation status = %d", code)
	}
}

func TestDirectTCPObserverReportsSocketRemoteAddr(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	o, err := ListenTCPObserver(ctx, "127.0.0.1:0", TCPObserverConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer o.Close()
	c, err := net.Dial("tcp", o.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	var ep ObservedEndpoint
	if err := json.NewDecoder(bufio.NewReader(c)).Decode(&ep); err != nil {
		t.Fatal(err)
	}
	la := c.LocalAddr().(*net.TCPAddr)
	if ep.Transport != "tcp" || ep.Observed.Port != la.Port || ep.Observed.IP != la.IP.String() {
		t.Fatalf("got %+v, want %s:%d", ep, la.IP, la.Port)
	}
}
