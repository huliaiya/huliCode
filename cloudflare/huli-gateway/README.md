# huli-gateway

huli 公益站账号体系 Cloudflare Worker：GitHub / 邮箱验证码登录、账号令牌、每日额度（请求数 + token），以及 OpenAI 兼容的 `/v1/models` 与 `/v1/chat/completions` 代理（流式透传）。

上游密钥只放在 Worker 环境变量里，不下发到 App；账号令牌在 D1 中只保存 SHA-256 哈希，邮箱验证码只保存加盐哈希；Worker 不记录对话内容与令牌日志。

## 文件

- `src/index.js`：Worker 入口（无第三方依赖）
- `wrangler.toml`：部署配置（D1 绑定、非敏感变量）
- `schema.sql`：D1 表结构（`accounts` / `tokens` / `email_codes` / `usage_daily` / `rate_limits` / `bind_requests` / `account_bind_audit` / `global_usage_daily` / `chat_in_flight`，及管理后台可选表 `admin_settings` / `account_admin` / `model_usage_daily` / `admin_audit`）
- `audit-legacy-accounts.sql`：存量账号审计（旧版未验证邮箱合并污染、规范化邮箱重复、一次性邮箱、污染头像），部署前必跑
- `test/gateway.test.mjs`：自动化测试（`npm test`，node --test + 真实 SQLite 假 D1，覆盖绑定/额度/规范化/发码顺序/health/管理后台）

## 部署步骤

前置：已注册 Cloudflare 账号，本机有 Node.js，命令均在本目录执行。

### 1. 创建 D1 数据库

```bash
cd cloudflare/huli-gateway
npx wrangler login
npx wrangler d1 create huli-gateway
```

把输出的 `database_id` 填进 `wrangler.toml`，替换占位符 `REPLACE_WITH_D1_DATABASE_ID`。

### 2. 存量审计 + 迁移（已有库升级先做完这步，再部署新代码）

新代码迁移未完成时 fail-closed：业务接口一律 503 `migration_required`，不退回内存限流/只计次数模式。顺序：

```bash
# 0) 备份 + 存量审计，人工处理双绑可疑行与规范化邮箱重复（见脚本内处置模板）
npx wrangler d1 export huli-gateway --remote --output=backup.sql
npx wrangler d1 execute huli-gateway --remote --file=./audit-legacy-accounts.sql
# 1) 补列（新库跳过；重复执行报 duplicate column 可忽略）
npx wrangler d1 execute huli-gateway --remote \
  --command "ALTER TABLE usage_daily ADD COLUMN tokens INTEGER NOT NULL DEFAULT 0;"
npx wrangler d1 execute huli-gateway --remote \
  --command "ALTER TABLE accounts ADD COLUMN email_canonical TEXT;"
npx wrangler d1 execute huli-gateway --remote \
  --command "ALTER TABLE bind_requests ADD COLUMN confirm_nonce TEXT;"
npx wrangler d1 execute huli-gateway --remote \
  --command "ALTER TABLE email_codes ADD COLUMN purpose TEXT NOT NULL DEFAULT 'login';"
npx wrangler d1 execute huli-gateway --remote \
  --command "ALTER TABLE email_codes ADD COLUMN consumed_request_hash TEXT;"
# consumed_request_hash 为新代码必填列：存量库漏补且
# ALLOW_AUTO_MIGRATION=false（默认）时部署后全站 503
# migration_required（不丢数据）。SQLite 无 ADD COLUMN
# IF NOT EXISTS，重复执行报 duplicate column 可忽略；
# 补齐后 /health 约 1 秒内恢复。完整 ALTER 清单：
# usage_daily.tokens / accounts.email_canonical /
# bind_requests.confirm_nonce / email_codes.purpose /
# email_codes.consumed_request_hash（表还不存在时跳过对应条，
# schema.sql 建表已含全部列），外加下面 schema.sql 建齐
# rate_limits 等新表与后台四表。
# 验证码唯一索引换 (email, purpose)：先删旧索引，schema.sql 会重建
npx wrangler d1 execute huli-gateway --remote \
  --command "DROP INDEX IF EXISTS idx_email_codes_one_active;"
# 2) 回填 email_canonical（schema.sql 文件末尾注释里的 UPDATE，先处理审计重复行）
# 3) 建新表与索引（唯一索引在文件末尾，失败不中断建表）
npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
```

（本地调试可用 `--local` 代替 `--remote`，再配合 `npx wrangler dev`。）

迁移说明：

- `schema.sql` 全部可重复执行；已有库新增 `rate_limits` / `bind_requests` / `account_bind_audit` / `global_usage_daily` / `chat_in_flight` 表与索引，补列走上面的 ALTER 清单（含 `email_codes.consumed_request_hash`）。必需表/列/索引缺任一，业务接口 503 `migration_required`（fail-closed），`/health` 暴露 `migrations` 状态与 `email_canonical_missing` 计数，`ok=true` 才部署。`ALLOW_AUTO_MIGRATION=false`（默认）时未鉴权请求不会触发任何 DDL 自愈，存量库必须先手动 ALTER + 跑 `schema.sql` 再部署新代码；临时改 `"true"` 自愈后必须改回。
- 唯一部分索引要求同邮箱同 purpose（login/bind 隔离）至多一个未消费验证码；若建索引失败，先执行 schema.sql 头部注释里的清理语句（会让当时未用的验证码失效），再重跑。部署前已发出的绑邮箱码迁移后标成 login 而失效，用户重新获取即可。
- 验证码哈希改为 v2 加盐格式存于原 `code_hash` 字段，无需改表；部署前已发出的旧码 10 分钟内仍可校验，之后自然过期。
- 若先部署代码、后迁移：全部业务接口 503 直到迁移完成（fail-closed，不静默放行），**必须先迁移再部署**。App 侧也须先支持两步确认流程再部署新网关，否则旧 App 会把「待确认」当绑定成功。

