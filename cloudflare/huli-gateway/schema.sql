-- huli 公益站账号网关 D1 表结构。
-- 时间字段均为毫秒级 Unix 时间戳；usage_daily.day 为北京时间日期（YYYY-MM-DD）。
--
-- 已有库迁移（部署新代码前先执行本文件；全部语句可重复执行）：
--   npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
-- 本文件对已有表只新增 rate_limits / bind_requests / account_bind_audit
-- 表与索引，不改已有列；双向绑定两步确认依赖后两张表，未迁移时绑定接口
-- 返回 503 bind_unavailable（fail-closed，不退回立即合并），登录不受影响。
-- usage_daily.tokens 是新增列，已有库还需单独执行一次（SQLite 不支持
-- ADD COLUMN IF NOT EXISTS，重复执行报 duplicate column 可忽略）：
--   npx wrangler d1 execute huli-gateway --remote \
--     --command "ALTER TABLE usage_daily ADD COLUMN tokens INTEGER NOT NULL DEFAULT 0;"
-- 未加此列前新代码自动退回只计请求次数的旧额度模式，不会报错，但 token 计费不生效。
-- email_codes.code_hash 改为 v2 加盐格式存于原字段（v2:<salt>:<hash>），无需改表；
-- 部署前已发出的旧码最长 10 分钟内仍可校验，之后自然过期。
-- 唯一部分索引 idx_email_codes_one_active 要求同邮箱至多一个未消费验证码；
-- 若已有库里存在同邮箱多个未消费码，建索引会失败，先执行：
--   UPDATE email_codes SET consumed_at = strftime('%s','now') * 1000
--    WHERE consumed_at IS NULL;
-- 再重跑本文件（会让当时未用的验证码失效，用户重新获取即可）。

-- accounts.github_id / email 为绑定关系：双向绑定两步确认（发起只落
-- bind_requests 待确认单，确认后才合并）；合并时被合并账号整行删除、
-- 用量相加封顶并入保留账号，审计写入 account_bind_audit；不提供解绑。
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
-- 新登录默认撤销该账号全部旧令牌（TOKEN_MAX_ACTIVE 可调保留数量）。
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
CREATE INDEX IF NOT EXISTS idx_tokens_account_active
  ON tokens(account_id, revoked_at, created_at);

-- 只保存邮箱验证码的加盐哈希：code_hash = v2:<随机盐hex>:sha256(pepper:盐:email:code)，
-- pepper 来自可选 secret EMAIL_CODE_PEPPER；含过期与尝试次数（原子条件更新）。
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
-- 同邮箱同时至多一个有效验证码（防并发发码产生多码并存、放大爆破面）。
CREATE UNIQUE INDEX IF NOT EXISTS idx_email_codes_one_active
  ON email_codes(email) WHERE consumed_at IS NULL;

-- 按账号、按北京时间自然日统计对话请求次数与 token 用量。
-- tokens 为预扣/结算后的净用量：请求先预扣（输入估算+输出上限），
-- 成功按上游 usage 结算差额，上游失败/超时退还。
CREATE TABLE IF NOT EXISTS usage_daily (
  account_id TEXT NOT NULL REFERENCES accounts(id),
  day TEXT NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  tokens INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (account_id, day)
);

-- 原子限流计数（固定窗口）：key 只存 scope + 标识符哈希，不落邮箱/IP 明文。
-- 用途：发码冷却/小时限额、验证与 GitHub 登录 IP 限流、注册 IP 日限额、/v1 分钟限流。
CREATE TABLE IF NOT EXISTS rate_limits (
  key TEXT NOT NULL,
  window_start INTEGER NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (key, window_start)
);

CREATE INDEX IF NOT EXISTS idx_rate_limits_window_start
  ON rate_limits(window_start);

-- 双向绑定待确认单：发起绑定只落此表并返回合并预览，确认后才合并；
-- 未确认/取消/过期（10 分钟）不改任何账号。kind=github 时 target_github_id
-- 为待绑 GitHub、target_display_name/avatar_url 为其资料快照（确认时补缺失
-- 资料用）；kind=email 时 target_email 为已用验证码验证的目标邮箱。
-- other_account_id 为目标身份已有的另一账号（需合并时非空）。
-- 不设 accounts 外键：合并删除被合并账号时不能被待确认单挡住，
-- 确认事务内会作废涉及被合并账号的其他待确认单。
CREATE TABLE IF NOT EXISTS bind_requests (
  id TEXT PRIMARY KEY,
  initiator_account_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  target_github_id INTEGER,
  target_email TEXT,
  other_account_id TEXT,
  target_display_name TEXT,
  target_avatar_url TEXT,
  status TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  confirmed_at INTEGER,
  keep_account_id TEXT
);

CREATE INDEX IF NOT EXISTS idx_bind_requests_initiator_status
  ON bind_requests(initiator_account_id, status);
CREATE INDEX IF NOT EXISTS idx_bind_requests_expires_at
  ON bind_requests(expires_at);

-- 绑定/合并审计：谁发起、保留谁（survivor）、合并谁（merged，纯绑定无
-- 对方账号时为空）、目标身份、两账号与合并后当日用量、确认时间。
-- 不记任何令牌/验证码；目标邮箱只记 SHA-256 哈希。bind_id 唯一防重复记账；
-- 不设 accounts 外键，被合并账号删除后审计仍保留。
CREATE TABLE IF NOT EXISTS account_bind_audit (
  id TEXT PRIMARY KEY,
  bind_id TEXT NOT NULL UNIQUE,
  kind TEXT NOT NULL,
  initiator_account_id TEXT NOT NULL,
  survivor_account_id TEXT NOT NULL,
  merged_account_id TEXT,
  target_github_id INTEGER,
  target_email_hash TEXT,
  initiator_count INTEGER NOT NULL DEFAULT 0,
  initiator_tokens INTEGER NOT NULL DEFAULT 0,
  other_count INTEGER NOT NULL DEFAULT 0,
  other_tokens INTEGER NOT NULL DEFAULT 0,
  merged_count INTEGER NOT NULL DEFAULT 0,
  merged_tokens INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_account_bind_audit_created_at
  ON account_bind_audit(created_at);
CREATE INDEX IF NOT EXISTS idx_account_bind_audit_survivor
  ON account_bind_audit(survivor_account_id, created_at);

-- ===== 已有库迁移（新库跳过；重复执行报错可忽略） =====
-- usage_daily 新增 tokens 列（新库上面的建表已包含此列）：
-- ALTER TABLE usage_daily ADD COLUMN tokens INTEGER NOT NULL DEFAULT 0;
