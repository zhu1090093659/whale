package api

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"
)

func identitiesOf(t *testing.T, res callResult, label string) []any {
	t.Helper()
	rows, ok := res.body["identities"].([]any)
	if !ok {
		t.Fatalf("%s identities must be array: %s", label, string(res.raw))
	}
	return rows
}

func expectNoSubject(t *testing.T, res callResult, label string) {
	t.Helper()
	if strings.Contains(string(res.raw), "subject") {
		t.Fatalf("%s leaked subject: %s", label, string(res.raw))
	}
}

func jwksHits(h *harness) int { h.apple.mu.Lock(); defer h.apple.mu.Unlock(); return h.apple.hits }

func postAppleToken(h *harness, idToken, nonce string) (int, error) {
	p, _ := json.Marshal(map[string]any{"identityToken": idToken, "nonce": nonce})
	req, err := http.NewRequest(http.MethodPost, h.server.URL+"/v1/auth/apple", bytes.NewReader(p))
	if err != nil {
		return 0, err
	}
	req.Header.Set("content-type", "application/json")
	resp, err := h.server.Client().Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode, nil
}

func TestAppleSignInAndIdentities(t *testing.T) {
	t.Parallel()
	t.Run("first login reuse hashed nonce and identities", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		res := h.signInApple("apple-sub-first", map[string]any{"email": "first@example.test"})
		h.expectStatus(res, http.StatusOK, "signIn")
		tok, user, ent := res.body["sessionToken"].(string), res.body["user"].(map[string]any), res.body["entitlement"].(map[string]any)
		_, cAtOK := user["createdAt"].(float64)
		h.check(strings.Join(keysOf(res.body), ",") == "entitlement,expiresAt,identities,pairingVault,sessionToken,user" && tok != "" &&
			user["id"] == user["appAccountToken"] && user["email"] == "first@example.test" && user["emailIsPrivate"] == true && user["displayName"] == nil &&
			cAtOK && ent["tier"] == "free" && ent["source"] == "none" && ent["trialEndsAt"] == nil && ent["expiresAt"] == nil && res.body["pairingVault"] == nil, "first login: %v", res.body)

		uid := userIDOf(t, res.body)
		h.wantRows(1, "SELECT count(*) FROM users WHERE id = ? AND app_account_token = ? AND suspended = 0", uid, uid)
		h.wantRows(1, "SELECT count(*) FROM identities WHERE provider = 'apple' AND subject = 'apple-sub-first' AND user_id = ?", uid)
		h.wantRows(1, "SELECT count(*) FROM entitlements WHERE user_id = ? AND tier = 'free' AND source = 'none'", uid)
		var hash string
		var cAt, eAt int64
		h.must(h.store.DB().QueryRow("SELECT token_hash, created_at, expires_at FROM sessions WHERE user_id = ?", uid).Scan(&hash, &cAt, &eAt), "session")
		h.check(len(hash) == 64 && !strings.ContainsAny(hash, "ghijklmnopqrstuvwxyz") && hash != tok && eAt-cAt == 30*86400 && int64(res.body["expiresAt"].(float64)) == eAt, "session row")

		second := h.signInApple("apple-sub-first", map[string]any{"email": "first@example.test"})
		h.expectStatus(second, http.StatusOK, "2nd")
		h.check(userIDOf(t, second.body) == uid, "reuse user")
		h.wantRows(1, "SELECT count(*) FROM users")
		h.wantRows(2, "SELECT count(*) FROM sessions WHERE user_id = ?", uid)

		rows := identitiesOf(t, res, "login")
		firstID := rows[0].(map[string]any)
		_, idTsOK := firstID["createdAt"].(float64)
		h.check(len(rows) == 1 && firstID["provider"] == "apple" && strings.Join(keysOf(firstID), ",") == "createdAt,provider" && idTsOK, "identities: %v", rows)
		expectNoSubject(t, res, "login")
		var appleCAt int64
		_ = h.store.DB().QueryRow("SELECT created_at FROM identities WHERE provider = 'apple' AND user_id = ?", uid).Scan(&appleCAt)
		h.execSQL("INSERT INTO identities (provider, subject, user_id, created_at) VALUES ('github', '4242', ?, ?)", uid, appleCAt+1)

		me := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
		h.expectStatus(me, http.StatusOK, "me")
		meU := me.body["user"].(map[string]any)
		h.check(strings.Join(keysOf(me.body), ",") == "entitlement,identities,pairingVault,user" && meU["id"] == user["id"] && meU["createdAt"] == user["createdAt"], "me")
		var provs []string
		for _, r := range identitiesOf(t, me, "me") {
			provs = append(provs, r.(map[string]any)["provider"].(string))
		}
		h.check(strings.Join(provs, ",") == "apple,github", "order: %v", provs)
		expectNoSubject(t, me, "me")

		h.execSQL("DELETE FROM identities WHERE user_id = ?", uid)
		emptyMe := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
		h.check(strings.Contains(string(emptyMe.raw), `"identities":[]`) && len(identitiesOf(t, emptyMe, "empty")) == 0, "empty []")

		nonce := "raw-nonce-1"
		hc := appleClaims(map[string]any{"sub": "apple-sub-hashed", "nonce": sha256Hex(nonce)})
		h.expectStatus(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": h.apple.sign(t, hc, nil), "nonce": nonce}}), http.StatusOK, "hashed nonce")
	})
	t.Run("token and body rejections", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		claims := appleClaims(map[string]any{"sub": "apple-sub-nonce", "nonce": "expected-nonce"})
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": h.apple.sign(t, claims, nil), "nonce": "other"}}), http.StatusUnauthorized, "unauthorized", "nonce")
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": h.apple.sign(t, claims, nil)}}), http.StatusBadRequest, "invalid_request", "no nonce")
		h.expectError(h.signInApple("apple-sub-aud", map[string]any{"aud": "not-the-bundle", "nonce": "nonce-apple-sub-aud"}), http.StatusUnauthorized, "unauthorized", "aud")
		h.expectError(h.signInApple("apple-sub-expired", map[string]any{"exp": time.Now().Unix() - 10, "nonce": "nonce-apple-sub-expired"}), http.StatusUnauthorized, "unauthorized", "exp")
		h.expectError(h.signInApple("apple-sub-issuer", map[string]any{"iss": "https://evil.example.test", "nonce": "nonce-apple-sub-issuer"}), http.StatusUnauthorized, "unauthorized", "iss")
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": "not-a-jwt", "nonce": "any"}}), http.StatusUnauthorized, "unauthorized", "malformed")
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": h.apple.sign(t, claims, map[string]any{"alg": "ES256"}), "nonce": "expected-nonce"}}), http.StatusUnauthorized, "unauthorized", "alg")
		bad, huge := "not-json", "{"+strings.Repeat("a", 256*1024)+"}"
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{raw: &bad}), http.StatusBadRequest, "invalid_json", "not json")
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{raw: &huge}), http.StatusRequestEntityTooLarge, "payload_too_large", "oversized")
		h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": "anything", "nonce": 42}}), http.StatusBadRequest, "invalid_request", "num nonce")
		h.wantRows(0, "SELECT count(*) FROM users")
	})
}

