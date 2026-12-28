package api

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
)

const (
	testAPNSKeyID          = "ABC123DEFG"
	testAPNSTeamID         = "TEAM123456"
	testRelaySecret        = "relay-secret-for-tests"
	testDeviceToken        = "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899"
	testFingerprint        = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
	testOtherBundle        = "dev.dsh.other"
	clientApprovalCategory = "dev.dsh.Whale.category.approval"
)

type apnsCall struct {
	Path, Raw string
	Headers   http.Header
	Body      map[string]any
}

type apnsStub struct {
	server *httptest.Server
	mu     sync.Mutex
	calls  []apnsCall
	status int
	reason string
}

func newAPNSStub(t *testing.T) *apnsStub {
	t.Helper()
	s := &apnsStub{status: http.StatusOK}
	s.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		payload, _ := io.ReadAll(r.Body)
		var body map[string]any
		_ = json.Unmarshal(payload, &body)
		s.mu.Lock()
		s.calls = append(s.calls, apnsCall{Path: r.URL.Path, Headers: r.Header.Clone(), Raw: string(payload), Body: body})
		st, reason := s.status, s.reason
		s.mu.Unlock()
		w.Header().Set("content-type", "application/json")
		w.WriteHeader(st)
		if reason != "" {
			_, _ = io.WriteString(w, "{\"reason\":\""+reason+"\"}")
		}
	}))
	t.Cleanup(s.server.Close)
	return s
}

func (s *apnsStub) respond(status int, reason string) {
	s.mu.Lock()
	s.status, s.reason = status, reason
	s.mu.Unlock()
}
func (s *apnsStub) snapshot() []apnsCall {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]apnsCall(nil), s.calls...)
}

type pushFixture struct {
	harness *harness
	apns    *apnsStub
	key     *ecdsa.PrivateKey
}

func newPushPrivateKey(t *testing.T) (*ecdsa.PrivateKey, string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("gen P256: %v", err)
	}
	der, _ := x509.MarshalPKCS8PrivateKey(key)
	return key, string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
}

func newPushHarness(t *testing.T, mutate func(*config.Config)) *pushFixture {
	t.Helper()
	stub := newAPNSStub(t)
	key, encoded := newPushPrivateKey(t)
	h := newHarness(t, func(cfg *config.Config) {
		cfg.APNs = &config.APNs{KeyID: testAPNSKeyID, TeamID: testAPNSTeamID, BundleID: testBundleID, PrivateKeyP8: encoded}
		cfg.RelayTokenSecret = testRelaySecret
		cfg.APNsBaseProduction, cfg.APNsBaseSandbox = stub.server.URL, stub.server.URL
		if mutate != nil {
			mutate(cfg)
		}
	})
	return &pushFixture{harness: h, apns: stub, key: key}
}

func (f *pushFixture) register(token string, overrides map[string]any) callResult {
	p := map[string]any{"deviceToken": testDeviceToken, "environment": "sandbox", "bundle": testBundleID, "platform": "ios", "fingerprint": testFingerprint}
	for k, v := range overrides {
		p[k] = v
	}
	return f.harness.call(http.MethodPost, "/v1/push/devices", callOptions{token: token, json: p})
}

func (f *pushFixture) registerRelay(sub string, overrides map[string]any) (string, string) {
	f.harness.t.Helper()
	tok, _ := f.harness.signedInUser(sub)
	res := f.register(tok, overrides)
	f.harness.expectStatus(res, http.StatusOK, "register "+sub)
	return tok, res.body["relayToken"].(string)
}

func (f *pushFixture) relay(rt string, payload map[string]any) callResult {
	return f.harness.call(http.MethodPost, "/v1/push/relay", callOptions{token: rt, json: payload})
}

func verifyProviderToken(t *testing.T, auth string, pub *ecdsa.PublicKey) (map[string]any, map[string]any) {
	t.Helper()
	scheme, tok, ok := strings.Cut(auth, " ")
	if !ok || strings.ToLower(scheme) != "bearer" {
		t.Fatalf("expected bearer, got %q", auth)
	}
	return verifyES256Token(t, tok, pub)
}

