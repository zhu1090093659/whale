package relay

import (
	"context"
	"database/sql"
	"fmt"
	"time"

	"dsh/accountservice/internal/netutil"
)

const (
	LeaseTTL = 90 * 24 * time.Hour
	ClaimTTL = 24 * time.Hour
)

const leaseSchema = `
CREATE TABLE IF NOT EXISTS relay_leases (
  id TEXT PRIMARY KEY,
  secret_sha256 TEXT NOT NULL,
  hostname TEXT NOT NULL,
  mode TEXT NOT NULL DEFAULT 'bridge',
  created_at INTEGER NOT NULL,
  claimed_at INTEGER NOT NULL,
  released_at INTEGER,
  plugin_version TEXT,
  stream_limit INTEGER NOT NULL DEFAULT 0,
  daily_bytes INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_relay_leases_claimed_at ON relay_leases(claimed_at);
`

var leaseColumns = []struct{ name, ddl string }{
	{"stream_limit", "ALTER TABLE relay_leases ADD COLUMN stream_limit INTEGER NOT NULL DEFAULT 0"},
	{"daily_bytes", "ALTER TABLE relay_leases ADD COLUMN daily_bytes INTEGER NOT NULL DEFAULT 0"},
}

const claimSQL = `
INSERT INTO relay_leases (id, secret_sha256, hostname, mode, created_at, claimed_at, released_at, plugin_version, stream_limit, daily_bytes)
VALUES ($1, $2, $3, 'bridge', $4, $5, NULL, $6, $7, $8)
ON CONFLICT(id) DO UPDATE SET
  hostname = excluded.hostname, plugin_version = excluded.plugin_version, claimed_at = excluded.claimed_at,
  released_at = NULL, stream_limit = excluded.stream_limit, daily_bytes = excluded.daily_bytes
WHERE relay_leases.secret_sha256 = excluded.secret_sha256
`

type Lease struct {
	ID, SecretSHA256, Hostname, Mode string
	CreatedAt, ClaimedAt             int64
	ReleasedAt                       *int64
	PluginVersion                    *string
	StreamLimit, DailyBytes          int64
}

func (l Lease) Quota() LeaseQuota {
	return LeaseQuota{StreamLimit: l.StreamLimit, DailyBytes: l.DailyBytes}
}

type LeaseStore struct {
	db     *sql.DB
	shared *sharedDirectory
}

func OpenLeases(path string) (*LeaseStore, error) {
	db, err := netutil.OpenSQLite(path)
	if err != nil {
		return nil, err
	}
	var private int
	if err := db.QueryRow("SELECT count(*) FROM sqlite_master WHERE name='standalone'").Scan(&private); err != nil || private != 0 {
		_ = db.Close()
		if err != nil {
			return nil, err
		}
		return nil, fmt.Errorf("个人实例不能作为托管中继数据库，请改用 --standalone 和专属目录")
	}
	if _, err := db.Exec(leaseSchema); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("prepare relay_leases: %w", err)
	}
	if err := ensureLeaseColumns(db); err != nil {
		_ = db.Close()
		return nil, err
	}
	return &LeaseStore{db: db}, nil
}

func ensureLeaseColumns(db *sql.DB) error {
	rows, err := db.Query("PRAGMA table_info(relay_leases)")
	if err != nil {
		return fmt.Errorf("read relay_leases columns: %w", err)
	}
	present := map[string]bool{}
	for rows.Next() {
		var pos, notNull, pk int
		var name, kind string
		var fallback sql.NullString
		if err := rows.Scan(&pos, &name, &kind, &notNull, &fallback, &pk); err != nil {
			_ = rows.Close()
			return fmt.Errorf("scan relay_leases columns: %w", err)
		}
		present[name] = true
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return fmt.Errorf("read relay_leases columns: %w", err)
	}
	_ = rows.Close()
	for _, col := range leaseColumns {
		if !present[col.name] {
			if _, err := db.Exec(col.ddl); err != nil {
				return fmt.Errorf("add relay_leases.%s: %w", col.name, err)
			}
		}
	}
	return nil
}

func (s *LeaseStore) Close() error { return s.db.Close() }

func (s *LeaseStore) Lookup(ctx context.Context, id string) (Lease, bool, error) {
	var l Lease
	var releasedAt sql.NullInt64
	var pluginVersion sql.NullString
	err := s.db.QueryRowContext(ctx,
		"SELECT id, secret_sha256, hostname, mode, created_at, claimed_at, released_at, plugin_version, stream_limit, daily_bytes FROM relay_leases WHERE id = $1", id).
		Scan(&l.ID, &l.SecretSHA256, &l.Hostname, &l.Mode, &l.CreatedAt, &l.ClaimedAt, &releasedAt, &pluginVersion, &l.StreamLimit, &l.DailyBytes)
	if err == sql.ErrNoRows {
		return Lease{}, false, nil
	}
	if err != nil {
		return Lease{}, false, fmt.Errorf("read lease %s: %w", id, err)
	}
	if releasedAt.Valid {
		v := releasedAt.Int64
		l.ReleasedAt = &v
	}
	if pluginVersion.Valid {
		v := pluginVersion.String
		l.PluginVersion = &v
	}
	return l, true, nil
}

func (s *LeaseStore) Claim(ctx context.Context, id, secretSHA256, hostname string, claimedAt int64, pluginVersion *string, quota LeaseQuota) (bool, error) {
	res, err := s.db.ExecContext(ctx, claimSQL, id, secretSHA256, hostname, claimedAt, claimedAt, pluginVersion, quota.StreamLimit, quota.DailyBytes)
	if err != nil {
		return false, fmt.Errorf("claim lease %s: %w", id, err)
	}
	n, err := res.RowsAffected()
	if err != nil {
		return false, fmt.Errorf("claim lease %s rows: %w", id, err)
	}
	return n == 1, nil
}

func (s *LeaseStore) Release(ctx context.Context, id string, releasedAt int64) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, "UPDATE relay_leases SET released_at = COALESCE(released_at, $1) WHERE id = $2", releasedAt, id); err != nil {
		return fmt.Errorf("release lease %s: %w", id, err)
	}
	if s.shared != nil {
		if _, err = tx.ExecContext(ctx, "DELETE FROM whale_rv_entries WHERE lease_id=$1", id); err != nil {
			return fmt.Errorf("revoke directory: %w", err)
		}
	}
	return tx.Commit()
}

func (s *LeaseStore) Prune(ctx context.Context, cutoff int64) (int64, error) {
	res, err := s.db.ExecContext(ctx, "DELETE FROM relay_leases WHERE claimed_at < $1", cutoff)
	if err != nil {
		return 0, fmt.Errorf("prune relay_leases: %w", err)
	}
	n, err := res.RowsAffected()
	if err != nil {
		return 0, fmt.Errorf("prune relay_leases rows: %w", err)
	}
	return n, nil
}
