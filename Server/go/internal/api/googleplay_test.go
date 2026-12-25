package api

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/store"
)

const (
	gpTestPackage        = "dev.dsh.whale.android"
	gpTestClientEmail    = "gp-svc@whale-test.iam.gserviceaccount.com"
	gpTestPubSubSA       = "pubsub-push@whale-test.iam.gserviceaccount.com"
	gpTestAudience       = "https://account.example.test/v1/billing/googleplay/notification"
	gpTestPlusProd       = "package.plus.monthly"
	gpTestProProd        = "package.pro.monthly"
	gpTestOIDCKid        = "gp-oidc-kid"
	gpTestAccessToken    = "gp-test-access-token-value"
	gpTestNotificationEp = "/v1/billing/googleplay/notification"
	gpTestSyncEp         = "/v1/billing/googleplay/sync"
)

var (
	gpSAOnce sync.Once
	gpSAKey  *rsa.PrivateKey
	gpSAErr  error
)

func gpServiceAccountKey(t *testing.T) *rsa.PrivateKey {
	t.Helper()
	gpSAOnce.Do(func() { gpSAKey, gpSAErr = rsa.GenerateKey(rand.Reader, 2048) })
	if gpSAErr != nil {
		t.Fatalf("gen SA key: %v", gpSAErr)
	}
	return gpSAKey
}

type googlePlayFixture struct {
	server         *httptest.Server
	saKey          *rsa.PrivateKey
	oidcKey        *rsa.PrivateKey
	mu             sync.Mutex
	tokenHits      int
	publisherHits  int
	requestedURIs  []string
	authHeaders    []string
	oauthErrs      []string
	purchases      map[string]any
	upstreamStatus map[string]int
	oauthStatus    int
}

func newGooglePlayFixture(t *testing.T) *googlePlayFixture {
	t.Helper()
	f := &googlePlayFixture{
		saKey:          gpServiceAccountKey(t),
		oidcKey:        cachedAppleRSAKey(t),
		purchases:      map[string]any{},
		upstreamStatus: map[string]int{},
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/token", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		_ = r.ParseForm()
		assertion := r.Form.Get("assertion")
		grant := r.Form.Get("grant_type")
		f.mu.Lock()
		f.tokenHits++
		status := f.oauthStatus
		f.mu.Unlock()

		var checkErr string
		if grant != "urn:ietf:params:oauth:grant-type:jwt-bearer" {
			checkErr = "bad grant_type: " + grant
		} else if d, err := decodeJWS(assertion); err != nil {
			checkErr = "assertion not a JWS"
		} else {
			if d.Header["alg"] != "RS256" {
				checkErr = "assertion alg != RS256"
			}
			digest := sha256.Sum256([]byte(d.SigningInput))
			if rsa.VerifyPKCS1v15(&f.saKey.PublicKey, crypto.SHA256, digest[:], d.Signature) != nil {
				checkErr = "assertion RS256 signature invalid"
			}
			if d.Claims["iss"] != gpTestClientEmail {
				checkErr = "assertion iss mismatch"
			}
			if d.Claims["scope"] != googlePlayOAuthScope {
				checkErr = "assertion scope mismatch"
			}
			if d.Claims["aud"] != f.server.URL+"/token" {
				checkErr = "assertion aud mismatch"
			}
			exp, expOK := numericClaim(d.Claims["exp"])
			iat, iatOK := numericClaim(d.Claims["iat"])
			if !expOK || !iatOK || exp-iat != googlePlayTokenLifetimeSec {
				checkErr = "assertion exp/iat invalid"
			}
		}
		if checkErr != "" {
			f.mu.Lock()
			f.oauthErrs = append(f.oauthErrs, checkErr)
			f.mu.Unlock()
			writeTestJSONStatus(w, http.StatusBadRequest, map[string]any{"error": "invalid_client"})
			return
		}
		if status != 0 && status != http.StatusOK {
			writeTestJSONStatus(w, status, map[string]any{"error": "upstream_oauth_failure"})
			return
		}
		writeTestJSON(w, map[string]any{"access_token": gpTestAccessToken, "expires_in": 3600, "token_type": "Bearer"})
	})
	mux.HandleFunc("/oauth2/v3/certs", func(w http.ResponseWriter, r *http.Request) {
		writeTestJSON(w, map[string]any{"keys": []any{map[string]any{
			"kty": "RSA", "alg": "RS256", "use": "sig", "kid": gpTestOIDCKid,
			"n": base64.RawURLEncoding.EncodeToString(f.oidcKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(f.oidcKey.E)).Bytes()),
		}}})
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		const prefix = "/androidpublisher/v3/applications/"
		const mid = "/purchases/subscriptionsv2/tokens/"
		escPath := r.URL.RawPath
		if escPath == "" {
			escPath = r.URL.EscapedPath()
		}
		f.mu.Lock()
		f.publisherHits++
		f.requestedURIs = append(f.requestedURIs, escPath)
		f.authHeaders = append(f.authHeaders, r.Header.Get("authorization"))
		f.mu.Unlock()

		if r.Method != http.MethodGet || !strings.HasPrefix(escPath, prefix) || !strings.Contains(escPath, mid) {
			writeTestJSONStatus(w, http.StatusNotFound, map[string]any{"error": "bad_path"})
			return
		}
		if r.Header.Get("authorization") != "Bearer "+gpTestAccessToken {
			writeTestJSONStatus(w, http.StatusUnauthorized, map[string]any{"error": "bad_auth"})
			return
		}
		tail := strings.TrimPrefix(escPath, prefix)
		idx := strings.Index(tail, mid)
		if idx < 0 || tail[:idx] != url.PathEscape(gpTestPackage) {
			writeTestJSONStatus(w, http.StatusBadRequest, map[string]any{"error": "pkg_mismatch"})
			return
		}
		tokenEsc := tail[idx+len(mid):]
		token, err := url.PathUnescape(tokenEsc)
		if err != nil {
			writeTestJSONStatus(w, http.StatusBadRequest, map[string]any{"error": "unescape"})
			return
		}
		f.mu.Lock()
		st := f.upstreamStatus[token]
		body := f.purchases[token]
		f.mu.Unlock()
		if st != 0 {
			writeTestJSONStatus(w, st, map[string]any{"error": map[string]any{"code": st, "message": "upstream error token=" + token}})
			return
		}
		if body == nil {
			writeTestJSONStatus(w, http.StatusNotFound, map[string]any{"error": map[string]any{"code": 404, "message": "subscription not found"}})
			return
		}
		writeTestJSON(w, body)
	})
	f.server = httptest.NewServer(mux)
	t.Cleanup(f.server.Close)
	return f
}