func TestPushRegistrationAndUnregister(t *testing.T) {
	t.Parallel()
	t.Run("issues reuses and renews relayToken", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		h := f.harness
		tok, _ := h.signedInUser("push-register")
		at := time.Now().UnixMilli()
		first := f.register(tok, nil)
		h.expectStatus(first, http.StatusOK, "register")
		rt, _ := first.body["relayToken"].(string)
		exp, _ := first.body["expiresAt"].(float64)
		h.check(first.body["ok"] == true && len(strings.Split(rt, ".")) == 3 && exp > float64(at+89*86400000) && exp < float64(at+91*86400000), "bad register: %v", first.body)
		again := f.register(tok, nil)
		h.expectStatus(again, http.StatusOK, "re-register")
		h.check(again.body["relayToken"] == first.body["relayToken"] && again.body["expiresAt"] == first.body["expiresAt"], "must reuse token")
		h.wantRows(1, "SELECT count(*) FROM push_devices")
		past := time.Now().Unix() - 3600
		h.execSQL("UPDATE push_devices SET relay_issued_at = ?, relay_expires_at = ?", past, past+60)
		ren := f.register(tok, nil)
		h.expectStatus(ren, http.StatusOK, "renew")
		h.check(ren.body["expiresAt"].(float64) > float64(at+89*86400000), "bad renewed expiry: %v", ren.body)
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE relay_issued_at > ?", past)
	})
	t.Run("rejects bad shape and enforces 64 cards", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		h := f.harness
		tok, _ := h.signedInUser("push-shape")
		h.expectStatus(f.register(tok, map[string]any{"deviceToken": strings.ToUpper(testDeviceToken)}), http.StatusOK, "upper hex")
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE device_token = ?", testDeviceToken)
		for _, bad := range []map[string]any{{"environment": "development"}, {"bundle": testOtherBundle}, {"deviceToken": "abc"}, {"fingerprint": ""}, {"platform": " "}} {
			r := f.register(tok, bad)
			h.expectStatus(r, http.StatusBadRequest, "bad")
			h.check(r.body["ok"] == false && r.body["code"] == "invalid_request", "envelope: %v", r.body)
		}
		h.expectStatus(f.register(tok, map[string]any{"liveActivities": []any{map[string]any{"activityId": "a1", "token": strings.Repeat("cc", 32)}}}), http.StatusOK, "no sid")
		h.expectStatus(f.register(tok, map[string]any{"liveActivities": []any{map[string]any{"activityId": "a1", "token": strings.Repeat("cc", 32), "sessionId": 7.0}}}), http.StatusBadRequest, "bad sid")
		tooMany := make([]any, 65)
		for i := range tooMany {
			tooMany[i] = map[string]any{"activityId": "a" + strconv.Itoa(i), "token": strings.Repeat("cc", 32)}
		}
		h.expectStatus(f.register(tok, map[string]any{"liveActivities": tooMany}), http.StatusBadRequest, "65 cards")
		h.expectStatus(f.register(tok, map[string]any{"liveActivities": []any{map[string]any{"activityId": "keep", "token": strings.Repeat("dd", 32)}}}), http.StatusOK, "keep")
		h.expectStatus(f.register(tok, nil), http.StatusOK, "omit preserves")
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE live_activities LIKE '%keep%'")
		h.expectStatus(f.register(tok, map[string]any{"liveActivities": []any{}}), http.StatusOK, "empty clears")
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE live_activities = '[]'")
	})
	t.Run("requires session", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		r := f.register("", nil)
		f.harness.expectStatus(r, http.StatusUnauthorized, "anon")
		f.harness.check(r.body["ok"] == false && r.body["code"] == "unauthorized", "envelope: %v", r.body)
	})
	t.Run("unregister by deviceToken and relayToken", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		h := f.harness
		tok, rt := f.registerRelay("push-unregister", nil)
		del := h.call(http.MethodDelete, "/v1/push/devices/"+testDeviceToken, callOptions{token: tok})
		h.expectStatus(del, http.StatusOK, "del")
		h.check(del.body["ok"] == true, "del ok: %v", del.body)
		h.wantRows(0, "SELECT count(*) FROM push_devices")
		st := h.call(http.MethodGet, "/v1/push/status", callOptions{token: rt})
		h.expectStatus(st, http.StatusOK, "status")
		h.check(st.body["ok"] == true && st.body["devices"] == 0.0 && st.body["liveActivities"] == 0.0, "status: %v", st.body)
		h.expectStatus(h.call(http.MethodDelete, "/v1/push/devices/"+testDeviceToken, callOptions{token: tok}), http.StatusOK, "idempotent")
		re := f.register(tok, nil)
		h.expectStatus(h.call(http.MethodDelete, "/v1/push/devices/"+re.body["relayToken"].(string), callOptions{token: tok}), http.StatusOK, "del by relay")
		h.wantRows(0, "SELECT count(*) FROM push_devices")
	})
}