### 3. 设置变量与密钥

在 `wrangler.toml` 的 `[vars]` 中填写非敏感配置：

- `UPSTREAM_BASE_URL`：上游 OpenAI 兼容地址，带或不带 `/v1` 结尾均可
- `MAIL_API_URL` / `MAIL_FROM`：邮件发送接口与发件人（不填则邮箱登录返回 501 `mail_not_configured`，GitHub 登录不受影响）
- `ALLOWED_MODELS`：模型白名单，**必须是逗号分隔的显式模型 id 清单**（只开放便宜模型）。`*`/`前缀*` 通配会开放上游全部/整族模型，token 上限不是金额上限；通配或留空时 `/v1` 接口 503 `allowed_models_not_explicit`、`/health` `ok=false`（`/auth` 不受影响）。合并/部署前先按上游 `/models` 与单价填显式清单，不要留空或通配上线
- 按需调整 `DAILY_REQUEST_LIMIT`（默认 500）、`DAILY_TOKEN_LIMIT`（默认 500 万 token/天）、`MAX_OUTPUT_TOKENS`（默认 16384）、`RATE_LIMIT_PER_MINUTE`（默认 20）、`UPSTREAM_TIMEOUT_MS`（默认 240000）、`TOKEN_TTL_DAYS`（默认 30）、`TOKEN_MAX_ACTIVE`（默认 1）、`REGISTRATION_IP_DAILY_LIMIT`（默认 10）、全站熔断 `GLOBAL_DAILY_REQUEST_LIMIT`（默认 10000）/ `GLOBAL_DAILY_TOKEN_LIMIT`（默认 1 亿）/ `GLOBAL_REGISTRATION_DAILY_LIMIT`（默认 200）/ `GLOBAL_REGISTRATION_HOURLY_LIMIT`（默认 100）/ `EMAIL_CODE_GLOBAL_DAILY_LIMIT`（默认 1000）/ `EMAIL_CODE_GLOBAL_HOURLY_LIMIT`（默认 300）、并发 `MAX_CONCURRENT_PER_ACCOUNT`（默认 3）/ `MAX_CONCURRENT_GLOBAL`（默认 50）、`DISPOSABLE_EMAIL_DOMAINS`（一次性域名追加黑名单）

密钥用 secret 设置，不要写进仓库：

```bash
npx wrangler secret put UPSTREAM_API_KEY
npx wrangler secret put MAIL_API_KEY
npx wrangler secret put EMAIL_CODE_PEPPER   # 部署前必须设置：至少 32 位高熵随机串，验证码/审计哈希 pepper
npx wrangler secret put GITHUB_OAUTH_CLIENT_SECRET  # GitHub 登录必填：hulicode-app 的 client secret，未配置时 GitHub 登录 503 fail-closed
npx wrangler secret put ADMIN_PASSWORD_HASH  # 后台账号密码登录必填：密码 PBKDF2 哈希，只走 secret
npx wrangler secret put ADMIN_SESSION_SECRET  # 后台账号密码登录必填：会话签名独立随机串，至少 32 位高熵
npx wrangler secret put ADMIN_TOKEN  # 可选：管理后台 /admin 登录令牌，至少 32 位高熵随机串
# npx wrangler secret put TURNSTILE_SECRET_KEY  # 可选，见下「Turnstile」警告
```

**部署前 vars/secrets 对账（必做）**：`wrangler deploy` / Workers Builds 部署会以 `wrangler.toml` 的 `[vars]` **覆盖** Cloudflare 面板里同名变量，面板里临时改过的值部署后会被仓库值盖掉。部署前逐项核对 `[vars]` 全部键与线上实际生效值是否一致，尤其 `ALLOWED_MODELS`、`REGISTRATION_ENABLED`、`MODELS_ENABLED`、`MODEL_AUTO_SYNC_ENABLED`、`ALLOW_AUTO_MIGRATION`、`TURNSTILE_EXPECTED_HOSTNAMES/ACTIONS`、各类限额与 `GITHUB_OAUTH_CLIENT_ID`；想保留面板值就先写回 `wrangler.toml`。secret 不被 `[vars]` 覆盖，但要核对名称齐全（`UPSTREAM_API_KEY`、`MAIL_API_KEY`、`EMAIL_CODE_PEPPER`、`GITHUB_OAUTH_CLIENT_SECRET`，后台再加 `ADMIN_PASSWORD_HASH`、`ADMIN_SESSION_SECRET`，且**不得残留旧名 `ADMIN_PASSWORD_HASH_OVERRIDE`**，见下「旧密码哈希轮换」）。`EMAIL_CODE_PEPPER`、`ADMIN_SESSION_SECRET`、`ADMIN_TOKEN` 都必须是至少 32 位高熵随机串（代码做熵粗检，`aaaa…` 凑长度不通过；弱 pepper 时 `/health` 不放量、业务 503，轮换 pepper 时把旧值放 `EMAIL_CODE_PEPPER_PREVIOUS` 过渡至少 2 天）。

**双入口与 http**：自有域名 `gateway.huliaiya.icu` 与 `workers.dev` 是两个入口（`workers_dev = true` 保留兜底），Cloudflare 面板 WAF / Rate Limiting 规则按 hostname 生效时**两个入口都要配**，只给自有域名配规则挡不住直打 workers.dev。Worker 代码拒绝非 https 请求（本地调试除外，400 `https_required`），面板同时应开启 Always Use HTTPS。

邮件接口约定：Worker 向 `MAIL_API_URL` 发送 `POST` JSON `{from, to, subject, text, html}`（HTML 版验证码邮件 + 纯文本兜底，Resend 接口原生支持），请求头带 `Authorization: Bearer <MAIL_API_KEY>`；接口返回 2xx 视为发送成功。若邮件服务商的接口格式不同，需要在中间加一层适配转发。