type gatedTransport struct {
	base                         http.RoundTripper
	mu                           sync.Mutex
	inFlight, maxInFlight, calls int
	once                         sync.Once
	entered, release             chan struct{}
}

func (g *gatedTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	g.mu.Lock()
	g.calls++
	g.inFlight++
	g.maxInFlight = max(g.maxInFlight, g.inFlight)
	g.mu.Unlock()
	g.once.Do(func() { close(g.entered) })
	<-g.release
	defer func() { g.mu.Lock(); g.inFlight--; g.mu.Unlock() }()
	return g.base.RoundTrip(req)
}

func (g *gatedTransport) snapshot() (int, int) {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.calls, g.maxInFlight
}

func TestAppleJWKSCacheBehavior(t *testing.T) {
	t.Parallel()
	t.Run("forced refresh throttled and rotation recovers", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		h.signedInUser("apple-jwks-throttle")
		before := jwksHits(h)
		for i := 1; i <= 2; i++ {
			bad := h.apple.sign(t, appleClaims(map[string]any{"sub": "apple-jwks-throttle"}), map[string]any{"kid": "not-in-the-set"})
			h.expectError(h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": bad, "nonce": "bad-" + itoaForTest(i)}}), http.StatusUnauthorized, "unauthorized", "bad")
		}
		h.check(jwksHits(h)-before == 1, "throttle hits=%d", jwksHits(h)-before)

		h2 := newHarness(t, nil)
		h2.signedInUser("apple-jwks-rotation")
		h2.apple.mu.Lock()
		h2.apple.kid = "rotated-key"
		h2.apple.mu.Unlock()
		b2 := jwksHits(h2)
		claims := appleClaims(map[string]any{"sub": "apple-jwks-rotation", "nonce": "rotated"})
		h2.expectStatus(h2.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": h2.apple.sign(t, claims, nil), "nonce": "rotated"}}), http.StatusOK, "rotated")
		h2.check(jwksHits(h2)-b2 == 1, "rotation hits=%d", jwksHits(h2)-b2)
	})
	t.Run("refresh does not hold cache lock and is single-flight", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		h.signedInUser("apple-jwks-lock")
		gate := &gatedTransport{base: http.DefaultTransport, entered: make(chan struct{}), release: make(chan struct{})}
		h.app.apple.client = &http.Client{Transport: gate}
		badDone, validDone := make(chan int, 1), make(chan int, 1)
		go func() {
			bad := h.apple.sign(t, appleClaims(map[string]any{"sub": "apple-jwks-lock"}), map[string]any{"kid": "not-in-the-set"})
			st, _ := postAppleToken(h, bad, "bad")
			badDone <- st
		}()
		select {
		case <-gate.entered:
		case <-time.After(5 * time.Second):
			t.Fatal("bad token did not trigger JWKS fetch")
		}
		go func() {
			valid := h.apple.sign(t, appleClaims(map[string]any{"sub": "apple-jwks-lock", "nonce": "valid"}), nil)
			st, _ := postAppleToken(h, valid, "valid")
			validDone <- st
		}()
		select {
		case st := <-validDone:
			h.check(st == http.StatusOK, "valid status=%d", st)
		case <-time.After(5 * time.Second):
			close(gate.release)
			t.Fatal("valid token blocked by refresh")
		}
		close(gate.release)
		h.check(<-badDone == http.StatusUnauthorized, "bad status want 401")

		gate2 := &gatedTransport{base: http.DefaultTransport, entered: make(chan struct{}), release: make(chan struct{})}
		cache := &jwksCache{url: h.apple.jwksURL(), client: &http.Client{Transport: gate2}, ttl: jwksTTL}
		started, results := make(chan struct{}, 8), make(chan error, 8)
		for i := 0; i < 8; i++ {
			go func() { started <- struct{}{}; _, err := cache.fetch(context.Background(), true); results <- err }()
		}
		for i := 0; i < 8; i++ {
			<-started
		}
		<-gate2.entered
		time.Sleep(10 * time.Millisecond)
		close(gate2.release)
		for i := 0; i < 8; i++ {
			h.must(<-results, "single-flight fetch")
		}
		calls, maxIF := gate2.snapshot()
		h.check(calls == 1 && maxIF == 1, "single-flight (%d,%d)", calls, maxIF)
	})
}
