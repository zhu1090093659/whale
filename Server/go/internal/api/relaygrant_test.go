package api

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/obs"
)

const (
	testGrantSecret    = "test-relay-grant-secret"
	testInternalSecret = "test-relay-internal-secret"
)

func grantHarness(t *testing.T) *harness {
	t.Helper()
	return newHarness(t, func(cfg *config.Config) {
		cfg.RelayGrantSecret, cfg.RelayInternalSecret = testGrantSecret, testInternalSecret
	})
}

func paidUser(t *testing.T, h *harness, tier string) (string, string) {
	t.Helper()
	tok, user := h.signedInUser("relay-" + tier + "-user")
	uid, _ := user["id"].(string)
	if uid == "" {
		t.Fatalf("missing user.id: %v", user)
	}
	if tier != "free" {
		if err := h.store.GrantEntitlement(context.Background(), uid, tier, "admin", nil); err != nil {
			t.Fatalf("grant entitlement: %v", err)
		}
	}
	return tok, uid
}

func signGrant(t *testing.T, secret string, claims grantClaims) string {
	t.Helper()
	tok, err := signHS256JWT(secret, claims)
	if err != nil {
		t.Fatalf("sign grant: %v", err)
	}
	return tok
}

func onlyKeys(body map[string]any, want ...string) bool {
	keys := keysOf(body)
	if len(keys) != len(want) {
		return false
	}
	seen := map[string]bool{}
	for _, k := range keys {
		seen[k] = true
	}
	for _, k := range want {
		if !seen[k] {
			return false
		}
	}
	return true
}

func ptr(text string) *string { return &text }

func validGrant(t *testing.T, h *harness, token string) string {
	t.Helper()
	res := h.call(http.MethodPost, relayGrantPath, callOptions{token: token})
	h.expectStatus(res, http.StatusOK, "issue grant")
	g, _ := res.body["grant"].(string)
	if g == "" {
		t.Fatalf("missing grant: %s", string(res.raw))
	}
	return g
}

