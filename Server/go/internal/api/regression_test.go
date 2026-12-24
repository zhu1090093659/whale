package api

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	cryptorand "crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"math"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/store"
)

func mkTestCert(t *testing.T, serial int64, cn string, isCA bool, usage x509.KeyUsage, parent *x509.Certificate, signer *ecdsa.PrivateKey) (*x509.Certificate, []byte, *ecdsa.PrivateKey) {
	t.Helper()
	now := time.Now()
	k, _ := ecdsa.GenerateKey(elliptic.P256(), cryptorand.Reader)
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(serial), Subject: pkix.Name{CommonName: cn},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour),
		IsCA: isCA, BasicConstraintsValid: true, KeyUsage: usage,
	}
	if parent == nil {
		parent, signer = tmpl, k
	}
	der := createCertificate(t, tmpl, parent, &k.PublicKey, signer)
	c, _ := x509.ParseCertificate(der)
	return c, der, k
}

// CE-02 (GO-08/GO-09): bundleId/Sandbox guards, unknown notificationType, stale signedDate, atomic tx, CA KeyUsage, numericClaim, relayToken exp, JWKS retry gating.
func TestRegressionCE02_AppStoreAndJWTVerificationFixes(t *testing.T) {
	t.Parallel()
	chain := newTestChain(t)

	hProd := newAppStoreHarness(t, nil, func(cfg *config.Config) { cfg.AllowAppStoreSandbox = false })
	hProd.useTestAnchors(chain.rootDER)
	_, prodUser := hProd.signedInUser("ce02-prod")
	hProd.expectError(hProd.postNotification(chain.notification(t, prodUser["id"].(string), notificationOptions{UUID: "ce02-sandbox-prod", Environment: "Sandbox"})), http.StatusForbidden, "sandbox_not_allowed", "sandbox in prod")
	hProd.wantRows(0, "SELECT count(*) FROM subscriptions")

	h := newAppStoreHarness(t, nil, nil)
	h.useTestAnchors(chain.rootDER)
	_, user := h.signedInUser("ce02-user")
	uid := user["id"].(string)

	mkEnvNotif := func(nt, uuid, bundle string, signedMs int64, inner any) string {
		return chain.sign(t, map[string]any{
			"notificationType": nt, "notificationUUID": uuid, "signedDate": signedMs,
			"data": map[string]any{"bundleId": bundle, "environment": "Production", "signedTransactionInfo": inner},
		}, jwsOptions{})
	}
	txSigned := func(overrides map[string]any) string {
		return chain.sign(t, transactionPayload(testPlusProduct, overrides), jwsOptions{})
	}

	h.expectError(h.postNotification(mkEnvNotif("SUBSCRIBED", "ce02-wrong-bundle", "com.other.app", time.Now().UnixMilli(),
		txSigned(map[string]any{"appAccountToken": uid, "environment": "Production"}))), http.StatusBadRequest, "bundle_mismatch", "bundleId mismatch")

	if st, ok := appStoreStatusFor("CONSUMPTION_REQUEST", ""); ok || st != "" {
		t.Fatalf("unknown type got (%q,%v)", st, ok)
	}
	h.expectStatus(h.postNotification(chain.notification(t, uid, notificationOptions{Type: "CONSUMPTION_REQUEST", UUID: "ce02-unknown-type", Environment: "Production"})), http.StatusOK, "unknown type")
	h.wantRows(0, "SELECT count(*) FROM subscriptions WHERE user_id = ?", uid)

	newerMs := time.Now().UnixMilli() + 10_000
	orderTx := txSigned(map[string]any{"appAccountToken": uid, "originalTransactionId": "tx-ce02-order", "environment": "Production"})
	h.expectStatus(h.postNotification(mkEnvNotif("REFUND", "ce02-refund-new", testBundleID, newerMs, orderTx)), http.StatusOK, "newer REFUND")
	h.expectStatus(h.postNotification(mkEnvNotif("DID_RENEW", "ce02-renew-old", testBundleID, newerMs-60_000, orderTx)), http.StatusOK, "older DID_RENEW")
	h.wantRows(1, "SELECT count(*) FROM subscriptions WHERE original_transaction_id = 'tx-ce02-order' AND status = 'refunded'")
	if ent, _, _ := h.store.LoadEntitlement(context.Background(), uid); ent.Tier != "free" {
		t.Fatalf("refunded user tier=%q, want free", ent.Tier)
	}

	h.expectError(h.postNotification(mkEnvNotif("SUBSCRIBED", "ce02-bad-inner-uuid", testBundleID, time.Now().UnixMilli(), "not-a-valid-jws")), http.StatusBadRequest, "malformed_jws", "bad inner")
	h.wantRows(0, "SELECT count(*) FROM appstore_events WHERE event_id = 'ce02-bad-inner-uuid'")

	rCert, _, rKey := mkTestCert(t, 1, "Root", true, x509.KeyUsageCertSign, nil, nil)
	iCert, _, iKey := mkTestCert(t, 2, "InterNoCertSign", true, x509.KeyUsageDigitalSignature, rCert, rKey)
	lCert, _, _ := mkTestCert(t, 3, "Leaf", false, x509.KeyUsageDigitalSignature, iCert, iKey)
	if _, err := verifyCertificateChain([]*x509.Certificate{lCert, iCert}, []*x509.Certificate{rCert}, time.Now()); err == nil {
		t.Fatal("intermediate missing KeyUsageCertSign must be rejected")
	}

	for _, bad := range []float64{math.NaN(), math.Inf(1), math.Inf(-1), math.Exp2(63), -math.Exp2(64), 1e30} {
		if _, ok := numericClaim(bad); ok {
			t.Fatalf("numericClaim(%v) must fail", bad)
		}
	}
	const hugeExp int64 = 1155192701567122399
	tok, err := issueRelayToken("secret-key", "user-1", "deadbeef", time.Now().Unix(), hugeExp)
	if err != nil {
		t.Fatalf("issueRelayToken: %v", err)
	}
	if claims, ok := verifyRelayToken("secret-key", tok); !ok || claims.ExpiresAt != hugeExp {
		t.Fatalf("verifyRelayToken failed on exp=%d", hugeExp)
	}

	hJWKS := newHarness(t, nil)
	hJWKS.signedInUser("ce02-jwks-warm")
	hitsBefore := jwksHits(hJWKS)
	hJWKS.expectError(hJWKS.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": "not-a-jwt", "nonce": "n1"}}), http.StatusUnauthorized, "unauthorized", "malformed")
	expJWT := hJWKS.apple.sign(t, appleClaims(map[string]any{"sub": "s", "nonce": "n2", "exp": time.Now().Unix() - 10}), nil)
	hJWKS.expectError(hJWKS.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{"identityToken": expJWT, "nonce": "n2"}}), http.StatusUnauthorized, "unauthorized", "expired")
	if got := jwksHits(hJWKS) - hitsBefore; got != 0 {
		t.Fatalf("expected 0 forced JWKS fetches, got %d", got)
	}
}

