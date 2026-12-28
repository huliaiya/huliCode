-- huli 公益站账号网关 D1 表结构。
-- 时间字段均为毫秒级 Unix 时间戳；usage_daily.day 为北京时间日期（YYYY-MM-DD）。
--
-- 已有库迁移顺序（部署新代码前完成；新代码迁移未完成时 fail-closed 503，
-- /health 暴露 migrations 状态，ok=true 才部署/放量）：
--   0. 先备份并跑存量审计：wrangler d1 export 备份后执行
--      audit-legacy-accounts.sql，处理 github_id+email 双绑可疑行与
--      规范化邮箱重复行（旧版未验证邮箱合并的污染关系不会被新代码修正）。
--   1. 补列（SQLite 不支持 ADD COLUMN IF NOT EXISTS，重复执行报
--      duplicate column 可忽略）：
--        ALTER TABLE usage_daily ADD COLUMN tokens INTEGER NOT NULL DEFAULT 0;
--        ALTER TABLE accounts ADD COLUMN email_canonical TEXT;
--        ALTER TABLE bind_requests ADD COLUMN confirm_nonce TEXT;
--        ALTER TABLE email_codes ADD COLUMN purpose TEXT NOT NULL DEFAULT 'login';
--        ALTER TABLE email_codes ADD COLUMN consumed_request_hash TEXT;
--      consumed_request_hash 是新代码必填列（验码幂等重放凭据哈希）：
--      存量库漏补且 ALLOW_AUTO_MIGRATION=false（默认）时，部署后
--      业务接口全站 503 migration_required，直到手动补列。SQLite
--      无 ADD COLUMN IF NOT EXISTS，重复执行报 duplicate column
--      可忽略；补列后 /health 约 1 秒内恢复（未就绪缓存短）。
--      bind_requests / email_codes 表还不存在时跳过对应条，schema.sql
--      建表已含该列。purpose 列补上后还须换唯一索引（旧索引只按 email，
--      登录码与绑邮箱码会互相失效）：
--        DROP INDEX IF EXISTS idx_email_codes_one_active;
--      再执行本文件重建 (email, purpose) 唯一索引；部署前已发出的
--      绑邮箱码会被标成 login 而失效（最长 10 分钟，用户重新获取）。
--   2. 回填 email_canonical（文件末尾注释里的 UPDATE；先处理审计查出的
--      规范化重复，否则唯一索引建不上/回填后仍多开）。
--   3. 执行本文件建新表与索引（唯一索引在文件末尾，失败不中断建表）：
--        npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
--      唯一部分索引 idx_email_codes_one_active 要求同邮箱同 purpose
--      至多一个未消费验证码；若建索引失败，先执行：
--        UPDATE email_codes SET consumed_at = strftime('%s','now') * 1000
--         WHERE consumed_at IS NULL;
--      再重跑本文件（当时未用的验证码失效，用户重新获取即可）。
--   4. 设置 EMAIL_CODE_PEPPER（至少 32 位高熵随机串，弱 pepper
--      /health 不放量、业务 503）与 GITHUB_OAUTH_CLIENT_SECRET
--      两个 secret（后者缺失时 GitHub 登录 fail-closed、/health
--      ok=false）、显式填写 ALLOWED_MODELS，后台表（本文件下半）
--      必须建齐（表缺失时开关 fail-closed 关闭），部署后 curl
--      /health 确认 ok=true 且 email_canonical_missing=0、
--      admin_settings_ready=true、admin_password_hash_legacy_override
--      =false，再自己 GitHub 登录一次确认不误杀。
-- email_codes.code_hash 为 v2 加盐格式存于原字段（v2:<salt>:<hash>），无需改表；
-- 部署前已发出的旧码最长 10 分钟内仍可校验，之后自然过期。

