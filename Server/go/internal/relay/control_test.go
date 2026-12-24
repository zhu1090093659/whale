package relay

import (
	"context"
	"fmt"
	"net/http"
	"testing"
	"time"
)

func TestClaimCreatesLeaseRow(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	res := h.call(http.MethodPut, claimPath, callOptions{body: map[string]any{
		"id": testID, "secret": testSecret, "new_secret": testSecret,
		"origin": map[string]any{"port": 47821}, "plugin": map[string]any{"version": "0.9.1"},
	}})
	h.expectStatus(res, http.StatusOK, "claim")
	grant, _ := res.body["bridge"].(map[string]any)
	if !sameKeys(keysOf(res.body), "mode", "hostname", "bridge") || res.body["mode"] != "bridge" ||
		res.body["hostname"] != testID+testSuffix || grant == nil ||
		grant["endpoint"] != h.cfg.ConnectorURL || grant["instance"] != testID || grant["credential"] != "lease-secret" {
		t.Fatalf("bad claim response: %v", res.body)
	}
	lease, found, err := h.leases.Lookup(context.Background(), testID)
	if err != nil || !found || lease.SecretSHA256 != sha256Hex(testSecret) || lease.Hostname != testID+testSuffix ||
		lease.Mode != "bridge" || lease.ClaimedAt == 0 || lease.CreatedAt == 0 || lease.ReleasedAt != nil ||
		lease.PluginVersion == nil || *lease.PluginVersion != "0.9.1" {
		t.Fatalf("bad lease row: found=%v err=%v %+v", found, err, lease)
	}
}

func TestClaimRefreshesExistingLease(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.claimOK(testID, testSecret)
	first, _, _ := h.leases.Lookup(context.Background(), testID)
	h.expectStatus(h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}}), http.StatusOK, "release")
	h.expectStatus(h.call(http.MethodPut, claimPath, callOptions{body: map[string]any{
		"id": testID, "secret": testSecret, "origin": map[string]any{"port": 47822}, "plugin": map[string]any{"version": "0.9.2"},
	}}), http.StatusOK, "refresh")
	again, _, err := h.leases.Lookup(context.Background(), testID)
	if err != nil || again.ClaimedAt < first.ClaimedAt || again.ReleasedAt != nil || again.PluginVersion == nil || *again.PluginVersion != "0.9.2" {
		t.Fatalf("bad refreshed lease: %+v %v", again, err)
	}
}

func TestClaimRejectsWrongSecret(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.claimOK(testID, testSecret)
	before, _, _ := h.leases.Lookup(context.Background(), testID)
	h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimBody(testID, otherSecret, "")}), http.StatusForbidden, "auth-failed", "wrong secret")
	after, _, _ := h.leases.Lookup(context.Background(), testID)
	if after.SecretSHA256 != before.SecretSHA256 || after.ClaimedAt != before.ClaimedAt {
		t.Fatal("rejected claim mutated row")
	}
}

func TestClaimUnknownIDNeedsNewSecret(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimBody(testID, testSecret, "")}), http.StatusNotFound, "unknown-id", "unknown")
	h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimBody(testID, testSecret, otherSecret)}), http.StatusBadRequest, "invalid-params", "mismatch")
	h.claimOK(testID, testSecret)
}

func TestClaimRejectsInvalidParams(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	for _, tc := range []struct {
		label string
		body  any
	}{
		{"upper id", claimBody("0123456789ABCDEF", testSecret, testSecret)},
		{"short id", claimBody("0123456789abcde", testSecret, testSecret)},
		{"short secret", claimBody(testID, testSecret[:42], testSecret)},
		{"bad char secret", claimBody(testID, testSecret[:42]+".", testSecret)},
		{"port 0", map[string]any{"id": testID, "secret": testSecret, "new_secret": testSecret, "origin": map[string]any{"port": 0}}},
		{"port 70000", map[string]any{"id": testID, "secret": testSecret, "new_secret": testSecret, "origin": map[string]any{"port": 70000}}},
		{"no origin", map[string]any{"id": testID, "secret": testSecret, "new_secret": testSecret}},
		{"bad json", "{"},
		{"array", "[1,2]"},
	} {
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: tc.body}), http.StatusBadRequest, "invalid-params", tc.label)
	}
	if _, found, err := h.leases.Lookup(context.Background(), testID); err != nil || found {
		t.Fatalf("invalid claim wrote row: found=%v err=%v", found, err)
	}
}

func TestClaimRateLimitedPerID(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(_ *Config, app *Server) { freezeRateWindows(app) })
	h.claimOK(testID, testSecret)
	for i := 0; i < rateIDLimit-1; i++ {
		h.expectStatus(h.call(http.MethodPut, claimPath, callOptions{body: claimBody(testID, testSecret, "")}), http.StatusOK, "refresh")
	}
	lim := h.call(http.MethodPut, claimPath, callOptions{body: claimBody(testID, testSecret, "")})
	h.expectError(lim, http.StatusTooManyRequests, "rate-limited", "7th")
	if retry, ok := lim.body["retryAfterMs"].(float64); !ok || retry <= 0 || retry > float64(rateWindowSeconds*1000) {
		t.Fatalf("bad retryAfterMs: %s", string(lim.raw))
	}
}