#### 自定义发信域名 / 二级域名

`MAIL_FROM` 可以填任意已验证域名下的地址，也可以带显示名，例如：

- `noreply@huliaiya.icu`（根域名，当前配置）
- `noreply@mail.huliaiya.icu`（二级域名）
- `huli <noreply@auth.huliaiya.icu>`（带显示名的二级域名）

注意：Resend 里每个域名/二级域名都要**单独添加并验证**，验证了根域名不自动覆盖二级域名，反过来也一样。换成二级域名发信的步骤：

1. 在 Resend 控制台 **Domains → Add Domain** 添加二级域名（如 `mail.huliaiya.icu`）。
2. 把 Resend 给出的 DKIM / SPF 记录原样加到 Cloudflare DNS；CNAME 记录必须选「仅 DNS」（灰色云朵，不要开代理），值不要截断。
3. 等 Resend 里该二级域名状态变成 **Verified**（通常几分钟，DNS 慢时可达数小时）。
4. 把 `wrangler.toml` 里的 `MAIL_FROM` 改成该二级域名下的地址，提交推送（Workers Builds 自动部署），或在 Cloudflare 控制台改 Worker 变量后重新部署。

在二级域名验证通过之前不要先改 `MAIL_FROM`，否则 Resend 会拒绝发送（403 域名未验证），接口返回 `mail_send_failed`。只改发件地址不需要改代码。

### 4. 部署

```bash
npx wrangler deploy
```

部署后得到 `https://huli-gateway.<你的子域>.workers.dev` 地址，先自检：

```bash
curl https://huli-gateway.<你的子域>.workers.dev/health
# {"ok":true,"configured":{...,"email_code_pepper":true},"migrations":{"ok":true,...}}
# ok 是部署放量门槛：迁移完整（表/列/唯一索引）+ email_canonical_missing=0
# 且无规范化重复 + EMAIL_CODE_PEPPER 已设置 + ALLOWED_MODELS 显式清单 +
# 数值配置合法 + 上游已配置 + GitHub audience 配置齐全（client id +
# secret）；缺一即 503，业务接口同样 fail-closed
# （migration_required / gateway_not_ready / allowed_models_not_explicit）。
# 按 configured/migrations 明细补齐再放量。
```

`configured.upstream` / `configured.mail` 为 `false` 时，回到第 3 步检查变量与密钥是否齐全。

### 5. 填进 App

把部署得到的 workers.dev 地址（不带末尾斜杠）填进 App 的常量 `DEFAULT_HULI_GATEWAY_URL`，重新构建 App 即可。之后如绑定自定义域名，只需更新该常量。

## 接口一览

| 方法与路径 | 鉴权 | 说明 |
| --- | --- | --- |
| `GET /health` | 无 | 健康检查：配置状态 + 迁移状态（表/列/索引/规范化回填计数），未就绪 503 |
| `POST /auth/github` | 请求体 `{"github_token": "..."}` | 用 GitHub 令牌换 huli 账号令牌；只按 `github_id` 查号，**不自动合并**已有邮箱账号（冲突时响应带 `bind_hint` 提示走绑定流程） |
| `POST /auth/bind/github` | `Authorization: Bearer <huli_令牌>` + 请求体 `{"github_token": "..."}` | 发起绑定 GitHub（两步确认第一步）：只返回待确认单与合并预览，不绑定不合并 |
| `POST /auth/bind/email/request` | `Authorization: Bearer <huli_令牌>` + 请求体 `{"email": "..."}` | 已登录账号向目标邮箱发送绑定验证码（与登录发码共用限流与验证码池） |
| `POST /auth/bind/email` | `Authorization: Bearer <huli_令牌>` + 请求体 `{"email": "...", "code": "123456"}` | 发起绑定邮箱（两步确认第一步）：验证码通过后只返回待确认单与合并预览 |
| `POST /auth/bind/confirm` | `Authorization: Bearer <huli_令牌>` + 请求体 `{"bind_id": "...", "keep_account_id": "..."}` | 确认绑定/合并（第二步）；有对方账号时 `keep_account_id` 必填（选保留哪个账号） |
| `POST /auth/bind/cancel` | `Authorization: Bearer <huli_令牌>` + 请求体 `{"bind_id": "..."}` | 取消待确认绑定；未确认不合并 |
| `POST /auth/email/request` | 请求体 `{"email": "..."}` | 发送 6 位邮箱验证码（10 分钟有效，60 秒冷却）；未配置邮件时 501 `mail_not_configured` |
| `POST /auth/email/verify` | 请求体 `{"email": "...", "code": "123456", "request_id": "..."}` | 校验验证码（每码最多尝试 5 次）并签发令牌；`request_id` 为幂等重放凭据，响应丢失后 10 分钟内同请求重试重新签发（新令牌撤销旧的），无 `request_id` 保持一次性 |
| `GET /auth/me` | `Authorization: Bearer <huli_令牌>` | 当前账号与今日额度（请求数与 token 两组字段） |
| `POST /auth/logout` | `Authorization: Bearer <huli_令牌>` | 撤销当前令牌 |
| `GET /v1/models` | `Authorization: Bearer <huli_令牌>` | 上游模型列表（配了 `ALLOWED_MODELS` 时按白名单过滤） |
| `POST /v1/chat/completions` | `Authorization: Bearer <huli_令牌>` | 上游对话代理，支持流式；模型白名单 + token 预扣/结算 |
| `GET /admin` | 无（页面内登录） | 管理后台页面（概览/用户/模型/设置/用量/审计） |
| `/admin/api/*` | `Authorization: Bearer <账号密码登录会话令牌 / ADMIN_TOKEN / 白名单账号令牌>` | 管理后台接口，见下「管理后台」 |

登录成功（GitHub / 邮箱）统一返回：

