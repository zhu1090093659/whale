package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	quic "github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

// Desktop mode is a UDP-only TLS endpoint owned by the bridge process. There is no regional hop.
const directALPN = "whale-v1"
const directHello = "WQ1 /ios/v1 "
const directReady = "WQ1 OK\n"

type directLink struct {
	connection *quic.Conn
	pending    chan string
	bytes      atomic.Int64
}
type directHost struct {
	mu      sync.Mutex
	slots   map[string]*directLink
	output  io.Writer
	writing sync.Mutex
}

func (d *directHost) emit(line string) error {
	d.writing.Lock()
	defer d.writing.Unlock()
	_, err := io.WriteString(d.output, line+"\n")
	return err
}

// Parent IPC: +/- register or withdraw a random 32-byte slot, = transports one sealed W1 line.
func (d *directHost) control(line string) bool {
	if len(line) < 44 || !validToken(line[1:44]) {
		return false
	}
	id := line[1:44]
	d.mu.Lock()
	defer d.mu.Unlock()
	peer, exists := d.slots[id]
	switch line[0] {
	case '+':
		if len(line) != 44 || exists || len(d.slots) >= maxSlots {
			return false
		}
		d.slots[id] = nil
	case '-':
		delete(d.slots, id)
		if peer != nil {
			go peer.connection.CloseWithError(0, "closed")
		}
	case '=':
		if peer == nil {
			return true
		}
		body := line[44:]
		if len(body) > maxFrame || !strings.HasPrefix(body, "W1.") {
			return false
		}
		if peer.bytes.Add(int64(len(body))) <= 16<<20 {
			select {
			case peer.pending <- body:
				return true
			default:
			}
		}
		go peer.connection.CloseWithError(1, "busy")
	default:
		return false
	}
	return true
}

func (d *directHost) stream(conn *quic.Conn, input io.Reader, output io.Writer, flush func() error) {
	r := bufio.NewReaderSize(input, 1024)
	header, err := r.ReadSlice(10)
	if err != nil || len(header) != len(directHello)+44 || !strings.HasPrefix(string(header), directHello) {
		return
	}
	id := string(header[len(directHello) : len(header)-1])
	session := &directLink{connection: conn, pending: make(chan string, 64)}
	d.mu.Lock()
	if previous, ok := d.slots[id]; !ok || previous != nil {
		d.mu.Unlock()
		return
	}
	d.slots[id] = session
	d.mu.Unlock()
	defer func() {
		d.mu.Lock()
		defer d.mu.Unlock()
		if d.slots[id] == session {
			d.slots[id] = nil
			_ = d.emit("-" + id)
		}
	}()
	if _, err = io.WriteString(output, directReady); err != nil || flush() != nil || d.emit("+"+id) != nil {
		return
	}
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		s := bufio.NewScanner(r)
		s.Buffer(make([]byte, 8192), maxFrame+1)
		for s.Scan() {
			data := s.Text()
			if !strings.HasPrefix(data, "W1.") || d.emit("="+id+data) != nil {
				return
			}
		}
	}()
	for {
		select {
		case <-readerDone:
			return
		case <-conn.Context().Done():
			return
		case packet := <-session.pending:
			session.bytes.Add(-int64(len(packet)))
			if _, err = io.WriteString(output, packet+"\n"); err != nil || flush() != nil {
				return
			}
		}
	}
}

func (d *directHost) serve(conn *quic.Conn) {
	defer conn.CloseWithError(0, "closed")
	// Idle QUIC handshakes, unknown slots and unconfirmed headers must not reserve a worker.
	deadline := time.AfterFunc(6*time.Second, func() { _ = conn.CloseWithError(1, "timeout") })
	defer deadline.Stop()
	switch conn.ConnectionState().TLS.NegotiatedProtocol {
	case directALPN:
		s, err := conn.AcceptStream(conn.Context())
		if err != nil {
			return
		}
		d.stream(conn, s, s, func() error { deadline.Stop(); return nil })
	case http3.NextProtoH3:
		var used atomic.Bool
		server := &http3.Server{MaxHeaderBytes: 8192, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.ProtoMajor != 3 || r.Method != "POST" || r.URL.RequestURI() != path || r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" || r.Header.Get("Origin") != "" || !used.CompareAndSwap(false, true) {
				w.WriteHeader(403)
				return
			}
			defer conn.CloseWithError(0, "closed")
			w.Header().Set("Content-Type", "application/octet-stream")
			w.Header().Set("Cache-Control", "no-store")
			w.Header().Set("Whale-Direct", directALPN)
			w.WriteHeader(http.StatusOK)
			f := http.NewResponseController(w)
			if f.Flush() != nil {
				return
			}
			d.stream(conn, r.Body, w, func() error { deadline.Stop(); return f.Flush() })
		})}
		_ = server.ServeQUICConn(conn)
	}
}

func (d *directHost) listen(packet net.PacketConn, cert tls.Certificate) error {
	cfg := &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}, NextProtos: []string{directALPN, http3.NextProtoH3}}
	listener, err := quic.Listen(packet, cfg, &quic.Config{
		HandshakeIdleTimeout:           4 * time.Second,
		MaxIdleTimeout:                 40 * time.Second,
		KeepAlivePeriod:                15 * time.Second,
		InitialStreamReceiveWindow:     1 << 20,
		MaxStreamReceiveWindow:         8 << 20,
		InitialConnectionReceiveWindow: 2 << 20,
		MaxConnectionReceiveWindow:     16 << 20,
		MaxIncomingStreams:             4,
		MaxIncomingUniStreams:          4,
	})
	if err != nil {
		return err
	}
	defer listener.Close()
	if err = d.emit("READY"); err != nil {
		return err
	}
	workers := make(chan struct{}, maxSlots)
	for {
		conn, err := listener.Accept(context.Background())
		if err != nil {
			return err
		}
		select {
		case workers <- struct{}{}:
			go func() { defer func() { <-workers }(); d.serve(conn) }()
		default:
			_ = conn.CloseWithError(1, "busy")
		}
	}
}

func desktop() error {
	cert, err := tls.LoadX509KeyPair(os.Getenv("DSH_REMOTE_QUIC_CERT"), os.Getenv("DSH_REMOTE_QUIC_KEY"))
	if err != nil {
		return errors.New("无法加载本机直连证书")
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil || leaf.VerifyHostname(os.Getenv("DSH_REMOTE_QUIC_HOST")) != nil || time.Now().Before(leaf.NotBefore) || !time.Now().Before(leaf.NotAfter) {
		return errors.New("直连证书名称或有效期不匹配")
	}
	addr := os.Getenv("DSH_REMOTE_QUIC_ADDR")
	if addr == "" {
		return errors.New("缺少直连监听地址")
	}
	p, err := net.ListenPacket("udp", addr)
	if err != nil {
		return errors.New("无法绑定直连 UDP 端口")
	}
	defer p.Close()
	d := &directHost{slots: make(map[string]*directLink), output: os.Stdout}
	end := make(chan error, 1)
	go func() { end <- d.listen(p, cert) }()
	go func() {
		s := bufio.NewScanner(os.Stdin)
		s.Buffer(make([]byte, 8192), maxFrame+128)
		for s.Scan() {
			if !d.control(s.Text()) {
				end <- fmt.Errorf("无效的本机控制消息")
				return
			}
		}
		end <- s.Err()
	}()
	return <-end
}