func TestReleaseIsIdempotent(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.claimOK(testID, testSecret)
	first := h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}})
	h.expectStatus(first, http.StatusOK, "release 1")
	if first.body["ok"] != true {
		t.Fatalf("expected ok=true: %s", string(first.raw))
	}
	rel, _, _ := h.leases.Lookup(context.Background(), testID)
	if rel.ReleasedAt == nil {
		t.Fatal("released_at missing")
	}
	h.expectStatus(h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}}), http.StatusOK, "release 2")
	again, _, _ := h.leases.Lookup(context.Background(), testID)
	if again.ReleasedAt == nil || *again.ReleasedAt != *rel.ReleasedAt {
		t.Fatalf("release not idempotent: %v -> %v", *rel.ReleasedAt, again.ReleasedAt)
	}
	h.expectError(h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": otherSecret}}), http.StatusForbidden, "auth-failed", "wrong secret")
	h.expectError(h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": secondID, "secret": testSecret}}), http.StatusForbidden, "auth-failed", "unknown id")
	h.expectError(h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": "nope", "secret": testSecret}}), http.StatusBadRequest, "invalid-params", "bad id")
}

func TestPruneDropsStaleLeases(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.claimOK(testID, testSecret)
	h.claimOK(secondID, testSecret)
	now := time.Now().Unix()
	if _, err := h.leases.db.Exec("UPDATE relay_leases SET claimed_at = ? WHERE id = ?", now-int64(LeaseTTL/time.Second)-60, secondID); err != nil {
		t.Fatalf("age lease: %v", err)
	}
	removed, err := h.leases.Prune(context.Background(), now-int64(LeaseTTL/time.Second))
	if err != nil || removed != 1 {
		t.Fatalf("removed=%d err=%v", removed, err)
	}
	if _, found, _ := h.leases.Lookup(context.Background(), secondID); found {
		t.Fatal("stale row not pruned")
	}
	if _, found, _ := h.leases.Lookup(context.Background(), testID); !found {
		t.Fatal("fresh row pruned")
	}
}

func TestHealthzAndUnknownPaths(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *Config, _ *Server) { rev := "relay-test-rev"; cfg.BuildRev = &rev })
	health := h.call(http.MethodGet, healthPath, callOptions{})
	h.expectStatus(health, http.StatusOK, "healthz")
	if health.body["ok"] != true || health.body["rev"] != "relay-test-rev" || health.header.Get("cache-control") != "no-store" {
		t.Fatalf("bad healthz: %v %s", health.header, string(health.raw))
	}
	for _, p := range []string{"/", "/v1/relay/register", "/v1/relay/unregister", "/ios", "/healthz/"} {
		h.expectError(h.call(http.MethodGet, p, callOptions{}), http.StatusNotFound, "not-found", p)
	}
	h.expectError(h.call(http.MethodGet, claimPath, callOptions{}), http.StatusMethodNotAllowed, "method-not-allowed", "GET claim")
	h.expectError(h.call(http.MethodPut, releasePath, callOptions{}), http.StatusMethodNotAllowed, "method-not-allowed", "PUT release")
}

func TestRateGuardsWindows(t *testing.T) {
	t.Parallel()
	now := time.Unix(1_700_000_000, 0)
	g := newRateGuards(func() time.Time { return now })
	for i := 0; i < rateIDLimit; i++ {
		if ex, _ := g.exhausted(fmt.Sprintf("198.51.100.%d", i), testID); ex {
			t.Fatalf("id attempt %d rejected", i+1)
		}
		g.spend(fmt.Sprintf("198.51.100.%d", i), testID)
	}
	if ex, retry := g.exhausted("198.51.100.99", testID); !ex || retry <= 0 {
		t.Fatalf("id limit failed: ex=%v retry=%v", ex, retry)
	}
	for i := 0; i < rateIPLimit; i++ {
		if ex, _ := g.exhausted("203.0.113.7", fmt.Sprintf("%016d", i)); ex {
			t.Fatalf("ip attempt %d rejected", i+1)
		}
		g.spend("203.0.113.7", fmt.Sprintf("%016d", i))
	}
	if ex, retry := g.exhausted("203.0.113.7", "ffffffffffffffff"); !ex || retry <= 0 {
		t.Fatalf("ip limit failed: ex=%v retry=%v", ex, retry)
	}
	if ex, _ := g.exhausted("203.0.113.8", "ffffffffffffffff"); ex {
		t.Fatal("other ip affected")
	}
	now = now.Add(time.Duration(rateWindowSeconds+1) * time.Second)
	if ex, _ := g.exhausted("203.0.113.7", testID); ex {
		t.Fatal("window did not reset")
	}
}

func TestRelayClientIPTrustsForwardedHeadersOnlyFromLoopbackPeer(t *testing.T) {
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
