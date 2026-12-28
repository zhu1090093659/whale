package api

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/obs"
)

const (
	testFCMDeviceToken = "{{SECRET_24kmqwzc}}"
	testFCMAppID       = "dev.dsh.whale.android"
	testFCMProjectID   = "whale-fcm-test"
	testFCMClientEmail = "svc@whale-fcm-test.iam.gserviceaccount.com"
)

type fcmTokenRecord struct {
	Method, Path, ContentType, Raw string
	Form                           url.Values
}

type fcmSendRecord struct {
	Method, Path, Auth, ContentType, Raw string
	Body                                 map[string]any
}

type fcmStub struct {
	server      *httptest.Server
	mu          sync.Mutex
	tokenCalls  []fcmTokenRecord
	sendCalls   []fcmSendRecord
	tokenStatus int
	tokenBody   string
	tokenDelay  time.Duration
	sendStatus  int
	sendBody    string
}

func newFCMStub(t *testing.T) *fcmStub {
	t.Helper()
	s := &fcmStub{tokenStatus: http.StatusOK, sendStatus: http.StatusOK}
	mux := http.NewServeMux()
	mux.HandleFunc("/token", func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		vals, _ := url.ParseQuery(string(raw))
		s.mu.Lock()
		s.tokenCalls = append(s.tokenCalls, fcmTokenRecord{Method: r.Method, Path: r.URL.Path, ContentType: r.Header.Get("content-type"), Raw: string(raw), Form: vals})
		st, body, delay, n := s.tokenStatus, s.tokenBody, s.tokenDelay, len(s.tokenCalls)
		s.mu.Unlock()
		if delay > 0 {
			time.Sleep(delay)
		}
		if body == "" {
			body = fmt.Sprintf(`{"access_token":"fcm-access-token-%d","token_type":"Bearer","expires_in":3600}`, n)
		}
		w.Header().Set("content-type", "application/json")
		w.WriteHeader(st)
		_, _ = io.WriteString(w, body)
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		var decoded map[string]any
		_ = json.Unmarshal(raw, &decoded)
		s.mu.Lock()
		s.sendCalls = append(s.sendCalls, fcmSendRecord{Method: r.Method, Path: r.URL.Path, Auth: r.Header.Get("authorization"), ContentType: r.Header.Get("content-type"), Raw: string(raw), Body: decoded})
		st, body := s.sendStatus, s.sendBody
		s.mu.Unlock()
		if body == "" {
			body = `{"name":"projects/whale-fcm-test/messages/msg-1"}`
		}
		w.Header().Set("content-type", "application/json")
		w.WriteHeader(st)
		_, _ = io.WriteString(w, body)
	})
	s.server = httptest.NewServer(mux)
	t.Cleanup(s.server.Close)
	return s
}

func (s *fcmStub) setToken(status int, body string, delay time.Duration) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.tokenStatus, s.tokenBody, s.tokenDelay = status, body, delay
}

func (s *fcmStub) setSend(status int, body string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.sendStatus, s.sendBody = status, body
}

func (s *fcmStub) tokens() []fcmTokenRecord {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]fcmTokenRecord(nil), s.tokenCalls...)
}

func (s *fcmStub) sends() []fcmSendRecord {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]fcmSendRecord(nil), s.sendCalls...)
}

var (
	fcmRSAOnce sync.Once
	fcmRSAKey  *rsa.PrivateKey
	fcmRSAErr  error
)

func cachedFCMTestRSAKey(t *testing.T) *rsa.PrivateKey {
	t.Helper()
	fcmRSAOnce.Do(func() { fcmRSAKey, fcmRSAErr = rsa.GenerateKey(rand.Reader, 2048) })
	if fcmRSAErr != nil {
		t.Fatalf("gen RSA key: %v", fcmRSAErr)
	}
	return fcmRSAKey
}

