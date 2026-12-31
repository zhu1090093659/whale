// 每个区域只有临时转发状态。一个手机会话并行注册到多个独立区域，不复制设备凭据。
package main

import (
	"bytes"
	"crypto/subtle"
	"crypto/tls"
	"encoding/base64"
	"io"
	"log"
	"math/rand/v2"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
	"github.com/quic-go/quic-go/http3"
)

const (
	path     = "/ios/v1"
	maxFrame = 10 << 20
	maxSlots = 128
)

type registration struct{ Secret, Slot, Host, Phone string }
type slot struct {
	peer    *websocket.Conn
	done    chan struct{}
	queue   chan []byte
	queued  atomic.Int64
	write   sync.Mutex
	meet    meeting
	polling atomic.Bool
}
type edge struct {
	mu        sync.RWMutex
	secret    string
	slots     map[string]*slot
	tickets   map[string]participant
	admission chan struct{}
	transfers chan struct{}
	front     *front
	port      int
	matchPort int
	local     bool
}

func newEdge(secret string, local bool) *edge {
	return &edge{secret: secret, local: local, slots: make(map[string]*slot), tickets: make(map[string]participant), admission: make(chan struct{}, 64), transfers: make(chan struct{}, 32)}
}

func validToken(s string) bool {
	b, err := base64.RawURLEncoding.Strict().DecodeString(s)
	return err == nil && len(b) == 32 && len(s) == 43
}

func (e *edge) attach(w http.ResponseWriter, r *http.Request) {
	select {
	case e.admission <- struct{}{}:
	default:
		w.WriteHeader(429)
		return
	}
	released := false
	defer func() {
		if !released {
			<-e.admission
		}
	}()
	up := websocket.Upgrader{HandshakeTimeout: 5 * time.Second, Subprotocols: []string{registerProtocol}}
	c, err := up.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer c.Close()
	c.SetReadLimit(1024)
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	var a registration
	if c.ReadJSON(&a) != nil || subtle.ConstantTimeCompare([]byte(e.secret), []byte(a.Secret)) != 1 || !validToken(a.Slot) || !validToken(a.Host) || !validToken(a.Phone) || a.Host == a.Phone {
		return
	}
	s := &slot{peer: c, queue: make(chan []byte, 128), done: make(chan struct{})}
	s.meet.until = time.Now().Add(30 * time.Second)
	hostID, phoneID := handle(a.Host), handle(a.Phone)
	e.mu.Lock()
	if len(e.slots) >= maxSlots || e.slots[a.Slot] != nil || e.tickets[hostID].m != nil || e.tickets[phoneID].m != nil {
		e.mu.Unlock()
		return
	}
	e.slots[a.Slot] = s
	e.tickets[hostID] = participant{&s.meet, 0, a.Host}
	e.tickets[phoneID] = participant{&s.meet, 1, a.Phone}
	e.mu.Unlock()
	<-e.admission
	released = true
	defer func() {
		e.mu.Lock()
		delete(e.slots, a.Slot)
		delete(e.tickets, phoneID)
		delete(e.tickets, hostID)
		close(s.done)
		e.mu.Unlock()
	}()
	c.SetReadLimit(maxFrame)
	_ = c.SetReadDeadline(time.Now().Add(60 * time.Second))
	c.SetPongHandler(func(string) error {
		return c.SetReadDeadline(time.Now().Add(60 * time.Second))
	})
	stopPing := make(chan struct{})
	defer close(stopPing)
	go func() {
		ticker := time.NewTicker(20 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				if !s.ping() {
					return
				}
			case <-stopPing:
				return
			}
		}
	}()
	if !s.send([]byte("ready")) {
		return
	}
	for {
		_ = c.SetReadDeadline(time.Now().Add(60 * time.Second))
		t, b, err := c.ReadMessage()
		if err != nil || t != websocket.TextMessage || !bytes.HasPrefix(b, []byte("W1.")) {
			return
		}
		if s.queued.Add(int64(len(b))) > 16<<20 {
			return
		}
		select {
		case s.queue <- b:
		default:
			return
		}
	}
}

func (s *slot) ping() bool {
	s.write.Lock()
	defer s.write.Unlock()
	if s.peer.WriteControl(websocket.PingMessage, nil, time.Now().Add(8*time.Second)) != nil {
		_ = s.peer.Close()
		return false
	}
	return true
}

func (s *slot) send(b []byte) bool {
	s.write.Lock()
	defer s.write.Unlock()
	_ = s.peer.SetWriteDeadline(time.Now().Add(8 * time.Second))
	if s.peer.WriteMessage(websocket.TextMessage, b) != nil {
		_ = s.peer.Close()
		return false
	}
	return true
}