```json
{
  "token": "huli_...",
  "expires_at": "2027-01-01T00:00:00.000Z",
  "account": {
    "id": "...",
    "display_name": "...",
    "email": "...",
    "avatar_url": "...",
    "provider": "github",
    "github_bound": true,
    "email_bound": false
  }
}
```

`account` 统一带 `github_bound` / `email_bound`；登录响应另带 `is_new_account`（GitHub/邮箱首登建号为 true）与 `bind_suggestion: {kind: "github"|"email", message}`（未绑另一边时建议绑定，都已绑为 null）。公开状态 `GET /auth/config`（未鉴权）返回 `registration_enabled` / `chat_enabled` / `models_enabled` / `allowed_model_count` / 邮箱与 GitHub 登录是否可用，App 打开登录页先拉，注册关闭/模型关闭/维护时提前横幅提示。GitHub 登录时若已验证邮箱已有邮箱账号，响应另带 `bind_hint: {type: "email_account_exists", email, suggested_action: "bind", message}`，账号本身独立登录、未合并，App 应提示用户登录后走绑定流程。

## 管理后台

部署后打开 `https://gateway.huliaiya.icu/admin`（或 workers.dev 入口的 `/admin`）即是管理后台页面，手机浏览器也能用。页面点左上角三条杠弹出抽屉式侧边栏（手机/桌面都不常驻侧栏，选完页签自动收起），外观默认跟随系统深色/浅色模式，抽屉底部可切换「跟随系统 / 浅色 / 深色」（选择存浏览器 localStorage）。功能：

- **概览**：总用户/今日新增/今日活跃、今日与近 7 天全站请求与 token、进行中对话、今日 Top 用户与 Top 模型、当前生效设置。
- **用户**：按邮箱/名字/用户 ID/GitHub ID 搜索，按今日/累计用量、注册、最近使用排序分页；点开用户看最近 30 天每日用量、累计、令牌状态，可**停用/解除停用**（停用立即撤销令牌且不能再登录）、**单独日额度**（次数/token，留空恢复全站默认）、备注、**重置今日用量**（同时退还全站今日用量）、**踢下线**、**删除账号**。
- **模型**：拉上游 `/models` 全量清单，**模型开放使用总开关**（关闭后所有模型都不能用：`/v1/models` 返回空清单、对话 403 `models_closed`，白名单保留、重新开放即恢复；默认值 `MODELS_ENABLED`，默认开放）+ 勾选开放哪些模型（显式白名单，禁止 `*` 通配，每行显示开放/已关闭），可手动添加上游未返回的模型 id；每模型显示今日/近 7 天次数与 token。保存后最多 2 秒生效，不用改配置重新部署。**自动同步只做已批准∩上游，新增模型待审不自动开放；也可点「立即同步上游」手动同步一次。上游拉取失败或清单为空/全部非法时保留现有白名单，绝不清空；同步结果（时间/新增/移除）在模型页显示并写审计。「恢复 env 默认」会先拉上游清单过滤：env 里上游已不存在的模型不会被加回来（页面会提示跳过了哪些），上游拉取失败或 env 模型全不存在时报错并保留现有白名单。
- **设置**：每用户每日次数/token、单次输出上限、每分钟上限、全站日熔断、单用户/全站并发、**暂停对话（维护）**开关、**开放注册**开关、**模型开放使用**开关、账号令牌有效期/同时有效令牌数、同 IP 与全站注册上限、全站验证码发送上限、上游响应超时（关闭后新用户无法在软件里注册——邮箱验证码不发给新邮箱、GitHub 首登不建号，统一返回 403 `registration_closed`；已有账号登录不受影响；默认值由 `wrangler.toml` 的 `REGISTRATION_ENABLED` 决定，默认开放）。保存值覆盖 `wrangler.toml` 默认，清空某项或「全部恢复默认」即回退 env。
- **用量**：近 7/30/90 天全站每日次数/token 图、模型用量合计、用户用量 Top 20。
- **审计**：最近 100 条后台操作（操作者/动作/目标/摘要），不记令牌与对话内容。

启用步骤：

1. 登录方式（可同时用）：**账号密码**——`wrangler.toml` 的 `ADMIN_USERNAME` + secret `ADMIN_PASSWORD_HASH`（密码的 PBKDF2-SHA256 哈希，格式严格校验：迭代 1000–100000、盐 ≥16 字节、哈希 32 字节，格式坏按未配置 503 不抛 500）+ 独立 secret `ADMIN_SESSION_SECRET`（至少 32 位高熵随机串，会话签名用），哈希与会话密钥都绝不进仓库；未配/弱会话 secret 时密码登录 fail-closed。后台页输账号密码登录，服务端签发 12 小时会话令牌，会话签名绑定当前密码哈希指纹：**只轮换密码哈希也立即作废全部已签发会话**，轮换 `ADMIN_SESSION_SECRET` 同样作废。登录同 IP 每小时 10 次、全站每小时 100 次，成功/失败/被限流都写审计。也可用令牌：`npx wrangler secret put ADMIN_TOKEN`（至少 32 位高熵随机串）；或在 `wrangler.toml` 填 `ADMIN_EMAILS` / `ADMIN_GITHUB_IDS` 白名单（逗号分隔），管理员账号在 App 登录后用自己的 huli 令牌进后台。都没配时后台接口 503 `admin_not_configured`。登录状态只存浏览器 sessionStorage，关闭标签页失效。
2. 后台表：部署前先跑 `schema.sql` 建齐 `admin_settings` / `account_admin` / `model_usage_daily` / `admin_audit`。默认 `ALLOW_AUTO_MIGRATION="false"`，未鉴权请求不能触发建表 DDL；确需在线自愈时临时改 `"true"` 部署、迁移完成后改回。表缺失、存量设置值损坏、或读取失败且最后已知值超过 5 分钟 TTL 时一律 hard fail-closed：注册/模型/对话/自动同步开关关闭、停用判定 503、`/health` 不放量，**绝不回退 env 重新开放**（读失败但最后已知在 TTL 内时沿用最后已知开关值）。后台写操作在表缺失时返回 503 `admin_migration_required` 并提示手动迁移命令（`npx wrangler d1 execute huli-gateway --remote --file=./schema.sql`，可重复执行）。审计不吞错：设置/用户操作/模型同步与审计同批事务，审计写失败整批回滚并 503 `audit_unavailable`；伪造凭据探测（401）、后台限流（429）节流写审计（同 IP 每小时至多 20 条/动作）；概览/用户列表/用户详情/用量/审计等 PII 读先写审计再返回。模型自动同步在设置 degraded 时不执行（防复活已移除模型），同步写入带 CAS 并发守卫，管理员刚保存的白名单不会被同步覆盖（冲突 409 `model_sync_conflict`，下一轮再收敛）；打开模型页 GET 触发的同步审计归因到当前管理员，不冒充 auto-sync。