func (f *googlePlayFixture) privateKeyPEM(t *testing.T) string {
	t.Helper()
	der, err := x509.MarshalPKCS8PrivateKey(f.saKey)
	if err != nil {
		t.Fatalf("marshal pkcs8: %v", err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
}

func (f *googlePlayFixture) setPurchase(token string, body map[string]any) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.purchases[token] = body
}

func (f *googlePlayFixture) setUpstreamStatus(token string, status int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.upstreamStatus[token] = status
}

func (f *googlePlayFixture) counts() (int, int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.tokenHits, f.publisherHits
}

func newGooglePlayHarness(t *testing.T, mutate func(*config.Config)) (*harness, *googlePlayFixture) {
	t.Helper()
	f := newGooglePlayFixture(t)
	pemStr := f.privateKeyPEM(t)
	h := newHarness(t, func(cfg *config.Config) {
		cfg.GooglePlay = &config.GooglePlay{PackageName: gpTestPackage, ClientEmail: gpTestClientEmail, PrivateKey: pemStr}
		cfg.GooglePlayAPIBase = f.server.URL
		cfg.GooglePlayTokenURL = f.server.URL + "/token"
		cfg.GooglePlayJWKSURL = f.server.URL + "/oauth2/v3/certs"
		cfg.GooglePlayNotificationAudience = gpTestAudience
		cfg.GooglePlayPubSubServiceAccount = gpTestPubSubSA
		if mutate != nil {
			mutate(cfg)
		}
	})
	return h, f
}

func gpFutureRFC3339(secFromNow int64) (string, int64) {
	t := time.Now().Add(time.Duration(secFromNow) * time.Second).Truncate(time.Second)
	return t.UTC().Format("2006-01-02T15:04:05.000Z"), t.Unix()
}

func gpPurchaseBody(state, productID string, expirySec int64, autoRenew bool) map[string]any {
	expStr := time.Unix(expirySec, 0).UTC().Format(time.RFC3339)
	li := map[string]any{
		"productId":    productID,
		"expiryTime":   expStr,
		"offerDetails": map[string]any{"basePlanId": "monthly-base"},
	}
	li["autoRenewingPlan"] = map[string]any{"autoRenewEnabled": autoRenew}
	return map[string]any{
		"kind":              "androidpublisher#subscriptionPurchaseV2",
		"startTime":         time.Now().Add(-24 * time.Hour).UTC().Format(time.RFC3339),
		"subscriptionState": state,
		"lineItems":         []any{li},
	}
}

func gpLineItem(p map[string]any) map[string]any {
	items, _ := p["lineItems"].([]any)
	if len(items) == 0 {
		return map[string]any{}
	}
	m, _ := items[0].(map[string]any)
	return m
}

func (f *googlePlayFixture) signOIDC(t *testing.T, claims map[string]any, headerOverride map[string]any) string {
	t.Helper()
	hdr := map[string]any{"alg": "RS256", "typ": "JWT", "kid": gpTestOIDCKid}
	for k, v := range headerOverride {
		if v == nil {
			delete(hdr, k)
		} else {
			hdr[k] = v
		}
	}
	tok, err := signRS256JWT(f.oidcKey, hdr, claims)
	if err != nil {
		t.Fatalf("sign oidc jwt: %v", err)
	}
	return tok
}

func gpOIDCClaims(overrides map[string]any) map[string]any {
	now := time.Now().Unix()
	c := map[string]any{
		"iss":            "https://accounts.google.com",
		"aud":            gpTestAudience,
		"sub":            "107000000000000000001",
		"email":          gpTestPubSubSA,
		"email_verified": true,
		"iat":            now,
		"exp":            now + 3600,
		"nbf":            now - 10,
	}
	for k, v := range overrides {
		if v == nil {
			delete(c, k)
		} else {
			c[k] = v
		}
	}
	return c
}

func gpPushEnvelope(data any, messageID string) map[string]any {
	var b64 string
	switch d := data.(type) {
	case map[string]any:
		raw, _ := json.Marshal(d)
		b64 = base64.StdEncoding.EncodeToString(raw)
	case []byte:
		b64 = base64.StdEncoding.EncodeToString(d)
	case string:
		b64 = d
	}
	msg := map[string]any{"data": b64}
	if messageID != "" {
		msg["messageId"] = messageID
	}
	return map[string]any{"message": msg, "subscription": "projects/whale-test/subscriptions/gp-notifications"}
}

func gpNotificationData(packageName, purchaseToken, subscriptionID string, notifType int, eventTimeMs int64) map[string]any {
	sn := map[string]any{
		"version":          "1.0",
		"notificationType": notifType,
		"purchaseToken":    purchaseToken,
	}
	if subscriptionID != "" {
		sn["subscriptionId"] = subscriptionID
	}
	return map[string]any{
		"version":                  "1.0",
		"packageName":              packageName,
		"eventTimeMillis":          eventTimeMs,
		"subscriptionNotification": sn,
	}
}

func (h *harness) pushGP(t *testing.T, bearer string, body any) callResult {
	t.Helper()
	opts := callOptions{json: body}
	if bearer != "" {
		auth := bearer
		opts.authorize = &auth
	}
	return h.call(http.MethodPost, gpTestNotificationEp, opts)
}

func (h *harness) syncGP(token, productID, purchaseToken string) callResult {
	return h.call(http.MethodPost, gpTestSyncEp, callOptions{token: token, json: map[string]any{"productId": productID, "purchaseToken": purchaseToken}})
}

func gpEntitlement(t *testing.T, res callResult) map[string]any {
	t.Helper()
	e, _ := res.body["entitlement"].(map[string]any)
	if e == nil {
		t.Fatalf("missing entitlement in %s", string(res.raw))
	}
	return e
}

func gpSubStatus(t *testing.T, h *harness, purchaseToken string) string {
	t.Helper()
	var status string
	err := h.store.DB().QueryRow("SELECT status FROM subscriptions WHERE original_transaction_id = ?", store.GooglePlayOriginalTxID(purchaseToken)).Scan(&status)
	if err != nil {
		t.Fatalf("query sub status: %v", err)
	}
	return status
}

func TestGooglePlaySyncHappyPathOAuthCacheAndSource(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-sync-a")
	appToken := user["appAccountToken"].(string)
	userID := user["id"].(string)
	token := "gp-token-happy-001"
	_, expUnix := gpFutureRFC3339(30 * 86400)
	p := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	p["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": appToken}
	f.setPurchase(token, p)

	for i := 0; i < 2; i++ {
		res := h.syncGP(session, gpTestPlusProd, token)
		h.expectStatus(res, http.StatusOK, "sync happy")
		ent := gpEntitlement(t, res)
		if ent["tier"] != "plus" || ent["source"] != "googleplay" {
			t.Fatalf("entitlement wrong: %v", ent)
		}
		if got, ok := ent["expiresAt"].(float64); !ok || int64(got) != expUnix {
			t.Fatalf("expiresAt mismatch: %v want %d", ent["expiresAt"], expUnix)
		}
	}
	tokenHits, pubHits := f.counts()
	if tokenHits != 1 || pubHits != 2 {
		t.Fatalf("OAuth token must be cached: tokenHits=%d pubHits=%d", tokenHits, pubHits)
	}
	f.mu.Lock()
	if len(f.oauthErrs) != 0 {
		t.Fatalf("oauth assertion errors: %v", f.oauthErrs)
	}
	for _, ah := range f.authHeaders {
		if ah != "Bearer "+gpTestAccessToken {
			t.Fatalf("publisher auth header: %q", ah)
		}
	}
	f.mu.Unlock()

	row, found, err := h.store.GetSubscription(context.Background(), "play:"+token)
	if err != nil || !found || row.Environment != "googleplay" || row.Status != "active" || row.UserID == nil || *row.UserID != userID {
		t.Fatalf("stored sub wrong: %+v found=%v err=%v", row, found, err)
	}
	if row.AutoRenew == nil || *row.AutoRenew != 1 {
		t.Fatalf("auto_renew not stored: %+v", row.AutoRenew)
	}
	h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE original_transaction_id = ?", "play:"+token)
	h.wantRows(2, "SELECT count(*) FROM audit_log WHERE action = ? AND subject = ?", "googleplay.client_sync", userID)
	h.wantRows(0, "SELECT count(*) FROM googleplay_events")
	h.wantRows(0, "SELECT count(*) FROM audit_log WHERE detail LIKE ?", "%"+token+"%")

	// Pro via Google Play
	tokenPro := "gp-token-pro-002"
	expPro := expUnix + 1000
	f.setPurchase(tokenPro, gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestProProd, expPro, true))
	res := h.syncGP(session, gpTestProProd, tokenPro)
	h.expectStatus(res, http.StatusOK, "sync pro")
	if ent := gpEntitlement(t, res); ent["tier"] != "pro" || ent["source"] != "googleplay" {
		t.Fatalf("pro entitlement: %v", ent)
	}
}

