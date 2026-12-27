-- 存量账号审计（P0-1）：旧版未验证邮箱自动合并可能把攻击者 github_id 写进
-- 受害者邮箱账号（或反之），新代码只阻止新的自动合并，不修正存量行。
-- 部署新网关前必须先跑本审计并人工处理可疑行，否则存量接管关系仍在。
--
-- 用法（只读查询，不改数据；输出含邮箱/github_id，勿外发/勿贴公开渠道）：
--   1. 先备份：npx wrangler d1 export huli-gateway --remote --output=backup.sql
--   2. 执行：  npx wrangler d1 execute huli-gateway --remote \
--                --file=./audit-legacy-accounts.sql
--   3. 按文末「处置模板」逐行核实：用 GitHub 已验证邮箱复核 github_id 与
--      email 是否同属一人（让用户分别用 GitHub / 邮箱验证码登录后走两步
--      绑定重确认最稳妥）；无法证明同属一人的拆分绑定并撤销令牌。
-- 本文件不依赖新列（email_canonical 等），可在迁移前直接跑。

-- ===== 1. 总览计数 =====
SELECT
  COUNT(*) AS total_accounts,
  SUM(CASE WHEN github_id IS NOT NULL AND email IS NOT NULL THEN 1 ELSE 0 END)
    AS github_and_email_both_bound,
  SUM(CASE WHEN github_id IS NOT NULL AND email IS NULL THEN 1 ELSE 0 END)
    AS github_only,
  SUM(CASE WHEN github_id IS NULL AND email IS NOT NULL THEN 1 ELSE 0 END)
    AS email_only,
  SUM(CASE WHEN github_id IS NULL AND email IS NULL THEN 1 ELSE 0 END)
    AS neither_bound
FROM accounts;

-- ===== 2. 双绑可疑行明细（重点核实） =====
-- provider=email 却带 github_id、或 provider=github 却带 email 的行，
-- 可能是旧版自动合并写入，也可能是合法两步绑定（有审计行可佐证）。
-- has_bind_audit=1 表示经两步绑定确认合并/绑定，可信度高；
-- has_bind_audit=0 的双绑行优先核实。
SELECT
  a.id,
  a.provider,
  a.github_id,
  a.email,
  a.display_name,
  datetime(a.created_at / 1000, 'unixepoch') AS created_utc,
  datetime(a.updated_at / 1000, 'unixepoch') AS updated_utc,
  (SELECT COUNT(*) FROM tokens t
    WHERE t.account_id = a.id AND t.revoked_at IS NULL
      AND t.expires_at > strftime('%s', 'now') * 1000) AS active_tokens,
  CASE WHEN EXISTS (
    SELECT 1 FROM sqlite_master
     WHERE type = 'table' AND name = 'account_bind_audit'
  ) THEN 'check_audit_table_separately' ELSE 'no_audit_table' END AS audit_note
FROM accounts a
WHERE a.github_id IS NOT NULL AND a.email IS NOT NULL
ORDER BY a.created_at;

-- 若 account_bind_audit 表已存在，再跑这一条看双绑行是否有绑定审计佐证
-- （表不存在时整条报错可忽略，说明双绑都不是两步绑定产生的）：
-- SELECT a.id, a.provider, a.github_id, a.email,
--        EXISTS (SELECT 1 FROM account_bind_audit b
--                 WHERE b.survivor_account_id = a.id) AS has_bind_audit
--   FROM accounts a
--  WHERE a.github_id IS NOT NULL AND a.email IS NOT NULL
--  ORDER BY has_bind_audit, a.created_at;

