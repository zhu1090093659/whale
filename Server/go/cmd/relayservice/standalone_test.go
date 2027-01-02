package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/relay"
)

func TestStandaloneConfigIsolation(t *testing.T) {
	for _, key := range []string{"DATABASE_PATH", "RELAY_INTERNAL_SECRET", "RELAY_GRANT_URL", "RELAY_CONNECTOR_URL", "RELAY_RENDEZVOUS_POSTGRES_URL"} {
		if _, _, err := parseOptions(nil, lookupFrom(map[string]string{key: "do-not-log"})); err == nil || !strings.Contains(err.Error(), key) || strings.Contains(err.Error(), "do-not-log") {
			t.Fatalf("conflict %s", key)
		}
	}
	for _, args := range [][]string{{"--port", "0"}, {"--max-hosts", "0"}, {"--invite", "not-a-real-invite"}} {
		if _, _, err := parseOptions(args, lookupFrom(nil)); err == nil {
			t.Fatal("accepted unsupported CLI input")
		}
	}
	if _, err := readConfig("", instanceConfig{}, true, nil); err == nil || !strings.Contains(err.Error(), "--port") {
		t.Fatal("missing non-interactive configuration accepted")
	}
	cfg, err := readConfig("", instanceConfig{}, true, bufio.NewScanner(strings.NewReader("wss://Relay.Example.org:443\n443\nauto\n")))
	if err != nil || cfg.PublicOrigin != "wss://relay.example.org" || cfg.TLS != "auto" || cfg.MaxHosts != 1 {
		t.Fatalf("interactive defaults: %+v %v", cfg, err)
	}
	cfg.Port = 8848
	if _, err := readConfig("", cfg, true, nil); err == nil {
		t.Fatal("ACME on nonstandard port")
	}
	cfg.TLS = "pinned"
	if _, err := readConfig("", cfg, true, nil); err == nil {
		t.Fatal("pin on domain")
	}
	cfg.TLS = "files"
	if _, err := readConfig("", cfg, true, nil); err == nil {
		t.Fatal("missing certificate")
	}
}

func TestStandaloneDirectoryAndIdentity(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "个人中继")
	lock, fresh, err := openDirectory(dir)
	if err != nil || !fresh {
		t.Fatalf("init: %v", err)
	}
	defer lock.Close()
	if other, _, err := openDirectory(dir); err == nil {
		other.Close()
		t.Fatal("second writer")
	}
	cfg, err := readConfig(dir, instanceConfig{PrivateIdentity: relay.PrivateIdentity{PublicOrigin: "wss://203.0.113.10:8443"}, Port: 8443}, true, nil)
	if err != nil || cfg.TLS != "pinned" {
		t.Fatalf("IP config: %v", err)
	}
	key, err := loadIdentity(dir, &cfg, true)
	if err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(cfg)
	raw, _ := x509.MarshalECPrivateKey(key)
	for name, payload := range map[string][]byte{"identity.key": raw, "instance.json": data} {
		if err := saveFile(dir, name, payload); err != nil {
			t.Fatal(err)
		}
	}
	app, err := relay.OpenStandalone(filepath.Join(dir, "standalone.sqlite"), cfg.PrivateIdentity, 1, true, obs.New(io.Discard, io.Discard))
	if err != nil {
		t.Fatal(err)
	}
	if err := app.Close(); err != nil {
		t.Fatal(err)
	}
	if err := lock.Close(); err != nil {
		t.Fatal(err)
	}
	lock, fresh, err = openDirectory(dir)
	if err != nil || fresh {
		t.Fatalf("reopen: %v", err)
	}
	defer lock.Close()
	restored, err := readConfig(dir, instanceConfig{MaxHosts: 2}, false, nil)
	if err != nil || restored.PrivateIdentity != cfg.PrivateIdentity || restored.MaxHosts != 2 {
		t.Fatalf("lost identity on restart: %v", err)
	}
	if _, err := loadIdentity(dir, &restored, false); err != nil {
		t.Fatal(err)
	}
	if _, err := readConfig(dir, instanceConfig{Port: 8444}, false, nil); err == nil {
		t.Fatal("changed announcement without confirmation")
	}
	if err := saveFile(dir, "identity.key", []byte("broken")); err != nil {
		t.Fatal(err)
	}
	if _, err := loadIdentity(dir, &restored, false); err == nil {
		t.Fatal("reminted damaged identity")
	}
	_ = lock.Close()
	if err := os.Remove(filepath.Join(dir, "identity.key")); err != nil {
		t.Fatal(err)
	}
	if other, _, err := openDirectory(dir); err == nil {
		other.Close()
		t.Fatal("missing identity accepted")
	}
}

