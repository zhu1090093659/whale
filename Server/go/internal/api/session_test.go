package api

import (
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestMeEnvelopeAndPairingVaultStamp(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-me")
	first := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
	h.expectStatus(first, http.StatusOK, "me")
	ent := first.body["entitlement"].(map[string]any)
	if strings.Join(keysOf(first.body), ",") != "entitlement,identities,pairingVault,user" || first.body["pairingVault"] != nil || ent["tier"] != "free" || ent["source"] != "none" {
		t.Fatalf("bad me: %v", first.body)
	}
	h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, '', 'ct', 'nonce', 'abcdef01', 1766000123)", user["id"])
	second := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
	h.expectStatus(second, http.StatusOK, "me with vault")
	if v, ok := second.body["pairingVault"].(map[string]any); !ok || v["updatedAt"] != float64(1766000123) {
		t.Fatalf("bad vault stamp: %v", second.body["pairingVault"])
	}
}

func TestPairingVaultStampPrefersNewestHost(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-me-multi-host")
	uid := user["id"].(string)
	if r := h.call(http.MethodGet, "/v1/me", callOptions{token: tok}); r.body["pairingVault"] != nil {
		t.Fatalf("expected nil: %v", r.body["pairingVault"])
	}
	const older, newer = int64(1766000123), int64(1766000123) + 900
	h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, '', 'ct', 'nonce', 'abcdef01', ?)", uid, older)
	h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, 'host-b', 'ct', 'nonce', 'abcdef01', ?)", uid, newer)
	me := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
	h.expectStatus(me, http.StatusOK, "multi-host me")
	v, ok := me.body["pairingVault"].(map[string]any)
	if !ok || strings.Join(keysOf(v), ",") != "updatedAt" || v["updatedAt"] != float64(newer) {
		t.Fatalf("expected newest stamp %d, got %v", newer, me.body["pairingVault"])
	}

	ltok, luser := h.signedInUser("session-me-legacy-only")
	h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, '', 'ct', 'nonce', 'abcdef01', ?)", luser["id"], older)
	lme := h.call(http.MethodGet, "/v1/me", callOptions{token: ltok})
	if lv, ok := lme.body["pairingVault"].(map[string]any); !ok || lv["updatedAt"] != float64(older) {
		t.Fatalf("legacy-only mismatch: %v", lme.body["pairingVault"])
	}
}

func TestSessionAuthRejects(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	for _, hdr := range []string{"", "Bearer", "Basic abc", "Bearer not-a-real-token", "Bearer   "} {
		v := hdr
		h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{authorize: &v}), http.StatusUnauthorized, "unauthorized", hdr)
	}
}

func TestSessionTTLAndExpiry(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-ttl")
	var cAt, eAt int64
	if err := h.store.DB().QueryRow("SELECT created_at, expires_at FROM sessions WHERE user_id = ?", user["id"]).Scan(&cAt, &eAt); err != nil || eAt-cAt != 30*86400 {
		t.Fatalf("bad ttl: diff=%d err=%v", eAt-cAt, err)
	}
	h.execSQL("UPDATE sessions SET expires_at = ? WHERE token_hash = ?", time.Now().Unix()-1, sha256Hex(tok))
	h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusUnauthorized, "unauthorized", "expired")
}

func TestSignoutRevokesCurrentSession(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-signout")
	res := h.call(http.MethodPost, "/v1/auth/signout", callOptions{token: tok})
	h.expectStatus(res, http.StatusNoContent, "signout")
	if len(res.raw) != 0 {
		t.Fatalf("204 non-empty: %q", string(res.raw))
	}
	var rev *int64
	if err := h.store.DB().QueryRow("SELECT revoked_at FROM sessions WHERE user_id = ?", user["id"]).Scan(&rev); err != nil || rev == nil {
		t.Fatalf("revoked_at missing: %v", err)
	}
	h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusUnauthorized, "unauthorized", "after signout")
}

func TestSuspendedBlocksSessionAndLogin(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-suspended")
	h.execSQL("UPDATE users SET suspended = 1 WHERE id = ?", user["id"])
	h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusForbidden, "suspended", "me")
	h.expectError(h.signInApple("session-suspended", nil), http.StatusForbidden, "suspended", "login")
}

