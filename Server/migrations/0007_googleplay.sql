-- Google Play Real-time Developer Notifications 事件去重表。
-- event_id 存 Pub/Sub message.messageId；type 存 subscriptionNotification.notificationType。
-- payload_hash 只存哈希，不存原始 purchaseToken 或报文。
CREATE TABLE IF NOT EXISTS googleplay_events (
  event_id TEXT PRIMARY KEY,
  type TEXT NOT NULL,
  received_at INTEGER NOT NULL,
  payload_hash TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_googleplay_events_received_at ON googleplay_events(received_at);