func fcmTestPEM(t *testing.T) string {
	t.Helper()
	der, err := x509.MarshalPKCS8PrivateKey(cachedFCMTestRSAKey(t))
	if err != nil {
		t.Fatalf("marshal RSA key: %v", err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
}

type fcmFixture struct {
	*pushFixture
	fcm *fcmStub
}

func newFCMFixture(t *testing.T, mutate func(*config.Config)) *fcmFixture {
	t.Helper()
	pemText := fcmTestPEM(t)
	stub := newFCMStub(t)
	pf := newPushHarness(t, func(cfg *config.Config) {
		cfg.FCM = &config.FCM{ProjectID: testFCMProjectID, ClientEmail: testFCMClientEmail, PrivateKey: pemText, AndroidApplicationID: testFCMAppID}
		cfg.FCMAPIBase = stub.server.URL
		cfg.FCMTokenURL = stub.server.URL + "/token"
		if mutate != nil {
			mutate(cfg)
		}
	})
	return &fcmFixture{pushFixture: pf, fcm: stub}
}

func (f *fcmFixture) registerAndroid(sub string, overrides map[string]any) (string, callResult) {
	f.harness.t.Helper()
	tok, _ := f.harness.signedInUser(sub)
	p := map[string]any{
		"deviceToken": testFCMDeviceToken, "environment": "production",
		"bundle": testFCMAppID, "platform": "android", "fingerprint": testFingerprint,
	}
	for k, v := range overrides {
		p[k] = v
	}
	return tok, f.harness.call(http.MethodPost, "/v1/push/devices", callOptions{token: tok, json: p})
}

func (f *fcmFixture) registerAndroidRelay(sub string, overrides map[string]any) (string, string) {
	f.harness.t.Helper()
	tok, res := f.registerAndroid(sub, overrides)
	f.harness.expectStatus(res, http.StatusOK, "register android "+sub)
	rt, _ := res.body["relayToken"].(string)
	if rt == "" {
		f.harness.t.Fatalf("missing relayToken: %v", res.body)
	}
	return tok, rt
}

func verifyRS256Token(t *testing.T, token string, pub *rsa.PublicKey) (map[string]any, map[string]any) {
	t.Helper()
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("token not 3 parts: %q", token)
	}
	hb, err1 := base64.RawURLEncoding.DecodeString(parts[0])
	cb, err2 := base64.RawURLEncoding.DecodeString(parts[1])
	sig, err3 := base64.RawURLEncoding.DecodeString(parts[2])
	if err1 != nil || err2 != nil || err3 != nil {
		t.Fatalf("decode RS256 token failed: %v %v %v", err1, err2, err3)
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if err := rsa.VerifyPKCS1v15(pub, crypto.SHA256, digest[:], sig); err != nil {
		t.Fatalf("RS256 signature verification failed: %v", err)
	}
	var hdr, claims map[string]any
	if json.Unmarshal(hb, &hdr) != nil || json.Unmarshal(cb, &claims) != nil {
		t.Fatal("unmarshal RS256 header/claims failed")
	}
	return hdr, claims
}

func TestFCMRegistrationValidation(t *testing.T) {
	t.Parallel()

	t.Run("valid opaque android token preserves case and reuses relayToken", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, badLeading := f.registerAndroid("and-ok", map[string]any{"deviceToken": " leading-space"})
		h.expectStatus(badLeading, http.StatusBadRequest, "leading space in opaque token rejected")

		first := f.registerAndroidOK("and-ok-main", map[string]any{"deviceToken": "aB9-_:XYZ!="})
		rt, _ := first.body["relayToken"].(string)
		h.check(first.body["ok"] == true && len(strings.Split(rt, ".")) == 3, "register body: %v", first.body)
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE platform = 'android' AND device_token = 'aB9-_:XYZ!=' AND environment = 'production' AND bundle = ? AND live_activities = '[]'", testFCMAppID)
		st := h.call(http.MethodGet, "/v1/push/status", callOptions{token: rt})
		h.expectStatus(st, http.StatusOK, "status")
		h.check(st.body["devices"] == 1.0 && st.body["liveActivities"] == 0.0, "status: %v", st.body)

		again := f.registerAndroidOK("and-ok-main", map[string]any{"deviceToken": "SecondToken:With-Dots.and_underscores", "liveActivities": []any{}})
		h.check(again.body["relayToken"] == first.body["relayToken"] && again.body["expiresAt"] == first.body["expiresAt"], "must reuse relayToken")
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE device_token = 'SecondToken:With-Dots.and_underscores'")
	})

	t.Run("token length boundaries measured in bytes", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		tok, _ := h.signedInUser("len-user")
		for _, tc := range []struct {
			name  string
			token string
			want  int
		}{
			{"1 byte", "x", http.StatusOK},
			{"4096 bytes ascii", strings.Repeat("a", 4096), http.StatusOK},
			{"4097 bytes ascii", strings.Repeat("a", 4097), http.StatusBadRequest},
			{"4095 bytes multibyte", strings.Repeat("中", 1365), http.StatusOK},
			{"4098 bytes under 4096 runes", strings.Repeat("中", 1366), http.StatusBadRequest},
		} {
			p := map[string]any{"platform": "android", "environment": "production", "bundle": testFCMAppID, "deviceToken": tc.token, "fingerprint": testFingerprint}
			res := f.register(tok, p)
			h.expectStatus(res, tc.want, tc.name)
		}
	})

	t.Run("rejects invalid android fields", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		tok, _ := h.signedInUser("and-bad")
		badCases := []map[string]any{
			{"deviceToken": ""},
			{"deviceToken": "   "},
			{"deviceToken": " leading"},
			{"deviceToken": "trailing "},
			{"deviceToken": "has inner space"},
			{"deviceToken": "line\nbreak"},
			{"deviceToken": "tab\tchar"},
			{"deviceToken": "cr\rchar"},
			{"deviceToken": "nul\x00byte"},
			{"deviceToken": "bell\x07ctl"},
			{"deviceToken": "del\x7fctl"},
			{"deviceToken": "nbsp\u00a0char"},
			{"deviceToken": "em\u2003space"},
			{"deviceToken": 12345},
			{"deviceToken": nil},
			{"deviceToken": true},
			{"deviceToken": []any{"a"}},
			{"environment": "sandbox"},
			{"environment": "Production"},
			{"environment": " production"},
			{"environment": nil},
			{"bundle": ""},
			{"bundle": " "},
			{"bundle": "dev.dsh.whale.android.other"},
			{"bundle": testBundleID},
			{"liveActivities": []any{map[string]any{"activityId": "a1", "token": "tok"}}},
			{"liveActivities": []any{"x"}},
			{"liveActivities": nil},
			{"liveActivities": "x"},
			{"liveActivities": map[string]any{}},
			{"fingerprint": ""},
			{"fingerprint": "zzzz"},
			{"platform": ""},
			{"platform": " "},
			{"platform": "web"},
			{"platform": "ANDROID"},
		}
		for i, overrides := range badCases {
			p := map[string]any{"deviceToken": testFCMDeviceToken, "environment": "production", "bundle": testFCMAppID, "platform": "android", "fingerprint": testFingerprint}
			for k, v := range overrides {
				p[k] = v
			}
			res := h.call(http.MethodPost, "/v1/push/devices", callOptions{token: tok, json: p})
			h.expectStatus(res, http.StatusBadRequest, fmt.Sprintf("case %d: %v", i, overrides))
			h.check(res.body["ok"] == false && res.body["code"] == "invalid_request", "envelope %d: %v", i, res.body)
		}
		p := map[string]any{"deviceToken": testFCMDeviceToken, "bundle": testFCMAppID, "platform": "android", "fingerprint": testFingerprint}
		h.expectStatus(h.call(http.MethodPost, "/v1/push/devices", callOptions{token: tok, json: p}), http.StatusBadRequest, "missing environment")
		h.wantRows(0, "SELECT count(*) FROM push_devices")

		res := h.call(http.MethodPost, "/v1/push/devices", callOptions{token: tok, json: map[string]any{
			"deviceToken": testFCMDeviceToken, "environment": "production", "bundle": testFCMAppID, "platform": "android", "fingerprint": testFingerprint, "liveActivities": []any{},
		}})
		h.expectStatus(res, http.StatusOK, "empty liveActivities ok")
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE live_activities = '[]'")
	})

	t.Run("bundle exact match only enforced when AndroidApplicationID configured", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, mismatch := f.registerAndroid("and-appid-set", map[string]any{"bundle": "other.app.id"})
		h.expectStatus(mismatch, http.StatusBadRequest, "mismatch must 400 when AndroidApplicationID set")

		f2 := newFCMFixture(t, func(cfg *config.Config) {
			cfg.FCM = &config.FCM{ProjectID: "p", ClientEmail: "e@p", PrivateKey: "k", AndroidApplicationID: ""}
		})
		h2 := f2.harness
		_, okAny := f2.registerAndroid("and-empty-appid", map[string]any{"bundle": "any.app.id"})
		h2.expectStatus(okAny, http.StatusOK, "empty AndroidApplicationID means app id not configured")
		_, stillRequireBundle := f2.registerAndroid("and-empty-appid2", map[string]any{"bundle": " "})
		h2.expectStatus(stillRequireBundle, http.StatusBadRequest, "bundle must remain non-empty")
	})

	t.Run("android registration works without FCM credentials but relay is 503", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, func(cfg *config.Config) { cfg.FCM = nil })
		h := f.harness
		_, rt := f.registerAndroidRelay("and-nofcm", map[string]any{"bundle": "any.nonempty.bundle"})
		res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-nc"})
		h.expectStatus(res, http.StatusServiceUnavailable, "relay without FCM")
		h.check(res.body["ok"] == false && res.body["code"] == notConfiguredCode, "envelope: %v", res.body)
		h.check(len(f.fcm.sends()) == 0 && len(f.fcm.tokens()) == 0 && len(f.apns.snapshot()) == 0, "must not call providers")
	})

	t.Run("registration without relay secret still 503 for android", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, func(cfg *config.Config) { cfg.RelayTokenSecret = "" })
		h := f.harness
		tok, _ := h.signedInUser("and-nosec")
		p := map[string]any{"platform": "android", "environment": "production", "bundle": testFCMAppID, "deviceToken": testFCMDeviceToken, "fingerprint": testFingerprint}
		res := h.call(http.MethodPost, "/v1/push/devices", callOptions{token: tok, json: p})
		h.expectStatus(res, http.StatusServiceUnavailable, "no relay secret")
		h.check(res.body["code"] == notConfiguredCode, "envelope: %v", res.body)
	})

	t.Run("ios validation unchanged when FCM configured", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		tok, _ := h.signedInUser("ios-with-fcm")
		h.expectStatus(f.register(tok, map[string]any{"liveActivities": []any{map[string]any{"activityId": "a1", "token": strings.Repeat("cc", 32)}}}), http.StatusOK, "ios sandbox ok")
		h.wantRows(1, "SELECT count(*) FROM push_devices WHERE platform = 'ios'")
		for _, bad := range []map[string]any{
			{"deviceToken": testFCMDeviceToken},
			{"bundle": testFCMAppID},
			{"environment": "production", "bundle": "wrong.bundle"},
		} {
			p := map[string]any{"deviceToken": testDeviceToken, "environment": "sandbox", "bundle": testBundleID, "platform": "ios", "fingerprint": testFingerprint}
			for k, v := range bad {
				p[k] = v
			}
			h.expectStatus(h.call(http.MethodPost, "/v1/push/devices", callOptions{token: tok, json: p}), http.StatusBadRequest, fmt.Sprintf("ios bad %v", bad))
		}
	})
}

