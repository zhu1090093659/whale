package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

type User struct {
	ID, AppAccountToken string
	Email, DisplayName  *string
	EmailIsPrivate      int
	CreatedAt           int64
	LastSeenAt          int64
	Suspended           int
	DeletedAt           *int64
}

type Identity struct {
	Provider, Subject, UserID string
	CreatedAt                 int64
}

type Entitlement struct {
	UserID, Tier, Source       string
	ExpiresAt, TrialConsumedAt *int64
	UpdatedAt                  int64
}

type NewUser struct {
	Email          *string
	EmailIsPrivate bool
	DisplayName    *string
}

const (
	userColumns  = "id, app_account_token, email, email_is_private, display_name, created_at, last_seen_at, suspended, deleted_at"
	userColumnsU = "u.id, u.app_account_token, u.email, u.email_is_private, u.display_name, u.created_at, u.last_seen_at, u.suspended, u.deleted_at"
)

var (
	ErrIdentityTaken         = errors.New("identity already belongs to another user")
	ErrProviderAlreadyLinked = errors.New("provider already linked to user")
	ErrIdentityNotFound      = errors.New("identity not found")
	ErrLastIdentity          = errors.New("cannot unlink last identity")
)

func scanUser(row rowScanner) (User, error) {
	var u User
	var email, displayName sql.NullString
	var deletedAt sql.NullInt64
	if err := row.Scan(&u.ID, &u.AppAccountToken, &email, &u.EmailIsPrivate, &displayName, &u.CreatedAt, &u.LastSeenAt, &u.Suspended, &deletedAt); err != nil {
		return User{}, err
	}
	u.Email, u.DisplayName, u.DeletedAt = nullStr(email), nullStr(displayName), nullInt(deletedAt)
	return u, nil
}

func (s *Store) findUser(ctx context.Context, query string, args ...any) (User, bool, error) {
	u, err := scanUser(s.db.QueryRowContext(ctx, query, args...))
	if errors.Is(err, sql.ErrNoRows) {
		return User{}, false, nil
	}
	return u, err == nil, err
}

// InsertUser creates a user (app_account_token == id) with a free/none entitlement atomically.
func (s *Store) InsertUser(ctx context.Context, profile NewUser) (User, error) {
	id, err := newUUID()
	if err != nil {
		return User{}, err
	}
	at := time.Now().Unix()
	u := User{ID: id, AppAccountToken: id, Email: profile.Email, DisplayName: profile.DisplayName, CreatedAt: at, LastSeenAt: at}
	if profile.EmailIsPrivate {
		u.EmailIsPrivate = 1
	}
	err = s.withTx(ctx, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx,
			"INSERT INTO users (id, app_account_token, email, email_is_private, display_name, created_at, last_seen_at, suspended, deleted_at) VALUES (?, ?, ?, ?, ?, ?, ?, 0, NULL)",
			u.ID, u.AppAccountToken, nullableString(u.Email), u.EmailIsPrivate, nullableString(u.DisplayName), u.CreatedAt, u.LastSeenAt); err != nil {
			return err
		}
		_, err := tx.ExecContext(ctx, "INSERT INTO entitlements (user_id, tier, source, expires_at, trial_consumed_at, updated_at) VALUES (?, 'free', 'none', NULL, NULL, ?)", u.ID, at)
		return err
	})
	return u, err
}

func (s *Store) FindUserByID(ctx context.Context, id string) (User, bool, error) {
	return s.findUser(ctx, "SELECT "+userColumns+" FROM users WHERE id = ?", id)
}

func (s *Store) FindUserByIdentity(ctx context.Context, provider, subject string) (User, bool, error) {
	return s.findUser(ctx, "SELECT "+userColumnsU+" FROM identities i JOIN users u ON u.id = i.user_id WHERE i.provider = ? AND i.subject = ? AND u.deleted_at IS NULL", provider, subject)
}

func (s *Store) FindUserByEmail(ctx context.Context, email string) (User, bool, error) {
	return s.findUser(ctx, "SELECT "+userColumns+" FROM users WHERE email IS NOT NULL AND lower(email) = lower(?) AND deleted_at IS NULL", email)
}

func (s *Store) FindUserByAppAccountToken(ctx context.Context, token string) (User, bool, error) {
	return s.findUser(ctx, "SELECT "+userColumns+" FROM users WHERE app_account_token = ?", token)
}

func (s *Store) TouchUser(ctx context.Context, u User, email *string) (User, error) {
	at := time.Now().Unix()
	if _, err := s.db.ExecContext(ctx, "UPDATE users SET last_seen_at = ? WHERE id = ?", at, u.ID); err != nil {
		return User{}, err
	}
	u.LastSeenAt = at
	if u.Email == nil && email != nil {
		if _, err := s.db.ExecContext(ctx, "UPDATE users SET email = ? WHERE id = ?", *email, u.ID); err != nil {
			return User{}, err
		}
		u.Email = email
	}
	return u, nil
}

func (s *Store) FindIdentity(ctx context.Context, provider, subject string) (Identity, bool, error) {
	var id Identity
	err := s.db.QueryRowContext(ctx, "SELECT provider, subject, user_id, created_at FROM identities WHERE provider = ? AND subject = ?", provider, subject).
		Scan(&id.Provider, &id.Subject, &id.UserID, &id.CreatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Identity{}, false, nil
	}
	return id, err == nil, err
}

