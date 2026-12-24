package api

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
)

const (
	testIAPKeyID        = "SELFHOSTKEY1"
	testIAPIssuerID     = "11111111-2222-3333-4444-555555555555"
	testPlusProduct     = testBundleID + ".plus.monthly"
	testGoldProduct     = testBundleID + ".gold.monthly"
	testStaleSeconds    = int64(1_700_000_000)
	benchmarkChainDepth = 200
)

type testChain struct {
	rootDER, intermediateDER, leafDER []byte
	leafKey                           *ecdsa.PrivateKey
}

func createCertificate(tb testing.TB, tmpl, parent *x509.Certificate, pub, signer any) []byte {
	tb.Helper()
	der, err := x509.CreateCertificate(rand.Reader, tmpl, parent, pub, signer)
	if err != nil {
		tb.Fatalf("create cert: %v", err)
	}
	return der
}

func newChainOfDepth(tb testing.TB, depth int) (*testChain, []string) {
	tb.Helper()
	now := time.Now()
	encoded, keys, parsed := make([][]byte, depth), make([]*ecdsa.PrivateKey, depth), make([]*x509.Certificate, depth)
	for lvl := depth - 1; lvl >= 0; lvl-- {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			tb.Fatalf("gen key %d: %v", lvl, err)
		}
		keys[lvl] = k
		isCA, usage := lvl > 0 || depth == 1, x509.KeyUsageCertSign|x509.KeyUsageDigitalSignature
		if !isCA {
			usage = x509.KeyUsageDigitalSignature
		}
		tmpl := &x509.Certificate{
			SerialNumber: big.NewInt(int64(depth - lvl)), Subject: pkix.Name{CommonName: fmt.Sprintf("Whale Test Cert %d", lvl)},
			NotBefore: now.Add(-time.Hour), NotAfter: now.Add(24 * time.Hour),
			IsCA: isCA, BasicConstraintsValid: true, KeyUsage: usage,
		}
		parent, signer := tmpl, any(k)
		if lvl < depth-1 {
			parent, signer = parsed[lvl+1], keys[lvl+1]
		}
		der := createCertificate(tb, tmpl, parent, &k.PublicKey, signer)
		c, _ := x509.ParseCertificate(der)
		encoded[lvl], parsed[lvl] = der, c
	}
	x5c := make([]string, depth)
	for i, der := range encoded {
		x5c[i] = base64.StdEncoding.EncodeToString(der)
	}
	var inter []byte
	if depth >= 2 {
		inter = encoded[1]
	}
	return &testChain{rootDER: encoded[depth-1], intermediateDER: inter, leafDER: encoded[0], leafKey: keys[0]}, x5c
}

func newTestChain(tb testing.TB) *testChain {
	tb.Helper()
	c, _ := newChainOfDepth(tb, 3)
	return c
}

type jwsOptions struct{ includeRoot, tamperSignature bool }

func (c *testChain) sign(t *testing.T, payload map[string]any, opts jwsOptions) string {
	t.Helper()
	x5c := []string{base64.StdEncoding.EncodeToString(c.leafDER), base64.StdEncoding.EncodeToString(c.intermediateDER)}
	if opts.includeRoot {
		x5c = append(x5c, base64.StdEncoding.EncodeToString(c.rootDER))
	}
	return c.signWithX5C(t, payload, x5c, opts.tamperSignature)
}

func (c *testChain) signWithX5C(tb testing.TB, payload map[string]any, x5c []string, tamper bool) string {
	tb.Helper()
	hb, _ := json.Marshal(map[string]any{"alg": "ES256", "x5c": x5c})
	cb, _ := json.Marshal(payload)
	input := base64.RawURLEncoding.EncodeToString(hb) + "." + base64.RawURLEncoding.EncodeToString(cb)
	digest := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, c.leafKey, digest[:])
	if err != nil {
		tb.Fatalf("sign JWS: %v", err)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	if tamper {
		for l, ri := 0, 63; l < ri; l, ri = l+1, ri-1 {
			sig[l], sig[ri] = sig[ri], sig[l]
		}
	}
	return input + "." + base64.RawURLEncoding.EncodeToString(sig)
}

