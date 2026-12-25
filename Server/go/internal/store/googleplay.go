package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

const (
	GooglePlayEnvironment      = "googleplay"
	GooglePlayOriginalTxPrefix = "play:"
)

// GooglePlayOriginalTxID 复用 subscriptions 主键存 purchaseToken 绑定（play: 前缀区分 App Store）。
func GooglePlayOriginalTxID(purchaseToken string) string {
	return GooglePlayOriginalTxPrefix + purchaseToken
}

// TierForGooglePlayProduct 将 Google Play productId 映射到 plus/pro。
func TierForGooglePlayProduct(plusID, proID, productID string) (string, bool) {
	if plusID == "" {
		plusID = "package.plus.monthly"
	}
	if proID == "" {
		proID = "package.pro.monthly"
	}
	switch productID {
	case plusID:
		return tierPlus, true
	case proID:
		return tierPro, true
	default:
		return "", false
	}
}

func (s *Store) GetSubscription(ctx context.Context, origTxID string) (Subscription, bool, error) {
	var row Subscription
	var owner sql.NullString
	var expiresAt, autoRenew sql.NullInt64
	err := s.db.QueryRowContext(ctx,
		"SELECT original_transaction_id, user_id, product_id, tier, status, environment, expires_at, auto_renew, updated_at FROM subscriptions WHERE original_transaction_id = ?",
		origTxID).Scan(&row.OriginalTransactionID, &owner, &row.ProductID, &row.Tier, &row.Status, &row.Environment, &expiresAt, &autoRenew, &row.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Subscription{}, false, nil
	}
	if err != nil {
		return Subscription{}, false, err
	}
	row.UserID, row.ExpiresAt, row.AutoRenew = nullStr(owner), nullInt(expiresAt), nullInt(autoRenew)
	return row, true, nil
}

// GooglePlayEventTx 描述一次 Google Play 同步或通知落库：去重、水位、订阅更新、trial、recompute、audit 同一事务。
type GooglePlayEventTx struct {
	EventID, Type, PayloadHash string
	At                         int64
	Subscription               *Subscription
	RequireUnclaimed           bool
	EventTimeMs                int64
	MarkTrial                  bool
	TrialPurchaseAt            int64
	AuditActor, AuditAction    string
	AuditSubject, AuditDetail  *string
}

type GooglePlayEventOutcome struct {
	Duplicate, Stale bool
}

// ApplyGooglePlayEvent atomically deduplicates messageId, guards eventTime watermark, upserts subscription,
// marks trial, recomputes entitlement, and writes audit. EventID == "" skips googleplay_events (client sync).
func (s *Store) ApplyGooglePlayEvent(ctx context.Context, in GooglePlayEventTx) (GooglePlayEventOutcome, error) {
	var out GooglePlayEventOutcome
	actor := in.AuditActor
	if actor == "" {
		actor = "googleplay"
	}
	at := in.At
	if at <= 0 {
		at = time.Now().Unix()
	}
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		if in.EventID != "" {
			res, err := tx.ExecContext(ctx,
				"INSERT OR IGNORE INTO googleplay_events (event_id, type, received_at, payload_hash) VALUES (?, ?, ?, ?)",
				in.EventID, in.Type, at, in.PayloadHash)
			if err != nil {
				return err
			}
			if n, err := res.RowsAffected(); err != nil {
				return err
			} else if n == 0 {
				out.Duplicate = true
				return nil
			}
		}

		if in.Subscription != nil {
			sub := *in.Subscription
			if sub.UserID == nil || *sub.UserID == "" {
				return errors.New("googleplay subscription update requires user id")
			}
			var prevOwner sql.NullString
			err := tx.QueryRowContext(ctx, "SELECT user_id FROM subscriptions WHERE original_transaction_id = ?", sub.OriginalTransactionID).Scan(&prevOwner)
			if err != nil && !errors.Is(err, sql.ErrNoRows) {
				return err
			}
			if err == nil && prevOwner.Valid && prevOwner.String != "" && prevOwner.String != *sub.UserID {
				return ErrSubscriptionOwnedByOther
			}

			if in.EventTimeMs > 0 {
				var wm int64
				err := tx.QueryRowContext(ctx, "SELECT signed_date_ms FROM subscription_watermarks WHERE original_transaction_id = ?", sub.OriginalTransactionID).Scan(&wm)
				if err != nil && !errors.Is(err, sql.ErrNoRows) {
					return err
				}
				if err == nil && wm > 0 && in.EventTimeMs < wm {
					out.Stale = true
					detail := "stale eventTimeMillis"
					if in.EventID != "" {
						detail = "event=" + in.EventID + " stale_event_time"
					}
					return appendAuditWith(ctx, tx, actor, "googleplay.stale_event", in.AuditSubject, &detail)
				}
			}

			if err := upsertSubscriptionWith(ctx, tx, sub); err != nil {
				return err
			}
			if in.EventTimeMs > 0 {
				if _, err := tx.ExecContext(ctx,
					`INSERT INTO subscription_watermarks (original_transaction_id, signed_date_ms) VALUES (?, ?)
					 ON CONFLICT(original_transaction_id) DO UPDATE SET
					   signed_date_ms = CASE WHEN excluded.signed_date_ms > subscription_watermarks.signed_date_ms
					     THEN excluded.signed_date_ms ELSE subscription_watermarks.signed_date_ms END`,
					sub.OriginalTransactionID, in.EventTimeMs); err != nil {
					return err
				}
			}
			if in.MarkTrial {
				trialAt := in.TrialPurchaseAt
				if trialAt <= 0 {
					trialAt = at
				}
				if err := markTrialConsumedWith(ctx, tx, *sub.UserID, trialAt); err != nil {
					return err
				}
			}
			if err := recomputeEntitlementWith(ctx, tx, *sub.UserID); err != nil {
				return err
			}
			if prevOwner.Valid && prevOwner.String != "" && prevOwner.String != *sub.UserID {
				if err := recomputeEntitlementWith(ctx, tx, prevOwner.String); err != nil {
					return err
				}
			}
		}

		if in.AuditAction != "" {
			return appendAuditWith(ctx, tx, actor, in.AuditAction, in.AuditSubject, in.AuditDetail)
		}
		return nil
	})
	return out, err
}
