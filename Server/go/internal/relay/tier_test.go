package relay

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const (
	testInternalSecret = "shared-secret-for-relay-tests"
	grantPlus          = "grant.plus.token"
	grantPro           = "grant.pro.token"
	grantFree          = "grant.free.token"
	grantBad           = "grant.invalid.token"
	internalGrantPath  = "/internal/relay/grant"
)

type accountCall struct {
	header http.Header
	body   map[string]any
}

type fakeAccount struct {
	server *httptest.Server
	secret string
	mu     sync.Mutex
	calls  []accountCall
	status int
}

func newFakeAccount(t *testing.T) *fakeAccount {
	t.Helper()
	a := &fakeAccount{secret: testInternalSecret}
	mux := http.NewServeMux()
	mux.HandleFunc(internalGrantPath, func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		a.mu.Lock()
		a.calls = append(a.calls, accountCall{header: r.Header.Clone(), body: body})
		st := a.status
		a.mu.Unlock()
		if st != 0 {
			writeJSON(w, st, map[string]any{"error": "internal"})
			return
		}
		if r.Header.Get(internalRelayHeader) != a.secret {
			writeJSON(w, http.StatusForbidden, map[string]any{"error": "grant-invalid"})
			return
		}
		exp := time.Now().Unix() + 86400
		tiers := map[any]string{grantPlus: "plus", grantPro: "pro", grantFree: "free"}
		if tier, ok := tiers[body["grant"]]; ok {
			writeJSON(w, http.StatusOK, map[string]any{"tier": tier, "expiresAt": exp})
			return
		}
		writeJSON(w, http.StatusForbidden, map[string]any{"error": "grant-invalid"})
	})
	a.server = httptest.NewServer(mux)
	t.Cleanup(a.server.Close)
	return a
}

func (a *fakeAccount) grantURL() string { return a.server.URL + internalGrantPath }
func (a *fakeAccount) recorded() []accountCall {
	a.mu.Lock()
	defer a.mu.Unlock()
	return append([]accountCall(nil), a.calls...)
}
func (a *fakeAccount) setStatus(st int) { a.mu.Lock(); a.status = st; a.mu.Unlock() }

func newTierHarness(t *testing.T, acc *fakeAccount, tune func(*Config, *Server)) *harness {
	t.Helper()
	return newHarness(t, func(cfg *Config, app *Server) {
		cfg.InternalSecret, cfg.GrantURL = acc.secret, acc.grantURL()
		app.grants = newGrantGate(cfg)
		if tune != nil {
			tune(cfg, app)
		}
	})
}

func claimWithGrant(id, secret, newSecret, grant string) map[string]any {
	b := claimBody(id, secret, newSecret)
	if grant != "" {
		b["grant"] = grant
	}
	return b
}

func (h *harness) claimTierOK(id, secret, grant string) callResult {
	h.t.Helper()
	res := h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(id, secret, secret, grant)})
	h.expectStatus(res, http.StatusOK, "claim "+id)
	return res
}

func (h *harness) attachTier(t *testing.T, id, secret string) *fakeConnector {
	t.Helper()
	h.claimTierOK(id, secret, grantPlus)
	c, st := h.attach(id, secret)
	h.check(c != nil, "attach failed: %d", st)
	return c
}