### 旧密码哈希轮换（必做，旧哈希曾进公开 git 历史）

旧版密码哈希曾写进公开仓库的 git 历史，**按已泄露处理**：把同哈希搬进 secret、密码不变，离线爆破风险原样保留。代码已拒绝旧名：只要 secret `ADMIN_PASSWORD_HASH_OVERRIDE` 还残留，账号密码登录一律 503 `admin_legacy_hash_present`、`/health` 不放量（`configured.admin_password_hash_legacy_override=true`）。轮换顺序（同一轮完成，不要只做一半）：

1. 换一个**全新密码**（不要复用旧密码或任何其他站点密码），本地生成新哈希（迭代 100000，盐随机；密码只经环境变量传入、不进 shell 历史与仓库）：
   `read -s ADMIN_NEW_PASSWORD; export ADMIN_NEW_PASSWORD; node -e "const c=require('crypto');const salt=c.randomBytes(16);const hash=c.pbkdf2Sync(process.env.ADMIN_NEW_PASSWORD,salt,100000,32,'sha256');console.log('pbkdf2-sha256$100000$'+salt.toString('base64')+'$'+hash.toString('base64'))"`，输出即新哈希，只粘贴到下一步的 secret 输入里，不要存文件/发聊天。
2. `npx wrangler secret put ADMIN_PASSWORD_HASH` 写入新哈希；`npx wrangler secret put ADMIN_SESSION_SECRET` 同轮换为新的至少 32 位高熵随机串（作废全部已签发会话）；如曾用 `ADMIN_TOKEN` 也一并轮换。
3. `npx wrangler secret delete ADMIN_PASSWORD_HASH_OVERRIDE` 删除旧名残留（不存在会报错，忽略即可），再部署新代码。
4. 部署后 `curl /health` 确认 `ok=true` 且 `admin_password_hash=true`、`admin_session_secret=true`、`admin_password_hash_legacy_override=false`，用新密码登录一次，旧密码应 401、旧会话应失效。
5. 查后台「审计」与 Cloudflare 日志：轮换前是否有陌生 IP 的 `admin.login` 成功、`admin.login_failed` 爆破、`admin.auth_failed`/`admin.rate_limited` 探测；有异常成功登录时再轮换一轮并检查后台设置/用户处置记录。

说明：模型维度用量从后台上线后开始记账（预扣记、结算按实际 usage 调整），历史用量只有用户/全站维度不回填；后台设置与单独额度在 `/auth/me`、模型列表、对话预扣/结算中一致生效；停用检查在每次鉴权与签发令牌时执行。

## 安全与额度规则