-- accounts.github_id / email 为绑定关系：双向绑定两步确认（发起只落
-- bind_requests 待确认单，确认后才合并）；合并时被合并账号整行删除、
-- 用量相加不封顶并入保留账号，审计写入 account_bind_audit；不提供解绑。
CREATE TABLE IF NOT EXISTS accounts (
  id TEXT PRIMARY KEY,
  github_id INTEGER UNIQUE,
  email TEXT UNIQUE,
  -- 规范化邮箱（已知子地址域名剥 +tag、Gmail 点号剥离、域名尾点剥离后）：
-- 身份去重唯一键，索引在文件末尾。
  email_canonical TEXT,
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
-- pepper 来自必填 secret EMAIL_CODE_PEPPER（未设业务 503）；含过期与尝试次数（原子条件更新）。
CREATE TABLE IF NOT EXISTS email_codes (
  id TEXT PRIMARY KEY,
  email TEXT NOT NULL,
  -- 用途隔离：login（登录）/ bind（绑邮箱），两池互不失效、各自一个有效码。
  purpose TEXT NOT NULL DEFAULT 'login',
  code_hash TEXT NOT NULL,
  request_ip TEXT,
  attempts INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  consumed_at INTEGER,
  -- 验码幂等重放凭据哈希（request_id）：响应丢失同请求重试重新签发。
  consumed_request_hash TEXT
);

CREATE INDEX IF NOT EXISTS idx_email_codes_email_created
  ON email_codes(email, created_at);
CREATE INDEX IF NOT EXISTS idx_email_codes_ip_created
  ON email_codes(request_ip, created_at);
-- 按账号、按北京时间自然日统计对话请求次数与 token 用量。
-- tokens 为预扣/结算后的净用量：请求先预扣（输入估算+输出上限），成功按
-- 上游 usage 结算（超日限额部分逐日摊入未来行债务、单日封顶）；上游已
-- 接受后失败/超时扣次数+输入估算，明确 4xx 才全额退还。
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
  keep_account_id TEXT,
  -- 确认抢占随机 nonce：同毫秒并发双确认只有一个能抢占，守卫不靠时间戳。
  confirm_nonce TEXT
);

CREATE INDEX IF NOT EXISTS idx_bind_requests_initiator_status
  ON bind_requests(initiator_account_id, status);
CREATE INDEX IF NOT EXISTS idx_bind_requests_expires_at
  ON bind_requests(expires_at);

-- 绑定/合并审计：谁发起、保留谁（survivor）、合并谁（merged，纯绑定无
-- 对方账号时为空）、目标身份、两账号与合并后当日用量、确认时间。
-- 不记任何令牌/验证码；目标邮箱只记加 pepper 的 SHA-256 哈希。bind_id 唯一防重复记账；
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

-- 全站日预算熔断：按北京时间自然日统计全站对话次数与 token（预扣/结算
-- 与账号额度同步增减），多开账号也烧不过全站上限。
CREATE TABLE IF NOT EXISTS global_usage_daily (
  day TEXT PRIMARY KEY,
  count INTEGER NOT NULL DEFAULT 0,
  tokens INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL
);