-- ===== 3. 规范化邮箱重复（已知子地址域名 +tag / Gmail 点号多开存量） =====
-- 与代码 canonicalEmail 同规则：域名剥单个尾点；仅已知支持子地址的
-- 域名剥 +tag（gmail/outlook/hotmail/live/msn/icloud/me/mac/proton/
-- fastmail，清单与代码 PLUS_ADDRESSING_DOMAINS 一致）；googlemail
-- 统一 gmail 且 gmail 去点号。其他域名 +tag 不剥（可能是不同邮箱）。
-- 重复组需人工合并/封停多余账号后再回填 email_canonical 并建唯一
-- 索引，否则回填后仍可多开。
WITH norm AS (
  SELECT id, email, github_id, provider, created_at,
         substr(lower(trim(email)), 1,
                instr(lower(trim(email)), '@') - 1) AS local0,
         substr(lower(trim(email)),
                instr(lower(trim(email)), '@') + 1) AS domain_raw
    FROM accounts
   WHERE email IS NOT NULL AND instr(email, '@') > 1
),
stripped AS (
  SELECT id, email, github_id, provider, created_at, local0,
         CASE WHEN substr(domain_raw, -1) = '.'
              THEN substr(domain_raw, 1, length(domain_raw) - 1)
              ELSE domain_raw END AS domain0
    FROM norm
),
canon AS (
  SELECT id, email, github_id, provider, created_at, local0,
         CASE WHEN domain0 = 'googlemail.com'
              THEN 'gmail.com' ELSE domain0 END AS domain1
    FROM stripped
),
localed AS (
  SELECT id, email, github_id, provider, created_at, domain1,
         CASE WHEN domain1 IN ('gmail.com', 'outlook.com', 'outlook.co.uk', 'hotmail.com', 'hotmail.co.uk', 'live.com', 'live.co.uk', 'msn.com', 'icloud.com', 'me.com', 'mac.com', 'proton.me', 'protonmail.com', 'pm.me', 'fastmail.com')
                   AND instr(local0, '+') > 0
              THEN substr(local0, 1, instr(local0, '+') - 1)
              ELSE local0 END AS local1
    FROM canon
),
keyed AS (
  SELECT id, email, github_id, provider, created_at,
         (CASE WHEN domain1 = 'gmail.com'
               THEN replace(local1, '.', '') ELSE local1 END)
         || '@' || domain1 AS canonical
    FROM localed
)
SELECT canonical, COUNT(*) AS account_count,
       GROUP_CONCAT(id, ',') AS account_ids,
       GROUP_CONCAT(email, ',') AS emails
  FROM keyed
 GROUP BY canonical
HAVING COUNT(*) > 1
 ORDER BY account_count DESC, canonical;

-- ===== 4. 一次性邮箱存量账号（新代码拒绝其发码，提前通知/处置） =====
-- 域名先剥单个尾点再比对（含子域名），与代码 isDisposableEmail 同规则，
-- mailinator.com. 这类尾点写法也查得出来；清单与代码内置黑名单一致。
WITH blocked(domain) AS (VALUES
       ('10minutemail.com'),
       ('10minutemail.net'),
       ('burnermail.io'),
       ('disposablemail.com'),
       ('dropmail.me'),
       ('emailondeck.com'),
       ('fakeinbox.com'),
       ('getairmail.com'),
       ('getnada.com'),
       ('guerrillamail.biz'),
       ('guerrillamail.com'),
       ('guerrillamail.de'),
       ('guerrillamail.info'),
       ('guerrillamail.net'),
       ('guerrillamail.org'),
       ('guerrillamailblock.com'),
       ('inboxkitten.com'),
       ('mailcatch.com'),
       ('maildrop.cc'),
       ('mailinator.com'),
       ('mailinator.net'),
       ('mailinator.org'),
       ('mintmail.com'),
       ('moakt.com'),
       ('mohmal.com'),
       ('mytemp.email'),
       ('pokemail.net'),
       ('sharklasers.com'),
       ('spam4.me'),
       ('temp-mail.org'),
       ('tempinbox.com'),
       ('tempmail.com'),
       ('tempmail.net'),
       ('tempmailo.com'),
       ('throwawaymail.com'),
       ('trashmail.com'),
       ('trashmail.de'),
       ('trashmail.net'),
       ('yopmail.com'),
       ('yopmail.fr'),
       ('yopmail.net')
),
norm AS (
  SELECT id, provider, github_id, email, created_at,
         substr(lower(trim(email)),
                instr(lower(trim(email)), '@') + 1) AS domain_raw
    FROM accounts
   WHERE email IS NOT NULL AND instr(email, '@') > 1
),
stripped AS (
  SELECT id, provider, github_id, email, created_at,
         CASE WHEN substr(domain_raw, -1) = '.'
              THEN substr(domain_raw, 1, length(domain_raw) - 1)
              ELSE domain_raw END AS domain
    FROM norm
)
SELECT id, provider, github_id, email,
       datetime(created_at / 1000, 'unixepoch') AS created_utc
  FROM stripped
 WHERE EXISTS (
   SELECT 1 FROM blocked
    WHERE stripped.domain = blocked.domain
       OR stripped.domain LIKE '%.' || blocked.domain
 )
 ORDER BY created_at;

-- ===== 5. 污染头像（白名单外 avatar_url，App 侧已拦截，存量建议清空） =====
-- 按 host 精确判断（LIKE 'https://%.githubusercontent.com/%' 会被
-- https://evil.example/a.githubusercontent.com/b 路径伪装绕过）。
SELECT id, provider, github_id, email, avatar_url
  FROM accounts
 WHERE avatar_url IS NOT NULL
   AND NOT (
     lower(avatar_url) LIKE 'https://%'
     AND (
       substr(lower(avatar_url), 9,
              instr(substr(lower(avatar_url), 9) || '/', '/') - 1)
         = 'githubusercontent.com'
       OR substr(lower(avatar_url), 9,
              instr(substr(lower(avatar_url), 9) || '/', '/') - 1)
         LIKE '%.githubusercontent.com'
     )
   )
 ORDER BY created_at;