func TestPushRelayAlertAndApproval(t *testing.T) {
	t.Parallel()
	t.Run("delivers alert with provider token and key order", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		h := f.harness
		_, rt := f.registerRelay("push-alert", nil)
		inv := f.relay("not-a-token", map[string]any{"event": "turn-end", "sessionId": "s-1"})
		h.expectStatus(inv, http.StatusUnauthorized, "bad rt")
		h.check(inv.body["code"] == "unauthorized", "code: %v", inv.body)

		res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "session-abc", "title": "重构推送通道", "workspace": "whale"})
		h.expectStatus(res, http.StatusOK, "deliver")
		h.check(res.body["ok"] == true && res.body["delivered"] == 1.0 && res.body["dead"] == 0.0, "res: %v", res.body)
		calls := f.apns.snapshot()
		h.check(len(calls) == 1 && calls[0].Path == "/3/device/"+testDeviceToken && calls[0].Headers.Get("apns-topic") == testBundleID &&
			calls[0].Headers.Get("apns-push-type") == "alert" && calls[0].Headers.Get("apns-priority") == "10", "headers: %+v", calls)
		_, hasExp := calls[0].Headers["Apns-Expiration"]
		h.check(!hasExp, "alert must omit apns-expiration")
		hdr, claims := verifyProviderToken(t, calls[0].Headers.Get("authorization"), &f.key.PublicKey)
		_, hasIat := claims["iat"].(float64)
		h.check(hdr["alg"] == "ES256" && hdr["kid"] == testAPNSKeyID && claims["iss"] == testAPNSTeamID && hasIat, "jwt: %v %v", hdr, claims)
		aps := calls[0].Body["aps"].(map[string]any)
		alert := aps["alert"].(map[string]any)
		h.check(alert["title"] == "重构推送通道" && alert["body"] == "回合结束" && aps["sound"] == "default" &&
			calls[0].Body["w"] == "whale" && calls[0].Body["s"] == "session-abc" && calls[0].Body["st"] == "turn-end" &&
			calls[0].Body["url"] == "whale://session/session-abc", "body: %v", calls[0].Body)
		prev := -1
		for _, k := range []string{`"aps"`, `"w"`, `"s"`, `"st"`, `"url"`} {
			idx := strings.Index(calls[0].Raw, k)
			h.check(idx >= 0 && idx > prev, "order at %s: %s", k, calls[0].Raw)
			prev = idx
		}
	})
	t.Run("falls back to fixed body and omits bad workspace", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-details", nil)
		for _, p := range []map[string]any{
			{"event": "question", "sessionId": "s-q"}, {"event": "turn-end", "sessionId": "s-empty", "workspace": ""}, {"event": "turn-error", "sessionId": "s-num", "workspace": 42.0},
		} {
			f.harness.expectStatus(f.relay(rt, p), http.StatusOK, "relay")
		}
		calls := f.apns.snapshot()
		f.harness.check(len(calls) == 3, "want 3 calls, got %d", len(calls))
		alert := calls[0].Body["aps"].(map[string]any)["alert"].(map[string]any)
		f.harness.check(alert["title"] == "有待回答的问题" && alert["body"] == "有待回答的问题", "fallback: %v", calls[0].Body)
		for _, c := range calls {
			_, hasW := c.Body["w"]
			f.harness.check(!hasW, "must omit w: %v", c.Body)
		}
	})
	t.Run("approval category and non-approval omission", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-approval-category", nil)
		f.harness.expectStatus(f.relay(rt, map[string]any{"event": "approval", "sessionId": "session-abc", "title": "重构推送通道", "workspace": "whale"}), http.StatusOK, "approval")
		c := f.apns.snapshot()[0]
		var want map[string]any
		_ = json.Unmarshal([]byte(`{"aps":{"alert":{"title":"重构推送通道","body":"有待确认的审批"},"sound":"default","category":"dev.dsh.Whale.category.approval"},"w":"whale","s":"session-abc","st":"approval","url":"whale://session/session-abc"}`), &want)
		aps := c.Body["aps"].(map[string]any)
		si, ci := strings.Index(c.Raw, `"sound"`), strings.Index(c.Raw, `"category"`)
		f.harness.check(reflect.DeepEqual(c.Body, want) && len(c.Body) == 5 && len(aps) == 3 && aps["category"] == clientApprovalCategory && si >= 0 && ci > si, "approval: %s", c.Raw)

		f2 := newPushHarness(t, nil)
		_, rt2 := f2.registerRelay("push-no-category", nil)
		for _, ev := range []string{"turn-end", "turn-error", "question"} {
			f2.harness.expectStatus(f2.relay(rt2, map[string]any{"event": ev, "sessionId": "s-" + ev}), http.StatusOK, ev)
		}
		for _, call := range f2.apns.snapshot() {
			a := call.Body["aps"].(map[string]any)
			_, has := a["category"]
			f2.harness.check(!has && len(a) == 2 && !strings.Contains(call.Raw, "category"), "non-approval: %s", call.Raw)
		}
	})
}

