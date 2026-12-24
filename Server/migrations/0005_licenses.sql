-- 自建实例的许可证：Pro 自建授权闸门第一阶段的唯一载体。
--
-- licenses 是 entitlements 的下游物化，不是第二个事实源：签发只读 entitlements、绝不回写它；
-- entitlements 落回 free 时由通知侧吊销这里的行，方向只有一个。契约见
-- docs/account-and-subscription.md §11，取舍见 .agents/notes/implemented 的对应记录。
--
-- license_id 同时是许可证 JWS 载荷里的 lic：一行一份许可证，吊销的粒度到单台实例。
-- instance_id 是实例首次启动生成的随机串（不是域名：域名会换，实例标识不该跟着换）；
-- UNIQUE(user_id, instance_id) 让同一台实例重复签发是覆盖，而不是长出一堆行。
-- license_jws 存签名后原文：实例拿着它对官方做在线复核，官方不需要再签一次。
CREATE TABLE IF NOT EXISTS licenses (
  license_id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  instance_id TEXT NOT NULL,
  instance_label TEXT,
  tier TEXT NOT NULL,
  issued_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  status TEXT NOT NULL,
  revoked_at INTEGER,
  revoked_reason TEXT,
  last_checked_at INTEGER,
  license_jws TEXT NOT NULL,
  UNIQUE (user_id, instance_id)
);

CREATE INDEX IF NOT EXISTS idx_licenses_user ON licenses(user_id);
-- active 判据：吊销为空且 expires_at + 30 天宽限期还没过。上限 2 台的计数走这条索引。
CREATE INDEX IF NOT EXISTS idx_licenses_active ON licenses(user_id, revoked_at, expires_at);