func (f *fcmFixture) registerAndroidOK(sub string, overrides map[string]any) callResult {
	_, res := f.registerAndroid(sub, overrides)
	f.harness.expectStatus(res, http.StatusOK, "register android ok "+sub)
	return res
}

func TestFCMRelayDataOnlyPayloadAndOAuth(t *testing.T) {
	t.Parallel()

	t.Run("data-only payload headers endpoint and RS256 assertion", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rt := f.registerAndroidRelay("fcm-payload", map[string]any{"deviceToken": "OpaqueTok:{{SECRET_h67l2drb}}.AB-_"})
		res := f.relay(rt, map[string]any{
			"event": "turn-end", "sessionId": "session-abc", "title": "重构推送通道", "workspace": "whale",
			"body": "SECRET_TURN_BODY", "text": "SECRET_TEXT", "content": "SECRET_CONTENT", "tool": "Bash", "toolName": "Bash", "path": "/secret/path",
		})
		h.expectStatus(res, http.StatusOK, "relay")
		h.check(res.body["ok"] == true && res.body["delivered"] == 1.0 && res.body["dead"] == 0.0, "res: %v", res.body)
		h.check(len(f.apns.snapshot()) == 0, "APNs must not be called for android")

		sends := f.fcm.sends()
		h.check(len(sends) == 1, "want 1 FCM call, got %d", len(sends))
		call := sends[0]
		h.check(call.Method == http.MethodPost && call.Path == "/v1/projects/"+testFCMProjectID+"/messages:send", "path: %s %s", call.Method, call.Path)
		h.check(strings.HasPrefix(call.ContentType, "application/json") && strings.HasPrefix(call.Auth, "Bearer fcm-access-token-"), "headers: %v %v", call.ContentType, call.Auth)
		h.check(len(call.Body) == 1, "top-level only message: %v", call.Body)
		msg, ok := call.Body["message"].(map[string]any)
		h.check(ok && len(msg) == 3, "message keys token/data/android: %v", call.Body)
		_, hasNotif := msg["notification"]
		_, hasAPS := call.Body["aps"]
		h.check(!hasNotif && !hasAPS, "data-only: no notification/aps")
		h.check(msg["token"] == "OpaqueTok:{{SECRET_h67l2drb}}.AB-_", "token verbatim: %v", msg["token"])

		data, ok := msg["data"].(map[string]any)
		h.check(ok, "data must be object: %v", msg["data"])
		h.check(len(data) == 6 && data["s"] == "session-abc" && data["st"] == "turn-end" && data["url"] == "whale://session/session-abc" &&
			data["w"] == "whale" && data["title"] == "重构推送通道" && data["body"] == "回合结束", "data: %v", data)
		for k, v := range data {
			_, isStr := v.(string)
			h.check(isStr, "data value %s must be string: %T", k, v)
		}
		for _, badSub := range []string{"SECRET_TURN_BODY", "SECRET_TEXT", "SECRET_CONTENT", `"tool"`, "/secret/path", `"aps"`, "category"} {
			h.check(!strings.Contains(call.Raw, badSub), "payload leaked %s: %s", badSub, call.Raw)
		}

		androidCfg, ok := msg["android"].(map[string]any)
		h.check(ok && androidCfg["priority"] == "HIGH" && androidCfg["time_to_live"] == "30s", "android config: %v", msg["android"])
		ck, _ := androidCfg["collapse_key"].(string)
		h.check(len(ck) > 0 && len(ck) <= 32, "collapse_key safe short: %q", ck)

		tokens := f.fcm.tokens()
		h.check(len(tokens) == 1, "want 1 token call, got %d", len(tokens))
		tc := tokens[0]
		h.check(tc.Method == http.MethodPost && tc.Path == "/token" && strings.HasPrefix(tc.ContentType, "application/x-www-form-urlencoded"), "token req: %+v", tc)
		h.check(tc.Form.Get("grant_type") == "urn:ietf:params:oauth:grant-type:jwt-bearer" && len(tc.Form) == 2, "grant form: %v", tc.Form)
		assertion := tc.Form.Get("assertion")
		hdr, claims := verifyRS256Token(t, assertion, &cachedFCMTestRSAKey(t).PublicKey)
		h.check(hdr["alg"] == "RS256", "alg: %v", hdr)
		nowSec := float64(time.Now().Unix())
		iat, iatOK := claims["iat"].(float64)
		exp, expOK := claims["exp"].(float64)
		h.check(claims["iss"] == testFCMClientEmail && claims["scope"] == "https://www.googleapis.com/auth/firebase.messaging" && claims["aud"] == h.cfg.FCMTokenURL, "claims: %v", claims)
		h.check(iatOK && expOK && iat >= nowSec-60 && iat <= nowSec+5 && exp-iat == 3600, "iat/exp: %v %v", iat, exp)
	})

	t.Run("fixed copy fallback optional w and token cache reuse with early expiry", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		f.fcm.setToken(http.StatusOK, `{"access_token":"tok-cached-1","expires_in":3600}`, 0)
		_, rt := f.registerAndroidRelay("fcm-copy", nil)
		cases := []struct {
			event, sid, wantTitle, wantBody string
			extra                           map[string]any
			wantW                           any
			wantHasW                        bool
		}{
			{"question", "s-q", "有待回答的问题", "有待回答的问题", nil, nil, false},
			{"approval", "s-a", "有待确认的审批", "有待确认的审批", map[string]any{"title": "   ", "workspace": ""}, nil, false},
			{"turn-error", "s-te", "回合异常结束", "回合异常结束", map[string]any{"workspace": "ws"}, "ws", true},
			{"turn-end", "s-te2", "自定义会话", "回合结束", map[string]any{"title": "  自定义会话  ", "workspace": "w2"}, "w2", true},
		}
		for i, tc := range cases {
			p := map[string]any{"event": tc.event, "sessionId": tc.sid}
			for k, v := range tc.extra {
				p[k] = v
			}
			res := f.relay(rt, p)
			h.expectStatus(res, http.StatusOK, "relay")
			h.check(res.body["delivered"] == 1.0, "delivered %d: %v", i, res.body)
		}
		sends := f.fcm.sends()
		h.check(len(sends) == len(cases), "send count %d", len(sends))
		for i, tc := range cases {
			msg := sends[i].Body["message"].(map[string]any)
			data := msg["data"].(map[string]any)
			w, hasW := data["w"]
			h.check(hasW == tc.wantHasW, "hasW %d = %v want %v (%v)", i, hasW, tc.wantHasW, data)
			if tc.wantHasW {
				h.check(w == tc.wantW, "w %d = %v want %v", i, w, tc.wantW)
			}
			h.check(data["title"] == tc.wantTitle && data["body"] == tc.wantBody, "copy %d: %v", i, data)
			h.check(sends[i].Auth == "Bearer tok-cached-1", "cached token reused %d: %s", i, sends[i].Auth)
		}
		h.check(len(f.fcm.tokens()) == 1, "OAuth token cached across deliveries: %d", len(f.fcm.tokens()))

		remain := time.Until(h.app.fcmTokenCache.expiresAt)
		h.check(remain > 55*time.Minute && remain <= 59*time.Minute, "early expiry margin applied: %v", remain)

		f.fcm.setToken(http.StatusOK, `{"access_token":"tok-cached-2","expires_in":30}`, 0)
		h.app.fcmTokenCache.expiresAt = time.Now().Add(-time.Second)
		res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-after-exp"})
		h.expectStatus(res, http.StatusOK, "after expire")
		h.check(res.body["delivered"] == 1.0 && len(f.fcm.tokens()) == 2, "refetched token: %d", len(f.fcm.tokens()))
		sends = f.fcm.sends()
		h.check(sends[len(sends)-1].Auth == "Bearer tok-cached-2", "new token used: %s", sends[len(sends)-1].Auth)
		remain = time.Until(h.app.fcmTokenCache.expiresAt)
		h.check(remain > 20*time.Second && remain <= 27*time.Second, "short TTL early expiry: %v", remain)
	})

	t.Run("concurrent token fetch is single-flight", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		f.fcm.setToken(http.StatusOK, `{"access_token":"tok-shared","expires_in":3600}`, 60*time.Millisecond)

		const workers = 16
		results := make(chan string, workers)
		var wg sync.WaitGroup
		for i := 0; i < workers; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				tok, err := h.app.fcmAccessToken(context.Background())
				if err != nil {
					results <- "ERR:" + err.Error()
					return
				}
				results <- tok
			}()
		}
		wg.Wait()
		close(results)
		for got := range results {
			if got != "tok-shared" {
				t.Fatalf("unexpected token %q", got)
			}
		}
		h.check(len(f.fcm.tokens()) == 1, "mutex single-flight token fetches = %d, want 1", len(f.fcm.tokens()))

		_, rt := f.registerAndroidRelay("fcm-conc-relay", nil)
		f.fcm.setToken(http.StatusOK, `{"access_token":"tok-concurrent-relay","expires_in":3600}`, 60*time.Millisecond)
		h.app.fcmTokenCache = nil
		var httpWG sync.WaitGroup
		statuses := make(chan int, 8)
		for i := 0; i < 8; i++ {
			httpWG.Add(1)
			go func(i int) {
				defer httpWG.Done()
				res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": fmt.Sprintf("s-conc-%d", i)})
				statuses <- res.status
			}(i)
		}
		httpWG.Wait()
		close(statuses)
		for code := range statuses {
			if code != http.StatusOK {
				t.Fatalf("concurrent relay status %d", code)
			}
		}
		h.check(len(f.fcm.tokens()) == 2, "concurrent relays share one token fetch, total token calls=%d want 2", len(f.fcm.tokens()))
		h.check(len(f.fcm.sends()) == 8, "8 FCM sends expected, got %d", len(f.fcm.sends()))
	})

	t.Run("key formats and invalid keys", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		key := cachedFCMTestRSAKey(t)
		pkcs1 := string(pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(key)}))
		der, _ := x509.MarshalPKCS8PrivateKey(key)
		pemText := fcmTestPEM(t)
		for _, raw := range []string{
			pemText,
			strings.ReplaceAll(pemText, "\n", `\n`),
			`"` + strings.ReplaceAll(pemText, "\n", `\n`) + `"`,
			pkcs1,
			base64.StdEncoding.EncodeToString(der),
		} {
			got, err := importFCMPrivateKey(raw)
			if err != nil || !got.Equal(key) {
				t.Fatalf("expected RSA key to import: %v", err)
			}
		}

		ecKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		ecDER, _ := x509.MarshalPKCS8PrivateKey(ecKey)
		ecPEM := string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: ecDER}))
		for _, raw := range []string{"", "not a pem key", ecPEM} {
			if _, err := importFCMPrivateKey(raw); err == nil {
				t.Fatal("expected key import error")
			}
		}

		_, rt := f.registerAndroidRelay("fcm-badkey", nil)
		f.harness.cfg.FCM.PrivateKey = "garbage-key"
		res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-badkey"})
		f.harness.expectStatus(res, http.StatusOK, "bad key relay")
		f.harness.check(res.body["delivered"] == 0.0 && res.body["dead"] == 0.0 && len(f.fcm.tokens()) == 0 && len(f.fcm.sends()) == 0, "bad key outcome: %v", res.body)
		f.harness.wantRows(1, "SELECT count(*) FROM push_devices")
	})
}

