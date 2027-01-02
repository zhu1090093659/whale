package main

import (
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"math/big"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"

	"golang.org/x/crypto/acme"
	"golang.org/x/crypto/acme/autocert"
)

// Provision off the handshake path: an arbitrary ClientHello cannot trigger
// issuance, choose a name, request extra RSA certificates, or stall the listener.
type certificates struct {
	host    string
	cfg     instanceConfig
	key     *ecdsa.PrivateKey
	acme    *autocert.Manager
	current atomic.Pointer[tls.Certificate]
}

func newCertificates(dir string, cfg instanceConfig, key *ecdsa.PrivateKey) (*certificates, error) {
	u, _ := url.Parse(cfg.PublicOrigin)
	c := &certificates{host: u.Hostname(), cfg: cfg, key: key}
	if cfg.TLS == "auto" {
		cache := filepath.Join(dir, "standalone-acme")
		if err := os.MkdirAll(cache, 0700); err != nil {
			return nil, err
		}
		info, err := os.Lstat(cache)
		if err != nil || !info.IsDir() || privateAccess(cache, info) != nil {
			return nil, errors.New("ACME 缓存目录不安全")
		}
		c.acme = &autocert.Manager{Prompt: autocert.AcceptTOS, HostPolicy: autocert.HostWhitelist(c.host), Cache: autocert.DirCache(cache), Client: &acme.Client{Key: key, DirectoryURL: autocert.DefaultACMEDirectory}}
	} else if err := c.refresh(time.Now()); err != nil {
		return nil, err
	}
	return c, nil
}

func (c *certificates) pinned(now time.Time) (*tls.Certificate, error) {
	if v := c.current.Load(); v != nil && v.Leaf.NotAfter.After(now.Add(30*24*time.Hour)) {
		return v, nil
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return nil, err
	}
	// A self-signed leaf is its own issuer. JVM/Android X.509 parsers reject
	// an empty issuer DN even with a valid IP SAN. Host verification still uses SAN.
	leaf := &x509.Certificate{
		Subject:      pkix.Name{CommonName: "Whale standalone relay"},
		SerialNumber: serial, NotBefore: now.Add(-5 * time.Minute), NotAfter: now.Add(90 * 24 * time.Hour),
		IPAddresses: []net.IP{net.ParseIP(c.host)}, KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, BasicConstraintsValid: true}
	der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &c.key.PublicKey, c.key)
	if err != nil {
		return nil, err
	}
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: c.key}, nil
}

func (c *certificates) refresh(now time.Time) error {
	var cert *tls.Certificate
	var err error
	switch c.cfg.TLS {
	case "files":
		if err := checkedFile(c.cfg.KeyFile); err != nil {
			return err
		}
		var pair tls.Certificate
		pair, err = tls.LoadX509KeyPair(c.cfg.CertFile, c.cfg.KeyFile)
		cert = &pair
	case "pinned":
		cert, err = c.pinned(now)
	case "auto":
		cert, err = c.acme.GetCertificate(&tls.ClientHelloInfo{ServerName: c.host, SupportedCurves: []tls.CurveID{tls.CurveP256}, SignatureSchemes: []tls.SignatureScheme{tls.ECDSAWithP256AndSHA256}, CipherSuites: []uint16{tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256}})
	}
	if err != nil || cert == nil || len(cert.Certificate) == 0 {
		return errors.New("证书不可用：请核对域名解析和 TCP 443 验证，或检查证书链与私钥")
	}
	copyCert := *cert
	copyCert.Leaf, err = x509.ParseCertificate(cert.Certificate[0])
	if err != nil || copyCert.Leaf.VerifyHostname(c.host) != nil || now.Before(copyCert.Leaf.NotBefore) || !now.Before(copyCert.Leaf.NotAfter) {
		return errors.New("证书身份或有效期不符，请检查 SAN、系统时钟并续签")
	}
	c.current.Store(&copyCert)
	return nil
}

func (c *certificates) config() *tls.Config {
	protos := []string{"http/1.1"}
	if c.acme != nil {
		protos = append(protos, acme.ALPNProto)
	}
	// Re-check certificate validity on every connection, including after renewal fails.
	return &tls.Config{SessionTicketsDisabled: true, MinVersion: tls.VersionTLS12, NextProtos: protos, GetCertificate: func(hello *tls.ClientHelloInfo) (*tls.Certificate, error) {
		if !strings.EqualFold(hello.ServerName, c.host) && (hello.ServerName != "" || net.ParseIP(c.host) == nil) {
			return nil, errors.New("TLS 入口不匹配")
		}
		if c.acme != nil && len(hello.SupportedProtos) == 1 && hello.SupportedProtos[0] == acme.ALPNProto {
			return c.acme.GetCertificate(hello)
		}
		cert := c.current.Load()
		now := time.Now()
		if cert == nil || now.Before(cert.Leaf.NotBefore) || !now.Before(cert.Leaf.NotAfter) {
			return nil, errors.New("TLS 证书未就绪或已经过期")
		}
		return cert, nil
	}}
}