// CE-06 (GO-06/GO-07): suspended & expired -> free, SetAdminTier clears expires_at, RecomputeEntitlement +Inf & admin preservation, DeleteAccount deletes licenses.
func TestRegressionCE06_TierSuspendedExpiredAdminAndDeleteLicenses(t *testing.T) {
	t.Parallel()
	h, ctx := grantHarness(t), context.Background()
	tok, uid := paidUser(t, h, "plus")
	grant := validGrant(t, h, tok)

	_ = h.store.SetSuspended(ctx, uid, true, "admin-test")
	if tier, err := h.app.tierOf(ctx, uid); err != nil || tier != "free" {
		t.Fatalf("suspended tier=%q err=%v", tier, err)
	}
	if st, raw := postInternal(t, h.server.URL, testInternalSecret, map[string]any{"grant": grant}); st != http.StatusOK || !strings.Contains(raw, `"tier":"free"`) {
		t.Fatalf("suspended grant: %d %s", st, raw)
	}

	_ = h.store.SetSuspended(ctx, uid, false, "admin-test")
	past := time.Now().Unix() - 10
	_ = h.store.GrantEntitlement(ctx, uid, "plus", "appstore", &past)
	if tier, err := h.app.tierOf(ctx, uid); err != nil || tier != "free" {
		t.Fatalf("expired tier=%q err=%v", tier, err)
	}

	_ = h.store.SetAdminTier(ctx, uid, "pro", "admin-test")
	if ent, ok, err := h.store.LoadEntitlement(ctx, uid); err != nil || !ok || ent.ExpiresAt != nil || ent.Tier != "pro" || ent.Source != "admin" {
		t.Fatalf("SetAdminTier failed: %+v %v", ent, err)
	}
	if tier, err := h.app.tierOf(ctx, uid); err != nil || tier != "pro" {
		t.Fatalf("admin pro tier=%q err=%v", tier, err)
	}

	future := time.Now().Unix() + 3600
	_ = h.store.UpsertSubscription(ctx, store.Subscription{OriginalTransactionID: "tx-ce06-plus", UserID: &uid, ProductID: testPlusProduct, Tier: "plus", Status: "active", Environment: "Production", ExpiresAt: &future, UpdatedAt: time.Now().Unix()})
	_ = h.store.RecomputeEntitlement(ctx, uid)
	if ent, _, _ := h.store.LoadEntitlement(ctx, uid); ent.Tier != "pro" || ent.Source != "admin" {
		t.Fatalf("admin pro downgraded: %+v", ent)
	}

	_, user2 := h.signedInUser("ce06-nil-expiry")
	u2 := user2["id"].(string)
	_ = h.store.UpsertSubscription(ctx, store.Subscription{OriginalTransactionID: "tx-ce06-nil", UserID: &u2, ProductID: testPlusProduct, Tier: "plus", Status: "active", Environment: "Production", ExpiresAt: nil, UpdatedAt: time.Now().Unix()})
	_ = h.store.UpsertSubscription(ctx, store.Subscription{OriginalTransactionID: "tx-ce06-finite", UserID: &u2, ProductID: testPlusProduct, Tier: "plus", Status: "active", Environment: "Production", ExpiresAt: &future, UpdatedAt: time.Now().Unix()})
	_ = h.store.RecomputeEntitlement(ctx, u2)
	if ent2, _, _ := h.store.LoadEntitlement(ctx, u2); ent2.Tier != "plus" || ent2.ExpiresAt != nil {
		t.Fatalf("nil expiry must beat finite: %+v", ent2)
	}

	h.execSQL("INSERT INTO licenses (license_id, user_id, instance_id, tier, issued_at, expires_at, status, license_jws) VALUES ('lic-1', ?, 'inst-1', 'pro', 1, 9999999999, 'active', 'jws')", u2)
	if err := h.store.DeleteAccount(ctx, u2); err != nil {
		t.Fatalf("DeleteAccount: %v", err)
	}
	h.wantRows(0, "SELECT count(*) FROM licenses WHERE user_id = ?", u2)
}