func (e *edge) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if r.URL.RequestURI() != path || r.Header.Get("Origin") != "" {
		w.WriteHeader(404)
		return
	}
	if e.port > 0 {
		w.Header().Set("Alt-Svc", `h3=":`+strconv.Itoa(e.port)+`"; ma=3600`)
	}
	if r.Method == "GET" && websocket.IsWebSocketUpgrade(r) {
		if r.Header.Get("Sec-WebSocket-Protocol") == registerProtocol {
			e.attach(w, r)
		} else if e.front != nil {
			e.front.serve(w, r)
		} else {
			w.WriteHeader(404)
		}
		return
	}
	if !strings.HasPrefix(r.Header.Get("Authorization"), "Bearer ") {
		w.WriteHeader(403)
		return
	}
	id := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
	e.mu.RLock()
	s := e.slots[id]
	e.mu.RUnlock()
	if s == nil {
		w.WriteHeader(404)
		return
	}
	switch r.Method {
	case "POST":
		select {
		case e.transfers <- struct{}{}:
			defer func() { <-e.transfers }()
		default:
			w.WriteHeader(429)
			return
		}
		b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxFrame))
		if err != nil || !bytes.HasPrefix(b, []byte("W1.")) {
			w.WriteHeader(400)
			return
		}
		if !s.send(b) {
			w.WriteHeader(502)
			return
		}
		w.WriteHeader(204)
	case "GET":
		if !s.polling.CompareAndSwap(false, true) {
			w.WriteHeader(409)
			return
		}
		defer s.polling.Store(false)
		select {
		case b := <-s.queue:
			s.queued.Add(-int64(len(b)))
			w.Header().Set("Content-Type", "application/octet-stream")
			_, _ = w.Write(b)
		case <-time.After(15 * time.Second):
			w.WriteHeader(204)
		case <-s.done:
			w.WriteHeader(410)
		case <-r.Context().Done():
		}
	default:
		w.WriteHeader(405)
	}
}

// Dynamic TCP ports may be reserved for UDP by the OS (and vice versa). Never move an explicit port.
func listenPair(addr, family string) (net.Listener, net.PacketConn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, nil, err
	}
	for attempt := 0; attempt < 16; attempt++ {
		target := addr
		if port == "0" && attempt != 0 {
			target = net.JoinHostPort(host, strconv.Itoa(49152+rand.IntN(16384)))
		}
		u, err := net.ListenPacket("udp"+family, target)
		if err != nil {
			if port == "0" {
				continue
			}
			return nil, nil, err
		}
		t, err := net.Listen("tcp"+family, u.LocalAddr().String())
		if err == nil {
			return t, u, nil
		}
		_ = u.Close()
		if port != "0" {
			return nil, nil, err
		}
	}
	return nil, nil, net.InvalidAddrError("无法同时分配 TCP 与 UDP 端口")
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == "direct" {
		if err := desktop(); err != nil {
			log.Fatal(err)
		}
		return
	}
	secret, addr := os.Getenv("WHALE_EDGE_SECRET"), os.Getenv("WHALE_EDGE_ADDR")
	cert, key := os.Getenv("WHALE_EDGE_CERT"), os.Getenv("WHALE_EDGE_KEY")
	if !validToken(secret) || cert == "" || key == "" || addr == "" {
		log.Fatal("请设置边缘监听地址、TLS 证书和 32 字节独立密钥（无填充 base64url）")
	}
	ln, p, err := listenPair(addr, "")
	if err != nil {
		log.Fatal(err)
	}
	e := newEdge(secret, ln.Addr().(*net.TCPAddr).IP.IsLoopback())
	e.front, err = newFront(os.Getenv("WHALE_EDGE_RELAYS"))
	if err != nil {
		log.Fatal(err)
	}
	e.port = ln.Addr().(*net.TCPAddr).Port
	if match := os.Getenv("WHALE_EDGE_MATCH"); match != "" {
		stop, err := e.matcher(match)
		if err != nil {
			log.Fatal(err)
		}
		defer stop()
	}
	identity, err := tls.LoadX509KeyPair(cert, key)
	if err != nil {
		log.Fatal("边缘 TLS 身份加载失败")
	}
	cfg := &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{identity}}
	h3 := &http3.Server{TLSConfig: cfg.Clone(), Handler: e, MaxHeaderBytes: 8192, IdleTimeout: 45 * time.Second}
	h := &http.Server{Handler: e, TLSConfig: cfg, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 25 * time.Second, WriteTimeout: 30 * time.Second, IdleTimeout: 45 * time.Second, MaxHeaderBytes: 8192}
	go func() { log.Fatal(h3.Serve(p)) }()
	log.Printf("边缘服务已启用 TLS 与 HTTP/3 :%d match=%d", e.port, e.matchPort)
	log.Fatal(h.ServeTLS(ln, "", ""))
}