-- 在途对话并发槽位：单账号/全站并发上限原子抢占，带过期自动释放。
CREATE TABLE IF NOT EXISTS chat_in_flight (
  id TEXT PRIMARY KEY,
  account_id TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_chat_in_flight_account_expires
  ON chat_in_flight(account_id, expires_at);
CREATE INDEX IF NOT EXISTS idx_chat_in_flight_expires
  ON chat_in_flight(expires_at);

-- ===== 管理后台表（部署前必须建齐） =====
-- 不进代码 REQUIRED_TABLES，但在 ALLOW_AUTO_MIGRATION=false
-- （默认）时表缺失会让设置 hard degraded：注册/模型/对话开关
-- fail-closed 关闭、停用判定 503、/health 不放量，绝不回退 env
-- 重新开放。存量设置值损坏同样 fail-closed。启用后台还需按
-- README「管理后台」设置 secret（哈希/会话 secret 只走 secret）。

-- 后台设置覆盖层：key 见代码 ADMIN_NUMERIC_SETTINGS / allowed_models /
-- chat_enabled，value 为文本；删行即回退 wrangler.toml/env 默认值。
CREATE TABLE IF NOT EXISTS admin_settings (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL,
  updated_at INTEGER NOT NULL
);

-- 每用户后台状态：停用、单独日额度（NULL = 用全站默认）、备注。
-- 不设 accounts 外键，删账号时后台删除流程一并清理本表。
CREATE TABLE IF NOT EXISTS account_admin (
  account_id TEXT PRIMARY KEY,
  disabled INTEGER NOT NULL DEFAULT 0,
  request_limit INTEGER,
  token_limit INTEGER,
  note TEXT,
  updated_at INTEGER NOT NULL
);

-- 按模型、按北京时间自然日的用量统计（预扣记账、结算按实际量调整；
-- 纯统计不参与额度判定）。后台上线前的历史用量没有模型维度，不回填。
CREATE TABLE IF NOT EXISTS model_usage_daily (
  model TEXT NOT NULL,
  day TEXT NOT NULL,
  count INTEGER NOT NULL DEFAULT 0,
  tokens INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (model, day)
);

CREATE INDEX IF NOT EXISTS idx_model_usage_daily_day
  ON model_usage_daily(day);

-- 后台操作审计：谁（admin_token / 管理员账号 id）、做了什么、目标与
-- 变更摘要。不记令牌明文与对话内容。
CREATE TABLE IF NOT EXISTS admin_audit (
  id TEXT PRIMARY KEY,
  actor TEXT NOT NULL,
  action TEXT NOT NULL,
  target TEXT,
  detail TEXT,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_admin_audit_created_at
  ON admin_audit(created_at);

-- ===== 唯一索引（文件末尾：建索引失败不中断前面建表） =====
-- 同邮箱同 purpose 同时至多一个有效验证码（防并发发码产生多码并存、
-- 放大爆破面；login/bind 两池隔离互不失效）。
CREATE UNIQUE INDEX IF NOT EXISTS idx_email_codes_one_active
  ON email_codes(email, purpose) WHERE consumed_at IS NULL;
-- 一个规范化邮箱至多一个账号（防已知子地址域名 +tag/Gmail 点号多开）；
-- NULL 不受限，
-- 存量未回填行靠审计脚本处理后回填。
CREATE UNIQUE INDEX IF NOT EXISTS idx_accounts_email_canonical
  ON accounts(email_canonical) WHERE email_canonical IS NOT NULL;

-- ===== 已有库补列与回填（新库跳过；重复执行报错可忽略） =====
-- ALTER TABLE usage_daily ADD COLUMN tokens INTEGER NOT NULL DEFAULT 0;
-- ALTER TABLE accounts ADD COLUMN email_canonical TEXT;
-- ALTER TABLE bind_requests ADD COLUMN confirm_nonce TEXT;
-- ALTER TABLE email_codes ADD COLUMN purpose TEXT NOT NULL DEFAULT 'login';
-- ALTER TABLE email_codes ADD COLUMN consumed_request_hash TEXT;
-- DROP INDEX IF EXISTS idx_email_codes_one_active; -- 再跑本文件重建 (email, purpose) 索引
-- 回填规范化邮箱（与代码 canonicalEmail 同规则：域名剥单个尾点；仅已知
-- 支持子地址的域名剥 +tag；googlemail->gmail、gmail 去点号；先用
-- audit-legacy-accounts.sql 处理规范化重复行。封停占位行
-- disabled-<id>@invalid.local 已带 email_canonical，不会被本 UPDATE 覆盖）：
-- UPDATE accounts SET email_canonical = (
--   SELECT (CASE WHEN d.domain1 = 'gmail.com'
--                THEN replace(d.local1, '.', '') ELSE d.local1 END)
--          || '@' || d.domain1
--     FROM (SELECT
--             CASE WHEN c.domain1 IN ('gmail.com', 'outlook.com', 'outlook.co.uk', 'hotmail.com', 'hotmail.co.uk', 'live.com', 'live.co.uk', 'msn.com', 'icloud.com', 'me.com', 'mac.com', 'proton.me', 'protonmail.com', 'pm.me', 'fastmail.com')
--                       AND instr(c.local0, '+') > 0
--                  THEN substr(c.local0, 1, instr(c.local0, '+') - 1)
--                  ELSE c.local0 END AS local1,
--             c.domain1 AS domain1
--           FROM (SELECT
--                   substr(lower(trim(accounts.email)), 1,
--                          instr(lower(trim(accounts.email)), '@') - 1)
--                     AS local0,
--                   CASE WHEN b.domain0 = 'googlemail.com'
--                        THEN 'gmail.com' ELSE b.domain0 END AS domain1
--                 FROM (SELECT
--                         CASE WHEN substr(a.domain_raw, -1) = '.'
--                              THEN substr(a.domain_raw, 1,
--                                          length(a.domain_raw) - 1)
--                              ELSE a.domain_raw END AS domain0
--                       FROM (SELECT substr(lower(trim(accounts.email)),
--                                           instr(lower(trim(accounts.email)),
--                                                 '@') + 1)
--                                      AS domain_raw) AS a
--                      ) AS b
--                ) AS c
--          ) AS d
-- ) WHERE email IS NOT NULL AND email_canonical IS NULL;