func TestImportFCMPrivateKeyQuotedPEM(t *testing.T) {
	raw := strings.TrimSpace(fcmTestPEM(t))
	if _, err := importFCMPrivateKey("\"" + raw + "\""); err != nil {
		t.Fatalf("double quoted PEM failed: %v", err)
	}
	if got, err := importFCMPrivateKey("'" + strings.ReplaceAll(raw, "\n", "\\n") + "'"); err != nil || !got.Equal(cachedFCMTestRSAKey(t)) {
		t.Fatalf("single quoted literal newline PEM failed: %v", err)
	}
}

type fcmOutcomeCase struct {
	name     string
	status   int
	body     string
	wantDead bool
}

func TestFCMRelayOutcomesDeadVsTransient(t *testing.T) {
	t.Parallel()

	cases := []fcmOutcomeCase{
		{"status NOT_FOUND 404", http.StatusNotFound, `{"error":{"code":404,"message":"Requested entity was not found.","status":"NOT_FOUND"}}`, true},
		{"details UNREGISTERED 404", http.StatusNotFound, `{"error":{"code":404,"message":"...","status":"NOT_FOUND","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}`, true},
		{"top status UNREGISTERED", http.StatusNotFound, `{"error":{"code":404,"status":"UNREGISTERED","message":"gone"}}`, true},
		{"details NOT_FOUND 404", http.StatusNotFound, `{"error":{"code":404,"status":"NOT_FOUND","details":[{"errorCode":"NOT_FOUND"}]}}`, true},
		{"details errorCode NOT_FOUND on 400", http.StatusBadRequest, `{"error":{"code":400,"status":"INVALID_ARGUMENT","details":[{"errorCode":"NOT_FOUND"}]}}`, true},
		{"400 INVALID_ARGUMENT other error", http.StatusBadRequest, `{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"Invalid registration token","details":[{"errorCode":"INVALID_ARGUMENT"}]}}`, false},
		{"400 SENDER_ID_MISMATCH", http.StatusBadRequest, `{"error":{"code":400,"status":"SENDER_ID_MISMATCH","details":[{"errorCode":"SENDER_ID_MISMATCH"}]}}`, false},
		{"bare 404 without explicit code", http.StatusNotFound, `{}`, false},
		{"non-JSON 404", http.StatusNotFound, `not json`, false},
		{"401 unauthorized", http.StatusUnauthorized, `{"error":{"code":401,"status":"UNAUTHENTICATED"}}`, false},
		{"403 forbidden", http.StatusForbidden, `{"error":{"code":403,"status":"PERMISSION_DENIED","details":[{"errorCode":"SENDER_ID_MISMATCH"}]}}`, false},
		{"429 rate limited", http.StatusTooManyRequests, `{"error":{"code":429,"status":"RESOURCE_EXHAUSTED"}}`, false},
		{"500 internal", http.StatusInternalServerError, `{"error":{"code":500,"status":"INTERNAL"}}`, false},
		{"503 unavailable", http.StatusServiceUnavailable, `{"error":{"code":503,"status":"UNAVAILABLE"}}`, false},
		{"5xx even with misleading code", http.StatusInternalServerError, `{"error":{"code":500,"status":"NOT_FOUND"}}`, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			f := newFCMFixture(t, nil)
			h := f.harness
			_, rt := f.registerAndroidRelay("outcome-user", nil)
			f.fcm.setSend(tc.status, tc.body)
			res := f.relay(rt, map[string]any{"event": "question", "sessionId": "s-outcome"})
			h.expectStatus(res, http.StatusOK, "relay outcome")
			wantDelivered, wantDead := 0.0, 0.0
			if tc.wantDead {
				wantDead = 1.0
			}
			h.check(res.body["ok"] == true && res.body["delivered"] == wantDelivered && res.body["dead"] == wantDead, "body: %v", res.body)
			h.check(len(f.fcm.sends()) == 1, "no retries: send calls=%d want 1", len(f.fcm.sends()))
			h.check(len(f.apns.snapshot()) == 0, "no APNs calls")
			wantRows := 1
			if tc.wantDead {
				wantRows = 0
			}
			h.wantRows(wantRows, "SELECT count(*) FROM push_devices")

			st := h.call(http.MethodGet, "/v1/push/status", callOptions{token: rt})
			h.expectStatus(st, http.StatusOK, "status")
			h.check(st.body["devices"] == float64(wantRows), "status devices: %v", st.body)

			res2 := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-outcome-next"})
			if tc.wantDead {
				h.expectStatus(res2, http.StatusUnauthorized, "dead device relayToken invalidated")
				h.check(len(f.fcm.sends()) == 1, "dead device sends nothing more")
			} else {
				h.expectStatus(res2, http.StatusOK, "transient device can receive future events")
				h.check(len(f.fcm.sends()) == 2, "exactly one send per accepted relay (no retry): %d", len(f.fcm.sends()))
			}
		})
	}

	t.Run("OAuth endpoint failure delivers 0 keeps device without retry", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rt := f.registerAndroidRelay("oauth-fail", nil)
		f.fcm.setToken(http.StatusBadRequest, `{"error":"invalid_grant","error_description":"bad assertion"}`, 0)
		for i := 0; i < 2; i++ {
			res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": fmt.Sprintf("s-oauth-%d", i)})
			h.expectStatus(res, http.StatusOK, "oauth fail relay")
			h.check(res.body["delivered"] == 0.0 && res.body["dead"] == 0.0, "oauth fail body: %v", res.body)
		}
		h.check(len(f.fcm.tokens()) == 2 && len(f.fcm.sends()) == 0, "no FCM send without token and failed token not cached: tokens=%d sends=%d", len(f.fcm.tokens()), len(f.fcm.sends()))
		h.wantRows(1, "SELECT count(*) FROM push_devices")
	})

	t.Run("network error on FCM send delivers 0 and keeps device", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rt := f.registerAndroidRelay("net-err", nil)
		first := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-before-close"})
		h.expectStatus(first, http.StatusOK, "warm token")
		h.check(first.body["delivered"] == 1.0, "warm delivered: %v", first.body)
		f.fcm.server.Close()

		res := f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-after-close"})
		h.expectStatus(res, http.StatusOK, "network error relay")
		h.check(res.body["delivered"] == 0.0 && res.body["dead"] == 0.0, "network error body: %v", res.body)
		h.wantRows(1, "SELECT count(*) FROM push_devices")
	})
}