func TestGooglePlaySyncOAuthSingleflightConcurrent(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-sf-user")
	token := "gp-token-singleflight"
	_, expUnix := gpFutureRFC3339(3600)
	p := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	p["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": user["appAccountToken"]}
	f.setPurchase(token, p)

	const n = 16
	statuses := make(chan int, n)
	var wg sync.WaitGroup
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			body := strings.NewReader(fmt.Sprintf(`{"productId":%q,"purchaseToken":%q}`, gpTestPlusProd, token))
			req, err := http.NewRequest(http.MethodPost, h.server.URL+gpTestSyncEp, body)
			if err != nil {
				statuses <- -1
				return
			}
			req.Header.Set("content-type", "application/json")
			req.Header.Set("authorization", "Bearer "+session)
			resp, err := h.server.Client().Do(req)
			if err != nil {
				statuses <- -2
				return
			}
			_, _ = io.Copy(io.Discard, resp.Body)
			_ = resp.Body.Close()
			statuses <- resp.StatusCode
		}()
	}
	wg.Wait()
	close(statuses)
	for st := range statuses {
		if st != http.StatusOK {
			t.Fatalf("concurrent sync status=%d", st)
		}
	}
	tokenHits, pubHits := f.counts()
	if tokenHits != 1 || pubHits != n {
		t.Fatalf("singleflight failed: tokenHits=%d want 1, pubHits=%d want %d", tokenHits, pubHits, n)
	}
}

func TestGooglePlaySyncStatusMapping(t *testing.T) {
	now := time.Now().Unix()
	cases := []struct {
		state       string
		expOffset   int64
		wantStatus  string
		wantTier    string
		autoRenew   bool
		wantAutoInt int64
	}{
		{"SUBSCRIPTION_STATE_ACTIVE", 3600, "active", "plus", true, 1},
		{"ACTIVE", 3600, "active", "plus", true, 1},
		{"SUBSCRIPTION_STATE_CANCELED", 3600, "active", "plus", false, 0},
		{"SUBSCRIPTION_STATE_CANCELED", -60, "expired", "free", false, 0},
		{"SUBSCRIPTION_STATE_IN_GRACE_PERIOD", 3600, "grace_period", "plus", true, 1},
		{"SUBSCRIPTION_STATE_ON_HOLD", 3600, "billing_retry", "plus", true, 1},
		{"SUBSCRIPTION_STATE_PAUSED", 3600, "paused", "free", false, 0},
		{"SUBSCRIPTION_STATE_EXPIRED", -3600, "expired", "free", false, 0},
		{"SUBSCRIPTION_STATE_PENDING", 3600, "pending", "free", false, 0},
		{"SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED", 3600, "cancelled", "free", false, 0},
		{"SUBSCRIPTION_STATE_REVOKED", 3600, "revoked", "free", false, 0},
	}
	for i, tc := range cases {
		t.Run(fmt.Sprintf("case-%d-%s", i, tc.state), func(t *testing.T) {
			h, f := newGooglePlayHarness(t, nil)
			session, _ := h.signedInUser(fmt.Sprintf("gp-status-%d", i))
			token := fmt.Sprintf("gp-tok-status-%d", i)
			p := gpPurchaseBody(tc.state, gpTestPlusProd, now+tc.expOffset, tc.autoRenew)
			if tc.state != "SUBSCRIPTION_STATE_ACTIVE" && tc.state != "ACTIVE" && tc.state != "SUBSCRIPTION_STATE_CANCELED" {
				gpLineItem(p)["autoRenewingPlan"] = map[string]any{"autoRenewEnabled": tc.autoRenew}
			}
			f.setPurchase(token, p)
			res := h.syncGP(session, gpTestPlusProd, token)
			h.expectStatus(res, http.StatusOK, "sync status")
			ent := gpEntitlement(t, res)
			if ent["tier"] != tc.wantTier {
				t.Fatalf("tier=%v want %s (ent=%v)", ent["tier"], tc.wantTier, ent)
			}
			if tc.wantTier != "free" && ent["source"] != "googleplay" {
				t.Fatalf("active-like source must be googleplay, got %v", ent["source"])
			}
			if got := gpSubStatus(t, h, token); got != tc.wantStatus {
				t.Fatalf("db status=%s want %s", got, tc.wantStatus)
			}
			row, _, _ := h.store.GetSubscription(context.Background(), "play:"+token)
			if row.AutoRenew == nil || *row.AutoRenew != tc.wantAutoInt {
				t.Fatalf("autoRenew=%v want %d", row.AutoRenew, tc.wantAutoInt)
			}
		})
	}
}