// CE-08 (GO-05): Transactional LinkIdentity, UnlinkIdentity, and non-hijacking SaveIdentity.
func TestRegressionCE08_TransactionalIdentityIntegrity(t *testing.T) {
	t.Parallel()
	h, ctx := newHarness(t, nil), context.Background()
	_, user := h.signedInUser("ce08-apple")
	uid := user["id"].(string)
	if err := h.store.LinkIdentity(ctx, "github", "ce08-gh-1", uid); err != nil {
		t.Fatalf("LinkIdentity: %v", err)
	}

	var okCount, lastErr, linkOK, linkConflict atomic.Int32
	var wg sync.WaitGroup
	for _, prov := range []string{"apple", "github"} {
		wg.Add(1)
		go func(p string) {
			defer wg.Done()
			switch err := h.store.UnlinkIdentity(ctx, uid, p); {
			case err == nil:
				okCount.Add(1)
			case errors.Is(err, store.ErrLastIdentity):
				lastErr.Add(1)
			default:
				t.Errorf("unlink %s: %v", p, err)
			}
		}(prov)
	}
	wg.Wait()
	rem, err := h.store.ListIdentities(ctx, uid)
	if okCount.Load() != 1 || lastErr.Load() != 1 || err != nil || len(rem) != 1 {
		t.Fatalf("concurrent unlink: ok=%d last=%d rem=%d err=%v", okCount.Load(), lastErr.Load(), len(rem), err)
	}

	_, user2 := h.signedInUser("ce08-u2")
	u2 := user2["id"].(string)
	for _, subj := range []string{"gh-race-a", "gh-race-b"} {
		wg.Add(1)
		go func(s string) {
			defer wg.Done()
			switch err := h.store.LinkIdentity(ctx, "github", s, u2); {
			case err == nil:
				linkOK.Add(1)
			case errors.Is(err, store.ErrProviderAlreadyLinked):
				linkConflict.Add(1)
			default:
				t.Errorf("link %s: %v", s, err)
			}
		}(subj)
	}
	wg.Wait()
	if linkOK.Load() != 1 || linkConflict.Load() != 1 {
		t.Fatalf("concurrent link: ok=%d conflict=%d", linkOK.Load(), linkConflict.Load())
	}
	if err := h.store.SaveIdentity(ctx, "apple", "ce08-u2", uid); !errors.Is(err, store.ErrIdentityTaken) {
		t.Fatalf("SaveIdentity hijack want ErrIdentityTaken, got %v", err)
	}
}

