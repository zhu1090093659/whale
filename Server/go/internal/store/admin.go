package store

import (
	"context"
	"database/sql"
	"strings"
	"time"
)

type AdminUserRow struct {
	User
	Tier, Source                          *string
	ExpiresAt, TrialConsumedAt, UpdatedAt *int64
	Identities                            []Identity
}

const adminUserFilter = `
 WHERE u.deleted_at IS NULL
   AND (? = '' OR u.email LIKE ? OR u.app_account_token LIKE ? OR u.id LIKE ?
        OR EXISTS (SELECT 1 FROM identities i WHERE i.user_id = u.id AND (i.subject LIKE ? OR i.provider LIKE ?)))`

func (s *Store) CountUsersForAdmin(ctx context.Context, query string) (int, error) {
	trimmed := strings.TrimSpace(query)
	like := "%" + trimmed + "%"
	var total int
	err := s.db.QueryRowContext(ctx, "SELECT count(*) FROM users u"+adminUserFilter, trimmed, like, like, like, like, like).Scan(&total)
	return total, err
}

func (s *Store) ListUsersForAdmin(ctx context.Context, query string, limit, offset int) ([]AdminUserRow, error) {
	trimmed := strings.TrimSpace(query)
	like := "%" + trimmed + "%"
	rows, err := s.db.QueryContext(ctx,
		"SELECT "+userColumnsU+", e.tier, e.source, e.expires_at, e.trial_consumed_at, e.updated_at FROM users u LEFT JOIN entitlements e ON e.user_id = u.id"+
			adminUserFilter+" ORDER BY u.created_at DESC LIMIT ? OFFSET ?",
		trimmed, like, like, like, like, like, limit, offset)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]AdminUserRow, 0, 16)
	for rows.Next() {
		var r AdminUserRow
		var email, displayName, tier, source sql.NullString
		var deletedAt, expiresAt, trialConsumedAt, updatedAt sql.NullInt64
		if err := rows.Scan(&r.ID, &r.AppAccountToken, &email, &r.EmailIsPrivate, &displayName,
			&r.CreatedAt, &r.LastSeenAt, &r.Suspended, &deletedAt,
			&tier, &source, &expiresAt, &trialConsumedAt, &updatedAt); err != nil {
			return nil, err
		}
		r.Email, r.DisplayName, r.DeletedAt = nullStr(email), nullStr(displayName), nullInt(deletedAt)
		r.Tier, r.Source = nullStr(tier), nullStr(source)
		r.ExpiresAt, r.TrialConsumedAt, r.UpdatedAt = nullInt(expiresAt), nullInt(trialConsumedAt), nullInt(updatedAt)
		out = append(out, r)
	}
	if err := rows.Err(); err != nil || len(out) == 0 {
		return out, err
	}
	args := make([]any, len(out))
	for i, r := range out {
		args[i] = r.ID
	}
	ph := strings.TrimSuffix(strings.Repeat("?, ", len(out)), ", ")
	idRows, err := s.db.QueryContext(ctx, "SELECT user_id, provider, subject, created_at FROM identities WHERE user_id IN ("+ph+") ORDER BY created_at, provider", args...)
	if err != nil {
		return nil, err
	}
	defer idRows.Close()
	byUser := map[string][]Identity{}
	for idRows.Next() {
		var id Identity
		if err := idRows.Scan(&id.UserID, &id.Provider, &id.Subject, &id.CreatedAt); err != nil {
			return nil, err
		}
		byUser[id.UserID] = append(byUser[id.UserID], id)
	}
	if err := idRows.Err(); err != nil {
		return nil, err
	}
	for i := range out {
		out[i].Identities = byUser[out[i].ID]
	}
	return out, nil
}

func (s *Store) SetAdminTier(ctx context.Context, userID, tier, actor string) error {
	if _, err := s.db.ExecContext(ctx,
		`INSERT INTO entitlements (user_id, tier, source, expires_at, trial_consumed_at, updated_at)
		 VALUES (?, ?, ?, NULL, NULL, ?)
		 ON CONFLICT(user_id) DO UPDATE SET tier = excluded.tier, source = excluded.source, expires_at = NULL, updated_at = excluded.updated_at`,
		userID, tier, sourceAdmin, time.Now().Unix()); err != nil {
		return err
	}
	detail := "tier=" + tier
	return s.AppendAudit(ctx, actor, "admin.set_tier", &userID, &detail)
}

func (s *Store) SetSuspended(ctx context.Context, userID string, suspended bool, actor string) error {
	flag, action := 0, "admin.resume"
	if suspended {
		flag, action = 1, "admin.suspend"
	}
	if _, err := s.db.ExecContext(ctx, "UPDATE users SET suspended = ? WHERE id = ?", flag, userID); err != nil {
		return err
	}
	if suspended {
		if _, err := s.db.ExecContext(ctx, "UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", time.Now().Unix(), userID); err != nil {
			return err
		}
	}
	return s.AppendAudit(ctx, actor, action, &userID, nil)
}