-- ===== 6. 异常行：无身份绑定 / 邮箱格式异常 =====
SELECT id, provider, github_id, email, display_name
  FROM accounts
 WHERE (github_id IS NULL AND email IS NULL)
    OR (email IS NOT NULL AND instr(email, '@') <= 1)
 ORDER BY created_at;

-- ===== 处置模板（人工核实后逐行执行，默认注释不执行） =====
-- 前置：已备份；已确认该行 github_id 与 email 不属同一人（或无法证明）。
-- 原则：拆分后双方各自重新登录、走两步绑定重确认；撤销该账号全部令牌，
-- 防止攻击者凭旧令牌继续使用。把 <ACCOUNT_ID> 换成目标行 id 后执行。
--
-- 方案 A：邮箱归属可信，解除 GitHub 绑定（GitHub 用户下次登录新建账号）：
--   UPDATE tokens SET revoked_at = strftime('%s','now') * 1000
--    WHERE account_id = '<ACCOUNT_ID>' AND revoked_at IS NULL;
--   UPDATE accounts SET github_id = NULL,
--          updated_at = strftime('%s','now') * 1000
--    WHERE id = '<ACCOUNT_ID>';
--
-- 方案 B：GitHub 归属可信，解除邮箱绑定（邮箱用户下次验证码登录新建账号；
-- email_canonical 列已迁移时一并清空）：
--   UPDATE tokens SET revoked_at = strftime('%s','now') * 1000
--    WHERE account_id = '<ACCOUNT_ID>' AND revoked_at IS NULL;
--   UPDATE accounts SET email = NULL, email_canonical = NULL,
--          updated_at = strftime('%s','now') * 1000
--    WHERE id = '<ACCOUNT_ID>';
--
-- 方案 C：规范化重复多开账号，保留主账号、封停其余（撤销令牌、解绑
-- github_id 防 GitHub 登录复活该行，并改邮箱为
-- 不可登录占位；用量不合并，防刷量转移）。占位邮箱必须每行唯一且其
-- 规范化形式也唯一：用 'disabled-' || id（连字符不用 '+'，旧写法
-- 'disabled+' || id 在剥 +tag 规则下全部碰撞成 disabled@invalid.local），
-- 并把 email_canonical 同步设为同一占位值——否则回填会把多行写成同一
-- canonical 撞唯一索引，且 canonical 为 NULL 会让 /health 的
-- email_canonical_missing 永远不为 0：
--   UPDATE tokens SET revoked_at = strftime('%s','now') * 1000
--    WHERE account_id = '<DUPLICATE_ACCOUNT_ID>' AND revoked_at IS NULL;
--   UPDATE accounts
--      SET email = 'disabled-' || id || '@invalid.local',
--          email_canonical = 'disabled-' || id || '@invalid.local',
--          github_id = NULL,
--          updated_at = strftime('%s','now') * 1000
--    WHERE id = '<DUPLICATE_ACCOUNT_ID>';
--
-- 污染头像批量清空（确认第 5 节输出无误后，host 判断与第 5 节一致）：
--   UPDATE accounts SET avatar_url = NULL
--    WHERE avatar_url IS NOT NULL
--      AND NOT (
--        lower(avatar_url) LIKE 'https://%'
--        AND (
--          substr(lower(avatar_url), 9,
--                 instr(substr(lower(avatar_url), 9) || '/', '/') - 1)
--            = 'githubusercontent.com'
--          OR substr(lower(avatar_url), 9,
--                 instr(substr(lower(avatar_url), 9) || '/', '/') - 1)
--            LIKE '%.githubusercontent.com'
--        )
--      );
--
-- 处置后：按 schema.sql 头部顺序补列、回填 email_canonical、跑 schema.sql，
-- curl /health 确认 ok=true 且 email_canonical_missing=0 再部署新代码。
-- email_canonical 列已迁移时可先跑（列不存在时整条报错可忽略）：
-- SELECT COUNT(*) AS email_canonical_missing FROM accounts
--  WHERE email IS NOT NULL AND email_canonical IS NULL;
-- SELECT email_canonical, COUNT(*) AS n FROM accounts
--  WHERE email_canonical IS NOT NULL
--  GROUP BY email_canonical HAVING COUNT(*) > 1;
