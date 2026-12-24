package store

import (
	"context"
	"fmt"
	"time"
)

func (s *Store) TakeRateLimit(ctx context.Context, bucket string, limit int, windowSeconds int64) (bool, error) {
	if windowSeconds <= 0 {
		return false, fmt.Errorf("rate limit window must be positive, got %d", windowSeconds)
	}
	windowStart := time.Now().Unix() / windowSeconds * windowSeconds
	var count int
	err := s.db.QueryRowContext(ctx,
		`INSERT INTO rate_limits (bucket, window_start, count) VALUES (?, ?, 1)
		 ON CONFLICT(bucket) DO UPDATE SET
		   count = CASE WHEN rate_limits.window_start = excluded.window_start THEN rate_limits.count + 1 ELSE 1 END,
		   window_start = excluded.window_start
		 RETURNING count`, bucket, windowStart).Scan(&count)
	return count <= limit, err
}

func (s *Store) PruneRateLimits(ctx context.Context) error {
	cutoff := time.Now().Unix() - 3600
	if _, err := s.db.ExecContext(ctx, "DELETE FROM rate_limits WHERE window_start < ?", cutoff); err != nil {
		return err
	}
	_, err := s.db.ExecContext(ctx, "DELETE FROM push_marks WHERE at < ?", cutoff)
	return err
}