func TestGooglePlaySyncProductOverrideAndErrors(t *testing.T) {
	h, f := newGooglePlayHarness(t, func(cfg *config.Config) {
		cfg.GooglePlayPlusProductID = "com.custom.whale.plus"
		cfg.GooglePlayProProductID = "com.custom.whale.pro"
	})
	session, _ := h.signedInUser("gp-prod-user")
	_, expUnix := gpFutureRFC3339(3600)

	f.setPurchase("t-custom-plus", gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", "com.custom.whale.plus", expUnix, true))
	res := h.syncGP(session, "com.custom.whale.plus", "t-custom-plus")
	h.expectStatus(res, http.StatusOK, "custom plus")
	if ent := gpEntitlement(t, res); ent["tier"] != "plus" {
		t.Fatalf("custom plus tier: %v", ent)
	}

	// old default product is unknown once overridden
	f.setPurchase("t-default-plus", gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true))
	h.expectError(h.syncGP(session, gpTestPlusProd, "t-default-plus"), http.StatusBadRequest, "unknown_product", "overridden default product")

	// requested product not present in lineItems
	f.setPurchase("t-other-line", gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", "com.custom.whale.pro", expUnix, true))
	h.expectError(h.syncGP(session, "com.custom.whale.plus", "t-other-line"), http.StatusBadRequest, "product_mismatch", "lineItem product mismatch")

	h.expectError(h.syncGP(session, "com.custom.whale.unknown", "t-custom-plus"), http.StatusBadRequest, "unknown_product", "unknown product")
	h.expectError(h.syncGP(session, "", "t-custom-plus"), http.StatusBadRequest, "invalid_request", "empty productId")
	h.expectError(h.syncGP(session, "com.custom.whale.plus", "  "), http.StatusBadRequest, "invalid_request", "blank token")
	h.expectError(h.syncGP("", "com.custom.whale.plus", "t-custom-plus"), http.StatusUnauthorized, "unauthorized", "no session")

	hNil, _ := newGooglePlayHarness(t, func(cfg *config.Config) { cfg.GooglePlay = nil })
	sessionNil, _ := hNil.signedInUser("gp-nil-cfg")
	hNil.expectError(hNil.syncGP(sessionNil, gpTestPlusProd, "whatever-token"), http.StatusServiceUnavailable, "not_configured", "unconfigured GooglePlay")
}

func TestGooglePlaySyncAccountOwnership(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	sessA, userA := h.signedInUser("gp-own-a")
	sessB, userB := h.signedInUser("gp-own-b")
	tokA := userA["appAccountToken"].(string)
	tokB := userB["appAccountToken"].(string)
	_, expUnix := gpFutureRFC3339(3600)

	// 1) obfuscated id of B cannot be claimed by A
	pForB := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	pForB["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": tokB}
	f.setPurchase("tok-for-b", pForB)
	h.expectError(h.syncGP(sessA, gpTestPlusProd, "tok-for-b"), http.StatusForbidden, "app_account_token_mismatch", "B obfuscated id")
	if _, found, _ := h.store.GetSubscription(context.Background(), "play:tok-for-b"); found {
		t.Fatal("mismatched obfuscated id must not persist subscription")
	}

	// 2) obfuscated id of A binds to A
	pForA := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	pForA["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": tokA}
	f.setPurchase("tok-for-a", pForA)
	h.expectStatus(h.syncGP(sessA, gpTestPlusProd, "tok-for-a"), http.StatusOK, "A sync own obf")
	h.expectError(h.syncGP(sessB, gpTestPlusProd, "tok-for-a"), http.StatusForbidden, "app_account_token_mismatch", "B sync A obf")
	pForA["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": tokB}
	f.setPurchase("tok-for-a", pForA)
	h.expectError(h.syncGP(sessB, gpTestPlusProd, "tok-for-a"), http.StatusForbidden, "app_account_token_mismatch", "bound token cannot change owner")
	rowA, _, _ := h.store.GetSubscription(context.Background(), "play:tok-for-a")
	if rowA.UserID == nil || *rowA.UserID != userA["id"].(string) {
		t.Fatal("bound purchase token changed owner")
	}

	// 3) missing obfuscated id: first user binds; other user rejected with 403
	pNoObf := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	f.setPurchase("tok-unclaimed", pNoObf)
	h.expectStatus(h.syncGP(sessA, gpTestPlusProd, "tok-unclaimed"), http.StatusOK, "A claims unclaimed")
	h.expectError(h.syncGP(sessB, gpTestPlusProd, "tok-unclaimed"), http.StatusForbidden, "app_account_token_mismatch", "B steals unclaimed token")
	row, found, _ := h.store.GetSubscription(context.Background(), "play:tok-unclaimed")
	if !found || row.UserID == nil || *row.UserID != userA["id"].(string) {
		t.Fatalf("token owner changed after failed steal: %+v", row)
	}
}

func TestGooglePlaySyncTestGateAndTrialWhitelist(t *testing.T) {
	h, f := newGooglePlayHarness(t, func(cfg *config.Config) {
		cfg.GooglePlayAllowTest = false
		cfg.GooglePlayTrialOfferIDs = []string{"trial-7d"}
	})
	session, _ := h.signedInUser("gp-test-gate")
	_, expUnix := gpFutureRFC3339(3600)

	for _, tp := range []any{map[string]any{}, true} {
		p := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
		p["testPurchase"] = tp
		f.setPurchase("tok-test-purchase", p)
		h.expectError(h.syncGP(session, gpTestPlusProd, "tok-test-purchase"), http.StatusForbidden, "sandbox_not_allowed", "testPurchase gate")
	}
	h.wantRows(0, "SELECT count(*) FROM subscriptions")

	// AllowTest=true accepts testPurchase
	h.cfg.GooglePlayAllowTest = true
	h.expectStatus(h.syncGP(session, gpTestPlusProd, "tok-test-purchase"), http.StatusOK, "testPurchase allowed when AllowTest=true")
	h.cfg.GooglePlayAllowTest = false

	// trial offer in whitelist -> trial consumed
	pTrial := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	gpLineItem(pTrial)["offerDetails"] = map[string]any{"basePlanId": "monthly-base", "offerId": "trial-7d"}
	f.setPurchase("tok-trial-ok", pTrial)
	res := h.syncGP(session, gpTestPlusProd, "tok-trial-ok")
	h.expectStatus(res, http.StatusOK, "trial sync")
	if ent := gpEntitlement(t, res); ent["trialEndsAt"] == nil {
		t.Fatalf("expected trialEndsAt non-null for whitelisted trial offer: %v", ent)
	}
	h.wantRows(1, "SELECT count(*) FROM entitlements WHERE trial_consumed_at IS NOT NULL AND user_id = (SELECT user_id FROM subscriptions WHERE original_transaction_id = ?)", "play:tok-trial-ok")

	// non-whitelist offer -> no trial
	session2, _ := h.signedInUser("gp-test-gate-2")
	pOther := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	gpLineItem(pOther)["offerDetails"] = map[string]any{"basePlanId": "monthly-base", "offerId": "intro-50-percent"}
	f.setPurchase("tok-trial-other", pOther)
	res2 := h.syncGP(session2, gpTestPlusProd, "tok-trial-other")
	h.expectStatus(res2, http.StatusOK, "non trial offer sync")
	if ent := gpEntitlement(t, res2); ent["trialEndsAt"] != nil {
		t.Fatalf("non-whitelisted offer must not MarkTrial: %v", ent)
	}
}

func TestGooglePlayPathEscapingAndSecretHygiene(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-escape-user")
	weirdToken := "tok/part+plus=eq_and-dash_123"
	_, expUnix := gpFutureRFC3339(3600)
	p := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	p["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": user["appAccountToken"]}
	f.setPurchase(weirdToken, p)
	res := h.syncGP(session, gpTestPlusProd, weirdToken)
	h.expectStatus(res, http.StatusOK, "weird token sync")
	f.mu.Lock()
	uris := append([]string(nil), f.requestedURIs...)
	f.mu.Unlock()
	wantTail := "/purchases/subscriptionsv2/tokens/" + url.PathEscape(weirdToken)
	if !strings.HasSuffix(uris[len(uris)-1], wantTail) || !strings.Contains(wantTail, "%2F") {
		t.Fatalf("token path not escaped: got %q want suffix %q", uris[len(uris)-1], wantTail)
	}

	// Trigger upstream errors containing the token in response body; verify logs/audit never include raw token.
	secretToken := "ultra-secret-token-998877"
	var logBuf bytes.Buffer
	h.app.log = obs.New(&logBuf, &logBuf)
	f.setUpstreamStatus(secretToken, http.StatusInternalServerError)
	// access token string literal never logged:
	resErr := h.syncGP(session, gpTestPlusProd, secretToken)
	h.expectError(resErr, http.StatusBadGateway, "googleplay_unavailable", "upstream 500")
	f.mu.Lock()
	f.oauthStatus = http.StatusInternalServerError
	f.mu.Unlock()
	// expire cached OAuth token so next sync must re-run OAuth
	h.app.googlePlayMu.Lock()
	h.app.googlePlayTokenCache = nil
	h.app.googlePlayMu.Unlock()
	resAuthErr := h.syncGP(session, gpTestPlusProd, secretToken)
	h.expectError(resAuthErr, http.StatusBadGateway, "googleplay_auth_failed", "oauth 500")

	if strings.Contains(logBuf.String(), secretToken) {
		t.Fatalf("raw purchaseToken leaked to logs: %s", logBuf.String())
	}
	if strings.Contains(logBuf.String(), "BEGIN") || strings.Contains(logBuf.String(), gpTestAccessToken) {
		t.Fatalf("private key or access token leaked to logs: %s", logBuf.String())
	}
	h.wantRows(0, "SELECT count(*) FROM audit_log WHERE detail LIKE ? OR subject LIKE ?", "%"+secretToken+"%", "%"+secretToken+"%")
	h.wantRows(0, "SELECT count(*) FROM audit_log WHERE detail LIKE ?", "%"+weirdToken+"%")
}

func TestGooglePlayNotificationOIDC(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-oidc-user")
	appToken := user["appAccountToken"].(string)
	token := "gp-oidc-purchase-token"
	_, expUnix := gpFutureRFC3339(3600)
	p := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	p["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": appToken}
	f.setPurchase(token, p)

	validData := gpNotificationData(gpTestPackage, token, gpTestPlusProd, 2, time.Now().UnixMilli())
	validBody := gpPushEnvelope(validData, "oidc-msg-base")

	// GET method rejected
	h.expectError(h.call(http.MethodGet, gpTestNotificationEp, callOptions{}), http.StatusMethodNotAllowed, "method_not_allowed", "GET push")

	negatives := []struct {
		label     string
		noAuth    bool
		bearerRaw string
		overrides map[string]any
		header    map[string]any
		tamperSig bool
	}{
		{label: "missing auth", noAuth: true},
		{label: "non-bearer scheme", bearerRaw: "Basic abcdef"},
		{label: "HS256 alg", header: map[string]any{"alg": "HS256"}},
		{label: "none alg", header: map[string]any{"alg": "none"}},
		{label: "bad iss", overrides: map[string]any{"iss": "https://evil.example.test"}},
		{label: "iss suffix trick", overrides: map[string]any{"iss": "https://accounts.google.com.evil.test"}},
		{label: "wrong aud", overrides: map[string]any{"aud": "https://other.example.test/hook"}},
		{label: "expired exp", overrides: map[string]any{"exp": time.Now().Unix() - 10}},
		{label: "missing exp", overrides: map[string]any{"exp": nil}},
		{label: "future iat", overrides: map[string]any{"iat": time.Now().Unix() + 3600}},
		{label: "future nbf", overrides: map[string]any{"nbf": time.Now().Unix() + 3600}},
		{label: "string iat", overrides: map[string]any{"iat": "soon"}},
		{label: "wrong email", overrides: map[string]any{"email": "attacker@whale-test.iam.gserviceaccount.com"}},
		{label: "missing email", overrides: map[string]any{"email": nil}},
		{label: "email_verified false", overrides: map[string]any{"email_verified": false}},
		{label: "email_verified string", overrides: map[string]any{"email_verified": "true"}},
		{label: "tampered signature", tamperSig: true},
		{label: "unknown kid", header: map[string]any{"kid": "nonexistent-kid"}},
	}
	for i, tc := range negatives {
		claims := gpOIDCClaims(tc.overrides)
		bearer := "Bearer " + f.signOIDC(t, claims, tc.header)
		if tc.tamperSig {
			bearer = bearer[:len(bearer)-4] + "AAAA"
		}
		if tc.bearerRaw != "" {
			bearer = tc.bearerRaw
		}
		if tc.noAuth {
			bearer = ""
		}
		res := h.pushGP(t, bearer, validBody)
		if res.status < 400 || res.status >= 500 {
			t.Fatalf("OIDC negative %d (%s) must be 4xx, got %d body=%s", i, tc.label, res.status, string(res.raw))
		}
	}

	// wrong RSA signing key with valid RS256 format and matching kid:
	otherRSA, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("gen other RSA: %v", err)
	}
	wrongSigned, err := signRS256JWT(otherRSA, map[string]any{"alg": "RS256", "kid": gpTestOIDCKid}, gpOIDCClaims(nil))
	if err != nil {
		t.Fatalf("sign wrong key: %v", err)
	}
	resWrongKey := h.pushGP(t, "Bearer "+wrongSigned, validBody)
	if resWrongKey.status != http.StatusUnauthorized {
		t.Fatalf("wrong key signature must be 401, got %d", resWrongKey.status)
	}

	h.wantRows(0, "SELECT count(*) FROM googleplay_events")
	h.wantRows(0, "SELECT count(*) FROM subscriptions")
	if e, _, _ := h.store.LoadEntitlement(context.Background(), user["id"].(string)); e.Tier != "free" {
		t.Fatalf("OIDC negatives changed entitlement: %+v", e)
	}

	// unconfigured audience/service account never accepts bare webhooks
	h.cfg.GooglePlayNotificationAudience = ""
	resNoAud := h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(map[string]any{"aud": ""}), nil), validBody)
	if resNoAud.status == http.StatusOK {
		t.Fatalf("empty configured audience must not return 200")
	}
	h.cfg.GooglePlayNotificationAudience = gpTestAudience

	// positive iss variants and message_id snake_case
	for i, iss := range []string{"accounts.google.com", "https://accounts.google.com"} {
		msgID := fmt.Sprintf("oidc-pos-%d", i)
		body := gpPushEnvelope(validData, msgID)
		if i == 1 {
			delete(body["message"].(map[string]any), "messageId")
			body["message"].(map[string]any)["message_id"] = msgID
		}
		res := h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(map[string]any{"iss": iss, "nbf": nil}), nil), body)
		h.expectStatus(res, http.StatusOK, "valid OIDC iss="+iss)
		if res.body["duplicate"] != false {
			t.Fatalf("first delivery must not be duplicate: %v", res.body)
		}
	}
	_ = session
	h.wantRows(2, "SELECT count(*) FROM googleplay_events")
}