func transactionPayload(productID string, overrides map[string]any) map[string]any {
	now := time.Now().UnixMilli()
	p := map[string]any{
		"originalTransactionId": "2000000000000001", "transactionId": "2000000000000002", "productId": productID,
		"appAccountToken": "00000000-0000-4000-8000-000000000000", "purchaseDate": now, "expiresDate": now + 7*86400000,
		"offerType": 1, "offerDiscountType": "FREE_TRIAL", "type": "Auto-Renewable Subscription", "environment": "Sandbox",
	}
	for k, v := range overrides {
		p[k] = v
	}
	return p
}

type notificationOptions struct {
	Type, UUID, Environment      string
	Transaction                  map[string]any
	IncludeRoot, TamperSignature bool
}

func (c *testChain) notification(t *testing.T, appAccountToken string, opts notificationOptions) string {
	t.Helper()
	nt, env, tx := opts.Type, opts.Environment, opts.Transaction
	if nt == "" {
		nt = "SUBSCRIBED"
	}
	if env == "" {
		env = "Sandbox"
	}
	if tx == nil {
		tx = transactionPayload(testPlusProduct, map[string]any{"appAccountToken": appAccountToken})
	}
	return c.sign(t, map[string]any{
		"notificationType": nt, "notificationUUID": opts.UUID, "version": "2.0", "signedDate": time.Now().UnixMilli(),
		"data": map[string]any{"bundleId": testBundleID, "environment": env, "signedTransactionInfo": c.sign(t, tx, jwsOptions{})},
	}, jwsOptions{includeRoot: opts.IncludeRoot, tamperSignature: opts.TamperSignature})
}

type storeKitStub struct {
	server  *httptest.Server
	mu      sync.Mutex
	calls   []string
	headers []http.Header
	handle  func(http.ResponseWriter, *http.Request)
}

func newStoreKitStub(t *testing.T) *storeKitStub {
	t.Helper()
	s := &storeKitStub{handle: func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("content-type", "application/json")
		_, _ = io.WriteString(w, "{}")
	}}
	s.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		s.calls = append(s.calls, r.URL.Path)
		s.headers = append(s.headers, r.Header.Clone())
		h := s.handle
		s.mu.Unlock()
		h(w, r)
	}))
	t.Cleanup(s.server.Close)
	return s
}

func (s *storeKitStub) respondJSON(status int, body map[string]any) {
	s.mu.Lock()
	s.handle = func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("content-type", "application/json")
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(body)
	}
	s.mu.Unlock()
}

func (s *storeKitStub) snapshot() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]string(nil), s.calls...)
}

func newAppStoreHarness(t *testing.T, stub *storeKitStub, mutate func(*config.Config)) *harness {
	t.Helper()
	_, encoded := newPushPrivateKey(t)
	return newHarness(t, func(cfg *config.Config) {
		cfg.AppStore = &config.AppStore{KeyID: testIAPKeyID, IssuerID: testIAPIssuerID, PrivateKeyPEM: encoded}
		if stub != nil {
			cfg.AppStoreAPIBase, cfg.AppStoreSandboxBase = "http://127.0.0.1:1/unreachable", stub.server.URL
		}
		if mutate != nil {
			mutate(cfg)
		}
	})
}

func (h *harness) useTestAnchors(der ...[]byte) {
	h.t.Helper()
	anchors := make([]*x509.Certificate, len(der))
	for i, b := range der {
		c, err := x509.ParseCertificate(b)
		h.must(err, "parse anchor")
		anchors[i] = c
	}
	h.app.appstoreRoots = anchors
}

func (h *harness) postNotification(signed string) callResult {
	return h.call(http.MethodPost, "/v1/billing/appstore/notification", callOptions{json: map[string]any{"signedPayload": signed}})
}

func seedExpiredSubscription(t *testing.T, h *harness, uid string) {
	t.Helper()
	h.execSQL("INSERT INTO subscriptions (original_transaction_id, user_id, product_id, tier, status, environment, expires_at, auto_renew, updated_at) VALUES ('3000000000000001', ?, ?, 'plus', 'active', 'Sandbox', ?, 1, ?)", uid, testPlusProduct, testStaleSeconds, testStaleSeconds)
	h.execSQL("INSERT INTO entitlements (user_id, tier, source, expires_at, trial_consumed_at, updated_at) VALUES (?, 'plus', 'appstore', ?, NULL, ?) ON CONFLICT(user_id) DO UPDATE SET tier = excluded.tier, source = excluded.source, expires_at = excluded.expires_at", uid, testStaleSeconds, testStaleSeconds)
}