func TestPushRelayDeadDedupQuotaLiveActivityAndNotConfigured(t *testing.T) {
	t.Parallel()
	t.Run("dead device and dead live activity", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-dead", map[string]any{"environment": "production"})
		f.apns.respond(http.StatusGone, "BadDeviceToken")
		res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-dead"})
		f.harness.expectStatus(res, http.StatusOK, "dead")
		f.harness.check(res.body["delivered"] == 0.0 && res.body["dead"] == 1.0 && len(f.apns.snapshot()) == 1 && f.apns.snapshot()[0].Path == "/3/device/"+testDeviceToken, "dead: %v", res.body)
		f.harness.wantRows(0, "SELECT count(*) FROM push_devices")

		f2 := newPushHarness(t, nil)
		_, rt2 := f2.registerRelay("push-dead-card", map[string]any{"liveActivities": []any{
			map[string]any{"activityId": "act-live", "token": strings.Repeat("cc", 32), "sessionId": "s-live"},
			map[string]any{"activityId": "act-other", "token": strings.Repeat("ee", 32), "sessionId": "s-other"},
		}})
		f2.apns.respond(http.StatusGone, "Unregistered")
		r2 := f2.relay(rt2, map[string]any{"event": "live-activity", "sessionId": "s-live", "activityId": "act-live", "activityEvent": "update", "contentState": map[string]any{"phase": "running", "statusLine": "Running", "runningCount": 1.0}})
		st := f2.harness.call(http.MethodGet, "/v1/push/status", callOptions{token: rt2})
		f2.harness.check(r2.body["delivered"] == 0.0 && r2.body["dead"] == 1.0 && st.body["devices"] == 1.0 && st.body["liveActivities"] == 1.0, "dead card: %v %v", r2.body, st.body)
	})
	t.Run("deduplication tiers and minute quota", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-dedupe", nil)
		f.harness.expectStatus(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-dedupe"}), http.StatusOK, "1st")
		f.harness.execSQL("UPDATE push_marks SET at = at - 15 WHERE bucket LIKE 'ps:%'")
		f.harness.check(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-dedupe"}).body["delivered"] == 0.0, "30s dedupe")
		f.harness.check(f.relay(rt, map[string]any{"event": "question", "sessionId": "s-dedupe"}).body["delivered"] == 1.0, "other event")
		f.harness.check(f.relay(rt, map[string]any{"event": "approval", "sessionId": "s-dedupe"}).body["delivered"] == 0.0, "10s gap")
		f.harness.check(f.relay(rt, map[string]any{"event": "approval", "sessionId": "s-other"}).body["delivered"] == 1.0, "other session")
		f.harness.check(len(f.apns.snapshot()) == 3, "want 3 calls")

		fm := newPushHarness(t, nil)
		_, rtm := fm.registerRelay("push-minute", nil)
		deliv := 0
		for i := 0; i < 31; i++ {
			r := fm.relay(rtm, map[string]any{"event": "turn-end", "sessionId": "s-minute-" + strconv.Itoa(i)})
			fm.harness.expectStatus(r, http.StatusOK, "minute")
			if r.body["delivered"] == 1.0 {
				deliv++
			}
		}
		fm.harness.check(deliv == relayPerMinute && len(fm.apns.snapshot()) == relayPerMinute, "minute quota: %d/%d", deliv, len(fm.apns.snapshot()))
	})
	t.Run("live activity update end and dismiss", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-live", map[string]any{"liveActivities": []any{
			map[string]any{"activityId": "act-live", "token": strings.Repeat("cc", 32), "sessionId": "s-live"},
			map[string]any{"activityId": "act-other", "token": strings.Repeat("dd", 32), "sessionId": "s-other"},
			map[string]any{"activityId": "act-orphan", "token": strings.Repeat("ee", 32)},
			map[string]any{"activityId": "act-end", "token": strings.Repeat("aa", 32), "sessionId": "s-end"},
			map[string]any{"activityId": "act-dismiss", "token": strings.Repeat("bb", 32), "sessionId": "s-dismiss"},
		}})
		res := f.relay(rt, map[string]any{"event": "live-activity", "sessionId": "s-live", "activityId": "act-live", "activityEvent": "update", "contentState": map[string]any{"phase": "waitingForAnswer", "statusLine": "Waiting", "runningCount": 2.0}})
		calls := f.apns.snapshot()
		f.harness.check(res.body["delivered"] == 1.0 && res.body["dead"] == 0.0 && len(calls) == 1 &&
			calls[0].Path == "/3/device/"+strings.Repeat("cc", 32) && calls[0].Headers.Get("apns-topic") == testBundleID+".push-type.liveactivity" &&
			calls[0].Headers.Get("apns-push-type") == "liveactivity" && calls[0].Headers.Get("apns-expiration") == "0", "live update: %+v", calls)
		aps := calls[0].Body["aps"].(map[string]any)
		st := aps["content-state"].(map[string]any)
		wantAsOf := float64(time.Now().UnixMilli())/1000 - appleReferenceOffsetSeconds
		f.harness.check(aps["event"] == "update" && aps["stale-date"].(float64) == aps["timestamp"].(float64)+liveActivityStaleSeconds &&
			aps["relevance-score"] == 100.0 && st["phase"] == "waitingForAnswer" && math.Abs(st["asOf"].(float64)-wantAsOf) <= 30, "live aps: %v", aps)
		f.harness.check(f.relay(rt, map[string]any{"event": "live-activity", "sessionId": "s-nobody", "activityId": "act-live", "activityEvent": "update", "contentState": map[string]any{"phase": "running"}}).body["delivered"] == 0.0 && len(f.apns.snapshot()) == 1, "mismatch")

		f.harness.expectStatus(f.relay(rt, map[string]any{"event": "live-activity", "sessionId": "s-end", "activityId": "act-end", "activityEvent": "end", "contentState": map[string]any{"phase": "ended", "statusLine": "Turn finished", "asOf": 771692800.0, "runningCount": 1.0}}), http.StatusOK, "end")
		ended := f.apns.snapshot()[1].Body["aps"].(map[string]any)
		_, hasDis := ended["dismissal-date"]
		f.harness.check(ended["event"] == "end" && ended["relevance-score"] == 10.0 && ended["content-state"].(map[string]any)["asOf"] == 771692800.0 && !hasDis, "end: %v", ended)

		f.harness.expectStatus(f.relay(rt, map[string]any{"event": "live-activity", "sessionId": "s-dismiss", "activityId": "act-dismiss", "activityEvent": "end", "contentState": map[string]any{"phase": "ended", "runningCount": 0.0}, "dismiss": true}), http.StatusOK, "dismiss")
		dis := f.apns.snapshot()[2].Body["aps"].(map[string]any)
		f.harness.check(dis["dismissal-date"] == dis["timestamp"] && len(dis) == 6, "dismiss: %v", dis)
	})
	t.Run("validation before quota and not configured", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-invalid", nil)
		for _, bad := range []map[string]any{
			{"event": "turn-end"}, {"event": "nope", "sessionId": "s"},
			{"event": "live-activity", "sessionId": "s", "activityEvent": "update", "contentState": map[string]any{}},
			{"event": "live-activity", "sessionId": "s", "activityId": "a", "activityEvent": "update", "contentState": []any{}},
		} {
			r := f.relay(rt, bad)
			f.harness.expectStatus(r, http.StatusBadRequest, "bad")
			f.harness.check(r.body["code"] == "invalid_request", "code: %v", r.body)
		}
		f.harness.check(len(f.apns.snapshot()) == 0 && f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-after-bad"}).body["delivered"] == 1.0, "400 spent quota")
		f.harness.wantRows(2, "SELECT count(*) FROM push_marks")

		noAPNs := newPushHarness(t, func(cfg *config.Config) { cfg.APNs = nil })
		_, rtNA := noAPNs.registerRelay("push-no-apns", nil)
		rNA := noAPNs.relay(rtNA, map[string]any{"event": "turn-end", "sessionId": "s-nc"})
		noAPNs.harness.expectStatus(rNA, http.StatusServiceUnavailable, "no APNs")
		noAPNs.harness.check(rNA.body["code"] == notConfiguredCode && len(noAPNs.apns.snapshot()) == 0, "no APNs: %v", rNA.body)

		noSec := newPushHarness(t, func(cfg *config.Config) { cfg.RelayTokenSecret = "" })
		tokNS, _ := noSec.harness.signedInUser("push-no-secret")
		rNS := noSec.register(tokNS, nil)
		noSec.harness.expectStatus(rNS, http.StatusServiceUnavailable, "no secret")
		noSec.harness.check(rNS.body["code"] == notConfiguredCode, "no secret: %v", rNS.body)
	})
}