- **普通登录不自动合并**：GitHub 登录只按 `github_id` 查号。已验证邮箱（`/user/emails` 中 `verified`，公开资料邮箱永不用）命中已有邮箱账号时不合并、不接管、不改绑：GitHub 账号独立登录（该邮箱被占用则本账号 `email` 留空；有其他未占用已验证邮箱时填入），响应带 `bind_hint` 提示走绑定流程。已有账号登录只补缺失的昵称/头像/邮箱，不覆盖保留账号已有资料，也不因 GitHub 已验证邮箱不同而改绑邮箱。
- **双向绑定两步确认**：邮箱账号绑 GitHub（已登录 + GitHub 令牌，`POST /auth/bind/github`）；GitHub 账号绑邮箱（已登录 + 先 `POST /auth/bind/email/request` 发码、再 `POST /auth/bind/email` 带验证码）。发起只验证对方身份、落 `bind_requests` 待确认单（10 分钟有效，同一账号新发起作废旧单）并返回 `{ok, status: "pending_confirmation", bind_id, kind, expires_at, merged: false, already_bound: false, account, preview}`，**不绑定不合并**；`preview` 含两账号资料与今日用量（`initiator` / `other`，无对方账号时 `other: null`）、目标身份（`target`）、`email_conflict`、合并后用量 `merged_usage_today`（相加不封顶）、`requires_keep_choice` 与保留方向选项 `keep_options`（每项含 `account_id` / `role` / `resulting_email` / `new_token_issued`）。用户确认才合并：`POST /auth/bind/confirm {bind_id, keep_account_id}`，有对方账号时 `keep_account_id` 必填、由用户选保留哪个账号/合并方向（邮箱冲突时保留账号的邮箱留下、另一邮箱释放，之后用它登录会新建账号）；无对方账号时可省略（默认保留发起账号）。`POST /auth/bind/cancel {bind_id}` 取消；过期确认返回 410 `bind_expired`，已取消/已确认重复提交 409，未确认一律不合并。
- **合并事务与审计**：确认时先复核两账号身份未变化（变了返回 409 `bind_conflict` 要求重新发起看新预览）、当前令牌仍有效（batch 抢占语句内同一守卫，防复核后被撤销竞态）、且任一账号无在途对话（有则 409 `bind_in_flight_chat`，等对话结束再确认，防被合并账号预扣结算丢失/流式被打断），再以单个 D1 `batch` 事务完成：抢占待确认单、`usage_daily` 按天请求数与 token 相加不封顶（超额当日自然被预扣守卫拦截，债务不洗掉）、撤销并删除被合并账号全部令牌与账号行、作废相关其他待确认单、保留账号写入最终 `github_id`/邮箱（资料保留账号优先，缺失才用对方/GitHub 资料补；本地头像优先由 App 侧保证）、写 `account_bind_audit`（发起/保留/合并账号 id、目标 GitHub id 或目标邮箱哈希、两账号与合并后今日用量、时间；不记令牌/验证码）。batch 内合并语句以抢占成功为守卫，抢占失败整批无副作用。确认成功返回 `{ok, status: "confirmed", bind_id, kind, merged, already_bound: false, keep_account_id, merged_account_id, account, usage_today}`；保留发起账号时当前令牌继续有效、响应不带新令牌；保留对方账号时当前令牌随被合并账号撤销，响应带新 `token` / `expires_at`，App 必须替换保存。
- **绑定冲突规则**：已绑同一 GitHub/邮箱幂等返回 `status: "already_bound"`；已绑其他 GitHub 返回 409 `github_already_bound`、当前账号已有不同邮箱且目标邮箱无账号返回 409 `email_already_bound`（不提供解绑/换绑）；两账号已绑不同 GitHub 时绑邮箱合并返回 409 `account_conflict`（合并会丢一个 GitHub）。不再要求 GitHub 已验证邮箱与主账号邮箱一致——两边身份都已证明（登录态 + GitHub 令牌/邮箱验证码），邮箱不一致在预览标 `email_conflict` 由用户选方向。绑定限流：发起同 IP 每小时 20 次、同账号每小时 10 次、同一 GitHub 令牌每小时 20 次；绑邮箱发码/验码与登录共用邮箱小时/IP 限流（同邮箱每小时 3 次、验码同 IP 每小时 30 次），60 秒冷却按 purpose（登录/绑邮箱）分开；确认同 IP/同账号每小时 20 次。
- **验证码**：加盐哈希存储（随机盐 + `EMAIL_CODE_PEPPER`，部署前必须设置，`/health` 门槛之一）；尝试次数、消费、发送限流全部 D1 条件更新原子抢占，并发爆破每码最多 5 次尝试、并发重放只有一个能签发令牌；同邮箱同 purpose 同时只有一个有效码，登录码与绑邮箱码分池隔离、互不失效。发送限额：同邮箱同 purpose 60 秒滑动冷却（按上次发送时刻计，窗口边界不能快速连发）、每小时 3 次；同 IP 每小时 10 次；验证同 IP 每小时 30 次；全站每日发码上限最后扣——per-email/per-IP 校验失败不烧全站额度，邮件发送失败退还全站额度与冷却（同邮箱小时/IP 上限保留防锤击）。错误码区分：只有同邮箱 60 秒冷却返回 429 `email_code_cooldown`（表示刚有验证码发出，App 按已发送处理）；同邮箱小时上限、同 IP 上限与全站熔断返回 429 `email_rate_limited`（本次未发码，App 不得误报已发送）。
- **注册门槛与多开**：同 IP 每日新建账号上限 `REGISTRATION_IP_DAILY_LIMIT`（默认 10）先扣、全站每日新建上限（默认 200）最后扣，已有账号登录不受影响；per-IP 校验失败不烧全站注册额度，建号失败/并发下实际是已有账号时退还已扣额度。邮箱身份按规范化地址去重：**只对已知支持子地址的域名剥 `+tag`**（gmail/googlemail、outlook/hotmail/live/msn（含 .co.uk）、icloud/me/mac、proton.me/protonmail/pm.me、fastmail.com；其他域名 `user+tag@` 与 `user@` 视为不同邮箱不误并），Gmail 再去点号、googlemail 统一 gmail，域名尾点（`user@example.com.`）规范化剥离；验证码仍发用户填写地址。一次性邮箱域名黑名单拒绝发码/绑邮箱（内置常见域名 + `DISPOSABLE_EMAIL_DOMAINS` 追加，含子域名与尾点写法，`mailinator.com.` 绕不过）；GitHub 已验证主邮箱若是一次性域名也不作账号邮箱（退到其他已验证邮箱）。GitHub 登录同 IP 每小时 60 次、同一 GitHub 令牌每小时 20 次。头像只接受 https + `*.githubusercontent.com`，存量污染地址出口过滤、App 侧同白名单且禁重定向。
- **GitHub 令牌 scope/audience（audience 默认强制）**：`GITHUB_TOKEN_ALLOWED_SCOPES` 默认 `read:user,user:email`（`wrangler.toml` 与代码默认一致，留空时代码默认同值；App 设备码流不申请 scope，`user`/`offline_access` 非只读、不在清单内），`/user` 响应头 `X-OAuth-Scopes` 可见的 classic PAT/OAuth token 必须为清单子集，否则 401 `github_token_scope_not_allowed`（GitHub App token 该头为空，无法据此判断、不拦截）。`GITHUB_OAUTH_CLIENT_ID` 已填 hulicode-app 的公开 client id（与 App 内置一致）；必须再用 `wrangler secret put GITHUB_OAUTH_CLIENT_SECRET` 配置其 client secret，网关调 GitHub check-a-token 接口确认令牌确由本应用签发，否则 401 `github_token_audience_mismatch`（响应缺 `app.client_id` 也按不匹配处理）。secret 未配置时 GitHub 登录直接 503 `github_audience_not_configured` fail-closed、`/health` `ok=false`，绝不静默放行其他应用签发的令牌；旧开关 `REQUIRE_GITHUB_AUDIENCE` 已废弃、改 `false` 不能关闭校验。部署本版前运营必须先配 secret 并自己 GitHub 登录一次确认不误杀，邮箱登录不受影响。
- **Turnstile（可选）**：配置 `TURNSTILE_SECRET_KEY` 后，邮箱发码与 GitHub 登录必须带 `turnstile_token` 并通过校验（未配置则只靠限流，不阻断现有登录）。启用时必须同时配置 `TURNSTILE_EXPECTED_HOSTNAMES` / `TURNSTILE_EXPECTED_ACTIONS`（逗号分隔，填 App 内 Turnstile widget 的 hostname 与 action），siteverify 返回值必须命中清单，防其他站点/动作的 token 重放；配了 secret 但清单为空时发码/GitHub 登录 503 `turnstile_misconfigured` fail-closed。**警告（强化）：App 发版支持传 token 之前严禁配置此 secret**，否则现有 App 登录会被 403 `turnstile_required` 全面拦住；当前 App 尚未支持传 token，必须保持未配置。误配时立即 `npx wrangler secret delete TURNSTILE_SECRET_KEY` 并确认 `/health` 的 `configured.turnstile=false`。
- **令牌**：默认 30 天有效；新登录撤销旧令牌（只保留最新 `TOKEN_MAX_ACTIVE` 个，默认 1，多设备登录会互踢）；退出登录即时撤销；D1 只存哈希。
- **模型与输出**：模型必须在显式白名单内，否则 403 `model_not_allowed`；`ALLOWED_MODELS` 为通配/留空时 `/v1` 整体 503 `allowed_models_not_explicit`。`/v1/models` 上游非标准响应不透传、直接 502。顶层未知字段剥离不透传，`service_tier` 剥离走默认档；音频/文件/视频等未计价能力深层键名扫描拒绝，图片单请求上限 20 张。所有已知输出上限字段（`max_tokens`/`max_completion_tokens`/`max_output_tokens`/`max_new_tokens`/`max_length`/`num_predict` 等别名）取较大值钳制到 `MAX_OUTPUT_TOKENS`，嵌套思考预算（`thinking.budget_tokens`/`reasoning.max_tokens` 等）只保留第一个出现的字段转发、其余删除（防多字段各钳制到上限被上游叠加生成），与输出上限**相加**纳入预扣（各自钳制、总量封顶 2 倍上限；转发 `max_tokens` 只写输出上限本身、与预扣对齐）；思考已启用但无预算字段时按上限预扣思考部分、结算退回；远程图片 URL 体积未知无法预扣、直接 400 拒绝（App 图片一律 `data:` 内嵌）；未知嵌套位置的输出上限类键名直接拒绝，`store`/`service_tier` 不转发，只保留一个规范字段转发、别名删除（防双字段低预扣），未传时显式写入；`n`/`best_of` 固定为 1；音频输出/联网搜索/`extra_body` 嵌套透传/托管工具（`tools` 只允许 `type=function`，web_search/file_search/code_interpreter/computer/mcp 等拒绝）直接 400 `unsupported_capability`。
- **额度**：每日请求数与 token 双限额（北京时间自然日）+ 全站日预算熔断 + 单账号/全站并发上限（默认 3/50，超限 429 `concurrent_limit_exceeded`）。请求先原子预扣「输入保守估算（文本字节/2；`data:` 媒体按解码后实际体积/2 预扣、图片下限 4000/张、其他下限 20000/份，大图不再只按份数低估，预扣超当日剩余额度直接 429 拒绝；未知扩展字段字符串也计入）+ 输出上限」，成功后按上游 `usage` 结算：多预扣退回，补扣今日封顶、超额逐日摊入未来债务（单日填到限额为止、最多摊 30 天，单请求透支不再只罚一天；流式自动注入 `stream_options.include_usage` 并旁路解析末尾 usage，流式另有总时长 30 分钟/总字节 20MB 上限 `STREAM_MAX_DURATION_MS`/`STREAM_MAX_BYTES`，超限截断并保留预扣、释放并发槽）；usage 畸形（`total_tokens: null`/空串/字符串/零总量等）不清零，保留预扣不全额退还。失败扣费：明确 4xx 参数错误全额退；429 扣次数；超时/连接错误/5xx/客户端断开扣次数 + 输入估算（连接错误只扣次数），不全额退款防免费重试消耗上游；拿不到 usage 时保留预估扣费。超额 429 `daily_quota_exceeded` / `daily_token_quota_exceeded` / `global_quota_exceeded` 并带 `Retry-After`。
- **限流**：`/v1` 每账号每分钟限流与上述登录限流均为 D1 原子条件更新（除发码 60 秒滑动冷却外为固定窗口，边界最多 2 倍突发）；释放邮箱用量墓碑在登录/绑定时以单个 D1 batch 事务原子消费（种回用量与删墓碑同批，失败墓碑保留待下次重试，不丢量）；标识符只存哈希。`rate_limits` 表未迁移时 fail-closed 503，不退回内存计数。清理为确定性节流（每 isolate 至多每分钟一次后台清理，不靠随机概率）；`bind_requests` 过期转 `expired` 并清目标邮箱/头像明文、终态清明文、终态满 30 天删除，且绑定发起/确认/取消路径同步执行同一清理。绑邮箱发码不预检冲突、验码后才查，防枚举邮箱注册状态。
- **请求体**：`/auth/*` 64KB、`/v1/chat/completions` 10MB，按**实际字节数**流式限长（不信任 `Content-Length`），超限 413 `request_too_large`；对话请求会解析 JSON 后转发钳制后的参数，不再盲透传原始流。
- 带 `Origin` 请求头的浏览器跨站请求会被拒绝（403）；原生 App 请求不带 `Origin`，不受影响。

