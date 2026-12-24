package store

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/base64"
	"errors"
	"time"

	"dsh/accountservice/internal/netutil"
)

const (
	SessionTTL              = 30 * 86400
	SessionSlidingThreshold = 3600
)

type Session struct {
	TokenHash, UserID                string
	CreatedAt, LastSeenAt, ExpiresAt int64
	RevokedAt                        *int64
}

func (s *Store) CreateSession(ctx context.Context, userID string) (string, int64, error) {
	var raw [32]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", 0, err
	}
	token := base64.RawURLEncoding.EncodeToString(raw[:])
	at := time.Now().Unix()
	expiresAt := at + SessionTTL
	_, err := s.db.ExecContext(ctx,
		"INSERT INTO sessions (token_hash, user_id, created_at, last_seen_at, expires_at, revoked_at) VALUES (?, ?, ?, ?, ?, NULL)",
		netutil.SHA256Hex(token), userID, at, at, expiresAt)
	if err != nil {
		return "", 0, err
	}
	return token, expiresAt, nil
}

func (s *Store) FindSessionByToken(ctx context.Context, token string) (Session, bool, error) {
	var sess Session
	var revokedAt sql.NullInt64
	err := s.db.QueryRowContext(ctx,
		"SELECT token_hash, user_id, created_at, last_seen_at, expires_at, revoked_at FROM sessions WHERE token_hash = ?",
		netutil.SHA256Hex(token)).Scan(&sess.TokenHash, &sess.UserID, &sess.CreatedAt, &sess.LastSeenAt, &sess.ExpiresAt, &revokedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return Session{}, false, nil
	}
	if err != nil {
		return Session{}, false, err
	}
	sess.RevokedAt = nullInt(revokedAt)
	return sess, true, nil
}

func (s *Store) RevokeSession(ctx context.Context, tokenHash string) error {
	_, err := s.db.ExecContext(ctx, "UPDATE sessions SET revoked_at = ? WHERE token_hash = ?", time.Now().Unix(), tokenHash)
	return err
}

func (s *Store) TouchSessionWindow(ctx context.Context, tokenHash, userID string, at, expiresAt int64) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, "UPDATE sessions SET last_seen_at = ?, expires_at = ? WHERE token_hash = ?", at, expiresAt, tokenHash); err != nil {
			return err
		}
		_, err := tx.ExecContext(ctx, "UPDATE users SET last_seen_at = ? WHERE id = ?", at, userID)
		return err
	})
}