func TestAppStoreNotifications(t *testing.T) {
	t.Parallel()
	t.Run("books subscription idempotent and chain with root", func(t *testing.T) {
		t.Parallel()
		h, chain := newAppStoreHarness(t, nil, nil), newTestChain(t)
		h.useTestAnchors(chain.rootDER)
		tok, user := h.signedInUser("notify-happy")
		uid, uuid := user["id"].(string), "11111111-aaaa-4bbb-8ccc-000000000001"

		signed := chain.notification(t, uid, notificationOptions{UUID: uuid})
		res := h.postNotification(signed)
		h.expectStatus(res, http.StatusOK, "book")
		h.check(res.body["ok"] == true && res.body["eventId"] == uuid && res.body["duplicate"] == false && res.body["userId"] == uid, "res: %v", res.body)
		h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE user_id = ? AND product_id = ? AND tier = 'plus' AND status = 'active' AND environment = 'Sandbox'", uid, testPlusProduct)
		me := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
		ent := me.body["entitlement"].(map[string]any)
		_, ok1 := ent["trialEndsAt"].(float64)
		_, ok2 := ent["expiresAt"].(float64)
		h.check(ent["tier"] == "plus" && ent["source"] == "appstore" && ok1 && ok2, "ent: %v", ent)
		h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'notification.SUBSCRIBED' AND subject = ?", uid)

		dup := h.postNotification(signed)
		h.expectStatus(dup, http.StatusOK, "dup")
		h.check(dup.body["duplicate"] == true && dup.body["eventId"] == uuid, "dup: %v", dup.body)
		h.wantRows(1, "SELECT count(*) FROM appstore_events")
		h.wantRows(1, "SELECT count(*) FROM subscriptions")
		h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'notification.SUBSCRIBED'")

		withRoot := h.postNotification(chain.notification(t, uid, notificationOptions{UUID: "11111111-aaaa-4bbb-8ccc-000000000003", IncludeRoot: true}))
		h.expectStatus(withRoot, http.StatusOK, "with root")
		h.check(withRoot.body["duplicate"] == false, "with root dup")
	})
	t.Run("route errors long chain and unpinned chain", func(t *testing.T) {
		t.Parallel()
		h, chain := newAppStoreHarness(t, nil, nil), newTestChain(t)
		_, user := h.signedInUser("notify-err")
		uid := user["id"].(string)
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/notification", callOptions{json: map[string]any{}}), http.StatusBadRequest, "invalid_request", "missing")
		h.expectError(h.call(http.MethodGet, "/v1/billing/appstore/notification", callOptions{}), http.StatusMethodNotAllowed, "method_not_allowed", "GET")
		h.expectError(h.postNotification("not-a-jws"), http.StatusBadRequest, "malformed_jws", "malformed")
		h.expectError(h.postNotification(chain.notification(t, uid, notificationOptions{UUID: "u4", TamperSignature: true})), http.StatusUnauthorized, "bad_signature", "tampered")
		h.expectError(h.postNotification(chain.notification(t, uid, notificationOptions{UUID: "u5"})), http.StatusUnauthorized, "bad_signature", "unpinned")
		longChain, longX5C := newChainOfDepth(t, maxChainCertificates+1)
		h.useTestAnchors(longChain.rootDER)
		h.expectError(h.postNotification(longChain.signWithX5C(t, transactionPayload(testPlusProduct, map[string]any{"appAccountToken": uid}), longX5C, false)), http.StatusUnauthorized, "bad_signature", "4-cert")
		h.wantRows(0, "SELECT count(*) FROM appstore_events")
	})
	t.Run("unknown product unmapped and expired fallback", func(t *testing.T) {
		t.Parallel()
		h, chain := newAppStoreHarness(t, nil, nil), newTestChain(t)
		h.useTestAnchors(chain.rootDER)
		_, owner := h.signedInUser("notify-unknown")
		oid := owner["id"].(string)
		unk := h.postNotification(chain.sign(t, map[string]any{
			"notificationType": "SUBSCRIBED", "notificationUUID": "u6", "version": "2.0", "signedDate": time.Now().UnixMilli(),
			"data": map[string]any{"environment": "Sandbox", "signedTransactionInfo": chain.sign(t, transactionPayload(testGoldProduct, map[string]any{"appAccountToken": oid}), jwsOptions{})},
		}, jwsOptions{}))
		h.expectStatus(unk, http.StatusOK, "unknown product")
		h.check(unk.body["userId"] == nil, "unk userId")
		h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'appstore.unknown_product'")

		unm := h.postNotification(chain.notification(t, "00000000-0000-4000-8000-999999999999", notificationOptions{UUID: "u7"}))
		h.expectStatus(unm, http.StatusOK, "unmapped")
		h.check(unm.body["userId"] == nil, "unm userId")
		h.wantRows(0, "SELECT count(*) FROM subscriptions")
		h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'appstore.unmapped'")
		h.wantRows(1, "SELECT count(*) FROM entitlements WHERE user_id = ? AND tier = 'free'", oid)
		h.wantRows(2, "SELECT count(*) FROM appstore_events")

		h.expectStatus(h.postNotification(chain.notification(t, oid, notificationOptions{UUID: "u8", Environment: "Production"})), http.StatusOK, "prod sub")
		h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE environment = 'Production'")
		h.expectStatus(h.postNotification(chain.notification(t, oid, notificationOptions{
			Type: "EXPIRED", UUID: "u9", Environment: "Production",
			Transaction: transactionPayload(testPlusProduct, map[string]any{"appAccountToken": oid, "expiresDate": time.Now().UnixMilli() - 1000, "purchaseDate": time.Now().UnixMilli() - 8*86400000}),
		})), http.StatusOK, "expired")
		h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE status = 'expired'")
		h.wantRows(1, "SELECT count(*) FROM entitlements WHERE user_id = ? AND tier = 'free'", oid)
	})
}

