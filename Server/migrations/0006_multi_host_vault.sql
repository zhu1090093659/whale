-- 多主机配对 vault：从「每账号一条」改成「每账号每主机一条」，多主机跨机恢复的地基。
--
-- 旧表主键是 user_id，一条 upsert 就把上一次配对整体覆盖：存进第二台宿主的密文，
-- 第一台的就没了。新主键是 (user_id, host_id)：一台宿主一行，互不覆盖；host_id 是
-- 客户端生成的稳定串（契约 §6），空串是「没有主机维度」的旧客户端槽位，旧的
-- /v1/pairing/vault 两条路径继续读写它，老客户端一字不改照旧能用。
--
-- SQLite 改不了主键，按官方做法整表重建。重建只该执行一次，幂等由 schema_migrations
-- 账本保证而不是靠这段 SQL 自己可重入——与 0004 同一条理由，见 store.Migrate 的注释。
DROP TABLE IF EXISTS pairing_vaults_next;
CREATE TABLE pairing_vaults_next (
  user_id TEXT NOT NULL,
  host_id TEXT NOT NULL,
  ciphertext TEXT NOT NULL,
  nonce TEXT NOT NULL,
  key_id TEXT NOT NULL,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (user_id, host_id)
);

-- 旧行一律落到空 host_id：它们来自没有主机维度的那版客户端，语义等价于 hostId = ""。
-- 每账号最多 16 行的上限由 store.SavePairingVault 在事务里把关，不在表上加 CHECK：
-- 上限是业务策略，改它不该需要再一次整表重建。
INSERT INTO pairing_vaults_next (user_id, host_id, ciphertext, nonce, key_id, updated_at)
SELECT user_id, '', ciphertext, nonce, key_id, updated_at FROM pairing_vaults;

DROP TABLE pairing_vaults;
ALTER TABLE pairing_vaults_next RENAME TO pairing_vaults;