// CE-20 (GO-11/GO-12): Atomic SQLite TakeRateLimit, ClaimPushSlot, RetirePushActivity, pushStatus token iat/exp check.
func TestRegressionCE20_SQLiteRateLimitAndPushAtomicityAndStatusToken(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.RelayTokenSecret = "ce20-relay-secret" })
	ctx := context.Background()

	const limit, callers = 10, 40
	var allowed, pushAllowed atomic.Int32
	var wg sync.WaitGroup
	for i := 0; i < callers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if ok, err := h.store.TakeRateLimit(ctx, "ce20-exact-bucket", limit, 60); err != nil {
				t.Errorf("TakeRateLimit: %v", err)
			} else if ok {
				allowed.Add(1)
			}
		}()
	}
	wg.Wait()
	if allowed.Load() != limit {
		t.Fatalf("TakeRateLimit allowed=%d want=%d", allowed.Load(), limit)
	}

	marks := []store.PushMark{{Bucket: "ce20-pe", GapSeconds: 30}, {Bucket: "ce20-ps", GapSeconds: 10}}
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if ok, err := h.store.ClaimPushSlot(ctx, marks, "ce20-push-min", 30, 60); err != nil {
				t.Errorf("ClaimPushSlot: %v", err)
			} else if ok {
				pushAllowed.Add(1)
			}
		}()
	}
	wg.Wait()
	if pushAllowed.Load() != 1 {
		t.Fatalf("ClaimPushSlot allowed=%d want=1", pushAllowed.Load())
	}

	now, sid := time.Now().Unix(), "sess-1"
	encoded, _ := store.EncodePushActivities([]store.PushActivity{
		{ActivityID: "act-1", Token: "tok-1", SessionID: &sid},
		{ActivityID: "act-2", Token: "tok-2", SessionID: &sid},
		{ActivityID: "act-3", Token: "tok-3", SessionID: &sid},
	})
	_ = h.store.SavePushDevice(ctx, store.PushDevice{
		UserID: "u-ce20", Fingerprint: "aabbccdd", DeviceToken: "11223344", Environment: "sandbox", Bundle: testBundleID, Platform: "ios",
		RelayIssuedAt: now, RelayExpiresAt: now + 3600, LiveActivities: encoded, CreatedAt: now, UpdatedAt: now,
	})
	for _, pair := range [][2]string{{"act-1", "tok-1"}, {"act-2", "tok-2"}} {
		wg.Add(1)
		go func(a, tk string) {
			defer wg.Done()
			if _, err := h.store.RetirePushActivity(ctx, "u-ce20", "aabbccdd", a, tk); err != nil {
				t.Errorf("retire %s: %v", a, err)
			}
		}(pair[0], pair[1])
	}
	wg.Wait()
	row, found, err := h.store.LoadPushDevice(ctx, "u-ce20", "aabbccdd")
	left := store.ParsePushActivities(row.LiveActivities)
	if err != nil || !found || len(left) != 1 || left[0].ActivityID != "act-3" {
		t.Fatalf("RetirePushActivity left=%+v found=%v err=%v", left, found, err)
	}

	staleTok, _ := issueRelayToken("ce20-relay-secret", "u-ce20", "aabbccdd", now-100, now+3500)
	h.expectStatus(h.call(http.MethodGet, "/v1/push/status", callOptions{token: staleTok}), http.StatusUnauthorized, "stale iat/exp")
	validTok, _ := issueRelayToken("ce20-relay-secret", "u-ce20", "aabbccdd", now, now+3600)
	h.expectStatus(h.call(http.MethodGet, "/v1/push/status", callOptions{token: validTok}), http.StatusOK, "valid iat/exp")
}
