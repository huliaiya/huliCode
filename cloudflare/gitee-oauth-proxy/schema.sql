-- Gitee 代换 Worker 的 D1 原子限流表（绑定名 DB）。
-- 绑了 D1 但未跑本文件时，Worker 会在首次限流时自动建表；仍建议部署前先执行：
--   npx wrangler d1 execute hulicode-gitee-oauth --remote --file=./schema.sql
-- key 只存 scope + 标识符（IP / code / refresh token）哈希，不落明文。
-- 过期行由 Worker 机会式清理（window_start 超过 2 小时删除），不只增不删。

CREATE TABLE IF NOT EXISTS rate_limits (
  key TEXT NOT NULL,
  window_start INTEGER NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (key, window_start)
);

CREATE INDEX IF NOT EXISTS idx_rate_limits_window_start
  ON rate_limits(window_start);

-- 本机秘密一次性意图：只存 intent_id/秘密/state 的 SHA-256 哈希，
-- 10 分钟过期、原子消费即删除；登记/清理时删过期行，全局未过期上限 10000。
CREATE TABLE IF NOT EXISTS oauth_intents (
  id_hash TEXT PRIMARY KEY,
  secret_hash TEXT NOT NULL,
  state_hash TEXT NOT NULL DEFAULT '',
  expires_at INTEGER NOT NULL,
  used INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_oauth_intents_expires_at
  ON oauth_intents(expires_at);
