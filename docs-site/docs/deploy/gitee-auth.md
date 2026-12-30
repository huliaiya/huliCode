# Gitee 一键授权配置


## 为什么需要代换 Worker

Gitee 官方只有授权码模式，换令牌必须带 Client Secret，且没有设备码、没有 PKCE。Secret 写进 App 会被拆包提取，所以放在 Cloudflare Worker（仓库 `cloudflare/gitee-oauth-proxy`）的加密环境变量里：App 把一次性授权码（或 refresh token）发给 Worker，Worker 带 Secret 向 Gitee 换令牌再返回。Worker 不记录任何授权码/令牌日志。

## 配置步骤

1. 打开 [Gitee 第三方应用](https://gitee.com/oauth/applications) 注册应用：
   - 回调地址原样填 `http://127.0.0.1:53682/oauth/gitee/callback`（App 在本机回环端口等回调，填错就回不来）；
   - 权限勾选仓库（projects）、Pull Requests、用户信息（user_info），与 App 申请的 scope `projects pull_requests user_info` 对应。
2. 创建后记下 Client ID 和 Client Secret。
3. 部署代换 Worker：

   ```bash
   cd cloudflare/gitee-oauth-proxy
   # 把 wrangler.toml 里的 GITEE_CLIENT_ID 换成你应用的（公开标识，可写配置）
   npx wrangler secret put GITEE_CLIENT_SECRET   # 粘贴 Client Secret，不要写进仓库
   npx wrangler deploy
   ```

4. 必须绑 D1 做原子限流（代换口无鉴权，限流是主要防线；默认 `REQUIRE_D1_RATE_LIMIT="true"`，未绑 D1 时代换口直接 503）：

   ```bash
   npx wrangler d1 create hulicode-gitee-oauth
   # 把输出的 database_id 填进 wrangler.toml 并取消 [[d1_databases]] 三行注释
   npx wrangler d1 execute hulicode-gitee-oauth --remote --file=./schema.sql
   npx wrangler deploy
   curl https://你的-worker-地址/health   # rate_backend 应为 "d1"
   ```

   `ALLOW_LEGACY_EXCHANGE` 默认 `"false"`（无本机秘密意图的旧代换默认拒绝；只在协调部署过渡期临时开启，且必须同时设 `ALLOW_LEGACY_EXCHANGE_UNTIL` 为未来 31 天内的 ISO 时间，缺期限/过期代码按关闭处理）。`wrangler.toml` 里 D1 绑定默认注释、database_id 为占位：部署前必须先建 D1、把真实 database_id 写回并取消注释（代码在 `REQUIRE_D1_RATE_LIMIT="true"` 且未绑 D1 时 fail-closed 返回 503，不会静默降级内存限流）；线上 Worker 是否已绑 D1、legacy 是否已关，须在 Cloudflare 控制台/两入口 `/health` 核对，仓库代码无法确认线上状态。
5. 把 App 代码 `GitOAuth.kt` 里两个常量改成你自己的，重新构建 App：
   - `DEFAULT_GITEE_CLIENT_ID` 改为你应用的 Client ID；
   - `DEFAULT_GITEE_PROXY_URL` 改为你 Worker 的地址。代换只在 Client ID 与内置默认一致时才走，两个必须配套改。
6. 在 App 里走一遍：Git 页钥匙图标 → 添加 Gitee 凭据 →「一键授权」，浏览器打开授权页、同意后自动回到 App 保存凭据，即配好。代换不可用时 App 会自动回退本机 Secret 流程。

## 不部署代换 Worker 的备选

不想部署 Worker 也可以：用户在 App 的 Gitee 一键授权配置里填自己注册应用的 Client ID 与 Client Secret（回调地址同样填上面的回环地址），Secret 只加密保存在本机、不进代码，授权码由 App 直接带 Secret 向 Gitee 换令牌。缺点是每个用户都要自己注册应用、手动填。

## 注意事项

- Client ID 是公开的可以写进配置，Client Secret 只能放 Worker secret（或用户本机加密保存），不要提交进仓库、不要下发到 App。
- 代换口带一次性意图校验与多维限流（同 IP / 同一授权码 / 全局），但 Gitee 无 PKCE，服务端无法把授权码与原授权请求密码学绑定；防线还包括授权码一次性短时效与限流，建议再在 Cloudflare 面板给该 Worker 加一条 Rate Limiting / WAF 规则兜底。细节见仓库 `cloudflare/gitee-oauth-proxy/README.md`。
- 完整变量说明见该目录的 `wrangler.toml` 注释。
- App 与 Worker 必须配套升级：新版 App 先向 Worker 登记一次性意图（`/gitee/intent`）再代换；旧版无意图回退已关闭：任一入口仍是无意图接口的旧版 Worker 时，App 拒绝无意图代换并轮换另一入口重试。部署后必须逐入口核对 `/health`：`version` 两入口一致、`legacy_exchange_allowed=false`、`rate_limit_pepper_configured=true`、`ready=true`。部署前先 `wrangler secret put RATE_LIMIT_PEPPER`（至少 16 字符随机串），未配置时代换口 503。Turnstile 尚未启用（App 不发送 token，强行配置 secret 会让代换全挂），`/health` 的 `turnstile_enabled` 明示状态。旧 huli-gateway 线上 Worker/D1/域名是否已删除须在 Cloudflare 控制台单独核对，仓库无法确认。
