package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	quic "github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

type notices chan string

func (q notices) Write(b []byte) (int, error) { q <- string(b); return len(b), nil }
func (q notices) expect(t *testing.T, expected string) {
	t.Helper()
	select {
	case got := <-q:
		if got != expected+"\n" {
			t.Fatal("unexpected pipe event")
		}
	case <-time.After(4 * time.Second):
		t.Fatal("missing pipe event")
	}
}

func directClient(ctx context.Context, addr string, cfg *tls.Config, mode string) (io.Reader, io.Writer, func(), error) {
	if mode == directALPN {
		cfg.NextProtos = []string{mode}
		c, err := quic.DialAddr(ctx, addr, cfg, nil)
		if err != nil {
			return nil, nil, nil, err
		}
		closeClient := func() { _ = c.CloseWithError(0, "done") }
		if state := c.ConnectionState().TLS; state.Version != tls.VersionTLS13 || state.NegotiatedProtocol != mode {
			closeClient()
			return nil, nil, nil, fmt.Errorf("wrong ALPN")
		}
		s, err := c.OpenStreamSync(ctx)
		if err != nil {
			closeClient()
			return nil, nil, nil, err
		}
		_ = s.SetDeadline(time.Now().Add(8 * time.Second))
		return s, s, closeClient, nil
	}
	tr := &http3.Transport{TLSClientConfig: cfg}
	reader, writer := io.Pipe()
	req, _ := http.NewRequestWithContext(ctx, "POST", "https://"+addr+path, reader)
	req.Header.Set("Content-Type", "application/octet-stream")
	resp, err := tr.RoundTrip(req)
	if err != nil {
		tr.Close()
		return nil, nil, nil, err
	}
	stop := func() { _ = writer.Close(); _ = resp.Body.Close(); _ = tr.Close() }
	if resp.StatusCode != 200 || resp.ProtoMajor != 3 || resp.TLS.NegotiatedProtocol != "h3" || resp.Header.Get("Whale-Direct") != directALPN {
		stop()
		return nil, nil, nil, fmt.Errorf("not a direct H3 stream")
	}
	return resp.Body, writer, stop, nil
}

func TestDesktopDirectQUIC(t *testing.T) {
	certs := httptest.NewTLSServer(http.NotFoundHandler())
	defer certs.Close()
	pool := x509.NewCertPool()
	pool.AddCert(certs.Certificate())
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	ch := make(notices, 32)
	d := &directHost{output: ch, slots: map[string]*directLink{}}
	go func() { _ = d.listen(udp, certs.TLS.Certificates[0]) }()
	ch.expect(t, "READY")
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	bad := &tls.Config{RootCAs: pool, ServerName: "wrong.invalid", NextProtos: []string{directALPN}}
	if c, err := quic.DialAddr(ctx, udp.LocalAddr().String(), bad, nil); err == nil {
		c.CloseWithError(0, "")
		t.Fatal("trusted the wrong certificate")
	}
	for _, mode := range []string{directALPN, "h3"} {
		t.Run(mode, func(t *testing.T) {
			slot := token()
			if !d.control("+" + slot) {
				t.Fatal("registration")
			}
			cfg := &tls.Config{RootCAs: pool, MinVersion: tls.VersionTLS13}
			addr := udp.LocalAddr().String()
			r, w, closeClient, err := directClient(ctx, addr, cfg.Clone(), mode)
			if err != nil {
				t.Fatal(err)
			}
			defer closeClient()
			if _, err = io.WriteString(w, directHello+slot+"\n"); err != nil {
				t.Fatal(err)
			}
			read := bufio.NewReader(r)
			if line, err := read.ReadString(10); err != nil || line != directReady {
				t.Fatal("preface", err)
			}
			ch.expect(t, "+"+slot)
			for i := 1; i <= 3; i++ {
				packet := fmt.Sprintf("W1.d.%d.%s.%s", i, token(), strings.Repeat("v", i*8192))
				if _, err = io.WriteString(w, packet+"\n"); err != nil {
					t.Fatal(err)
				}
				ch.expect(t, "="+slot+packet)
				if !d.control("=" + slot + packet) {
					t.Fatal("IPC failed")
				}
				if line, err := read.ReadString(10); err != nil || line != packet+"\n" {
					t.Fatal("missing downstream", err)
				}
			}
			badRead, badWrite, stop, err := directClient(ctx, addr, cfg.Clone(), mode)
			if err != nil {
				t.Fatal(err)
			}
			defer stop()
			_, _ = io.WriteString(badWrite, directHello+slot+"\n")
			if line, _ := bufio.NewReader(badRead).ReadString(10); line == directReady {
				t.Fatal("duplicate stream stole slot")
			}
			if !d.control("-" + slot) {
				t.Fatal("revoke")
			}
			if _, err := read.ReadByte(); err == nil {
				t.Fatal("still readable after revoke")
			}
		})
	}
}

// Invoked only by the JVM cross-repository fixture. It replaces the unavailable OS QUIC runtime, not the AEAD/business code.
func TestDirectClientPipe(t *testing.T) {
	addr := os.Getenv("WHALE_DEVICE_ADDR")
	if addr == "" {
		t.Skip("JVM transport fixture only")
	}
	host, _, err := net.SplitHostPort(addr)
	if err != nil || host != "127.0.0.1" {
		t.Fatal("not loopback")
	}
	mode := os.Getenv("WHALE_DEVICE_MODE")
	if mode != directALPN && mode != "h3" {
		t.Fatal("invalid mode")
	}
	roots := x509.NewCertPool()
	der, err := os.ReadFile(os.Getenv("WHALE_DEVICE_CA"))
	if err != nil || !roots.AppendCertsFromPEM(der) {
		t.Fatal("missing test root")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	r, w, stop, err := directClient(ctx, addr, &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS13}, mode)
	if err != nil {
		t.Fatal(err)
	}
	defer stop()
	done := make(chan struct{})
	go func() { _, _ = io.Copy(w, os.Stdin); close(done) }()
	go func() { _, _ = io.Copy(os.Stdout, r) }()
	select {
	case <-done:
	case <-ctx.Done():
		t.Fatal("fixture deadline")
	}
}