func TestTierClaimAdmission(t *testing.T) {
	t.Parallel()
	t.Run("missing free invalid and 503", func(t *testing.T) {
		t.Parallel()
		acc := newFakeAccount(t)
		h := newTierHarness(t, acc, nil)
		r1 := h.call(http.MethodPut, claimPath, callOptions{body: claimBody(testID, testSecret, testSecret)})
		h.expectError(r1, http.StatusForbidden, errorCodeTierRequired, "no grant")
		h.check(sameKeys(keysOf(r1.body), "error") && len(acc.recorded()) == 0, "no grant")
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, testSecret, grantFree)}), http.StatusForbidden, errorCodeTierRequired, "free")
		calls := acc.recorded()
		h.check(len(calls) == 1 && calls[0].header.Get(internalRelayHeader) == testInternalSecret && sameKeys(keysOf(calls[0].body), "grant") && calls[0].body["grant"] == grantFree, "account call")
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, testSecret, grantBad)}), http.StatusForbidden, errorCodeGrantInvalid, "bad")
		acc.setStatus(http.StatusServiceUnavailable)
		r503 := h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, testSecret, grantPlus)})
		h.expectError(r503, http.StatusInternalServerError, "internal", "503")
		h.check(!strings.Contains(string(r503.raw), grantPlus), "leaked grant")
		_, found, _ := h.leases.Lookup(context.Background(), testID)
		h.check(!found, "no row on rejection")
	})
	t.Run("writes quota preserves order and ungated fallback", func(t *testing.T) {
		t.Parallel()
		h := newTierHarness(t, newFakeAccount(t), func(_ *Config, app *Server) { freezeRateWindows(app) })
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: map[string]any{"id": "0123456789ABCDEF", "secret": testSecret, "new_secret": testSecret, "origin": map[string]any{"port": 47821}, "grant": grantPlus}}), http.StatusBadRequest, errorCodeInvalidParams, "bad id")
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, "", grantPlus)}), http.StatusNotFound, errorCodeUnknownID, "unknown")
		plus := h.claimTierOK(testID, testSecret, grantPlus)
		lease, found, _ := h.leases.Lookup(context.Background(), testID)
		s, d, u := h.app.bridge.quotas.snapshot(testID)
		h.check(sameKeys(keysOf(plus.body), "mode", "hostname", "bridge") && found && lease.StreamLimit == plusStreamLimit && lease.DailyBytes == plusDailyBytes && s == plusStreamLimit && d == plusDailyBytes && u == 0, "plus")
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, otherSecret, "", "")}), http.StatusForbidden, errorCodeAuthFailed, "wrong secret")
		h.expectStatus(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, "", grantPro)}), http.StatusOK, "pro")
		ref, _, _ := h.leases.Lookup(context.Background(), testID)
		s, d, _ = h.app.bridge.quotas.snapshot(testID)
		h.check(ref.StreamLimit == proStreamLimit && ref.DailyBytes == proDailyBytes && s == proStreamLimit && d == proDailyBytes, "pro")
		for i := 0; i < rateIDLimit-2; i++ {
			h.expectStatus(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, "", grantPlus)}), http.StatusOK, "refresh")
		}
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(testID, testSecret, "", grantPlus)}), http.StatusTooManyRequests, errorCodeRateLimited, "rate limit")

		ungated := newHarness(t, nil)
		plain := ungated.claimOK(testID, testSecret)
		ul, ufound, _ := ungated.leases.Lookup(context.Background(), testID)
		ungated.check(sameKeys(keysOf(plain.body), "mode", "hostname", "bridge") && ufound && ul.StreamLimit == 0 && ul.DailyBytes == 0, "ungated")
	})
}

