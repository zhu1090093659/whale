package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

type PushActivity struct {
	ActivityID string  `json:"activityId"`
	Token      string  `json:"token"`
	SessionID  *string `json:"sessionId,omitempty"`
}

type PushDevice struct {
	UserID, Fingerprint, DeviceToken string
	Environment, Bundle, Platform    string
	RelayIssuedAt, RelayExpiresAt    int64
	LiveActivities                   string
	CreatedAt, UpdatedAt             int64
}

type PushMark struct {
	Bucket     string
	GapSeconds int64
}

func (s *Store) LoadPushDevice(ctx context.Context, userID, fingerprint string) (PushDevice, bool, error) {
	var r PushDevice
	err := s.db.QueryRowContext(ctx,
		`SELECT user_id, fingerprint, device_token, environment, bundle, platform,
		        relay_issued_at, relay_expires_at, live_activities, created_at, updated_at
		 FROM push_devices WHERE user_id = ? AND fingerprint = ?`, userID, fingerprint).
		Scan(&r.UserID, &r.Fingerprint, &r.DeviceToken, &r.Environment, &r.Bundle, &r.Platform,
			&r.RelayIssuedAt, &r.RelayExpiresAt, &r.LiveActivities, &r.CreatedAt, &r.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return PushDevice{}, false, nil
	}
	return r, err == nil, err
}

func (s *Store) SavePushDevice(ctx context.Context, r PushDevice) error {
	return s.withTx(ctx, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx,
			"DELETE FROM push_devices WHERE device_token = ? AND NOT (user_id = ? AND fingerprint = ?)",
			r.DeviceToken, r.UserID, r.Fingerprint); err != nil {
			return err
		}
		_, err := tx.ExecContext(ctx,
			`INSERT INTO push_devices (user_id, fingerprint, device_token, environment, bundle, platform,
			                           relay_issued_at, relay_expires_at, live_activities, created_at, updated_at)
			 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			 ON CONFLICT(user_id, fingerprint) DO UPDATE SET
			   device_token = excluded.device_token, environment = excluded.environment, bundle = excluded.bundle,
			   platform = excluded.platform, relay_issued_at = excluded.relay_issued_at,
			   relay_expires_at = excluded.relay_expires_at, live_activities = excluded.live_activities,
			   updated_at = excluded.updated_at`,
			r.UserID, r.Fingerprint, r.DeviceToken, r.Environment, r.Bundle, r.Platform,
			r.RelayIssuedAt, r.RelayExpiresAt, r.LiveActivities, r.CreatedAt, r.UpdatedAt)
		return err
	})
}

func (s *Store) DeletePushDevice(ctx context.Context, userID, fingerprint string) error {
	_, err := s.db.ExecContext(ctx, "DELETE FROM push_devices WHERE user_id = ? AND fingerprint = ?", userID, fingerprint)
	return err
}

func (s *Store) DeletePushDeviceByToken(ctx context.Context, userID, token string) (int64, error) {
	res, err := s.db.ExecContext(ctx, "DELETE FROM push_devices WHERE user_id = ? AND device_token = ?", userID, token)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

func ParsePushActivities(raw string) []PushActivity {
	var parsed []PushActivity
	if raw == "" || json.Unmarshal([]byte(raw), &parsed) != nil || parsed == nil {
		return []PushActivity{}
	}
	kept := make([]PushActivity, 0, len(parsed))
	for _, item := range parsed {
		if item.ActivityID != "" && item.Token != "" {
			kept = append(kept, item)
		}
	}
	return kept
}

func EncodePushActivities(activities []PushActivity) (string, error) {
	if activities == nil {
		activities = []PushActivity{}
	}
	encoded, err := json.Marshal(activities)
	return string(encoded), err
}

func (s *Store) RetirePushActivity(ctx context.Context, userID, fingerprint, activityID, token string) (bool, error) {
	removed := false
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		var raw string
		if err := tx.QueryRowContext(ctx, "SELECT live_activities FROM push_devices WHERE user_id = ? AND fingerprint = ?", userID, fingerprint).Scan(&raw); errors.Is(err, sql.ErrNoRows) {
			return nil
		} else if err != nil {
			return err
		}
		activities := ParsePushActivities(raw)
		kept := make([]PushActivity, 0, len(activities))
		for _, item := range activities {
			if item.ActivityID == activityID && item.Token == token {
				removed = true
				continue
			}
			kept = append(kept, item)
		}
		if !removed {
			return nil
		}
		encoded, err := EncodePushActivities(kept)
		if err != nil {
			return err
		}
		_, err = tx.ExecContext(ctx, "UPDATE push_devices SET live_activities = ?, updated_at = ? WHERE user_id = ? AND fingerprint = ?",
			encoded, time.Now().Unix(), userID, fingerprint)
		return err
	})
	return removed && err == nil, err
}

