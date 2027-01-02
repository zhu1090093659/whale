package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"io"
	"math/big"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/relay"
)

// Run the real bridge, including its private gate, pairing service and AEAD,
// against Go on loopback. Node drives the phone protocol through a WSS pipe.
func TestStandaloneHostInterop(t *testing.T) {
	if os.Getenv("WHALE_BRIDGE_DIR") == "" {
		t.Skip("set WHALE_BRIDGE_DIR to the companion dsh-remote-bridge package")
	}
	t.Run("domain-files", func(t *testing.T) { exerciseHost(t, "relay.example.org", "files") })
	t.Run("ip-pinned", func(t *testing.T) { exerciseHost(t, "203.0.113.10", "pinned") })
}

func exerciseHost(t *testing.T, host, mode string) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	port := ln.Addr().(*net.TCPAddr).Port
	authority := net.JoinHostPort(host, strconv.Itoa(port))
	cfg := instanceConfig{PrivateIdentity: relay.PrivateIdentity{PublicOrigin: "wss://" + authority}, TLS: mode}
	dir := t.TempDir()
	if err := protectDirectory(dir); err != nil {
		t.Fatal(err)
	}
	key, err := loadIdentity(dir, &cfg, true)
	if err != nil {
		t.Fatal(err)
	}
	// The test leaf is trusted only by the two fixture clients; no machine-wide roots.
	var ca string
	if mode == "files" {
		now := time.Now()
		leaf := &x509.Certificate{Subject: pkix.Name{CommonName: host}, SerialNumber: big.NewInt(1),
			DNSNames: []string{host}, NotBefore: now.Add(-time.Minute), NotAfter: now.Add(time.Hour),
			KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
		der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
		if err != nil {
			t.Fatal(err)
		}
		ca = string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
		raw, err := x509.MarshalECPrivateKey(key)
		if err != nil {
			t.Fatal(err)
		}
		if err := saveFile(dir, "domain.key", pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: raw})); err != nil {
			t.Fatal(err)
		}
		if err := saveFile(dir, "domain.crt", []byte(ca)); err != nil {
			t.Fatal(err)
		}
		cfg.CertFile = filepath.Join(dir, "domain.crt")
		cfg.KeyFile = filepath.Join(dir, "domain.key")
	}
	certs, err := newCertificates(dir, cfg, key)
	if err != nil {
		t.Fatal(err)
	}
	app, err := relay.OpenStandalone(filepath.Join(dir, "test.db"), cfg.PrivateIdentity, 1, true, obs.New(io.Discard, io.Discard))
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	invite, err := app.Invite()
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	done := make(chan error, 1)
	go func() { done <- serveStandalone(ctx, ln, app, certs) }()
	defer func() {
		cancel()
		if err := <-done; err != nil {
			t.Error(err)
		}
	}()
	cmd := exec.CommandContext(ctx, "node", "--experimental-transform-types", "testdata/standalone-interop.mjs")
	cmd.Stderr = os.Stderr
	in, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = in.Close()
		if err := cmd.Wait(); err != nil {
			t.Error(err)
		}
	}()
	if err := json.NewEncoder(in).Encode(map[string]any{"invite": invite, "home": dir, "ca": ca}); err != nil {
		t.Fatal(err)
	}
	scanner := bufio.NewScanner(out)
	scanner.Buffer(make([]byte, 64<<10), 16<<20)
	roots := x509.NewCertPool()
	roots.AddCert(certs.current.Load().Leaf)
	dialer := websocket.Dialer{TLSClientConfig: &tls.Config{ServerName: host, RootCAs: roots, MinVersion: tls.VersionTLS12}, HandshakeTimeout: 5 * time.Second}
	var phone *websocket.Conn
	defer func() {
		if phone != nil {
			_ = phone.Close()
		}
	}()
	var route string
	verified := false
	for scanner.Scan() {
		line := scanner.Text()
		switch {
		case strings.HasPrefix(line, "dial:"):
			next := strings.TrimPrefix(line, "dial:")
			if len(next) != 22 || route != "" && route != next {
				t.Fatal("host did not return a stable route")
			}
			if phone != nil {
				_ = phone.Close()
			}
			route = next
			phone, _, err = dialer.DialContext(ctx, "wss://"+ln.Addr().String()+"/ios/v1", http.Header{"Host": {authority}, "X-Whale-Route": {route}})
			if err != nil {
				t.Fatal(err)
			}
		case phone != nil && strings.HasPrefix(line, "send:"):
			payload := strings.TrimPrefix(line, "send:")
			if strings.Contains(payload, "pair.begin") || strings.Contains(payload, "session.prompt") || strings.Contains(payload, "deviceToken") {
				t.Fatal("plaintext request")
			}
			if err := phone.WriteMessage(websocket.TextMessage, []byte(payload)); err != nil {
				t.Fatal(err)
			}
		case phone != nil && line == "read":
			_ = phone.SetReadDeadline(time.Now().Add(4 * time.Second))
			_, payload, err := phone.ReadMessage()
			if err != nil {
				t.Fatal(err)
			}
			if strings.Contains(string(payload), "deviceToken") {
				t.Fatal("plaintext pairing response")
			}
			if err := json.NewEncoder(in).Encode(string(payload)); err != nil {
				t.Fatal(err)
			}
		case line == "verified":
			verified = true
			_ = in.Close()
		default:
			t.Fatal("unexpected interop output")
		}
	}
	if !verified || scanner.Err() != nil {
		t.Fatal("pairing, reconnect or release failed")
	}
	list, err := app.Bindings()
	if err != nil || len(list) != 0 {
		t.Fatal("binding not released")
	}
}
