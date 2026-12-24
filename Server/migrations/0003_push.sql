-- 推送中继的实现内部表，不属于 docs/account-and-subscription.md §4 的账号数据契约；
-- 端点的请求/响应与这两张表的关系见同文件 §10「推送中继」。
--
-- push_devices：一台手机一行，主键是 (user_id, fingerprint)。fingerprint 是该手机配对公钥
-- SPKI 的 sha256，所以「同一账号的同一台手机」只有一个投递地址；relayToken 作用域就是这一行。
CREATE TABLE IF NOT EXISTS push_devices (
  user_id TEXT NOT NULL,
  fingerprint TEXT NOT NULL,
  device_token TEXT NOT NULL,
  environment TEXT NOT NULL,
  bundle TEXT NOT NULL,
  platform TEXT NOT NULL,
  relay_issued_at INTEGER NOT NULL,
  relay_expires_at INTEGER NOT NULL,
  live_activities TEXT NOT NULL DEFAULT '[]',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (user_id, fingerprint)
);

CREATE INDEX IF NOT EXISTS idx_push_devices_token ON push_devices(device_token);
CREATE INDEX IF NOT EXISTS idx_push_devices_relay ON push_devices(user_id);

-- push_marks：去重与限流的时间戳标记（滑动窗口）。一条 bucket 一行，at 是上一次放行的
-- Unix 秒。超出的请求被丢弃，不排队、不补发。
CREATE TABLE IF NOT EXISTS push_marks (
  bucket TEXT PRIMARY KEY,
  at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_push_marks_at ON push_marks(at);