func (s *Store) ListIdentities(ctx context.Context, userID string) ([]Identity, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT provider, subject, user_id, created_at FROM identities WHERE user_id = ? ORDER BY created_at, provider", userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Identity
	for rows.Next() {
		var id Identity
		if err := rows.Scan(&id.Provider, &id.Subject, &id.UserID, &id.CreatedAt); err != nil {
			return nil, err
		}
		out = append(out, id)
	}
	return out, rows.Err()
}

// SaveIdentity upserts an identity atomically without hijacking another user's (provider, subject).
func (s *Store) SaveIdentity(ctx context.Context, provider, subject, userID string) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		var owner string
		err := tx.QueryRowContext(ctx, "SELECT user_id FROM identities WHERE provider = ? AND subject = ?", provider, subject).Scan(&owner)
		if err == nil {
			if owner != userID {
				return ErrIdentityTaken
			}
			_, err = tx.ExecContext(ctx, "UPDATE identities SET created_at = ? WHERE provider = ? AND subject = ? AND user_id = ?", time.Now().Unix(), provider, subject, userID)
			return err
		}
		if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		_, err = tx.ExecContext(ctx, "INSERT INTO identities (provider, subject, user_id, created_at) VALUES (?, ?, ?, ?)", provider, subject, userID, time.Now().Unix())
		return err
	})
}

// LinkIdentity binds (provider, subject) atomically, rejecting hijacks and duplicate providers per user.
func (s *Store) LinkIdentity(ctx context.Context, provider, subject, userID string) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		var owner string
		if err := tx.QueryRowContext(ctx, "SELECT user_id FROM identities WHERE provider = ? AND subject = ?", provider, subject).Scan(&owner); err == nil {
			if owner != userID {
				return ErrIdentityTaken
			}
			return nil
		} else if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		var existing string
		if err := tx.QueryRowContext(ctx, "SELECT subject FROM identities WHERE user_id = ? AND provider = ? LIMIT 1", userID, provider).Scan(&existing); err == nil && existing != subject {
			return ErrProviderAlreadyLinked
		} else if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		_, err := tx.ExecContext(ctx, "INSERT INTO identities (provider, subject, user_id, created_at) VALUES (?, ?, ?, ?)", provider, subject, userID, time.Now().Unix())
		return err
	})
}

// UnlinkIdentity atomically unlinks provider while preventing removal of the last identity.
func (s *Store) UnlinkIdentity(ctx context.Context, userID, provider string) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		var subject string
		if err := tx.QueryRowContext(ctx, "SELECT subject FROM identities WHERE user_id = ? AND provider = ? LIMIT 1", userID, provider).Scan(&subject); errors.Is(err, sql.ErrNoRows) {
			return ErrIdentityNotFound
		} else if err != nil {
			return err
		}
		res, err := tx.ExecContext(ctx,
			"DELETE FROM identities WHERE provider = ? AND subject = ? AND user_id = ? AND (SELECT count(*) FROM identities WHERE user_id = ?) > 1",
			provider, subject, userID, userID)
		if err != nil {
			return err
		}
		if n, err := res.RowsAffected(); err != nil {
			return err
		} else if n == 0 {
			return ErrLastIdentity
		}
		return nil
	})
}

func (s *Store) DeleteIdentity(ctx context.Context, provider, subject, userID string) error {
	_, err := s.db.ExecContext(ctx, "DELETE FROM identities WHERE provider = ? AND subject = ? AND user_id = ?", provider, subject, userID)
	return err
}

func (s *Store) LoadEntitlement(ctx context.Context, userID string) (Entitlement, bool, error) {
	return loadEntitlementWith(ctx, s.db, userID)
}

// PairingVaultStamp returns the most recent vault updated_at (ORDER BY updated_at DESC).
func (s *Store) PairingVaultStamp(ctx context.Context, userID string) (*int64, error) {
	var updatedAt int64
	err := s.db.QueryRowContext(ctx, "SELECT updated_at FROM pairing_vaults WHERE user_id = ? ORDER BY updated_at DESC LIMIT 1", userID).Scan(&updatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &updatedAt, nil
}

// DeleteAccount hard-deletes user rows, unlinks subscriptions, and writes an audit entry atomically.
func (s *Store) DeleteAccount(ctx context.Context, userID string) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		for _, stmt := range []string{
			"DELETE FROM identities WHERE user_id = ?",
			"DELETE FROM push_devices WHERE user_id = ?",
			"DELETE FROM pairing_vaults WHERE user_id = ?",
			"DELETE FROM sessions WHERE user_id = ?",
			"DELETE FROM entitlements WHERE user_id = ?",
			"DELETE FROM licenses WHERE user_id = ?",
			"UPDATE subscriptions SET user_id = NULL WHERE user_id = ?",
			"DELETE FROM users WHERE id = ?",
		} {
			if _, err := tx.ExecContext(ctx, stmt, userID); err != nil {
				return err
			}
		}
		detail := "hard delete"
		return appendAuditWith(ctx, tx, userID, "account.delete", &userID, &detail)
	})
}
