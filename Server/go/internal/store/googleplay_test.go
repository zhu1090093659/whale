package store

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

func openGooglePlayTestStore(t *testing.T) *Store {
	t.Helper()
	st, err := Open(filepath.Join(t.TempDir(), "gp.db"))
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	if _, err := Migrate(context.Background(), st.DB(), testMigrationsDir); err != nil {
		t.Fatalf("migrate: %v", err)
	}
	return st
}

func TestGooglePlayRecomputeEntitlementSourcesAndAdminPriority(t *testing.T) {
	ctx := context.Background()
	st := openGooglePlayTestStore(t)
	u, err := st.InsertUser(ctx, NewUser{})
	if err != nil {
		t.Fatalf("insert user: %v", err)
	}
	now := time.Now().Unix()
	exp1 := now + 3600
	exp2 := now + 7200
	plusProd := "package.plus.monthly"
	proProd := "package.pro.monthly"

	putSub := func(orig, userID, prod, tier, env string, exp *int64) {
		t.Helper()
		uid := userID
		if err := st.UpsertSubscription(ctx, Subscription{
			OriginalTransactionID: orig, UserID: &uid, ProductID: prod, Tier: tier,
			Status: "active", Environment: env, ExpiresAt: exp, UpdatedAt: now,
		}); err != nil {
			t.Fatalf("upsert sub: %v", err)
		}
		if err := st.RecomputeEntitlement(ctx, userID); err != nil {
			t.Fatalf("recompute: %v", err)
		}
	}

	putSub("1001", u.ID, plusProd, "plus", "Production", &exp1)
	if e, ok, _ := st.LoadEntitlement(ctx, u.ID); !ok || e.Tier != "plus" || e.Source != "appstore" {
		t.Fatalf("appstore entitlement: %+v ok=%v", e, ok)
	}
	putSub("play:tok1", u.ID, plusProd, "plus", GooglePlayEnvironment, &exp2)
	if e, ok, _ := st.LoadEntitlement(ctx, u.ID); !ok || e.Tier != "plus" || e.Source != "googleplay" {
		t.Fatalf("googleplay later expiry must win source=googleplay: %+v ok=%v", e, ok)
	}
	putSub("play:tok2", u.ID, proProd, "pro", GooglePlayEnvironment, &exp1)
	if e, _, _ := st.LoadEntitlement(ctx, u.ID); e.Tier != "pro" || e.Source != "googleplay" {
		t.Fatalf("higher tier googleplay must win: %+v", e)
	}

	// admin grant >= best is preserved
	if err := st.GrantEntitlement(ctx, u.ID, "pro", "admin", nil); err != nil {
		t.Fatalf("grant admin: %v", err)
	}
	if err := st.RecomputeEntitlement(ctx, u.ID); err != nil {
		t.Fatalf("recompute admin: %v", err)
	}
	if e, _, _ := st.LoadEntitlement(ctx, u.ID); e.Tier != "pro" || e.Source != "admin" {
		t.Fatalf("admin priority broken: %+v", e)
	}
}

func TestGooglePlayApplyEventAtomicDedupWatermarkAndOwnerGuard(t *testing.T) {
	ctx := context.Background()
	st := openGooglePlayTestStore(t)
	u1, _ := st.InsertUser(ctx, NewUser{})
	u2, _ := st.InsertUser(ctx, NewUser{})
	now := time.Now().Unix()
	exp := now + 3600
	token := "secret-purchase-token-xyz"
	orig := GooglePlayOriginalTxID(token)
	if orig != "play:secret-purchase-token-xyz" {
		t.Fatalf("unexpected orig id: %s", orig)
	}
	sub := &Subscription{OriginalTransactionID: orig, UserID: &u1.ID, ProductID: "package.plus.monthly", Tier: "plus", Status: "active", Environment: GooglePlayEnvironment, ExpiresAt: &exp, UpdatedAt: now}

	// unmapped event: no subscription change, event + audit recorded together
	out, err := st.ApplyGooglePlayEvent(ctx, GooglePlayEventTx{
		EventID: "msg-unmapped", Type: "4", PayloadHash: "h1", At: now, Subscription: nil,
		AuditActor: "googleplay", AuditAction: "googleplay.unmapped",
	})
	if err != nil || out.Duplicate {
		t.Fatalf("unmapped insert: %+v %v", out, err)
	}
	if _, found, _ := st.GetSubscription(ctx, orig); found {
		t.Fatal("unmapped event must not create subscription")
	}

	in := GooglePlayEventTx{EventID: "msg-1", Type: "2", PayloadHash: "h2", At: now, EventTimeMs: 2000, Subscription: sub, AuditActor: "googleplay", AuditAction: "googleplay.notification"}
	out, err = st.ApplyGooglePlayEvent(ctx, in)
	if err != nil || out.Duplicate || out.Stale {
		t.Fatalf("first event failed: %+v %v", out, err)
	}

	// replay with different subscription must not overwrite
	replaySub := *sub
	replaySub.Status = "expired"
	out, err = st.ApplyGooglePlayEvent(ctx, GooglePlayEventTx{EventID: "msg-1", Type: "2", PayloadHash: "h3", At: now, EventTimeMs: 3000, Subscription: &replaySub, AuditActor: "googleplay", AuditAction: "googleplay.notification"})
	if err != nil || !out.Duplicate {
		t.Fatalf("duplicate not detected: %+v %v", out, err)
	}
	got, _, _ := st.GetSubscription(ctx, orig)
	if got.Status != "active" {
		t.Fatalf("duplicate overwrote subscription: %+v", got)
	}

	// stale event with new messageId must not overwrite but still dedups messageId
	out, err = st.ApplyGooglePlayEvent(ctx, GooglePlayEventTx{EventID: "msg-stale", Type: "13", PayloadHash: "h4", At: now, EventTimeMs: 1500, Subscription: &replaySub, AuditActor: "googleplay", AuditAction: "googleplay.notification"})
	if err != nil || !out.Stale || out.Duplicate {
		t.Fatalf("stale outcome wrong: %+v %v", out, err)
	}
	got, _, _ = st.GetSubscription(ctx, orig)
	if got.Status != "active" {
		t.Fatalf("stale overwrote subscription: %+v", got)
	}
	var wm int64
	if err := st.DB().QueryRow("SELECT signed_date_ms FROM subscription_watermarks WHERE original_transaction_id = ?", orig).Scan(&wm); err != nil || wm != 2000 {
		t.Fatalf("watermark changed: %d %v", wm, err)
	}

	// RequireUnclaimed rejects another user atomically
	sub2 := *sub
	sub2.UserID = &u2.ID
	_, err = st.ApplyGooglePlayEvent(ctx, GooglePlayEventTx{At: now, Subscription: &sub2, RequireUnclaimed: true, AuditActor: "client", AuditAction: "googleplay.client_sync"})
	if !errors.Is(err, ErrSubscriptionOwnedByOther) {
		t.Fatalf("expected ErrSubscriptionOwnedByOther, got %v", err)
	}
	got, _, _ = st.GetSubscription(ctx, orig)
	if got.UserID == nil || *got.UserID != u1.ID {
		t.Fatalf("owner changed on rejected claim: %+v", got)
	}
}
