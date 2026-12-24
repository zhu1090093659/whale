package api

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
)

func stringPointer(v string) *string { return &v }

func harnessWithKey(t *testing.T, mutate func(*config.Config)) (*harness, *assertionFixture) {
	t.Helper()
	key := newAssertionKey(t, testAssertionKid)
	h := newHarness(t, func(cfg *config.Config) {
		cfg.AssertionKeyJWK = key.env
		cfg.AccountServiceOrigin = stringPointer(testServiceOrigin)
		if mutate != nil {
			mutate(cfg)
		}
	})
	return h, key
}

func TestJWKSPublishesOnlyThePublicKey(t *testing.T) {
	t.Parallel()
	h, key := harnessWithKey(t, nil)
	res := h.call(http.MethodGet, jwksPath, callOptions{})
	h.expectStatus(res, http.StatusOK, "JWKS")
	keys, _ := res.body["keys"].([]any)
	jwk, _ := keys[0].(map[string]any)
	if res.header.Get("cache-control") != "public, max-age=300" || len(keys) != 1 ||
		strings.Join(keysOf(jwk), ",") != "alg,crv,kid,kty,x,y" ||
		jwk["kty"] != "EC" || jwk["crv"] != "P-256" || jwk["alg"] != "ES256" || jwk["kid"] != testAssertionKid ||
		jwk["x"] != key.public.X || jwk["y"] != key.public.Y {
		t.Fatalf("bad JWKS: hdr=%q body=%v", res.header.Get("cache-control"), res.body)
	}
	if _, leaked := jwk["d"]; leaked {
		t.Fatal("leaked private d")
	}
	h.expectError(h.call(http.MethodPost, jwksPath, callOptions{}), http.StatusMethodNotAllowed, "method_not_allowed", "POST")
}

func TestAssertionIsVerifiableAgainstJWKS(t *testing.T) {
	t.Parallel()
	h, _ := harnessWithKey(t, nil)
	tok, user := h.signedInUser("assertion-sub")
	jwk := h.call(http.MethodGet, jwksPath, callOptions{}).body["keys"].([]any)[0].(map[string]any)

	issued := h.call(http.MethodPost, "/v1/auth/assertion", callOptions{token: tok})
	h.expectStatus(issued, http.StatusOK, "assertion")
	if strings.Join(keysOf(issued.body), ",") != "assertion,expiresAt" {
		t.Fatalf("bad keys: %v", keysOf(issued.body))
	}
	hdr, claims := verifyAssertion(t, issued.body["assertion"].(string), jwk)
	iat, exp := claims["iat"].(float64), claims["exp"].(float64)
	jti, _ := claims["jti"].(string)
	if hdr["alg"] != "ES256" || hdr["typ"] != "JWT" || hdr["kid"] != testAssertionKid ||
		claims["aud"] != AssertionAudience || claims["sub"] != user["id"] || claims["iss"] != testServiceOrigin ||
		claims["name"] != nil || exp-iat != AssertionTTL || int64(issued.body["expiresAt"].(float64)) != int64(exp) ||
		len(jti) != 22 {
		t.Fatalf("bad assertion: hdr=%v claims=%v body=%v", hdr, claims, issued.body)
	}
	if delta := int64(iat) - time.Now().Unix(); delta > 5 || delta < -5 {
		t.Fatalf("iat drift: %d", delta)
	}
	for _, r := range jti {
		if !(r == '-' || r == '_' || (r >= '0' && r <= '9') || (r >= 'A' && r <= 'Z') || (r >= 'a' && r <= 'z')) {
			t.Fatalf("non-base64url jti: %q", jti)
		}
	}
	second := h.call(http.MethodPost, "/v1/auth/assertion", callOptions{token: tok})
	h.expectStatus(second, http.StatusOK, "2nd assertion")
	_, claims2 := verifyAssertion(t, second.body["assertion"].(string), jwk)
	if claims2["jti"] == jti || second.body["expiresAt"].(float64) < issued.body["expiresAt"].(float64) {
		t.Fatal("jti must be unique and non-decreasing exp")
	}
}

