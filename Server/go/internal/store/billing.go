package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

type Subscription struct {
	OriginalTransactionID string
	UserID                *string
	ProductID, Tier       string
	Status, Environment   string
	ExpiresAt, AutoRenew  *int64
	UpdatedAt             int64
}

const (
	plusSuffix       = ".plus.monthly"
	proSuffix        = ".pro.monthly"
	tierFree         = "free"
	tierPlus         = "plus"
	tierPro          = "pro"
	sourceNone       = "none"
	sourceAdmin      = "admin"
	sourceStore      = "appstore"
	sourceGooglePlay = "googleplay"
)

func NormalizeTier(v string) string {
	if v == tierPlus || v == tierPro {
		return v
	}
	return tierFree
}

func TierForProduct(bundleID, productID string) (string, bool) {
	switch productID {
	case bundleID + plusSuffix:
		return tierPlus, true
	case bundleID + proSuffix:
		return tierPro, true
	default:
		return "", false
	}
}

func tierRank(tier string) int {
	switch tier {
	case tierPro:
		return 2
	case tierPlus:
		return 1
	default:
		return 0
	}
}

func (s *Store) AppendAudit(ctx context.Context, actor, action string, subject, detail *string) error {
	return appendAuditWith(ctx, s.db, actor, action, subject, detail)
}

func appendAuditWith(ctx context.Context, db sqlExecQuerier, actor, action string, subject, detail *string) error {
	id, err := newUUID()
	if err != nil {
		return err
	}
	_, err = db.ExecContext(ctx,
		"INSERT INTO audit_log (id, actor, action, subject, at, detail) VALUES (?, ?, ?, ?, ?, ?)",
		id, actor, action, nullableString(subject), time.Now().Unix(), nullableString(detail))
	return err
}

func (s *Store) UpsertSubscription(ctx context.Context, row Subscription) error {
	return upsertSubscriptionWith(ctx, s.db, row)
}

func upsertSubscriptionWith(ctx context.Context, db sqlExecQuerier, row Subscription) error {
	_, err := db.ExecContext(ctx,
		`INSERT INTO subscriptions (original_transaction_id, user_id, product_id, tier, status, environment, expires_at, auto_renew, updated_at)
		 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
		 ON CONFLICT(original_transaction_id) DO UPDATE SET
		   user_id = excluded.user_id, product_id = excluded.product_id, tier = excluded.tier,
		   status = excluded.status, environment = excluded.environment, expires_at = excluded.expires_at,
		   auto_renew = excluded.auto_renew, updated_at = excluded.updated_at`,
		row.OriginalTransactionID, nullableString(row.UserID), row.ProductID, row.Tier, row.Status,
		row.Environment, nullableInt(row.ExpiresAt), nullableInt(row.AutoRenew), row.UpdatedAt)
	return err
}

func (s *Store) UpdateSubscriptionLookup(ctx context.Context, origTxID string, patch *Subscription, at int64) error {
	if patch == nil {
		_, err := s.db.ExecContext(ctx, "UPDATE subscriptions SET updated_at = ? WHERE original_transaction_id = ?", at, origTxID)
		return err
	}
	_, err := s.db.ExecContext(ctx,
		"UPDATE subscriptions SET product_id = ?, tier = ?, status = ?, expires_at = ?, updated_at = ? WHERE original_transaction_id = ?",
		patch.ProductID, patch.Tier, patch.Status, nullableInt(patch.ExpiresAt), at, origTxID)
	return err
}

func (s *Store) LatestSubscription(ctx context.Context, userID string) (Subscription, bool, error) {
	var row Subscription
	var owner sql.NullString
	var expiresAt, autoRenew sql.NullInt64
	err := s.db.QueryRowContext(ctx,
		"SELECT original_transaction_id, user_id, product_id, tier, status, environment, expires_at, auto_renew, updated_at FROM subscriptions WHERE user_id = ? ORDER BY updated_at DESC LIMIT 1",
		userID).Scan(&row.OriginalTransactionID, &owner, &row.ProductID, &row.Tier, &row.Status, &row.Environment, &expiresAt, &autoRenew, &row.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Subscription{}, false, nil
	}
	if err != nil {
		return Subscription{}, false, err
	}
	row.UserID, row.ExpiresAt, row.AutoRenew = nullStr(owner), nullInt(expiresAt), nullInt(autoRenew)
	return row, true, nil
}

func (s *Store) MarkTrialConsumed(ctx context.Context, userID string, at int64) error {
	return markTrialConsumedWith(ctx, s.db, userID, at)
}

func markTrialConsumedWith(ctx context.Context, db sqlExecQuerier, userID string, at int64) error {
	_, err := db.ExecContext(ctx,
		`INSERT INTO entitlements (user_id, tier, source, expires_at, trial_consumed_at, updated_at)
		 VALUES (?, ?, ?, NULL, ?, ?)
		 ON CONFLICT(user_id) DO UPDATE SET
		   trial_consumed_at = COALESCE(entitlements.trial_consumed_at, excluded.trial_consumed_at),
		   updated_at = excluded.updated_at`,
		userID, tierPlus, sourceStore, at, time.Now().Unix())
	return err
}