func TestTierQuotasPersistenceRateWindowsAndStaleLease(t *testing.T) {
	t.Parallel()
	t.Run("stream quota refusal preserves existing streams", func(t *testing.T) {
		t.Parallel()
		h := newTierHarness(t, newFakeAccount(t), nil)
		c := h.attachTier(t, testID, testSecret)
		h.app.bridge.quotas.set(testID, LeaseQuota{StreamLimit: 2, DailyBytes: plusDailyBytes})
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		var results []<-chan httpResult
		var streams []controlFrame
		for i := 0; i < 2; i++ {
			results = append(results, requestAsync(ctx, h, http.MethodGet, nil))
			streams = append(streams, c.expectControl("req"))
			_ = c.expectControl("end")
		}
		h.expectError(h.call(http.MethodGet, testHTTPStreamPath, callOptions{}), http.StatusTooManyRequests, errorCodeQuotaExceeded, "3rd")
		h.dialRefused("/ios/v1", http.StatusTooManyRequests)
		c.silent(100 * time.Millisecond)
		c.sendControl(map[string]any{"t": "res", "id": streams[0].ID, "status": 200})
		c.sendChunk(chunkHTTPBody, streams[0].ID, []byte("ok"))
		c.sendControl(map[string]any{"t": "fin", "id": streams[0].ID})
		resp := awaitResponse(t, results[0])
		h.check(resp.StatusCode == http.StatusOK && readBody(resp) == "ok", "existing stream")
	})
	t.Run("lease row carries quota and no identity or grant", func(t *testing.T) {
		t.Parallel()
		acc := newFakeAccount(t)
		h := newHarnessWithDB(t, filepath.Join(t.TempDir(), "relay.db"), func(cfg *Config, app *Server) {
			cfg.InternalSecret, cfg.GrantURL = testInternalSecret, acc.grantURL()
			app.grants = newGrantGate(cfg)
		})
		h.claimTierOK(testID, testSecret, grantPlus)
		rows, _ := h.leases.db.Query("PRAGMA table_info(relay_leases)")
		cols := map[string]bool{}
		for rows.Next() {
			var pos, nn, pk int
			var name, kind string
			var fb any
			_ = rows.Scan(&pos, &name, &kind, &nn, &fb, &pk)
			cols[name] = true
			low := strings.ToLower(name)
			h.check(!strings.Contains(low, "user") && !strings.Contains(low, "account") && !strings.Contains(low, "identity"), "bad col %s", name)
		}
		_ = rows.Close()
		lease, found, _ := h.leases.Lookup(context.Background(), testID)
		h.check(cols["stream_limit"] && cols["daily_bytes"] && found && lease.StreamLimit == plusStreamLimit && lease.DailyBytes == plusDailyBytes, "quota cols")
		entries, _ := os.ReadDir(filepath.Dir(h.cfg.DatabasePath))
		scanned := 0
		for _, e := range entries {
			if !e.IsDir() {
				data, _ := os.ReadFile(filepath.Join(filepath.Dir(h.cfg.DatabasePath), e.Name()))
				scanned++
				h.check(!strings.Contains(string(data), grantPlus), "grant in %s", e.Name())
			}
		}
		h.check(scanned > 0, "no files scanned")
	})
	t.Run("daily egress quota resets at UTC midnight", func(t *testing.T) {
		t.Parallel()
		clock := &testClock{now: time.Date(2026, 11, 2, 23, 59, 0, 0, time.UTC)}
		h := newTierHarness(t, newFakeAccount(t), func(_ *Config, app *Server) { app.bridge.quotas.now = clock.Now })
		c := h.attachTier(t, testID, testSecret)
		h.app.bridge.quotas.set(testID, LeaseQuota{StreamLimit: plusStreamLimit, DailyBytes: 8})
		phone, open := h.openSocket(c, "/ios/v1")
		defer func() { _ = phone.Close() }()
		c.sendChunk(chunkWSText, open.ID, []byte("0123456789abcdef"))
		_, p, err := phone.ReadMessage()
		h.check(err == nil && string(p) == "0123456789abcdef", "down frame")
		waitUsage := func(want int64) {
			for deadline := time.Now().Add(3 * time.Second); time.Now().Before(deadline); time.Sleep(5 * time.Millisecond) {
				if _, _, used := h.app.bridge.quotas.snapshot(testID); used >= want {
					return
				}
			}
		}
		waitUsage(16)
		h.expectError(h.call(http.MethodGet, testHTTPStreamPath, callOptions{}), http.StatusTooManyRequests, errorCodeQuotaExceeded, "exhausted")
		c.sendChunk(chunkWSText, open.ID, []byte("still-alive"))
		_, p, err = phone.ReadMessage()
		h.check(err == nil && string(p) == "still-alive", "existing alive")
		waitUsage(27)
		clock.Advance(2 * time.Minute)
		reopened, _ := h.openSocket(c, "/ios/v1")
		_ = reopened.Close()
	})
	t.Run("bad grant spends per-id and per-ip windows", func(t *testing.T) {
		t.Parallel()
		acc := newFakeAccount(t)
		h := newTierHarness(t, acc, func(_ *Config, app *Server) { freezeRateWindows(app) })
		body := claimWithGrant(testID, testSecret, testSecret, grantBad)
		for i := 0; i < rateIDLimit; i++ {
			h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: body}), http.StatusForbidden, errorCodeGrantInvalid, "bad")
		}
		h.expectError(h.call(http.MethodPut, claimPath, callOptions{body: body}), http.StatusTooManyRequests, errorCodeRateLimited, "id limit")
		h.check(len(acc.recorded()) == rateIDLimit, "account calls=%d", len(acc.recorded()))

		h2 := newTierHarness(t, newFakeAccount(t), func(_ *Config, app *Server) { freezeRateWindows(app) })
		for i := 0; i < rateIPLimit; i++ {
			h2.expectError(h2.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant(fmt.Sprintf("%016d", i), testSecret, testSecret, grantBad)}), http.StatusForbidden, errorCodeGrantInvalid, "bad")
		}
		h2.expectError(h2.call(http.MethodPut, claimPath, callOptions{body: claimWithGrant("ffffffffffffffff", testSecret, testSecret, grantBad)}), http.StatusTooManyRequests, errorCodeRateLimited, "ip limit")
	})
	t.Run("connector refuses stale lease", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		h.claimOK(testID, testSecret)
		_, _ = h.leases.db.Exec("UPDATE relay_leases SET claimed_at = ? WHERE id = ?", time.Now().Unix()-int64(ClaimTTL/time.Second)-3600, testID)
		conn, resp, err := websocket.DefaultDialer.Dial(wsURL(h.server.URL)+connectorPath+"?id="+url.QueryEscape(testID), http.Header{"authorization": []string{"Bearer " + testSecret}})
		if err == nil && conn != nil {
			_ = conn.Close()
		}
		var body map[string]any
		if resp != nil {
			raw, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			_ = json.Unmarshal(raw, &body)
		}
		h.check(resp != nil && resp.StatusCode == http.StatusForbidden && body["error"] == errorCodeLeaseStale, "stale lease: %v", body)
		h.claimOK(testID, testSecret)
		c, st := h.attach(testID, testSecret)
		h.check(c != nil, "reattach: %d", st)
		c.silent(80 * time.Millisecond)
	})
}