## 错误码

错误统一为 OpenAI 风格：`{"error": {"message": "中文说明", "type": "...", "code": "..."}}`。

| 状态 | code | 说明 |
| --- | --- | --- |
| 400 | `invalid_email` / `disposable_email_not_allowed` / `invalid_code` / `code_expired` / `missing_github_token` / `missing_bind_id` / `keep_account_required` / `invalid_keep_account` / `unsupported_capability` | 参数/验证码/一次性邮箱/未计价能力问题；确认合并未选保留账号或选择不正确 |
| 401 | `invalid_token` / `invalid_github_token` / `github_token_scope_not_allowed` / `github_token_audience_mismatch` | huli 令牌或 GitHub 令牌无效；GitHub 令牌 scope 超出允许清单 / 非本应用签发（audience 默认强制校验） |
| 403 | `model_not_allowed` / `turnstile_required` / `turnstile_failed` / `origin_not_allowed` | 模型不在白名单 / 人机验证 / 跨站 |
| 404 | `model_not_found` / `bind_not_found` | 上游称模型不存在 / 绑定确认单不存在 |
| 409 | `account_conflict` / `github_already_bound` / `email_already_bound` / `bind_conflict` / `bind_cancelled` / `bind_already_confirmed` / `bind_in_flight_chat` | 两账号已绑不同 GitHub 不能合并 / 已绑其他 GitHub 或邮箱（不能换绑）/ 绑定状态已变化需重新发起 / 待确认单已取消或已确认 / 有在途对话，结束后再确认绑定 |
| 410 | `bind_expired` | 待确认绑定已过期（10 分钟），需重新发起 |
| 413 | `request_too_large` | 请求体超限 |
| 429 | `rate_limit_exceeded` / `daily_quota_exceeded` / `daily_token_quota_exceeded` / `global_quota_exceeded` / `concurrent_limit_exceeded` / `email_code_cooldown` / `email_rate_limited` / `too_many_attempts` / `auth_rate_limited` / `registration_rate_limited` / `upstream_rate_limited` | 各类限流/超额/并发/全站熔断，带 `Retry-After`；`email_code_cooldown` 仅同邮箱 60 秒冷却（刚发过码），其余发码限流为 `email_rate_limited` |
| 502 | `upstream_unavailable` / `upstream_error` / `upstream_auth_failed` / `github_unavailable` / `mail_send_failed` | 上游连接/服务/鉴权异常（上游 401/403 不透传为用户令牌无效） |
| 501 | `mail_not_configured` | 邮件发送未配置，邮箱登录/绑邮箱不可用 |
| 503 | `upstream_not_configured` / `model_list_unavailable` / `rate_limit_unavailable` / `bind_unavailable` / `migration_required` / `github_audience_not_configured` | 未配置 / 白名单拉取失败 / 限流存储故障 / 绑定表未迁移 / 迁移未完成 fail-closed（先审计+迁移，查 /health）/ GitHub audience secret 未配置（先 `wrangler secret put GITHUB_OAUTH_CLIENT_SECRET`） |
| 504 | `upstream_timeout` | 网关等上游响应头超时，或上游返回 504/408；App 据此走 504 瘦身重试与退避 |