func TestAssertionRequiresSession(t *testing.T) {
	t.Parallel()
	h, _ := harnessWithKey(t, nil)
	h.expectError(h.call(http.MethodPost, "/v1/auth/assertion", callOptions{}), http.StatusUnauthorized, "unauthorized", "anon")
}

func TestAssertionKeyMissingAnswers503(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.expectError(h.call(http.MethodGet, jwksPath, callOptions{}), http.StatusServiceUnavailable, "not_configured", "jwks")
	tok, _ := h.signedInUser("no-key-sub")
	h.expectError(h.call(http.MethodPost, "/v1/auth/assertion", callOptions{token: tok}), http.StatusServiceUnavailable, "not_configured", "assertion")
	h.expectStatus(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusOK, "me ok")
}

func TestAssertionKeyInvalidAnswers503(t *testing.T) {
	t.Parallel()
	broken, _ := json.Marshal(map[string]string{"kty": "RSA", "n": "abc", "e": "AQAB", "d": "x", "kid": "wrong-kind"})
	h := newHarness(t, func(cfg *config.Config) { cfg.AssertionKeyJWK = string(broken) })
	h.expectError(h.call(http.MethodGet, jwksPath, callOptions{}), http.StatusServiceUnavailable, "not_configured", "invalid key")
}

func TestAssertionIssuerVariants(t *testing.T) {
	t.Parallel()
	t.Run("fallback to request origin", func(t *testing.T) {
		h, key := harnessWithKey(t, func(cfg *config.Config) { cfg.AccountServiceOrigin = nil })
		tok, _ := h.signedInUser("fallback-origin-sub")
		issued := h.call(http.MethodPost, "/v1/auth/assertion", callOptions{token: tok})
		h.expectStatus(issued, http.StatusOK, "fallback")
		_, claims := verifyAssertion(t, issued.body["assertion"].(string), map[string]any{"x": key.public.X, "y": key.public.Y})
		if claims["iss"] != h.server.URL {
			t.Fatalf("got %v want %s", claims["iss"], h.server.URL)
		}
	})
	t.Run("strip trailing slash", func(t *testing.T) {
		h, key := harnessWithKey(t, func(cfg *config.Config) { cfg.AccountServiceOrigin = stringPointer(testServiceOrigin + "/") })
		tok, _ := h.signedInUser("normalised-origin-sub")
		issued := h.call(http.MethodPost, "/v1/auth/assertion", callOptions{token: tok})
		h.expectStatus(issued, http.StatusOK, "normalized")
		_, claims := verifyAssertion(t, issued.body["assertion"].(string), map[string]any{"x": key.public.X, "y": key.public.Y})
		if claims["iss"] != testServiceOrigin {
			t.Fatalf("got %v want %s", claims["iss"], testServiceOrigin)
		}
	})
	t.Run("invalid origin 503 while JWKS 200", func(t *testing.T) {
		for _, origin := range []string{"", "account.example.test", testServiceOrigin + "/admin", "ftp://account.example.test"} {
			h, _ := harnessWithKey(t, func(cfg *config.Config) { cfg.AccountServiceOrigin = stringPointer(origin) })
			tok, _ := h.signedInUser("bad-origin-sub")
			h.expectError(h.call(http.MethodPost, "/v1/auth/assertion", callOptions{token: tok}), http.StatusServiceUnavailable, "not_configured", origin)
			h.expectStatus(h.call(http.MethodGet, jwksPath, callOptions{}), http.StatusOK, "jwks")
		}
	})
}

func TestJWKSAvailableOnStandardPath(t *testing.T) {
	t.Parallel()
	h, key := harnessWithKey(t, nil)
	legacy := h.call(http.MethodGet, jwksPath, callOptions{})
	std := h.call(http.MethodGet, wellKnownJWKSPath, callOptions{})
	h.expectStatus(std, http.StatusOK, "well-known")
	jwk := std.body["keys"].([]any)[0].(map[string]any)
	if legacy.status != http.StatusOK || std.header.Get("cache-control") != "public, max-age=300" ||
		jwk["kid"] != testAssertionKid || jwk["x"] != key.public.X || jwk["y"] != key.public.Y {
		t.Fatalf("well-known mismatch: %v", std.body)
	}
}