func pushMarksClearWith(ctx context.Context, db sqlExecQuerier, marks []PushMark, at int64) (bool, error) {
	if len(marks) == 0 {
		return true, nil
	}
	args := make([]any, len(marks))
	for i, m := range marks {
		args[i] = m.Bucket
	}
	ph := strings.TrimSuffix(strings.Repeat("?, ", len(marks)), ", ")
	rows, err := db.QueryContext(ctx, "SELECT bucket, at FROM push_marks WHERE bucket IN ("+ph+")", args...)
	if err != nil {
		return false, err
	}
	defer rows.Close()
	lastAt := map[string]int64{}
	for rows.Next() {
		var bucket string
		var stamp int64
		if err := rows.Scan(&bucket, &stamp); err != nil {
			return false, err
		}
		lastAt[bucket] = stamp
	}
	if err := rows.Err(); err != nil {
		return false, err
	}
	for _, m := range marks {
		if prev, ok := lastAt[m.Bucket]; ok && at-prev < m.GapSeconds {
			return false, nil
		}
	}
	return true, nil
}

func recordPushMarksWith(ctx context.Context, db sqlExecQuerier, marks []PushMark, at int64) error {
	for _, m := range marks {
		if _, err := db.ExecContext(ctx,
			"INSERT INTO push_marks (bucket, at) VALUES (?, ?) ON CONFLICT(bucket) DO UPDATE SET at = excluded.at",
			m.Bucket, at); err != nil {
			return err
		}
	}
	return nil
}

var errPushSlotDenied = errors.New("push slot denied")

// ClaimPushSlot atomically checks dedup marks, increments minute quota, and records marks (GO-12).
func (s *Store) ClaimPushSlot(ctx context.Context, marks []PushMark, minuteBucket string, minuteLimit int, minuteWindowSeconds int64) (bool, error) {
	at := time.Now().Unix()
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		clear, err := pushMarksClearWith(ctx, tx, marks, at)
		if err != nil {
			return err
		}
		if !clear {
			return errPushSlotDenied
		}
		if minuteWindowSeconds > 0 && minuteBucket != "" {
			windowStart := at / minuteWindowSeconds * minuteWindowSeconds
			var count int
			if err := tx.QueryRowContext(ctx,
				`INSERT INTO rate_limits (bucket, window_start, count) VALUES (?, ?, 1)
				 ON CONFLICT(bucket) DO UPDATE SET
				   count = CASE WHEN rate_limits.window_start = excluded.window_start THEN rate_limits.count + 1 ELSE 1 END,
				   window_start = excluded.window_start
				 RETURNING count`,
				minuteBucket, windowStart).Scan(&count); err != nil {
				return err
			}
			if count > minuteLimit {
				return errPushSlotDenied
			}
		}
		return recordPushMarksWith(ctx, tx, marks, at)
	})
	if errors.Is(err, errPushSlotDenied) {
		return false, nil
	}
	return err == nil, err
}

func (s *Store) PushMarksClear(ctx context.Context, marks []PushMark) (bool, error) {
	return pushMarksClearWith(ctx, s.db, marks, time.Now().Unix())
}

func (s *Store) RecordPushMarks(ctx context.Context, marks []PushMark) error {
	if len(marks) == 0 {
		return nil
	}
	at := time.Now().Unix()
	return s.withTx(ctx, func(tx *sql.Tx) error { return recordPushMarksWith(ctx, tx, marks, at) })
}
