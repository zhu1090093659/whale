package netutil

import (
	"math/rand/v2"
	"net/http"
	"testing"
)

func TestPropertyPF15_ClientIPTrustBoundaryCartesian(t *testing.T) {
	t.Parallel()
	rng := rand.New(rand.NewPCG(1501, 1502))

	peers := []struct {
		remote   string
		loopback bool
		wantPeer string
	}{
		{"127.0.0.1:4000", true, "127.0.0.1"},
		{"127.0.0.2:80", true, "127.0.0.2"},
		{"[::1]:443", true, "::1"},
		{"[::ffff:127.0.0.1]:8080", true, "::ffff:127.0.0.1"},
		{"127.0.0.1", true, "127.0.0.1"},
		{"203.0.113.10:5000", false, "203.0.113.10"},
		{"198.51.100.7:443", false, "198.51.100.7"},
		{"10.0.0.5:1234", false, "10.0.0.5"},
		{"[2001:db8::1]:443", false, "2001:db8::1"},
		{"", false, "local"},
	}
	realIPs := []string{"", " ", "198.51.100.20", " 2001:db8::9 "}
	xffs := []string{
		"",
		"192.0.2.1",
		"10.0.0.1, 10.0.0.2, 198.51.100.88",
		"10.0.0.1, ",
		"  203.0.113.99  ",
	}
	cfIPs := []string{"", "192.0.2.250"}

	for _, p := range peers {
		if got := IsLoopbackRemote(p.remote); got != p.loopback {
			t.Fatalf("IsLoopbackRemote(%q) = %v, want %v", p.remote, got, p.loopback)
		}
		for _, realIP := range realIPs {
			for _, xff := range xffs {
				for _, cf := range cfIPs {
					req := &http.Request{RemoteAddr: p.remote, Header: http.Header{}}
					if realIP != "" {
						req.Header.Set("X-Real-IP", realIP)
					}
					if xff != "" {
						req.Header.Set("X-Forwarded-For", xff)
					}
					if cf != "" {
						req.Header.Set("CF-Connecting-IP", cf)
					}
					got := ClientIP(req)
					if !p.loopback {
						if got != p.wantPeer {
							t.Fatalf("non-loopback peer=%q real=%q xff=%q cf=%q => got %q, want %q",
								p.remote, realIP, xff, cf, got, p.wantPeer)
						}
						continue
					}
					if got == "192.0.2.250" {
						t.Fatalf("ClientIP must never trust CF-Connecting-IP (peer=%q)", p.remote)
					}
					_ = rng.IntN(10)
				}
			}
		}
	}
}

func TestBearerTokenAndTimingSafeEqual(t *testing.T) {
	t.Parallel()
	if got := BearerToken("bearer   abc123 "); got != "abc123" {
		t.Fatalf("got %q, want abc123", got)
	}
	if got := BearerToken("Bearer a b"); got != "" {
		t.Fatalf("whitespace inside token must be rejected, got %q", got)
	}
	if got := BearerToken("Basic abc"); got != "" {
		t.Fatalf("non-bearer must be rejected, got %q", got)
	}
	if !TimingSafeEqualString("secret-1", "secret-1") || TimingSafeEqualString("secret-1", "secret-2") {
		t.Fatal("TimingSafeEqualString mismatch")
	}
}
