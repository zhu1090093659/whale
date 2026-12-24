package store

import "context"

func (s *Store) InsertAppStoreEvent(ctx context.Context, eventID, notificationType string, at int64, payloadHash string) (bool, error) {
	res, err := s.db.ExecContext(ctx,
		"INSERT OR IGNORE INTO appstore_events (event_id, type, received_at, payload_hash) VALUES (?, ?, ?, ?)",
		eventID, notificationType, at, payloadHash)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n > 0, err
}