func TestFCMLiveActivityDedupAndConfigRouting(t *testing.T) {
	t.Parallel()

	t.Run("android live-activity returns 200 delivered 0 without APNs or FCM", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rt := f.registerAndroidRelay("and-la", nil)
		h.execSQL(`UPDATE push_devices SET live_activities = ?`, `[{"activityId":"a1","token":"some-token","sessionId":"s-la"}]`)
		res := f.relay(rt, map[string]any{"event": "live-activity", "sessionId": "s-la", "activityId": "a1", "activityEvent": "update", "contentState": map[string]any{"phase": "running"}})
		h.expectStatus(res, http.StatusOK, "android live activity")
		h.check(res.body["ok"] == true && res.body["delivered"] == 0.0 && res.body["dead"] == 0.0, "body: %v", res.body)
		h.check(len(f.apns.snapshot()) == 0 && len(f.fcm.sends()) == 0 && len(f.fcm.tokens()) == 0, "no APNs/FCM/OAuth calls")

		bad := f.relay(rt, map[string]any{"event": "live-activity", "sessionId": "s-la2", "activityId": "a1", "activityEvent": "update"})
		h.expectStatus(bad, http.StatusBadRequest, "invalid card still 400")
		h.check(bad.body["code"] == "invalid_request", "code: %v", bad.body)
	})

	t.Run("android dedup and quota match relay policy", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rt := f.registerAndroidRelay("and-dedup", nil)
		h.check(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-d"}).body["delivered"] == 1.0, "1st")
		h.check(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-d"}).body["delivered"] == 0.0, "immediate dedup")
		h.check(f.relay(rt, map[string]any{"event": "question", "sessionId": "s-d"}).body["delivered"] == 0.0, "10s session gap")
		h.execSQL("UPDATE push_marks SET at = at - 15 WHERE bucket LIKE 'ps:%'")
		h.check(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-d"}).body["delivered"] == 0.0, "30s event dedup")
		h.check(f.relay(rt, map[string]any{"event": "question", "sessionId": "s-d"}).body["delivered"] == 1.0, "other event after gap")
		h.check(len(f.fcm.sends()) == 2, "only allowed events sent to FCM: %d", len(f.fcm.sends()))

		fm := newFCMFixture(t, nil)
		_, rtm := fm.registerAndroidRelay("and-quota", nil)
		delivered := 0
		for i := 0; i < relayPerMinute+3; i++ {
			res := fm.relay(rtm, map[string]any{"event": "turn-end", "sessionId": fmt.Sprintf("s-q-%d", i)})
			fm.harness.expectStatus(res, http.StatusOK, "quota")
			if res.body["delivered"] == 1.0 {
				delivered++
			}
		}
		fm.harness.check(delivered == relayPerMinute && len(fm.fcm.sends()) == relayPerMinute, "minute quota android: %d", delivered)
	})

	t.Run("config gating is per row platform", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rtAnd := f.registerAndroidRelay("cfg-and", nil)
		iosTok, _ := h.signedInUser("cfg-ios")
		iosReg := f.register(iosTok, map[string]any{"environment": "production"})
		h.expectStatus(iosReg, http.StatusOK, "register ios")
		rtIOS := iosReg.body["relayToken"].(string)

		h.cfg.FCM = nil
		resAnd := f.relay(rtAnd, map[string]any{"event": "turn-end", "sessionId": "s-cfg-and"})
		h.expectStatus(resAnd, http.StatusServiceUnavailable, "android without FCM")
		h.check(resAnd.body["code"] == notConfiguredCode, "code: %v", resAnd.body)
		resIOS := f.relay(rtIOS, map[string]any{"event": "turn-end", "sessionId": "s-cfg-ios-1"})
		h.expectStatus(resIOS, http.StatusOK, "ios with APNs")
		h.check(resIOS.body["delivered"] == 1.0 && len(f.apns.snapshot()) == 1, "ios delivered: %v", resIOS.body)

		f2 := newFCMFixture(t, nil)
		h2 := f2.harness
		_, rtAnd2 := f2.registerAndroidRelay("cfg-and2", nil)
		iosTok2, _ := h2.signedInUser("cfg-ios2")
		iosReg2 := f2.register(iosTok2, map[string]any{"environment": "production"})
		h2.expectStatus(iosReg2, http.StatusOK, "register ios2")
		h2.cfg.APNs = nil

		resIOS2 := f2.relay(iosReg2.body["relayToken"].(string), map[string]any{"event": "turn-end", "sessionId": "s-ios2"})
		h2.expectStatus(resIOS2, http.StatusServiceUnavailable, "ios without APNs")
		h2.check(resIOS2.body["code"] == notConfiguredCode, "ios 503 code: %v", resIOS2.body)
		resAnd2 := f2.relay(rtAnd2, map[string]any{"event": "turn-end", "sessionId": "s-and-noapns"})
		h2.expectStatus(resAnd2, http.StatusOK, "android with FCM and no APNs")
		h2.check(resAnd2.body["delivered"] == 1.0 && len(f2.fcm.sends()) == 1 && len(f2.apns.snapshot()) == 0, "android delivered: %v", resAnd2.body)

		h2.cfg.RelayTokenSecret = ""
		resNoSec := f2.relay(rtAnd2, map[string]any{"event": "turn-end", "sessionId": "s-x"})
		h2.expectStatus(resNoSec, http.StatusServiceUnavailable, "no relay secret on relay")
		h2.check(resNoSec.body["code"] == notConfiguredCode, "no secret code: %v", resNoSec.body)

		// Invalid relay token on android row with FCM configured returns 401 (row/token checked first).
		f3 := newFCMFixture(t, nil)
		_, rt3 := f3.registerAndroidRelay("cfg-invalid-rt", nil)
		_ = rt3
		badRT := f3.relay("garbage.token.value", map[string]any{"event": "turn-end", "sessionId": "s-badrt"})
		f3.harness.expectStatus(badRT, http.StatusUnauthorized, "bad relay token")
		f3.harness.check(badRT.body["code"] == "unauthorized", "bad rt code: %v", badRT.body)
	})

	t.Run("iOS APNs regression and Android coexist with strict routing", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		iosTok, _ := h.signedInUser("ios-coexist")
		regIOS := f.register(iosTok, map[string]any{"fingerprint": strings.Repeat("11", 32), "deviceToken": testDeviceToken, "environment": "sandbox"})
		h.expectStatus(regIOS, http.StatusOK, "ios reg")
		_, rtAnd := f.registerAndroidRelay("and-coexist", map[string]any{"fingerprint": strings.Repeat("22", 32), "deviceToken": testFCMDeviceToken})

		resIOS := f.relay(regIOS.body["relayToken"].(string), map[string]any{"event": "approval", "sessionId": "sess-ios-1", "title": "审批会话", "workspace": "ws"})
		h.expectStatus(resIOS, http.StatusOK, "ios relay")
		h.check(resIOS.body["delivered"] == 1.0, "ios delivered: %v", resIOS.body)
		calls := f.apns.snapshot()
		h.check(len(calls) == 1 && len(f.fcm.sends()) == 0, "APNs called once and FCM zero: %d/%d", len(calls), len(f.fcm.sends()))
		h.check(calls[0].Path == "/3/device/"+testDeviceToken && calls[0].Headers.Get("apns-topic") == testBundleID && calls[0].Headers.Get("apns-push-type") == "alert" && calls[0].Headers.Get("apns-priority") == "10", "APNs headers: %+v", calls[0].Headers)
		_, claims := verifyProviderToken(t, calls[0].Headers.Get("authorization"), &f.key.PublicKey)
		h.check(claims["iss"] == testAPNSTeamID, "APNs provider token iss: %v", claims)

		resAnd := f.relay(rtAnd, map[string]any{"event": "approval", "sessionId": "sess-and-1"})
		h.expectStatus(resAnd, http.StatusOK, "android relay")
		h.check(resAnd.body["delivered"] == 1.0 && len(f.apns.snapshot()) == 1 && len(f.fcm.sends()) == 1, "android to FCM only")
	})
}