func TestAppStoreSync(t *testing.T) {
	t.Parallel()
	t.Run("skips without keys", func(t *testing.T) {
		t.Parallel()
		stub := newStoreKitStub(t)
		h := newHarness(t, func(cfg *config.Config) {
			cfg.AppStore = nil
			cfg.AppStoreAPIBase, cfg.AppStoreSandboxBase = stub.server.URL, stub.server.URL
		})
		tok, u := h.signedInUser("sync-no-keys")
		seedExpiredSubscription(t, h, u["id"].(string))
		h.expectStatus(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusOK, "me")
		h.check(len(stub.snapshot()) == 0, "skipped")
	})
	t.Run("404 and bad signature preserve verdict", func(t *testing.T) {
		t.Parallel()
		stub := newStoreKitStub(t)
		stub.respondJSON(http.StatusNotFound, map[string]any{"errorCode": 4040000})
		h := newAppStoreHarness(t, stub, nil)
		tok, u := h.signedInUser("sync-404")
		seedExpiredSubscription(t, h, u["id"].(string))
		res := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
		h.expectStatus(res, http.StatusOK, "404")
		h.check(len(stub.snapshot()) == 1 && stub.snapshot()[0] == "/inApps/v1/subscriptions/3000000000000001" && res.body["entitlement"].(map[string]any)["tier"] == "plus", "404: %v", res.body)
		h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE updated_at > ?", testStaleSeconds)

		chain, stub2 := newTestChain(t), newStoreKitStub(t)
		signed := chain.sign(t, transactionPayload(testPlusProduct, map[string]any{"appAccountToken": "whoever"}), jwsOptions{})
		stub2.respondJSON(http.StatusOK, map[string]any{"data": []any{map[string]any{"lastTransactions": []any{map[string]any{"status": 1, "signedTransactionInfo": signed}}}}})
		h2 := newAppStoreHarness(t, stub2, nil)
		tok2, u2 := h2.signedInUser("sync-bad-sig")
		seedExpiredSubscription(t, h2, u2["id"].(string))
		res2 := h2.call(http.MethodGet, "/v1/me", callOptions{token: tok2})
		h2.expectStatus(res2, http.StatusOK, "bad sig")
		h2.check(len(stub2.snapshot()) == 1 && res2.body["entitlement"].(map[string]any)["tier"] == "plus", "bad sig")
		h2.wantRows(1, "SELECT count(*) FROM subscriptions WHERE status = 'active'")
	})
	t.Run("writes back valid subscription", func(t *testing.T) {
		t.Parallel()
		chain, stub := newTestChain(t), newStoreKitStub(t)
		signed := chain.sign(t, transactionPayload(testPlusProduct, map[string]any{"appAccountToken": "placeholder", "expiresDate": time.Now().Add(7 * 24 * time.Hour).UnixMilli()}), jwsOptions{})
		stub.respondJSON(http.StatusOK, map[string]any{"data": []any{map[string]any{"lastTransactions": []any{map[string]any{"status": 1, "signedTransactionInfo": signed}}}}})
		h := newAppStoreHarness(t, stub, nil)
		h.useTestAnchors(chain.rootDER)
		tok, u := h.signedInUser("sync-ok")
		uid := u["id"].(string)
		seedExpiredSubscription(t, h, uid)
		h.check(h.app.syncEntitlementFromAppStore(context.Background(), uid), "sync true")
		auth := stub.headers[0].Get("authorization")
		h.check(len(stub.snapshot()) == 1 && stub.snapshot()[0] == "/inApps/v1/subscriptions/3000000000000001" && strings.HasPrefix(auth, "Bearer ") && len(strings.Split(auth, ".")) == 3, "call/auth")
		h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE status = 'active' AND expires_at > ?", time.Now().Unix())
		ent := h.call(http.MethodGet, "/v1/me", callOptions{token: tok}).body["entitlement"].(map[string]any)
		exp, ok := ent["expiresAt"].(float64)
		h.check(ok && int64(exp) > time.Now().Unix() && ent["tier"] == "plus" && ent["source"] == "appstore", "ent: %v", ent)
		h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'appstore.sync'")
	})
}