func postInternal(t *testing.T, baseURL, secret string, payload any) (int, string) {
	t.Helper()
	encoded, _ := json.Marshal(payload)
	req, err := http.NewRequest(http.MethodPost, baseURL+internalRelayGrantPath, bytes.NewReader(encoded))
	if err != nil {
		t.Fatalf("new req: %v", err)
	}
	req.Header.Set("content-type", "application/json")
	if secret != "" {
		req.Header.Set(internalRelayHeader, secret)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("do internal: %v", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(raw)
}

func servingAs(t *testing.T, h *harness, remoteAddr string, logs io.Writer) *httptest.Server {
	t.Helper()
	sink := logs
	if sink == nil {
		sink = io.Discard
	}
	handler := New(h.cfg, h.store, obs.New(sink, sink))
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if remoteAddr != "" {
			r.RemoteAddr = remoteAddr
		}
		handler.ServeHTTP(w, r)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestRelayGrantRefusedForFreeTier(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	tok, _ := paidUser(t, h, "free")
	res := h.call(http.MethodPost, relayGrantPath, callOptions{token: tok})
	h.expectError(res, http.StatusForbidden, "tier-required", "free tier")
	if !onlyKeys(res.body, "error") {
		t.Fatalf("extra keys: %s", string(res.raw))
	}
}

func TestRelayGrantIssuesVerifiableGrant(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	for _, tier := range []string{"plus", "pro"} {
		tok, uid := paidUser(t, h, tier)
		before := time.Now().Unix()
		res := h.call(http.MethodPost, relayGrantPath, callOptions{token: tok})
		h.expectStatus(res, http.StatusOK, tier)
		grant, _ := res.body["grant"].(string)
		exp, _ := res.body["expiresAt"].(float64)
		if !onlyKeys(res.body, "grant", "expiresAt", "tier") || res.body["tier"] != tier || grant == "" || exp == 0 {
			t.Fatalf("%s bad response: %s", tier, string(res.raw))
		}
		parts := strings.Split(grant, ".")
		if len(parts) != 3 {
			t.Fatalf("not 3 parts: %q", grant)
		}
		var hdr, claims map[string]any
		hb, _ := base64.RawURLEncoding.DecodeString(parts[0])
		cb, _ := base64.RawURLEncoding.DecodeString(parts[1])
		_ = json.Unmarshal(hb, &hdr)
		_ = json.Unmarshal(cb, &claims)
		if len(hdr) != 2 || hdr["alg"] != "HS256" || hdr["typ"] != "JWT" ||
			!onlyKeys(claims, "sub", "scp", "iat", "exp") || claims["sub"] != uid || claims["scp"] != grantScope {
			t.Fatalf("bad jwt header/claims: %v %v", hdr, claims)
		}
		iat, expiry := int64(claims["iat"].(float64)), int64(claims["exp"].(float64))
		if expiry != int64(exp) || expiry-iat != grantTTLSeconds || iat < before || iat > time.Now().Unix() {
			t.Fatalf("bad timestamps: iat=%d exp=%d resp=%v", iat, expiry, exp)
		}
		verified, ok := verifyRelayGrant(testGrantSecret, grant, time.Now().Unix())
		if !ok || verified.Sub != uid || verified.Scp != grantScope || verified.Exp != expiry {
			t.Fatalf("self-verify failed: ok=%v %+v", ok, verified)
		}
	}
}

func TestRelayGrantRequiresSession(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	h.expectError(h.call(http.MethodPost, relayGrantPath, callOptions{}), http.StatusUnauthorized, "unauthorized", "no session")
}

func TestRelayGrantNotConfiguredWithoutSecret(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, _ := paidUser(t, h, "plus")
	h.expectError(h.call(http.MethodPost, relayGrantPath, callOptions{token: tok}), http.StatusServiceUnavailable, "not_configured", "no secret")
}

func TestInternalRelayGrantAnswersTier(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	tok, uid := paidUser(t, h, "plus")
	issued := h.call(http.MethodPost, relayGrantPath, callOptions{token: tok})
	h.expectStatus(issued, http.StatusOK, "issue")
	grant, exp := issued.body["grant"].(string), int64(issued.body["expiresAt"].(float64))

	hdr := map[string]string{internalRelayHeader: testInternalSecret}
	res := h.call(http.MethodPost, internalRelayGrantPath, callOptions{json: map[string]any{"grant": grant}, headers: hdr})
	h.expectStatus(res, http.StatusOK, "exchange")
	if !onlyKeys(res.body, "tier", "expiresAt") || res.body["tier"] != "plus" || int64(res.body["expiresAt"].(float64)) != exp || strings.Contains(string(res.raw), grant) {
		t.Fatalf("bad internal response: %s", string(res.raw))
	}
	if err := h.store.GrantEntitlement(context.Background(), uid, "free", "admin", nil); err != nil {
		t.Fatalf("downgrade: %v", err)
	}
	down := h.call(http.MethodPost, internalRelayGrantPath, callOptions{json: map[string]any{"grant": grant}, headers: hdr})
	h.expectStatus(down, http.StatusOK, "downgraded")
	if down.body["tier"] != "free" {
		t.Fatalf("expected free, got %v", down.body["tier"])
	}
}

func TestInternalRelayGrantRequiresLoopbackAndSecret(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	tok, _ := paidUser(t, h, "plus")
	grant := validGrant(t, h, tok)

	h.expectError(h.call(http.MethodPost, internalRelayGrantPath, callOptions{json: map[string]any{"grant": grant}, headers: map[string]string{internalRelayHeader: "wrong"}}), http.StatusForbidden, "grant-invalid", "wrong secret")
	h.expectError(h.call(http.MethodPost, internalRelayGrantPath, callOptions{json: map[string]any{"grant": grant}}), http.StatusForbidden, "grant-invalid", "missing secret")

	remote := servingAs(t, h, "203.0.113.9:41234", nil)
	if st, body := postInternal(t, remote.URL, testInternalSecret, map[string]any{"grant": grant}); st != http.StatusForbidden || !strings.Contains(body, "grant-invalid") {
		t.Fatalf("non-loopback must fail: %d %s", st, body)
	}
	if st, body := postInternal(t, h.server.URL, testInternalSecret, map[string]any{"grant": grant}); st != http.StatusOK {
		t.Fatalf("loopback must pass: %d %s", st, body)
	}

	noSec := newHarness(t, func(cfg *config.Config) { cfg.RelayGrantSecret = testGrantSecret })
	now := time.Now().Unix()
	noSec.expectError(noSec.call(http.MethodPost, internalRelayGrantPath, callOptions{
		json:    map[string]any{"grant": signGrant(t, testGrantSecret, grantClaims{Sub: "whoever", Scp: grantScope, Iat: now, Exp: now + 60})},
		headers: map[string]string{internalRelayHeader: testInternalSecret},
	}), http.StatusForbidden, "grant-invalid", "unconfigured internal secret")
}

func TestInternalRelayGrantRejectsBadGrants(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	now := time.Now().Unix()
	hdr := map[string]string{internalRelayHeader: testInternalSecret}
	for _, tc := range []struct{ label, grant string }{
		{"empty", ""},
		{"not-jwt", "not-a-jwt"},
		{"wrong-secret", signGrant(t, "another-secret", grantClaims{Sub: "whoever", Scp: grantScope, Iat: now, Exp: now + 3600})},
		{"expired", signGrant(t, testGrantSecret, grantClaims{Sub: "whoever", Scp: grantScope, Iat: now - 7200, Exp: now - 60})},
		{"wrong-scope", signGrant(t, testGrantSecret, grantClaims{Sub: "whoever", Scp: "relay.other", Iat: now, Exp: now + 3600})},
		{"missing-sub", signGrant(t, testGrantSecret, grantClaims{Scp: grantScope, Iat: now, Exp: now + 3600})},
		{"alg-none", "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJzdWIiOiJ4In0."},
	} {
		res := h.call(http.MethodPost, internalRelayGrantPath, callOptions{json: map[string]any{"grant": tc.grant}, headers: hdr})
		h.expectError(res, http.StatusForbidden, "grant-invalid", tc.label)
		if !onlyKeys(res.body, "error") || (tc.grant != "" && strings.Contains(string(res.raw), tc.grant)) {
			t.Fatalf("%s leaked/extra: %s", tc.label, string(res.raw))
		}
	}
	h.expectError(h.call(http.MethodPost, internalRelayGrantPath, callOptions{raw: ptr("[1,2]"), headers: hdr}), http.StatusForbidden, "grant-invalid", "array")
	h.expectError(h.call(http.MethodPost, internalRelayGrantPath, callOptions{json: map[string]any{}, headers: hdr}), http.StatusForbidden, "grant-invalid", "no grant key")

	noGrantSec := newHarness(t, func(cfg *config.Config) { cfg.RelayInternalSecret = testInternalSecret })
	noGrantSec.expectError(noGrantSec.call(http.MethodPost, internalRelayGrantPath, callOptions{
		json: map[string]any{"grant": signGrant(t, "", grantClaims{Sub: "whoever", Scp: grantScope, Iat: now, Exp: now + 60})}, headers: hdr,
	}), http.StatusForbidden, "grant-invalid", "no grant secret")
}

func TestInternalRelayGrantKeepsGrantOutOfLogs(t *testing.T) {
	t.Parallel()
	h := grantHarness(t)
	now := time.Now().Unix()
	expired := signGrant(t, testGrantSecret, grantClaims{Sub: "whoever", Scp: grantScope, Iat: now - 7200, Exp: now - 60})
	var logs bytes.Buffer
	remote := servingAs(t, h, "", &logs)
	if st, raw := postInternal(t, remote.URL, testInternalSecret, map[string]any{"grant": expired}); st != http.StatusForbidden {
		t.Fatalf("expected 403, got %d %s", st, raw)
	}
	if strings.Contains(logs.String(), expired) {
		t.Fatalf("grant leaked in logs: %s", logs.String())
	}
	for _, p := range strings.Split(expired, ".") {
		if len(p) >= 24 && strings.Contains(logs.String(), p) {
			t.Fatalf("grant segment leaked: %s", logs.String())
		}
	}
	tok, _ := paidUser(t, h, "plus")
	grant := validGrant(t, h, tok)
	logs.Reset()
	if st, raw := postInternal(t, remote.URL, testInternalSecret, map[string]any{"grant": grant}); st != http.StatusOK {
		t.Fatalf("expected 200, got %d %s", st, raw)
	}
	if strings.Contains(logs.String(), grant) {
		t.Fatalf("grant leaked on 200: %s", logs.String())
	}
}