func TestSlidingExpiryRenewsAfterOneHour(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-sliding")
	stale := time.Now().Unix() - 7200
	h.execSQL("UPDATE sessions SET last_seen_at = ?, expires_at = created_at + 86400 WHERE token_hash = ?", stale, sha256Hex(tok))
	var shortened, renewed, lastSeen, userLastSeen int64
	_ = h.store.DB().QueryRow("SELECT expires_at FROM sessions WHERE token_hash = ?", sha256Hex(tok)).Scan(&shortened)

	h.expectStatus(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusOK, "sliding")
	_ = h.store.DB().QueryRow("SELECT expires_at, last_seen_at FROM sessions WHERE token_hash = ?", sha256Hex(tok)).Scan(&renewed, &lastSeen)
	_ = h.store.DB().QueryRow("SELECT last_seen_at FROM users WHERE id = ?", user["id"]).Scan(&userLastSeen)
	if delta := renewed - (time.Now().Unix() + 30*86400); renewed <= shortened || delta > 5 || delta < -5 || lastSeen < stale+3600 || userLastSeen < stale+3600 {
		t.Fatalf("sliding renew mismatch: %d->%d delta=%d lastSeen=%d userLastSeen=%d", shortened, renewed, delta, lastSeen, userLastSeen)
	}
}

func TestDeleteAccountHardDeletes(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("session-delete")
	uid, at := user["id"].(string), time.Now().Unix()
	h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, '', 'ct', 'nonce', 'abcdef01', ?)", uid, at)
	h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, 'second-host', 'ct-2', 'nonce-2', 'abcdef02', ?)", uid, at)
	h.execSQL("INSERT INTO push_devices (user_id, fingerprint, device_token, environment, bundle, platform, relay_issued_at, relay_expires_at, live_activities, created_at, updated_at) VALUES (?, 'fp', 'tok', 'production', ?, 'ios', ?, ?, '[]', ?, ?)", uid, testBundleID, at, at, at, at)
	h.execSQL("INSERT INTO subscriptions (original_transaction_id, user_id, product_id, tier, status, environment, expires_at, auto_renew, updated_at) VALUES ('otx-1', ?, 'plus.monthly', 'plus', 'active', 'Production', NULL, 1, ?)", uid, at)

	res := h.call(http.MethodDelete, "/v1/account", callOptions{token: tok})
	h.expectStatus(res, http.StatusNoContent, "delete account")
	if len(res.raw) != 0 {
		t.Fatalf("204 non-empty: %q", string(res.raw))
	}
	for _, tbl := range []struct{ t, c string }{
		{"users", "id"}, {"identities", "user_id"}, {"sessions", "user_id"}, {"entitlements", "user_id"}, {"pairing_vaults", "user_id"}, {"push_devices", "user_id"},
	} {
		h.wantRows(0, "SELECT count(*) FROM "+tbl.t+" WHERE "+tbl.c+" = ?", uid)
	}
	var owner *string
	if err := h.store.DB().QueryRow("SELECT user_id FROM subscriptions WHERE original_transaction_id = 'otx-1'").Scan(&owner); err != nil || owner != nil {
		t.Fatalf("subscription must remain with NULL owner: %v %v", owner, err)
	}
	var actor, subject string
	if err := h.store.DB().QueryRow("SELECT actor, subject FROM audit_log WHERE action = 'account.delete'").Scan(&actor, &subject); err != nil || actor != uid || subject != uid {
		t.Fatalf("audit mismatch: %s/%s %v", actor, subject, err)
	}
	h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusUnauthorized, "unauthorized", "after delete")
}

func TestRoutingUnknownPathsAndTrailingSlash(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.expectError(h.call(http.MethodGet, "/v1/nope", callOptions{}), http.StatusUnauthorized, "unauthorized", "unauth /v1")
	tok, _ := h.signedInUser("session-routing")
	h.expectError(h.call(http.MethodGet, "/v1/nope", callOptions{token: tok}), http.StatusNotFound, "not_found", "unknown")
	h.expectError(h.call(http.MethodGet, "/v1/auth/signout", callOptions{token: tok}), http.StatusNotFound, "not_found", "wrong method")
	h.expectStatus(h.call(http.MethodGet, "/v1/me/", callOptions{token: tok}), http.StatusOK, "trailing slash")
	h.expectError(h.call(http.MethodGet, "/nope", callOptions{}), http.StatusNotFound, "not_found", "outside")
}
