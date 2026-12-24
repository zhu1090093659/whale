-- 统一身份第一阶段：identities 是「谁是谁」的唯一依据，一行一个外部身份。
--
-- (provider, subject) 唯一：subject 是提供方侧不可变的主体标识（Apple identityToken 的 sub、
-- GitHub 数值 id 的十进制串），provider 目前有 'apple' 与 'github'。一个 user 可以有多行，
-- 所以同一个账号能同时用两种登录方式进来；登录认人也只看这张表。
--
-- users.apple_sub 在本迁移里删掉：账号不再绑定「只有 Apple 一种来源」的假设，
-- 身份归属全部落在这张表上，避免同一事实有两个写入点。详见 Server/README「安全模型」。
CREATE TABLE IF NOT EXISTS identities (
  provider TEXT NOT NULL,
  subject TEXT NOT NULL,
  user_id TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (provider, subject)
);

CREATE INDEX IF NOT EXISTS idx_identities_user ON identities(user_id);

-- 回填：现有用户都是 Apple 来源，各自补一条 apple 身份，重建 users 前先把 sub 搬过来，
-- 之后从 Apple 入口进来照旧认回本人。
INSERT OR IGNORE INTO identities (provider, subject, user_id, created_at)
SELECT 'apple', apple_sub, id, created_at FROM users;

-- SQLite 改不掉列的约束，按官方做法整表重建；账号数据没有外键引用 users，直接搬运。
DROP TABLE IF EXISTS users_next;
CREATE TABLE users_next (
  id TEXT PRIMARY KEY,
  app_account_token TEXT NOT NULL UNIQUE,
  email TEXT,
  email_is_private INTEGER NOT NULL DEFAULT 0,
  display_name TEXT,
  created_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL,
  suspended INTEGER NOT NULL DEFAULT 0,
  deleted_at INTEGER
);

INSERT INTO users_next (id, app_account_token, email, email_is_private, display_name,
                        created_at, last_seen_at, suspended, deleted_at)
SELECT id, app_account_token, email, email_is_private, display_name,
       created_at, last_seen_at, suspended, deleted_at
FROM users;

DROP TABLE users;
ALTER TABLE users_next RENAME TO users;

CREATE INDEX IF NOT EXISTS idx_users_email ON users(email);