上游其他 4xx 保留状态码、code 归一化为 `upstream_invalid_request` 并保留上游 message（截断 300 字）；流式已开始后的流内错误 chunk 原样透传。

## 已知残留

- 除发码滑动冷却外的固定窗口限流在窗口边界可短时 2 倍突发；并发槽位靠过期自动释放，流式总时长上限默认 30 分钟、超限截断。
- 失败扣费后反复触发超时仍消耗上游资源（扣次数+输入估算封顶单账号成本，全站熔断封顶总成本）；如被滥用可在 Cloudflare 面板加 Rate Limiting / WAF 规则。无幂等键去重，App 重试按新请求计。
- Turnstile 默认未启用（需 App 先支持传 token），GitHub 小号多开靠全站熔断兜底；攻击者可刷满某邮箱的发码限额使其暂时收不到验证码，启用 Turnstile 或面板 Rate Limiting 规则可缓解。一次性邮箱存量账号将无法再用邮箱验证码登录（审计脚本第 4 节提前处置）。
- 输入 token 为保守粗估，实际以 usage 结算；上游不返回 usage 时按预估扣费，可能略多扣。结算债务逐日摊入未来（单日封顶、最多 30 天），超出 30 天部分不再追扣。
- 待确认绑定单终态 30 天后清理、目标邮箱明文终态即清空；绑定不提供解绑，绑错只能靠审计定位后人工处理。登录态令牌被盗时攻击者仍可发起并确认绑定自己的 GitHub/邮箱（两步确认防误合并、不防令牌被盗）。服务端已支持确认二次证明（`REQUIRE_BIND_CONFIRM_REPROOF=true` 时确认须带 `github_token` 或邮箱验证码且与待确认单一致），但当前 App 确认请求只带 `bind_id`/`keep_account_id`，App 支持传 reproof 前开关保持关，属已知残留；审计表可追溯合并来源。
- Turnstile 未启用（App 未支持传 token）；启用时须同时配 hostname/action 清单。GitHub 令牌 audience 默认强制、需配置 client secret（未配置 GitHub 登录 fail-closed），scope 对 GitHub App token 不可见。在途对话槽位带心跳续期，超长流式期间合并守卫持续有效。App 优先走自有域名 `gateway.huliaiya.icu`（wrangler.toml custom_domain），`workers.dev` 保留作兜底入口（`workers_dev = true` 不要关），两入口任一可达即可登录；WAF/Rate Limiting 规则必须两个 hostname 都配，只配自有域名挡不住直打 workers.dev。额度排程：`/auth/me` 的 `quota.reset_at` 与额度 429 的 `Retry-After` / `X-Quota-Reset-At` 头给出北京时间午夜重置时刻，App 应读它安排重试；403 `models_closed`/`registration_closed` 不是额度问题，不要按额度排程自动重试。后台仍是单角色全权（无二次证明/分权），属已知残留。