func TestGooglePlayNotificationPayloadValidationAndBareWebhook(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-val-user")
	token := "gp-val-token-1"
	_, expUnix := gpFutureRFC3339(3600)
	p := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	f.setPurchase(token, p)

	// bind token to user first via sync (no obfuscated id)
	h.expectStatus(h.syncGP(session, gpTestPlusProd, token), http.StatusOK, "initial bind")

	// bare webhook without OIDC cannot downgrade entitlement even though token is bound
	expiredP := gpPurchaseBody("SUBSCRIPTION_STATE_EXPIRED", gpTestPlusProd, time.Now().Add(-time.Hour).Unix(), false)
	f.setPurchase(token, expiredP)
	evMs := time.Now().UnixMilli()
	validData := gpNotificationData(gpTestPackage, token, gpTestPlusProd, 13, evMs)
	h.expectStatus(h.pushGP(t, "", gpPushEnvelope(validData, "bare-attack-1")), http.StatusUnauthorized, "bare webhook")
	if e, _, _ := h.store.LoadEntitlement(context.Background(), user["id"].(string)); e.Tier != "plus" || e.Source != "googleplay" {
		t.Fatalf("bare webhook changed entitlement: %+v", e)
	}
	f.setPurchase(token, p) // restore active state

	sign := func(data any, msgID string) callResult {
		return h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(data, msgID))
	}

	// base64 garbage
	h.expectStatus(sign("%%%invalid-base64%%%", "bad-b64-1"), http.StatusBadRequest, "bad base64")
	// valid base64 but non-JSON
	h.expectStatus(sign([]byte("this is not json"), "bad-json-1"), http.StatusBadRequest, "bad json")
	// wrong packageName
	wrongPkg := gpNotificationData("com.evil.other", token, gpTestPlusProd, 2, evMs+1)
	h.expectError(sign(wrongPkg, "wrong-pkg-1"), http.StatusBadRequest, "package_mismatch", "wrong packageName")
	// missing packageName
	missPkg := gpNotificationData(gpTestPackage, token, gpTestPlusProd, 2, evMs+1)
	delete(missPkg, "packageName")
	h.expectStatus(sign(missPkg, "miss-pkg-1"), http.StatusBadRequest, "missing packageName")
	// missing messageId
	h.expectStatus(sign(gpNotificationData(gpTestPackage, token, gpTestPlusProd, 2, evMs+1), ""), http.StatusBadRequest, "missing messageId")
	// bad eventTimeMillis
	for _, badEv := range []any{nil, 0, -5, "abc"} {
		d := gpNotificationData(gpTestPackage, token, gpTestPlusProd, 2, evMs+1)
		if badEv == nil {
			delete(d, "eventTimeMillis")
		} else {
			d["eventTimeMillis"] = badEv
		}
		h.expectStatus(sign(d, "bad-ev-1"), http.StatusBadRequest, "bad eventTimeMillis")
	}
	// missing subscriptionNotification / purchaseToken
	missSub := gpNotificationData(gpTestPackage, token, gpTestPlusProd, 2, evMs+1)
	delete(missSub, "subscriptionNotification")
	h.expectStatus(sign(missSub, "miss-subnotif"), http.StatusBadRequest, "missing subscriptionNotification")
	missPT := gpNotificationData(gpTestPackage, token, gpTestPlusProd, 2, evMs+1)
	delete(missPT["subscriptionNotification"].(map[string]any), "purchaseToken")
	h.expectStatus(sign(missPT, "miss-pt"), http.StatusBadRequest, "missing purchaseToken")

	h.wantRows(0, "SELECT count(*) FROM googleplay_events")
	if got := gpSubStatus(t, h, token); got != "active" {
		t.Fatalf("validation failures altered subscription: %s", got)
	}
}

