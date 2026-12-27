# HuliCode Gitee OAuth 代换 Worker

Gitee 官方只有授权码模式，换 token 必须带 `client_secret`，且无设备码/PKCE。
Secret 写进 App 会被拆包提取，所以放在这个 Cloudflare Worker 的加密环境变量里：
App 把一次性授权码（或 refresh token）发给 Worker，Worker 带 secret 向
`https://gitee.com/oauth/token` 换令牌并原样返回。授权码/令牌会经过 Worker，
Worker 不记录任何 code/token 日志。

## 接口

- `POST /gitee/token`，JSON：`{"code": "...", "redirect_uri": "http://127.0.0.1:53682/oauth/gitee/callback"}`
- `POST /gitee/refresh`，JSON：`{"refresh_token": "..."}`

只接受无 `Origin` 的原生请求（浏览器跨站拒绝 403 `origin_not_allowed`），回调地址固定校验，
请求体按实际字节数限长 4KB（413 `body_too_large`）。Gitee 返回的 JSON 原样透传状态码与正文；
上游超时（默认 15 秒）返回 504 `upstream_timeout`，连接失败 502 `upstream_unavailable`，
非 JSON 正文归一化为 `upstream_error`。

## 限流（无鉴权口的主要防线）

每分钟固定窗口，超限 429 `rate_limited` 并带 `Retry-After`：

| 维度 | 默认上限 | 变量 |
| --- | --- | --- |
| 同 IP | 10 | `RATE_LIMIT_IP_PER_MINUTE` |
| 同一 code / refresh token（只存哈希） | 5 | `RATE_LIMIT_TOKEN_PER_MINUTE` |
| 全局 | 600 | `RATE_LIMIT_GLOBAL_PER_MINUTE` |

存储按优先级自动选择：

1. **D1（推荐，原子）**：绑定名 `DB`，条件更新抢占，并发下不超发。表不存在时 Worker 会自动建表，也可先执行 `schema.sql`。
2. **KV（次选，非原子）**：绑定名 `RATE_LIMIT_KV`，读-改-写 + 最终一致，并发下可能多放行少量请求。
3. **内存兜底**：都没绑定时单 isolate 计数，多 isolate 下实际限额会成倍放大，只作最后防线。

限流存储故障时 fail-closed 返回 503 `rate_limit_unavailable`，不无限制放行。
请求先校验格式/凭证/回调地址再扣限流，无效请求不烧全局/IP 配额；限流扣取顺序为 per-IP -> per-token -> 全局，全局额度最后扣，per-* 校验失败不烧全局额度，全局扣取失败退还已扣 per-* 额度；D1
`rate_limits` 过期行机会式清理（超过 2 小时删除），上游响应体 64KB 有界读取。
无论绑哪种存储，都建议再在 Cloudflare 面板给该 Worker 加一条 Rate Limiting / WAF 规则兜底。
注意：`wrangler.toml` 里 D1 绑定默认注释，未绑时跑内存兜底多 isolate 放大限额，
部署时务必绑 D1 并核验（仓库内无法验证线上实际绑定）。

启用 D1 限流：

```bash
cd cloudflare/gitee-oauth-proxy
npx wrangler d1 create hulicode-gitee-oauth
# 把输出的 database_id 填进 wrangler.toml 并取消 [[d1_databases]] 三行注释
npx wrangler d1 execute hulicode-gitee-oauth --remote --file=./schema.sql
npx wrangler deploy
```

## 部署

```bash
cd cloudflare/gitee-oauth-proxy
npm i -g wrangler        # 或 npx wrangler
wrangler login
wrangler secret put GITEE_CLIENT_SECRET   # 粘贴 Gitee 应用详情页的 Client Secret
wrangler deploy
```

已部署地址 `https://hulicode-gitee-oauth.huli-1ec.workers.dev` 已填进 App 代码常量
`GitOAuth.DEFAULT_GITEE_PROXY_URL`（也可在 App 的 Gitee 一键授权配置里改「代换地址」）。
Gitee 一键授权不用再填 Secret；
代换不可用时 App 自动回退本机 Secret 流程。

注意：`wrangler.toml` 里的 `GITEE_CLIENT_ID` 必须与 Secret 对应同一个 Gitee 应用，
且该应用回调地址为 `http://127.0.0.1:53682/oauth/gitee/callback`。