func loadEntitlementWith(ctx context.Context, db sqlExecQuerier, userID string) (Entitlement, bool, error) {
	var e Entitlement
	var expiresAt, trialConsumedAt sql.NullInt64
	err := db.QueryRowContext(ctx,
		"SELECT user_id, tier, source, expires_at, trial_consumed_at, updated_at FROM entitlements WHERE user_id = ?", userID).
		Scan(&e.UserID, &e.Tier, &e.Source, &expiresAt, &trialConsumedAt, &e.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Entitlement{}, false, nil
	}
	if err != nil {
		return Entitlement{}, false, err
	}
	e.ExpiresAt, e.TrialConsumedAt = nullInt(expiresAt), nullInt(trialConsumedAt)
	return e, true, nil
}

func (s *Store) GrantEntitlement(ctx context.Context, userID, tier, source string, expiresAt *int64) error {
	return grantEntitlementWith(ctx, s.db, userID, tier, source, expiresAt)
}

func grantEntitlementWith(ctx context.Context, db sqlExecQuerier, userID, tier, source string, expiresAt *int64) error {
	current, found, err := loadEntitlementWith(ctx, db, userID)
	if err != nil {
		return err
	}
	var trial *int64
	if found {
		trial = current.TrialConsumedAt
	}
	_, err = db.ExecContext(ctx,
		`INSERT INTO entitlements (user_id, tier, source, expires_at, trial_consumed_at, updated_at)
		 VALUES (?, ?, ?, ?, ?, ?)
		 ON CONFLICT(user_id) DO UPDATE SET
		   tier = excluded.tier, source = excluded.source, expires_at = excluded.expires_at, updated_at = excluded.updated_at`,
		userID, tier, source, nullableInt(expiresAt), nullableInt(trial), time.Now().Unix())
	return err
}

// RecomputeEntitlement sets entitlements to the highest active subscription (preserving admin grants >= best).
func (s *Store) RecomputeEntitlement(ctx context.Context, userID string) error {
	return recomputeEntitlementWith(ctx, s.db, userID)
}

func recomputeEntitlementWith(ctx context.Context, db sqlExecQuerier, userID string) error {
	rows, err := db.QueryContext(ctx,
		"SELECT tier, expires_at, environment FROM subscriptions WHERE user_id = ? AND status IN ('active', 'billing_retry', 'grace_period') AND (expires_at IS NULL OR expires_at > ?)",
		userID, time.Now().Unix())
	if err != nil {
		return err
	}
	defer rows.Close()
	best := tierFree
	var bestExpiry *int64
	bestSource := sourceStore
	for rows.Next() {
		var tier string
		var expiresAt sql.NullInt64
		var env string
		if err := rows.Scan(&tier, &expiresAt, &env); err != nil {
			return err
		}
		norm, expiry := NormalizeTier(tier), nullInt(expiresAt)
		if tierRank(norm) > tierRank(best) || (tierRank(norm) == tierRank(best) && norm != tierFree && expiryLater(expiry, bestExpiry)) {
			best, bestExpiry = norm, expiry
			if env == "googleplay" {
				bestSource = sourceGooglePlay
			} else {
				bestSource = sourceStore
			}
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	current, found, err := loadEntitlementWith(ctx, db, userID)
	if err != nil {
		return err
	}
	if found && current.Source == sourceAdmin && tierRank(NormalizeTier(current.Tier)) >= tierRank(best) {
		return nil
	}
	source := sourceNone
	var expiry *int64
	if best != tierFree {
		source, expiry = bestSource, bestExpiry
	}
	return grantEntitlementWith(ctx, db, userID, best, source, expiry)
}

func expiryLater(candidate, current *int64) bool {
	if candidate == nil {
		return current != nil
	}
	return current != nil && *candidate > *current
}

type AppStoreNotificationTx struct {
	EventID, NotificationType, PayloadHash string
	At, SignedDateMs                       int64
	Subscription                           *Subscription
	MarkTrial                              bool
	TrialPurchaseAt                        int64
	AuditActor, AuditAction                string
	AuditSubject, AuditDetail              *string
}

type AppStoreNotificationOutcome struct {
	Duplicate, Stale bool
}

var ErrSubscriptionOwnedByOther = errors.New("subscription owned by another user")

type ClientTransactionSync struct {
	Subscription     Subscription
	SignedDateMs     int64
	RequireUnclaimed bool
	MarkTrial        bool
	TrialPurchaseAt  int64
	AuditDetail      *string
}

func (s *Store) SyncClientAppStoreTransaction(ctx context.Context, in ClientTransactionSync) (bool, error) {
	stale := false
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		sub := in.Subscription
		if sub.UserID == nil {
			return errors.New("client sync requires user id")
		}
		if in.RequireUnclaimed {
			var owner sql.NullString
			err := tx.QueryRowContext(ctx, "SELECT user_id FROM subscriptions WHERE original_transaction_id = ?", sub.OriginalTransactionID).Scan(&owner)
			if err != nil && !errors.Is(err, sql.ErrNoRows) {
				return err
			}
			if err == nil && owner.Valid && owner.String != "" && owner.String != *sub.UserID {
				return ErrSubscriptionOwnedByOther
			}
		}
		if in.SignedDateMs > 0 {
			var wm int64
			err := tx.QueryRowContext(ctx, "SELECT signed_date_ms FROM subscription_watermarks WHERE original_transaction_id = ?", sub.OriginalTransactionID).Scan(&wm)
			if err == nil && wm > 0 && in.SignedDateMs < wm {
				stale = true
				return nil
			}
			if err != nil && !errors.Is(err, sql.ErrNoRows) {
				return err
			}
		}
		if err := upsertSubscriptionWith(ctx, tx, sub); err != nil {
			return err
		}
		if in.SignedDateMs > 0 {
			if _, err := tx.ExecContext(ctx,
				`INSERT INTO subscription_watermarks (original_transaction_id, signed_date_ms) VALUES (?, ?)
				 ON CONFLICT(original_transaction_id) DO UPDATE SET
				   signed_date_ms = CASE WHEN excluded.signed_date_ms > subscription_watermarks.signed_date_ms
				     THEN excluded.signed_date_ms ELSE subscription_watermarks.signed_date_ms END`,
				sub.OriginalTransactionID, in.SignedDateMs); err != nil {
				return err
			}
		}
		if in.MarkTrial {
			if err := markTrialConsumedWith(ctx, tx, *sub.UserID, in.TrialPurchaseAt); err != nil {
				return err
			}
		}
		if err := recomputeEntitlementWith(ctx, tx, *sub.UserID); err != nil {
			return err
		}
		return appendAuditWith(ctx, tx, "client", "appstore.client_sync", sub.UserID, in.AuditDetail)
	})
	return stale, err
}