func TestGooglePlayNotificationPullsGoogleDedupAndWatermark(t *testing.T) {
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-life-user")
	userID := user["id"].(string)
	token := "gp-life-token"
	nowMs := time.Now().UnixMilli()
	_, expUnix := gpFutureRFC3339(7 * 86400)

	// token bound without obfuscated id via sync; notification must reuse bound owner
	f.setPurchase(token, gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true))
	h.expectStatus(h.syncGP(session, gpTestPlusProd, token), http.StatusOK, "bind via sync")

	signAndPush := func(msgID string, evMs int64, notifType int, dataOverride func(map[string]any)) callResult {
		d := gpNotificationData(gpTestPackage, token, gpTestPlusProd, notifType, evMs)
		if dataOverride != nil {
			dataOverride(d)
		}
		return h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(d, msgID))
	}

	// 1) push says EXPIRED (13) but Google API says ACTIVE -> active entitlement (never trust push for entitlement)
	res1 := signAndPush("life-m1", nowMs, 13, nil)
	h.expectStatus(res1, http.StatusOK, "notification active")
	if res1.body["duplicate"] != false || gpSubStatus(t, h, token) != "active" {
		t.Fatalf("unexpected res1: %v", res1.body)
	}
	if e, _, _ := h.store.LoadEntitlement(context.Background(), userID); e.Tier != "plus" || e.Source != "googleplay" {
		t.Fatalf("entitlement should come from Google pull: %+v", e)
	}

	// 2) Google now reports grace period; newer eventTime advances state
	f.setPurchase(token, gpPurchaseBody("SUBSCRIPTION_STATE_IN_GRACE_PERIOD", gpTestPlusProd, expUnix, true))
	res2 := signAndPush("life-m2", nowMs+1000, 3, nil)
	h.expectStatus(res2, http.StatusOK, "notification grace")
	if gpSubStatus(t, h, token) != "grace_period" {
		t.Fatalf("expected grace_period, got %s", gpSubStatus(t, h, token))
	}
	h.wantRows(2, "SELECT count(*) FROM googleplay_events")

	// 3) replay same messageId (even with different eventTimeMillis) -> duplicate, no watermark advance, no state overwrite
	resDup := signAndPush("life-m2", nowMs+999999, 13, nil)
	h.expectStatus(resDup, http.StatusOK, "duplicate replay")
	if resDup.body["duplicate"] != true {
		t.Fatalf("replay must report duplicate=true: %v", resDup.body)
	}
	h.wantRows(2, "SELECT count(*) FROM googleplay_events")

	// 4) stale event (eventTimeMillis < watermark, new messageId) must not change state, advances nothing, still deduped
	f.setPurchase(token, gpPurchaseBody("SUBSCRIPTION_STATE_EXPIRED", gpTestPlusProd, nowMs/1000-3600, false))
	resStale := signAndPush("life-stale", nowMs+500, 13, nil)
	h.expectStatus(resStale, http.StatusOK, "stale event")
	if resStale.body["stale"] != true || resStale.body["ignored"] != true || resStale.body["duplicate"] != false {
		t.Fatalf("stale flags wrong: %v", resStale.body)
	}
	if gpSubStatus(t, h, token) != "grace_period" {
		t.Fatalf("stale event overwrote status: %s", gpSubStatus(t, h, token))
	}
	var wm int64
	if err := h.store.DB().QueryRow("SELECT signed_date_ms FROM subscription_watermarks WHERE original_transaction_id = ?", "play:"+token).Scan(&wm); err != nil || wm != nowMs+1000 {
		t.Fatalf("watermark moved on stale/dup: wm=%d err=%v want=%d", wm, err, nowMs+1000)
	}
	h.wantRows(3, "SELECT count(*) FROM googleplay_events")
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = ?", "googleplay.stale_event")

	// watermark check uses < (not <=), and an event between wm and dup fake timestamp is accepted
	resMid := signAndPush("life-mid", nowMs+1500, 2, nil)
	h.expectStatus(resMid, http.StatusOK, "mid event")
	if resMid.body["stale"] != false {
		t.Fatalf("event newer than watermark must not be stale (dup bumped wm?): %v", resMid.body)
	}
}

