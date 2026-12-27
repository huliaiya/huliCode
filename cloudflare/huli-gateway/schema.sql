-- huli 公益站账号网关 D1 表结构。
-- 时间字段均为毫秒级 Unix 时间戳；usage_daily.day 为北京时间日期（YYYY-MM-DD）。

CREATE TABLE IF NOT EXISTS accounts (
  id TEXT PRIMARY KEY,
  github_id INTEGER UNIQUE,
  email TEXT UNIQUE,
  display_name TEXT,
  avatar_url TEXT,
  provider TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

-- 只保存账号令牌的 SHA-256 哈希，明文令牌只在签发时返回给 App。
CREATE TABLE IF NOT EXISTS tokens (
  id TEXT PRIMARY KEY,
  account_id TEXT NOT NULL REFERENCES accounts(id),
  token_hash TEXT NOT NULL UNIQUE,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  revoked_at INTEGER,
  last_used_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_tokens_account_id ON tokens(account_id);

-- 只保存邮箱验证码的 SHA-256 哈希（email:code），含过期与尝试次数。
CREATE TABLE IF NOT EXISTS email_codes (
  id TEXT PRIMARY KEY,
  email TEXT NOT NULL,
  code_hash TEXT NOT NULL,
  request_ip TEXT,
  attempts INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  consumed_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_email_codes_email_created
  ON email_codes(email, created_at);
CREATE INDEX IF NOT EXISTS idx_email_codes_ip_created
  ON email_codes(request_ip, created_at);

-- 按账号、按北京时间自然日统计对话请求次数。
CREATE TABLE IF NOT EXISTS usage_daily (
  account_id TEXT NOT NULL REFERENCES accounts(id),
  day TEXT NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (account_id, day)
);
