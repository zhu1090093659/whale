package api

import (
	"net/http"
	"strconv"
	"testing"
	"time"
)

const testOtherIP = "198.51.100.10"

func freezeLimiter(h *harness) {
	fixed := time.Unix(1_700_000_010, 0)
	h.app.limiter.now = func() time.Time { return fixed }
}

func appleLogin(t *testing.T, h *harness, sub string, headers map[string]string) callResult {
	t.Helper()
	return h.call(http.MethodPost, "/v1/auth/apple", callOptions{
		json:    map[string]any{"identityToken": h.apple.sign(t, appleClaims(map[string]any{"sub": sub, "nonce": "n" + sub}), nil), "nonce": "n" + sub},
		headers: headers,
	})
}

func TestAppleSignInRateLimitPerIP(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	freezeLimiter(h)
	for i := 0; i < authPerIP; i++ {
		h.expectStatus(appleLogin(t, h, "apple-rate-"+string(rune('a'+i)), map[string]string{"x-forwarded-for": "198.51.100.9"}), http.StatusOK, "ok")
	}
	h.expectError(appleLogin(t, h, "apple-rate-over", map[string]string{"x-forwarded-for": "198.51.100.9"}), http.StatusTooManyRequests, "rate_limited", "over")
	h.expectStatus(appleLogin(t, h, "apple-rate-other", map[string]string{"x-forwarded-for": testOtherIP}), http.StatusOK, "other IP")
}

func TestAppleSignInRateLimitIgnoresSpoofedForwardedFor(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	freezeLimiter(h)
	spoof := func(i int) map[string]string {
		return map[string]string{"x-forwarded-for": "10.0.0." + itoaForTest(i) + ", 198.51.100.77"}
	}
	for i := 0; i < authPerIP; i++ {
		h.expectStatus(appleLogin(t, h, "apple-spoof-"+itoaForTest(i), spoof(i)), http.StatusOK, "ok")
	}
	h.expectError(appleLogin(t, h, "apple-spoof-over", spoof(authPerIP)), http.StatusTooManyRequests, "rate_limited", "spoof over")
}

func TestAppleSignInRateLimitPrefersRealIP(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	freezeLimiter(h)
	for i := 0; i < authPerIP; i++ {
		h.expectStatus(appleLogin(t, h, "apple-real-"+itoaForTest(i), map[string]string{"x-real-ip": "203.0.113.5", "x-forwarded-for": "10.1.0." + itoaForTest(i)}), http.StatusOK, "ok")
	}
	h.expectError(appleLogin(t, h, "apple-real-over", map[string]string{"x-real-ip": "203.0.113.5", "x-forwarded-for": "10.1.0.250"}), http.StatusTooManyRequests, "rate_limited", "real-ip over")
}

func TestClientIPTrustsForwardedHeadersOnlyFromLoopbackPeer(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name, remote, want string
		headers            map[string]string
	}{
		{"direct ignores headers", "203.0.113.9:4010", "203.0.113.9", map[string]string{"x-forwarded-for": "10.0.0.1", "x-real-ip": "10.0.0.2"}},
		{"direct no headers", "203.0.113.10:4010", "203.0.113.10", nil},
		{"loopback prefers real-ip", "127.0.0.1:4010", "198.51.100.20", map[string]string{"x-real-ip": "198.51.100.20", "x-forwarded-for": "10.0.0.1"}},
		{"loopback last xff", "127.0.0.1:4010", "198.51.100.21", map[string]string{"x-forwarded-for": "10.0.0.1, 10.0.0.2, 198.51.100.21"}},
		{"loopback fallback", "[::1]:4010", "::1", nil},
		{"empty remote", "", "local", map[string]string{"x-real-ip": "198.51.100.22"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := &http.Request{RemoteAddr: tc.remote, Header: http.Header{}}
			for k, v := range tc.headers {
				req.Header.Set(k, v)
			}
			if got := clientIP(req); got != tc.want {
				t.Fatalf("got %q want %q", got, tc.want)
			}
		})
	}
}

func TestTokenRateLimitPerSession(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	freezeLimiter(h)
	tok, _ := h.signedInUser("rate-token")
	for i := 0; i < tokenPerToken; i++ {
		h.expectStatus(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusOK, "ok")
	}
	h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusTooManyRequests, "rate_limited", "over")
	other, _ := h.signedInUser("rate-token-other")
	h.expectStatus(h.call(http.MethodGet, "/v1/me", callOptions{token: other}), http.StatusOK, "other token")
}

func itoaForTest(v int) string { return strconv.Itoa(v) }