func TestFCMLogsNeverLeakSecrets(t *testing.T) {
	var logBuf bytes.Buffer
	deviceToken := "secret-fcm-device-token-marker-001"
	accessToken := "oauth-access-token-secret-marker-xyz"
	f := newFCMFixture(t, nil)
	h := f.harness
	h.app.log = obs.New(io.Discard, &logBuf)
	_, rt := f.registerAndroidRelay("log-safe", map[string]any{"deviceToken": deviceToken})

	f.fcm.setToken(http.StatusUnauthorized, `{"error":"invalid_grant","error_description":"`+deviceToken+`"}`, 0)
	h.expectStatus(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-log-1"}), http.StatusOK, "oauth fail")

	f.fcm.setToken(http.StatusOK, `{"access_token":"`+accessToken+`","expires_in":3600}`, 0)
	f.fcm.setSend(http.StatusNotFound, `{"error":{"code":404,"status":"UNREGISTERED","message":"token `+deviceToken+` and `+accessToken+` rejected"}}`)
	h.expectStatus(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-log-2"}), http.StatusOK, "unregistered fail")
	h.wantRows(0, "SELECT count(*) FROM push_devices")

	// Re-register a live row after UNREGISTERED deleted the previous one.
	_, rt = f.registerAndroidRelay("log-safe-2", map[string]any{"deviceToken": deviceToken})
	h.cfg.FCM.PrivateKey = "bad-private-key-material-marker-123"
	h.app.fcmTokenCache = nil
	h.expectStatus(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-log-3"}), http.StatusOK, "bad key")

	out := logBuf.String()
	if out == "" {
		t.Fatal("expected warning logs to be emitted")
	}
	for _, secret := range []string{deviceToken, accessToken, "bad-private-key-material-marker-123"} {
		if strings.Contains(out, secret) {
			t.Fatalf("log leaked secret %q: %s", secret, out)
		}
	}

	keyPEM := fcmTestPEM(t)
	fragment := strings.Split(strings.TrimSpace(keyPEM), "\n")[1][:48]
	h.cfg.FCM.PrivateKey = keyPEM
	h.app.fcmTokenCache = nil
	f.fcm.setToken(http.StatusBadGateway, `{"error":"upstream"}`, 0)
	h.expectStatus(f.relay(rt, map[string]any{"event": "turn-end", "sessionId": "s-log-4"}), http.StatusOK, "token 502 after signing")
	if strings.Contains(logBuf.String(), fragment) {
		t.Fatal("log leaked private key PEM body")
	}
}

func TestFCMRelayMetadataWhitelist(t *testing.T) {
	t.Parallel()

	t.Run("FCM data mirrors whitelist metadata and category", func(t *testing.T) {
		t.Parallel()
		f := newFCMFixture(t, nil)
		h := f.harness
		_, rt := f.registerAndroidRelay("fcm-meta-wl", nil)
		qcat := "dev.dsh.Whale.category.question.ee8dcfd4f2014210"
		cases := []struct {
			name      string
			event     string
			extra     map[string]any
			wantExtra map[string]string
		}{
			{
				name:      "approval with hostTag and approvalId",
				event:     "approval",
				extra:     map[string]any{"hostTag": "mac", "approvalId": "ap-9"},
				wantExtra: map[string]string{"category": pushApprovalCategory, "hostTag": "mac", "approvalId": "ap-9"},
			},
			{
				name:      "question derives category from questionKey",
				event:     "question",
				extra:     map[string]any{"questionKey": "s-1/c-1", "hostTag": "studio"},
				wantExtra: map[string]string{"category": qcat, "questionKey": "s-1/c-1", "hostTag": "studio"},
			},
			{
				name:  "question explicit category and invalid extras dropped",
				event: "question",
				extra: map[string]any{
					"category":    pushQuestionCategoryPrefix + "0123456789abcdef",
					"questionKey": 123, "hostTag": strings.Repeat("h", pushMaxHostTagLen+1),
					"approvalId": map[string]any{"bad": true},
				},
				wantExtra: map[string]string{"category": pushQuestionCategoryPrefix + "0123456789abcdef"},
			},
			{
				name:      "invalid category dropped",
				event:     "question",
				extra:     map[string]any{"category": pushQuestionCategoryPrefix + "BAD"},
				wantExtra: map[string]string{},
			},
			{
				name:  "legacy turn-end omits metadata and category",
				event: "turn-end",
				extra: map[string]any{
					"category": pushApprovalCategory,
					"text":     "SECRET_TEXT", "content": "SECRET_CONTENT", "tool": "Bash", "path": "/secret/path",
				},
				wantExtra: map[string]string{},
			},
		}
		for i, tc := range cases {
			p := map[string]any{"event": tc.event, "sessionId": "fcm-meta-" + fmt.Sprint(i)}
			for k, v := range tc.extra {
				p[k] = v
			}
			res := f.relay(rt, p)
			h.expectStatus(res, http.StatusOK, tc.name)
			h.check(res.body["delivered"] == 1.0, "%s delivered: %v", tc.name, res.body)
		}
		sends := f.fcm.sends()
		h.check(len(sends) == len(cases), "send count %d want %d", len(sends), len(cases))
		for i, tc := range cases {
			msg := sends[i].Body["message"].(map[string]any)
			_, hasNotif := msg["notification"]
			data := msg["data"].(map[string]any)
			h.check(!hasNotif && len(data) == 5+len(tc.wantExtra), "%s data key set: %v", tc.name, data)
			h.check(data["s"] == "fcm-meta-"+fmt.Sprint(i) && data["st"] == tc.event, "%s base fields: %v", tc.name, data)
			for k, want := range tc.wantExtra {
				v, ok := data[k].(string)
				h.check(ok && v == want, "%s data[%s] = %v want %q", tc.name, k, data[k], want)
			}
			for k, v := range data {
				_, isStr := v.(string)
				h.check(isStr, "%s data value %s must be string: %T", tc.name, k, v)
			}
			for _, leaked := range []string{"SECRET_TEXT", "SECRET_CONTENT", "/secret/path", `"tool"`} {
				h.check(!strings.Contains(sends[i].Raw, leaked), "%s leaked %s: %s", tc.name, leaked, sends[i].Raw)
			}
		}
	})
}
