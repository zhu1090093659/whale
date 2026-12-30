package relay

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync/atomic"
	"time"

	_ "github.com/lib/pq"
)

// Shared mode owns the lease and its directory together. Never mix a replica-local lease with a shared token.
const pgSchema = `
CREATE TABLE IF NOT EXISTS whale_rv_entries (
  host_id TEXT PRIMARY KEY, lease_id TEXT NOT NULL REFERENCES relay_leases(id) ON DELETE CASCADE,
  expires_ms BIGINT NOT NULL, payload BYTEA NOT NULL, digest BYTEA NOT NULL CHECK (octet_length(digest)=32)
 );
CREATE INDEX IF NOT EXISTS whale_rv_lease ON whale_rv_entries (lease_id);
CREATE INDEX IF NOT EXISTS whale_rv_expiry ON whale_rv_entries (expires_ms);
CREATE TABLE IF NOT EXISTS whale_rv_rates (
  bucket TEXT PRIMARY KEY, start_s BIGINT NOT NULL, used INTEGER NOT NULL CHECK (used>0)
 );
CREATE INDEX IF NOT EXISTS whale_rv_rate_start ON whale_rv_rates(start_s);`

type sharedDirectory struct {
	db     *sql.DB
	lastGC atomic.Int64
}

// The DSN is a secret. Only explicit loopback IPs may use a non-TLS connection.
func postgresURL(raw string) (string, error) {
	invalid := errors.New("共享数据库需要带库名的 PostgreSQL URL；远程必须使用 sslmode=verify-full")
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "postgres" && u.Scheme != "postgresql") || u.Hostname() == "" || len(u.Path) < 2 || strings.ContainsAny(u.Hostname(), ",/ ") || u.Fragment != "" {
		return "", invalid
	}
	q, err := url.ParseQuery(u.RawQuery)
	if err != nil {
		return "", invalid
	}
	for key, values := range q {
		if len(values) != 1 {
			return "", invalid
		}
		switch key {
		case "sslmode", "sslrootcert", "sslcert", "sslkey":
		default:
			return "", invalid
		}
	}
	ip, _ := netip.ParseAddr(u.Hostname())
	if q.Get("sslmode") != "verify-full" && !(q.Get("sslmode") == "disable" && ip.IsLoopback()) {
		return "", invalid
	}
	q.Set("connect_timeout", "5")
	q.Set("statement_timeout", "5000")
	q.Set("lock_timeout", "3000")
	u.RawQuery = q.Encode()
	return u.String(), nil
}

// OpenPostgresLeases initializes the shared schema under a migration lock. No fallback to a local store.
func OpenPostgresLeases(raw string) (*LeaseStore, error) {
	dsn, err := postgresURL(raw)
	if err != nil {
		return nil, err
	}
	db, err := sql.Open("postgres", dsn)
	if err != nil {
		return nil, errors.New("无法配置共享数据库")
	}
	db.SetMaxOpenConns(24)
	db.SetMaxIdleConns(6)
	db.SetConnMaxLifetime(15 * time.Minute)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err = initShared(ctx, db); err != nil {
		_ = db.Close()
		return nil, errors.New("无法启动共享目录，请检查 PostgreSQL 连接、TLS 与建表权限")
	}
	return &LeaseStore{db: db, shared: &sharedDirectory{db: db}}, nil
}

func initShared(ctx context.Context, db *sql.DB) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, "SELECT pg_advisory_xact_lock(937421, 1)"); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, strings.ReplaceAll(leaseSchema, "INTEGER", "BIGINT")+pgSchema); err != nil {
		return err
	}
	return tx.Commit()
}

// Row-level UPSERT makes admission linearizable across independent relay processes.
type pgQuery interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func sharedRate(ctx context.Context, q pgQuery, key string, limit int) (bool, time.Duration, error) {
	var count int
	var retry int64
	err := q.QueryRowContext(ctx, `WITH tick AS (SELECT floor(extract(epoch FROM statement_timestamp()))::bigint AS now_s)
INSERT INTO whale_rv_rates (bucket,start_s,used) SELECT $1, (now_s/$2)*$2, 1 FROM tick
ON CONFLICT(bucket) DO UPDATE SET
 used=CASE WHEN whale_rv_rates.start_s<excluded.start_s THEN 1 ELSE least(whale_rv_rates.used+1,$3+1) END,
 start_s=greatest(whale_rv_rates.start_s,excluded.start_s)
RETURNING used, greatest(1,start_s+$2-(SELECT now_s FROM tick))`, key, rateWindowSeconds, limit).Scan(&count, &retry)
	return count > limit, time.Duration(retry) * time.Second, err
}

func (p *sharedDirectory) spendIP(ctx context.Context, publish bool, key string, limit int) (bool, time.Duration, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if publish {
		key = "pub:" + key
	} else {
		key = "get:" + key
	}
	limited, retry, err := sharedRate(ctx, p.db, key, limit)
	if err == nil {
		now := time.Now().Unix() / rateWindowSeconds
		old := p.lastGC.Load()
		if old != now && p.lastGC.CompareAndSwap(old, now) {
			_, _ = p.db.ExecContext(ctx, `DELETE FROM whale_rv_rates WHERE start_s < extract(epoch FROM now())::bigint - 120`)
		}
	}
	return limited, retry, err
}

