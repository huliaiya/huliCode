# huli-gateway

huli 公益站账号体系 Cloudflare Worker：GitHub / 邮箱验证码登录、账号令牌、每日额度，以及 OpenAI 兼容的 `/v1/models` 与 `/v1/chat/completions` 代理（流式透传）。

上游密钥只放在 Worker 环境变量里，不下发到 App；账号令牌与邮箱验证码在 D1 中只保存 SHA-256 哈希；Worker 不记录对话内容与令牌日志。

## 文件

- `src/index.js`：Worker 入口（无第三方依赖）
- `wrangler.toml`：部署配置（D1 绑定、非敏感变量）
- `schema.sql`：D1 表结构（`accounts` / `tokens` / `email_codes` / `usage_daily`）

## 部署步骤

前置：已注册 Cloudflare 账号，本机有 Node.js，命令均在本目录执行。

### 1. 创建 D1 数据库

```bash
cd cloudflare/huli-gateway
npx wrangler login
npx wrangler d1 create huli-gateway
```

把输出的 `database_id` 填进 `wrangler.toml`，替换占位符 `REPLACE_WITH_D1_DATABASE_ID`。

### 2. 执行表结构

```bash
npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
```

（本地调试可用 `--local` 代替 `--remote`，再配合 `npx wrangler dev`。）

### 3. 设置变量与密钥

在 `wrangler.toml` 的 `[vars]` 中填写非敏感配置：

- `UPSTREAM_BASE_URL`：上游 OpenAI 兼容地址，带或不带 `/v1` 结尾均可
- `MAIL_API_URL` / `MAIL_FROM`：邮件发送接口与发件人（不填则邮箱登录返回 501 `mail_not_configured`，GitHub 登录不受影响）
- 按需调整 `DAILY_REQUEST_LIMIT`（默认 200）、`RATE_LIMIT_PER_MINUTE`（默认 20）、`TOKEN_TTL_DAYS`（默认 90）

密钥用 secret 设置，不要写进仓库：

```bash
npx wrangler secret put UPSTREAM_API_KEY
npx wrangler secret put MAIL_API_KEY
```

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
# {"ok":true,"configured":{"upstream":true,"mail":true}}
```

`configured.upstream` / `configured.mail` 为 `false` 时，回到第 3 步检查变量与密钥是否齐全。

### 5. 填进 App

把部署得到的 workers.dev 地址（不带末尾斜杠）填进 App 的常量 `DEFAULT_HULI_GATEWAY_URL`，重新构建 App 即可。之后如绑定自定义域名，只需更新该常量。

## 接口一览

| 方法与路径 | 鉴权 | 说明 |
| --- | --- | --- |
| `GET /health` | 无 | 健康检查与上游/邮件配置状态 |
| `POST /auth/github` | 请求体 `{"github_token": "..."}` | 用 GitHub 令牌换 huli 账号令牌；Worker 调 `api.github.com/user` 验证，不保存 GitHub 令牌 |
| `POST /auth/email/request` | 请求体 `{"email": "..."}` | 发送 6 位邮箱验证码（10 分钟有效）；未配置邮件时 501 `mail_not_configured`；同邮箱每小时最多 5 次、同 IP 每小时最多 20 次 |
| `POST /auth/email/verify` | 请求体 `{"email": "...", "code": "123456"}` | 校验验证码（最多尝试 5 次）并签发令牌 |
| `GET /auth/me` | `Authorization: Bearer <huli_令牌>` | 当前账号与今日额度（`daily_limit` / `used_today` / `remaining` / `reset_at`） |
| `POST /auth/logout` | `Authorization: Bearer <huli_令牌>` | 撤销当前令牌 |
| `GET /v1/models` | `Authorization: Bearer <huli_令牌>` | 透传上游模型列表 |
| `POST /v1/chat/completions` | `Authorization: Bearer <huli_令牌>` | 透传上游对话接口，支持流式响应；计入每日额度 |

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
    "provider": "github"
  }
}
```

## 规则说明

- 每日额度只统计 `POST /v1/chat/completions`，按北京时间自然日重置；超额返回 429 `daily_quota_exceeded`。每分钟速率限制作用于两个 `/v1` 接口（单实例内存计数）。
- 错误统一为 OpenAI 风格：`{"error": {"message": "中文说明", "type": "...", "code": "..."}}`；鉴权失败 401，限流/超额 429 并带 `Retry-After`。
- 带 `Origin` 请求头的浏览器跨站请求会被拒绝（403）；原生 App 请求不带 `Origin`，不受影响。
- 请求体大小上限：`/auth/*` 64KB，`/v1/chat/completions` 10MB（按 `Content-Length` 检查）。
- 账号令牌默认 90 天有效，可通过退出登录即时撤销；D1 中只存哈希，泄露数据库也无法还原令牌。