// IngestAppStoreNotification atomically deduplicates, guards stale signedDate, upserts subscription, recomputes entitlement, and audits (GO-08).
func (s *Store) IngestAppStoreNotification(ctx context.Context, in AppStoreNotificationTx) (AppStoreNotificationOutcome, error) {
	var out AppStoreNotificationOutcome
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		res, err := tx.ExecContext(ctx,
			"INSERT OR IGNORE INTO appstore_events (event_id, type, received_at, payload_hash) VALUES (?, ?, ?, ?)",
			in.EventID, in.NotificationType, in.At, in.PayloadHash)
		if err != nil {
			return err
		}
		if n, err := res.RowsAffected(); err != nil {
			return err
		} else if n == 0 {
			out.Duplicate = true
			return nil
		}
		if in.Subscription != nil {
			sub := *in.Subscription
			if in.SignedDateMs > 0 {
				var wm int64
				err := tx.QueryRowContext(ctx, "SELECT signed_date_ms FROM subscription_watermarks WHERE original_transaction_id = ?", sub.OriginalTransactionID).Scan(&wm)
				if err == nil && wm > 0 && in.SignedDateMs < wm {
					detail := "event=" + in.EventID + " stale_signed_date"
					out.Stale = true
					return appendAuditWith(ctx, tx, in.AuditActor, "appstore.stale_event", in.AuditSubject, &detail)
				}
				if err != nil && !errors.Is(err, sql.ErrNoRows) {
					return err
				}
			}
			if err := upsertSubscriptionWith(ctx, tx, sub); err != nil {
				return err
			}
			if in.SignedDateMs > 0 {
				if _, err := tx.ExecContext(ctx,
					`INSERT INTO subscription_watermarks (original_transaction_id, signed_date_ms) VALUES (?, ?)
					 ON CONFLICT(original_transaction_id) DO UPDATE SET
					   signed_date_ms = CASE WHEN excluded.signed_date_ms > subscription_watermarks.signed_date_ms
					     THEN excluded.signed_date_ms ELSE subscription_watermarks.signed_date_ms END`,
					sub.OriginalTransactionID, in.SignedDateMs); err != nil {
					return err
				}
			}
			if in.MarkTrial && sub.UserID != nil {
				if err := markTrialConsumedWith(ctx, tx, *sub.UserID, in.TrialPurchaseAt); err != nil {
					return err
				}
			}
			if sub.UserID != nil {
				if err := recomputeEntitlementWith(ctx, tx, *sub.UserID); err != nil {
					return err
				}
			}
		}
		if in.AuditAction != "" {
			return appendAuditWith(ctx, tx, in.AuditActor, in.AuditAction, in.AuditSubject, in.AuditDetail)
		}
		return nil
	})
	return out, err
}