func TestGooglePlayNotificationUnmappedAndTestGate(t *testing.T) {
	h, f := newGooglePlayHarness(t, func(cfg *config.Config) {
		cfg.GooglePlayAllowTest = false
	})
	_, expUnix := gpFutureRFC3339(3600)
	nowMs := time.Now().UnixMilli()

	// no obfuscated id + unbound token -> ignored, audit only, dedup recorded
	tokUnbound := "gp-unbound-token"
	f.setPurchase(tokUnbound, gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true))
	d := gpNotificationData(gpTestPackage, tokUnbound, gpTestPlusProd, 4, nowMs)
	res := h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(d, "unmapped-1"))
	h.expectStatus(res, http.StatusOK, "unmapped push")
	if res.body["ignored"] != true || res.body["duplicate"] != false || res.body["userId"] != nil {
		t.Fatalf("unmapped response: %v", res.body)
	}
	h.wantRows(1, "SELECT count(*) FROM googleplay_events WHERE event_id = ?", "unmapped-1")
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = ?", "googleplay.unmapped")
	h.wantRows(0, "SELECT count(*) FROM subscriptions")

	resDup := h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(d, "unmapped-1"))
	h.expectStatus(resDup, http.StatusOK, "unmapped replay")
	if resDup.body["duplicate"] != true {
		t.Fatalf("unmapped replay must be duplicate: %v", resDup.body)
	}

	// obfuscated id pointing to nonexistent user -> unmapped, no subscription created
	pObfUnknown := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	pObfUnknown["externalAccountIdentifiers"] = map[string]any{"obfuscatedExternalAccountId": "00000000-0000-0000-0000-000000000000"}
	f.setPurchase("gp-unknown-obf", pObfUnknown)
	d2 := gpNotificationData(gpTestPackage, "gp-unknown-obf", gpTestPlusProd, 4, nowMs+10)
	res2 := h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(d2, "unmapped-obf"))
	h.expectStatus(res2, http.StatusOK, "unknown obf push")
	if res2.body["ignored"] != true {
		t.Fatalf("unknown obf must be ignored: %v", res2.body)
	}
	h.wantRows(0, "SELECT count(*) FROM subscriptions")

	// testPurchase gate on notification also blocks when not allowed
	pTest := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, expUnix, true)
	pTest["testPurchase"] = map[string]any{}
	f.setPurchase("gp-test-notif", pTest)
	d3 := gpNotificationData(gpTestPackage, "gp-test-notif", gpTestPlusProd, 4, nowMs+20)
	h.expectError(h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(d3, "test-gate-notif")), http.StatusForbidden, "sandbox_not_allowed", "notification test gate")
	h.wantRows(0, "SELECT count(*) FROM subscriptions")

	// unknown product from Google -> ignored + audit, no subscription change
	pUnknown := gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", "com.unknown.sku", expUnix, true)
	f.setPurchase("gp-unknown-sku-token", pUnknown)
	d4 := gpNotificationData(gpTestPackage, "gp-unknown-sku-token", "com.unknown.sku", 4, nowMs+30)
	res4 := h.pushGP(t, "Bearer "+f.signOIDC(t, gpOIDCClaims(nil), nil), gpPushEnvelope(d4, "unknown-sku-ev"))
	h.expectStatus(res4, http.StatusOK, "unknown sku notification")
	if res4.body["ignored"] != true {
		t.Fatalf("unknown sku must be ignored: %v", res4.body)
	}
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = ?", "googleplay.unknown_product")
	h.wantRows(0, "SELECT count(*) FROM subscriptions")
}