func TestAppStoreClientTransactionSync(t *testing.T) {
	t.Parallel()
	t.Run("books verified transaction immediately and blocks stale replay after refund", func(t *testing.T) {
		t.Parallel()
		h, chain := newAppStoreHarness(t, nil, nil), newTestChain(t)
		h.useTestAnchors(chain.rootDER)
		tok, u := h.signedInUser("client-sync-ok")
		uid := u["id"].(string)
		nowMs := time.Now().UnixMilli()
		tx := transactionPayload(testPlusProduct, map[string]any{
			"bundleId": testBundleID, "appAccountToken": uid, "signedDate": nowMs,
		})
		signed := chain.sign(t, tx, jwsOptions{})
		res := h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{
			token: tok, json: map[string]any{"signedTransactionInfo": signed},
		})
		h.expectStatus(res, http.StatusOK, "client sync")
		ent := res.body["entitlement"].(map[string]any)
		h.check(ent["tier"] == "plus" && ent["source"] == "appstore", "ent: %v", ent)
		h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE user_id = ? AND status = 'active' AND environment = 'Sandbox'", uid)
		h.wantRows(1, "SELECT count(*) FROM audit_log WHERE actor = 'client' AND action = 'appstore.client_sync' AND subject = ?", uid)

		// S2S refund with newer signedDate revokes entitlement; replaying older client JWS must NOT re-grant plus.
		refundTx := transactionPayload(testPlusProduct, map[string]any{
			"bundleId": testBundleID, "appAccountToken": uid, "signedDate": nowMs + 5000,
		})
		refundPayload := chain.sign(t, map[string]any{
			"notificationType": "REFUND", "notificationUUID": "refund-1", "version": "2.0", "signedDate": nowMs + 5000,
			"data": map[string]any{"bundleId": testBundleID, "environment": "Sandbox", "signedTransactionInfo": chain.sign(t, refundTx, jwsOptions{})},
		}, jwsOptions{})
		h.expectStatus(h.postNotification(refundPayload), http.StatusOK, "refund")
		replayed := h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{
			token: tok, json: map[string]any{"signedTransactionInfo": signed},
		})
		h.expectStatus(replayed, http.StatusOK, "stale replay")
		h.check(replayed.body["entitlement"].(map[string]any)["tier"] == "free", "stale must stay free: %v", replayed.body)
	})
	t.Run("validates auth, signature, bundle, sandbox, product, and ownership", func(t *testing.T) {
		t.Parallel()
		h, chain := newAppStoreHarness(t, nil, func(cfg *config.Config) { cfg.AllowAppStoreSandbox = false }), newTestChain(t)
		h.useTestAnchors(chain.rootDER)
		tokA, uA := h.signedInUser("client-sync-a")
		tokB, _ := h.signedInUser("client-sync-b")
		uidA := uA["id"].(string)

		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{json: map[string]any{"signedTransactionInfo": "x"}}), http.StatusUnauthorized, "unauthorized", "no auth")
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokA, json: map[string]any{}}), http.StatusBadRequest, "invalid_request", "missing")
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokA, json: map[string]any{"signedTransactionInfo": "bad"}}), http.StatusBadRequest, "malformed_jws", "malformed")

		sandboxTx := chain.sign(t, transactionPayload(testPlusProduct, map[string]any{"bundleId": testBundleID, "appAccountToken": uidA, "environment": "Sandbox"}), jwsOptions{})
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokA, json: map[string]any{"signedTransactionInfo": sandboxTx}}), http.StatusForbidden, "sandbox_not_allowed", "sandbox blocked")

		wrongBundle := chain.sign(t, transactionPayload(testPlusProduct, map[string]any{"bundleId": "com.other.app", "appAccountToken": uidA, "environment": "Production"}), jwsOptions{})
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokA, json: map[string]any{"signedTransactionInfo": wrongBundle}}), http.StatusBadRequest, "bundle_mismatch", "bundle")

		unknownProd := chain.sign(t, transactionPayload(testGoldProduct, map[string]any{"bundleId": testBundleID, "appAccountToken": uidA, "environment": "Production"}), jwsOptions{})
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokA, json: map[string]any{"signedTransactionInfo": unknownProd}}), http.StatusBadRequest, "unknown_product", "product")

		prodForA := chain.sign(t, transactionPayload(testPlusProduct, map[string]any{"bundleId": testBundleID, "appAccountToken": uidA, "environment": "Production"}), jwsOptions{})
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokB, json: map[string]any{"signedTransactionInfo": prodForA}}), http.StatusForbidden, "app_account_token_mismatch", "other user token")

		// Unclaimed (empty appAccountToken) binds to first caller, then rejects another caller.
		unclaimed := chain.sign(t, transactionPayload(testPlusProduct, map[string]any{"bundleId": testBundleID, "appAccountToken": "", "environment": "Production", "originalTransactionId": "9000000001"}), jwsOptions{})
		resA := h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokA, json: map[string]any{"signedTransactionInfo": unclaimed}})
		h.expectStatus(resA, http.StatusOK, "unclaimed first")
		h.check(resA.body["entitlement"].(map[string]any)["tier"] == "plus", "unclaimed plus")
		h.expectError(h.call(http.MethodPost, "/v1/billing/appstore/sync", callOptions{token: tokB, json: map[string]any{"signedTransactionInfo": unclaimed}}), http.StatusForbidden, "app_account_token_mismatch", "unclaimed stolen")
	})
}

func BenchmarkAppStoreVerify(b *testing.B) {
	payload := transactionPayload(testPlusProduct, map[string]any{"appAccountToken": "00000000-0000-4000-8000-000000000000"})
	short := newTestChain(b)
	shortSigned := short.signWithX5C(b, payload, []string{base64.StdEncoding.EncodeToString(short.leafDER), base64.StdEncoding.EncodeToString(short.intermediateDER)}, false)
	long, longX5C := newChainOfDepth(b, benchmarkChainDepth)
	longSigned := long.signWithX5C(b, payload, longX5C, false)
	roots := appleTrustAnchors([]string{base64.StdEncoding.EncodeToString(short.rootDER)})
	for _, sc := range []struct {
		name, signed string
		wantErr      bool
	}{{"chain3", shortSigned, false}, {"chain200", longSigned, true}} {
		b.Run(sc.name, func(b *testing.B) {
			b.ReportAllocs()
			for i := 0; i < b.N; i++ {
				if _, err := verifySignedPayload(sc.signed, roots); (err != nil) != sc.wantErr {
					b.Fatalf("wantErr=%v err=%v", sc.wantErr, err)
				}
			}
		})
	}
}