func TestStandaloneTLSLifecycleAndAdmin(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "relay")
	lock, _, err := openDirectory(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	const ip = "203.0.113.10"
	cfg := instanceConfig{PrivateIdentity: relay.PrivateIdentity{PublicOrigin: "wss://" + ip}, TLS: "pinned"}
	key, err := loadIdentity(dir, &cfg, true)
	if err != nil {
		t.Fatal(err)
	}
	certs, err := newCertificates(dir, cfg, key)
	if err != nil {
		t.Fatal(err)
	}
	cert := certs.current.Load()
	if len(cert.Leaf.Issuer.Names) == 0 || !bytes.Equal(cert.Leaf.RawIssuer, cert.Leaf.RawSubject) {
		t.Fatal("self-signed certificate needs a nonempty matching issuer for JVM clients")
	}
	hash := sha256.Sum256(cert.Leaf.RawSubjectPublicKeyInfo)
	if cfg.Pin != base64.RawURLEncoding.EncodeToString(hash[:]) || cert.Leaf.VerifyHostname(ip) != nil {
		t.Fatal("pin or IP SAN mismatch")
	}
	if _, err := certs.config().GetCertificate(&tls.ClientHelloInfo{ServerName: "unrelated.example"}); err == nil {
		t.Fatal("wrong SNI allowed")
	}
	renewed, err := certs.pinned(time.Now().Add(70 * 24 * time.Hour))
	if err != nil {
		t.Fatal(err)
	}
	next, err := x509.ParseCertificate(renewed.Certificate[0])
	if err != nil || bytes.Equal(next.Raw, cert.Leaf.Raw) || !bytes.Equal(next.RawSubjectPublicKeyInfo, cert.Leaf.RawSubjectPublicKeyInfo) {
		t.Fatal("renewal changed key or failed")
	}
	app, err := relay.OpenStandalone(filepath.Join(dir, "test.db"), cfg.PrivateIdentity, 1, true, obs.New(io.Discard, io.Discard))
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	var output bytes.Buffer
	administer(bufio.NewScanner(strings.NewReader("invite\nlist\ncancel\n")), &output, app, func() {})
	var invitation relay.Invitation
	for _, line := range strings.Split(output.String(), "\n") {
		if strings.HasPrefix(line, "{") {
			if err := json.Unmarshal([]byte(line), &invitation); err != nil {
				t.Fatal(err)
			}
		}
	}
	if len(invitation.Invite) != 43 || invitation.Pin != cfg.Pin || invitation.Relay != relay.StandaloneVersion || strings.Count(output.String(), invitation.Invite) != 1 {
		t.Fatal("invitation missing or repeated")
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- serveStandalone(ctx, ln, app, certs) }()
	roots := x509.NewCertPool()
	roots.AddCert(cert.Leaf)
	tr := &http.Transport{TLSClientConfig: &tls.Config{ServerName: ip, RootCAs: roots, MinVersion: tls.VersionTLS12}}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: 3 * time.Second}
	req, _ := http.NewRequest("GET", "https://"+ln.Addr().String()+"/healthz", nil)
	req.Host = ip
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	payload, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if resp.StatusCode != 200 || resp.ProtoMajor != 1 || !bytes.Contains(payload, []byte(cfg.InstanceID)) || bytes.Contains(payload, []byte(invitation.Invite)) {
		t.Fatal("bad TLS health response")
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	cfg.TLS = "files"
	cfg.KeyFile = filepath.Join(dir, "test.key")
	cfg.CertFile = filepath.Join(dir, "test.crt")
	raw, _ := x509.MarshalECPrivateKey(key)
	if err := saveFile(dir, "test.key", pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: raw})); err != nil {
		t.Fatal(err)
	}
	if err := saveFile(dir, "test.crt", pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert.Certificate[0]})); err != nil {
		t.Fatal(err)
	}
	files, err := newCertificates(dir, cfg, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := files.refresh(cert.Leaf.NotAfter); err == nil {
		t.Fatal("expired certificate accepted")
	}
	cfg.PublicOrigin = "wss://relay.example.org"
	if _, err := newCertificates(dir, cfg, key); err == nil {
		t.Fatal("wrong SAN accepted")
	}
	cfg.TLS = "auto"
	automatic, err := newCertificates(dir, cfg, key)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := automatic.config().GetCertificate(&tls.ClientHelloInfo{ServerName: "relay.example.org"}); err == nil {
		t.Fatal("not-yet-issued served")
	}
}
