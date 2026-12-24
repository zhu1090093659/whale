package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

const (
	LegacyHostID          = ""
	PairingVaultHostLimit = 16
)

var ErrPairingVaultHostLimit = errors.New("pairing vault host limit reached")

type PairingVault struct {
	HostID, Ciphertext, Nonce, KeyID string
	UpdatedAt                        int64
}

// SavePairingVault upserts a per-host vault atomically while enforcing PairingVaultHostLimit.
func (s *Store) SavePairingVault(ctx context.Context, userID, hostID, ciphertext, nonce, keyID string) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		var rows, mine int
		if err := tx.QueryRowContext(ctx, "SELECT count(*), coalesce(sum(host_id = ?), 0) FROM pairing_vaults WHERE user_id = ?", hostID, userID).Scan(&rows, &mine); err != nil {
			return err
		}
		if mine == 0 && rows >= PairingVaultHostLimit {
			return ErrPairingVaultHostLimit
		}
		_, err := tx.ExecContext(ctx,
			`INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, ?, ?, ?, ?, ?)
			 ON CONFLICT(user_id, host_id) DO UPDATE SET
			   ciphertext = excluded.ciphertext, nonce = excluded.nonce, key_id = excluded.key_id, updated_at = excluded.updated_at`,
			userID, hostID, ciphertext, nonce, keyID, time.Now().Unix())
		return err
	})
}

func (s *Store) LoadPairingVault(ctx context.Context, userID, hostID string) (PairingVault, bool, error) {
	var v PairingVault
	err := s.db.QueryRowContext(ctx, "SELECT host_id, ciphertext, nonce, key_id, updated_at FROM pairing_vaults WHERE user_id = ? AND host_id = ?", userID, hostID).
		Scan(&v.HostID, &v.Ciphertext, &v.Nonce, &v.KeyID, &v.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return PairingVault{}, false, nil
	}
	return v, err == nil, err
}

func (s *Store) ListPairingVaults(ctx context.Context, userID string) ([]PairingVault, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT host_id, ciphertext, nonce, key_id, updated_at FROM pairing_vaults WHERE user_id = ? ORDER BY updated_at DESC, host_id ASC", userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	vaults := []PairingVault{}
	for rows.Next() {
		var v PairingVault
		if err := rows.Scan(&v.HostID, &v.Ciphertext, &v.Nonce, &v.KeyID, &v.UpdatedAt); err != nil {
			return nil, err
		}
		vaults = append(vaults, v)
	}
	return vaults, rows.Err()
}

func (s *Store) DeletePairingVault(ctx context.Context, userID, hostID string) error {
	_, err := s.db.ExecContext(ctx, "DELETE FROM pairing_vaults WHERE user_id = ? AND host_id = ?", userID, hostID)
	return err
}