func TestGooglePlayEntitlementSourceWithAppStoreAndAdminCoexistence(t *testing.T) {
	ctx := context.Background()
	h, f := newGooglePlayHarness(t, nil)
	session, user := h.signedInUser("gp-coexist-user")
	userID := user["id"].(string)
	now := time.Now().Unix()

	// App Store active plus with later expiry than Google Play plus -> appstore source
	appExp := now + 10000
	gpExp := now + 5000
	if err := h.store.UpsertSubscription(ctx, store.Subscription{
		OriginalTransactionID: "100999", UserID: &userID, ProductID: testBundleID + ".plus.monthly", Tier: "plus",
		Status: "active", Environment: "Production", ExpiresAt: &appExp, UpdatedAt: now,
	}); err != nil {
		t.Fatalf("upsert appstore sub: %v", err)
	}
	h.must(h.store.RecomputeEntitlement(ctx, userID), "recompute initial")
	if e, _, _ := h.store.LoadEntitlement(ctx, userID); e.Source != "appstore" {
		t.Fatalf("expected appstore source: %+v", e)
	}

	f.setPurchase("coexist-gp-tok", gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, gpExp, true))
	res := h.syncGP(session, gpTestPlusProd, "coexist-gp-tok")
	h.expectStatus(res, http.StatusOK, "sync coexist")
	if ent := gpEntitlement(t, res); ent["source"] != "appstore" || ent["tier"] != "plus" {
		t.Fatalf("appstore later expiry must remain source: %v", ent)
	}

	// Google Play pro beats App Store plus -> source googleplay
	f.setPurchase("coexist-gp-pro", gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestProProd, gpExp, true))
	resPro := h.syncGP(session, gpTestProProd, "coexist-gp-pro")
	h.expectStatus(resPro, http.StatusOK, "sync coexist pro")
	if ent := gpEntitlement(t, resPro); ent["source"] != "googleplay" || ent["tier"] != "pro" {
		t.Fatalf("googleplay pro must win with source googleplay: %v", ent)
	}

	// Google Play pro expires -> falls back to App Store plus with source appstore
	f.setPurchase("coexist-gp-pro", gpPurchaseBody("SUBSCRIPTION_STATE_EXPIRED", gpTestProProd, now-10, false))
	resExp := h.syncGP(session, gpTestProProd, "coexist-gp-pro")
	h.expectStatus(resExp, http.StatusOK, "sync coexist expired")
	if ent := gpEntitlement(t, resExp); ent["source"] != "appstore" || ent["tier"] != "plus" {
		t.Fatalf("fallback to appstore failed: %v", ent)
	}

	// admin grant preserved over googleplay
	h.must(h.store.GrantEntitlement(ctx, userID, "pro", "admin", nil), "grant admin")
	f.setPurchase("coexist-gp-tok", gpPurchaseBody("SUBSCRIPTION_STATE_ACTIVE", gpTestPlusProd, gpExp+20000, true))
	h.expectStatus(h.syncGP(session, gpTestPlusProd, "coexist-gp-tok"), http.StatusOK, "sync under admin")
	if e, _, _ := h.store.LoadEntitlement(ctx, userID); e.Source != "admin" || e.Tier != "pro" {
		t.Fatalf("admin priority lost: %+v", e)
	}
}