// Store exactly one verified host per transaction, not a process-wide snapshot copied over concurrent changes.
func (st *rendezvousStore) withEntry(ctx context.Context, host, leaseID, secret string, fn func(*rendezvousStore) (int, any)) (int, any) {
	if st.shared == nil {
		return st.transact(func() (int, any) { return fn(st) })
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	status, body, err := st.shared.transaction(ctx, st, host, leaseID, secret, fn)
	if err != nil {
		return http.StatusServiceUnavailable, errorBody("unavailable")
	}
	return status, body
}

func (p *sharedDirectory) transaction(ctx context.Context, base *rendezvousStore, host, leaseID, secret string, fn func(*rendezvousStore) (int, any)) (int, any, error) {
	tx, err := p.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return 0, nil, err
	}
	defer tx.Rollback()
	publishing := leaseID != ""
	if publishing {
		// Hold the lease through COMMIT so release cannot be followed by a stale publication.
		var hash string
		var live bool
		err = tx.QueryRowContext(ctx, `SELECT secret_sha256,released_at IS NULL AND claimed_at>=floor(extract(epoch FROM clock_timestamp()))::bigint-$2 FROM relay_leases WHERE id=$1 FOR SHARE`, leaseID, int64(ClaimTTL/time.Second)).Scan(&hash, &live)
		if err == sql.ErrNoRows || (err == nil && !secretMatches(hash, secret)) {
			return 403, errorBody(errorCodeAuthFailed), nil
		}
		if err != nil {
			return 0, nil, err
		}
		if !live {
			return 403, errorBody(errorCodeLeaseStale), nil
		}
	}
	// Host locks also cover a first insert, where FOR UPDATE alone would not lock a row.
	if _, err = tx.ExecContext(ctx, "SELECT pg_advisory_xact_lock(937422, hashtext($1))", host); err != nil {
		return 0, nil, err
	}
	var ms int64
	if err = tx.QueryRowContext(ctx, "SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint").Scan(&ms); err != nil {
		return 0, nil, err
	}
	view := newRendezvousStore(func() time.Time { return time.UnixMilli(ms) })
	var payload []byte
	var digest []byte
	var owner string
	var expiry int64
	err = tx.QueryRowContext(ctx, `SELECT d.payload,d.digest,d.lease_id,d.expires_ms FROM whale_rv_entries d JOIN relay_leases l ON l.id=d.lease_id
WHERE d.host_id=$1 AND d.expires_ms>$2 AND l.released_at IS NULL AND l.claimed_at >= $3`, host, ms, ms/1000-int64(ClaimTTL/time.Second)).Scan(&payload, &digest, &owner, &expiry)
	if err != nil && err != sql.ErrNoRows {
		return 0, nil, err
	}
	if err == nil {
		var e rendezvousEntrySnapshot
		sum := sha256.Sum256(payload)
		if len(digest) != 32 || sum != [32]byte(digest) || decodeStrictSnapshotJSON(payload, &e) != nil || e.LeaseID != owner || e.ExpiresAt != expiry {
			return 0, nil, errors.New("共享目录记录损坏")
		}
		snap := rendezvousSnapshot{Entries: map[string]rendezvousEntrySnapshot{host: e}}
		if err = view.restoreSnapshot(&snap, ms); err != nil {
			return 0, nil, err
		}
	}
	prior := view.entries[host]
	status, body := fn(view)
	// The existing handler decides whether authentication was sufficient to spend host budget.
	kind, limiter, limit := "get:", view.getHost, base.getHostLimit
	if publishing {
		kind, limiter, limit = "pub:", view.pubHost, base.pubHostLimit
	}
	if count, _ := limiter.peek("host:" + host); count > 0 {
		limited, retry, e := sharedRate(ctx, tx, kind+"host:"+host, limit)
		if e != nil {
			return 0, nil, e
		}
		if limited {
			status, body = rendezvousLimitResult(retry)
		}
	}
	if next := view.entries[host]; publishing && status == http.StatusOK && next != nil && next != prior {
		if prior == nil {
			if _, err = tx.ExecContext(ctx, "SELECT pg_advisory_xact_lock(937421, 2)"); err != nil {
				return 0, nil, err
			}
			if _, err = tx.ExecContext(ctx, "DELETE FROM whale_rv_entries WHERE expires_ms <= $1", ms); err != nil {
				return 0, nil, err
			}
			var count int
			if err = tx.QueryRowContext(ctx, "SELECT count(*) FROM whale_rv_entries").Scan(&count); err != nil {
				return 0, nil, err
			}
			if count >= base.maxEntries {
				status, body = 429, errorBody(errorCodeRateLimited)
			}
		}
		if status == http.StatusOK {
			b, e := json.Marshal(view.buildSnapshotLocked().Entries[host])
			if e != nil {
				return 0, nil, e
			}
			sum := sha256.Sum256(b)
			_, err = tx.ExecContext(ctx, `INSERT INTO whale_rv_entries(host_id,lease_id,expires_ms,payload,digest) VALUES($1,$2,$3,$4,$5)
ON CONFLICT(host_id) DO UPDATE SET lease_id=excluded.lease_id,expires_ms=excluded.expires_ms,payload=excluded.payload,digest=excluded.digest`, host, next.leaseID, next.expiresAt, b, sum[:])
			if err != nil {
				return 0, nil, err
			}
		}
	}
	return status, body, tx.Commit()
}