func TestPushMetadataWhitelist(t *testing.T) {
	t.Parallel()

	t.Run("question category matches bridge FNV vectors and bounds", func(t *testing.T) {
		t.Parallel()
		if got := questionCategoryForKey("s-1/c-1"); got != "dev.dsh.Whale.category.question.ee8dcfd4f2014210" {
			t.Fatalf("bridge vector mismatch: %s", got)
		}
		if got := questionCategoryForKey("a"); got != "dev.dsh.Whale.category.question.af63dc4c8601ec8c" {
			t.Fatalf("a vector mismatch: %s", got)
		}
		valid := []string{
			pushQuestionCategoryPrefix + "0",
			pushQuestionCategoryPrefix + "ee8dcfd4f2014210",
			pushQuestionCategoryPrefix + "0123456789abcdef",
		}
		for _, c := range valid {
			if !validQuestionCategory(c) {
				t.Fatalf("expected valid category: %q", c)
			}
		}
		invalid := []string{
			"", pushApprovalCategory, pushQuestionCategoryPrefix,
			pushQuestionCategoryPrefix + "0123456789abcdef0",
			pushQuestionCategoryPrefix + "ABC", pushQuestionCategoryPrefix + "xyz",
			"evil.category." + pushQuestionCategoryPrefix + "abcd",
		}
		for _, c := range invalid {
			if validQuestionCategory(c) {
				t.Fatalf("expected invalid category: %q", c)
			}
		}
	})

	t.Run("builders sanitize direct metadata and derive question category", func(t *testing.T) {
		t.Parallel()
		p := buildAlertPayload("question", "s-u", nil, nil, pushMetadata{
			HostTag: strings.Repeat("h", pushMaxHostTagLen+1), ApprovalID: "ap-ok",
			QuestionKey: "s-1/c-1", Category: "not-a-category",
		})
		if p.HostTag != "" || p.ApprovalID != "ap-ok" || p.QuestionKey != "s-1/c-1" ||
			p.APS.Category != "dev.dsh.Whale.category.question.ee8dcfd4f2014210" {
			t.Fatalf("unexpected alert payload: %+v", p)
		}
		turn := buildAlertPayload("turn-end", "s-t", nil, nil, pushMetadata{
			HostTag: "mac", ApprovalID: "ap", QuestionKey: "k", Category: pushApprovalCategory,
		})
		if turn.APS.Category != "" || turn.HostTag != "mac" || turn.ApprovalID != "ap" || turn.QuestionKey != "k" {
			t.Fatalf("turn-end category must be omitted, metadata kept: %+v", turn)
		}
		fcm := buildFCMMessage("tok", "question", "s-f", nil, nil, pushMetadata{QuestionKey: "s-1/c-1", HostTag: "mac"})
		if fcm.Message.Data["category"] != "dev.dsh.Whale.category.question.ee8dcfd4f2014210" ||
			fcm.Message.Data["questionKey"] != "s-1/c-1" || fcm.Message.Data["hostTag"] != "mac" {
			t.Fatalf("unexpected fcm data: %v", fcm.Message.Data)
		}
	})

	t.Run("APNs relay forwards whitelist and drops invalid metadata", func(t *testing.T) {
		t.Parallel()
		f := newPushHarness(t, nil)
		_, rt := f.registerRelay("push-meta-wl", nil)
		qcat := "dev.dsh.Whale.category.question.ee8dcfd4f2014210"
		cases := []struct {
			name       string
			extra      map[string]any
			wantFields map[string]string
			wantCateg  string
		}{
			{
				name:       "approval metadata and category",
				extra:      map[string]any{"event": "approval", "hostTag": "mac-studio", "approvalId": "ap-123", "questionKey": "s/c"},
				wantFields: map[string]string{"hostTag": "mac-studio", "approvalId": "ap-123", "questionKey": "s/c"},
				wantCateg:  pushApprovalCategory,
			},
			{
				name:       "question derives category from questionKey",
				extra:      map[string]any{"event": "question", "questionKey": "s-1/c-1", "hostTag": "studio"},
				wantFields: map[string]string{"questionKey": "s-1/c-1", "hostTag": "studio"},
				wantCateg:  qcat,
			},
			{
				name:       "question explicit 16 hex category",
				extra:      map[string]any{"event": "question", "category": pushQuestionCategoryPrefix + "0123456789abcdef", "questionKey": "s/c2"},
				wantFields: map[string]string{"questionKey": "s/c2"},
				wantCateg:  pushQuestionCategoryPrefix + "0123456789abcdef",
			},
			{
				name:       "question unpadded category from aps.category",
				extra:      map[string]any{"event": "question", "aps": map[string]any{"category": pushQuestionCategoryPrefix + "abc", "mutable-content": 1}},
				wantFields: map[string]string{},
				wantCateg:  pushQuestionCategoryPrefix + "abc",
			},
			{
				name:       "non-string metadata dropped",
				extra:      map[string]any{"event": "question", "hostTag": 42, "approvalId": true, "questionKey": []any{"q"}, "category": 99},
				wantFields: map[string]string{},
			},
			{
				name: "overlong and control characters dropped",
				extra: map[string]any{
					"event": "question", "hostTag": strings.Repeat("h", pushMaxHostTagLen+1),
					"approvalId":  strings.Repeat("a", pushMaxApprovalIDLen+1),
					"questionKey": strings.Repeat("q", pushMaxQuestionKeyLen+1),
					"category":    "bad\ncategory",
				},
				wantFields: map[string]string{},
			},
			{
				name:       "invalid question categories dropped",
				extra:      map[string]any{"event": "question", "category": pushQuestionCategoryPrefix + "ABCDEF"},
				wantFields: map[string]string{},
			},
			{
				name:       "approval category rejected as question category",
				extra:      map[string]any{"event": "question", "category": pushApprovalCategory},
				wantFields: map[string]string{},
			},
			{
				name:       "17 hex digits rejected",
				extra:      map[string]any{"event": "question", "category": pushQuestionCategoryPrefix + "0123456789abcdef0"},
				wantFields: map[string]string{},
			},
			{
				name:       "non-decision event never carries category",
				extra:      map[string]any{"event": "turn-end", "category": pushQuestionCategoryPrefix + "abcdef", "hostTag": "tag"},
				wantFields: map[string]string{"hostTag": "tag"},
			},
		}
		for i, tc := range cases {
			sid := "meta-s-" + strconv.Itoa(i)
			p := map[string]any{
				"event": "question", "sessionId": sid, "title": "标题",
				"body": "SECRET_BODY_MUST_NOT_PASS", "text": "SECRET_TEXT_MUST_NOT_PASS",
				"toolName": "Bash", "path": "/secret/path", "token": "SECRET_TOKEN_MUST_NOT_PASS",
			}
			for k, v := range tc.extra {
				p[k] = v
			}
			res := f.relay(rt, p)
			f.harness.expectStatus(res, http.StatusOK, tc.name)
			f.harness.check(res.body["delivered"] == 1.0, "%s delivered: %v", tc.name, res.body)
		}
		calls := f.apns.snapshot()
		f.harness.check(len(calls) == len(cases), "APNs call count %d want %d", len(calls), len(cases))
		allowedKeys := map[string]bool{"aps": true, "s": true, "st": true, "url": true, "hostTag": true, "approvalId": true, "questionKey": true}
		for i, tc := range cases {
			c := calls[i]
			for k := range c.Body {
				f.harness.check(allowedKeys[k], "%s unexpected top-level key %s: %v", tc.name, k, c.Body)
			}
			for _, secret := range []string{"SECRET_", "/secret/path", `"mutable-content"`, `"toolName"`} {
				f.harness.check(!strings.Contains(c.Raw, secret), "%s leaked %s: %s", tc.name, secret, c.Raw)
			}
			for k, want := range tc.wantFields {
				f.harness.check(c.Body[k] == want, "%s field %s = %v want %q", tc.name, k, c.Body[k], want)
			}
			for _, k := range []string{"hostTag", "approvalId", "questionKey"} {
				if _, want := tc.wantFields[k]; !want {
					_, has := c.Body[k]
					f.harness.check(!has, "%s must omit %s: %v", tc.name, k, c.Body)
				}
			}
			aps := c.Body["aps"].(map[string]any)
			cat, hasCat := aps["category"]
			if tc.wantCateg == "" {
				f.harness.check(!hasCat, "%s must omit aps.category: %v", tc.name, aps)
			} else {
				f.harness.check(hasCat && cat == tc.wantCateg, "%s category = %v want %s", tc.name, cat, tc.wantCateg)
			}
		}
	})
}
