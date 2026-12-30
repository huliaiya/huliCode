# HuliCode Gitee OAuth 代换 Worker

Gitee 官方只有授权码模式，换 token 必须带 `client_secret`，且无设备码/PKCE。
Secret 写进 App 会被拆包提取，所以放在这个 Cloudflare Worker 的加密环境变量里：
App 把一次性授权码（或 refresh token）发给 Worker，Worker 带 secret 向
`https://gitee.com/oauth/token` 换令牌并原样返回。授权码/令牌会经过 Worker，
Worker 不记录任何 code/token 日志。

## 接口

- `POST /gitee/intent`，JSON：`{"secret_hash": "<本机一次性秘密的 SHA-256>", "state_hash": "<授权 state 的 SHA-256，授权码流程必填>"}`，返回 `{"intent_id": "...", "expires_in": 600}`；意图 10 分钟过期、只能消费一次（消费即删行），只存哈希；登记有同 IP（代换口 2 倍）+ 全局限流，未过期意图全局上限 10000，过期/已用行登记与定期清理时删除。授权码代换的意图必须绑定 `state_hash`：登记时没带 `state_hash` 的意图不能换 code（只可用于 refresh 的无 state 流程），`local_secret` 至少 32 位且字符多样（App 为 32 字节随机 base64url）。
- `POST /gitee/token`，JSON：`{"code": "...", "redirect_uri": "http://127.0.0.1:53682/oauth/gitee/callback", "state": "...", "intent_id": "...", "local_secret": "..."}`；Worker 先过限流、再校验秘密/state 摘要与登记意图一致并消费意图后才代换（被限流拒绝不烧意图），无秘密或不符返回 403。
- `POST /gitee/refresh`，JSON：`{"refresh_token": "...", "intent_id": "...", "local_secret": "..."}`，同样必须先登记意图。
- `GET /health`：`{ok, ready, rate_backend, d1_required, legacy_exchange_allowed, turnstile, warnings}`；`warnings` 非空时 `ok`/`ready=false` 且返回 503（legacy 过渡期有意开启时亦然，代换口本身不受影响），部署后核验 D1 绑定是否生效（`rate_backend` 应为 `d1`、`legacy_exchange_allowed` 应为 `false`、`warnings=[]`）

**设计残留（明示，架构级）**：本机恶意应用抢占回环端口窃取 code 时没有 App 的一次性秘密，
无法直接经代换口换 token。但意图登记本身无鉴权，攻击者窃取后自行登记新意图（自选秘密）仍可代换——
Gitee 无 PKCE，服务端无法把 code 与原授权请求密码学绑定，也无法区分 App 登记与攻击者登记。
已收紧的是秘密强度、state 绑定与登记限流；防线还包括 code 一次性+短时效、refresh token
保密、多维限流与面板 WAF。部署顺序：先建 D1 并绑定（默认 `REQUIRE_D1_RATE_LIMIT="true"`，未绑代换口 503），再部署本 Worker；`ALLOW_LEGACY_EXCHANGE` 默认 `"false"`，只在协调部署过渡期临时开启且必须同时设 `ALLOW_LEGACY_EXCHANGE_UNTIL` 为未来 31 天内的 ISO 时间（缺期限/过期/过远代码按关闭处理），新 App 全量后改回 `"false"` 并清空期限（`/health` 的 `warnings` 会标出 `legacy_exchange_allowed` 或 `legacy_exchange_misconfigured_or_expired`，验收须清零）。仓库代码默认关闭不等于线上已关闭：线上旧 Worker 的实际变量值须在 Cloudflare 控制台核对，仓库无法确认。

只接受无 `Origin` 的原生请求（浏览器跨站拒绝 403 `origin_not_allowed`），回调地址固定校验，
请求体按实际字节数限长 4KB（413 `body_too_large`）。Gitee 返回的 JSON 原样透传状态码与正文；
上游超时（默认 15 秒）返回 504 `upstream_timeout`，连接失败 502 `upstream_unavailable`（授权码代换对瞬时故障内部重试，refresh 代换不重试、防轮换语义下烧掉新令牌），
非 JSON 正文归一化为 `upstream_error`。

## 限流（无鉴权口的主要防线）

每分钟固定窗口，超限 429 `rate_limited` 并带 `Retry-After`：

| 维度 | 默认上限 | 变量 |
| --- | --- | --- |
| 同 IP | 10 | `RATE_LIMIT_IP_PER_MINUTE` |
| 同一 code / refresh token（只存哈希） | 5 | `RATE_LIMIT_TOKEN_PER_MINUTE` |
| 全局（token/refresh 分池） | 每池 300/分钟 + 5000/小时 | `RATE_LIMIT_GLOBAL_PER_MINUTE` / `RATE_LIMIT_GLOBAL_PER_HOUR` |

存储按优先级自动选择：

1. **D1（推荐，原子）**：绑定名 `DB`，条件更新抢占，并发下不超发。表不存在时 Worker 会自动建表，也可先执行 `schema.sql`。
2. **KV（次选，非原子）**：绑定名 `RATE_LIMIT_KV`，读-改-写 + 最终一致，并发下可能多放行少量请求。
3. **内存兜底**：都没绑定时单 isolate 计数，多 isolate 下实际限额会成倍放大，只作最后防线。

限流存储故障时 fail-closed 返回 503 `rate_limit_unavailable`，不无限制放行。
可选 Turnstile：配置 `TURNSTILE_SECRET_KEY`（secret）后请求必须带 `turnstile_token`
且 `TURNSTILE_EXPECTED_HOSTNAMES`/`TURNSTILE_EXPECTED_ACTIONS` 必须同时填写，
否则 503；**当前 App 未传 token，严禁配置此 secret**，误配会让代换全挂，
误配时立即 `wrangler secret delete TURNSTILE_SECRET_KEY` 并确认 `/health`
`turnstile=false`。必填 `RATE_LIMIT_PEPPER`（secret，至少 16 字符；未配时代换口 503、`/health` 报 `rate_limit_pepper_not_configured`）
混入限流键哈希。Worker 输出结构化日志（路径/状态/限流后端，不记 IP/code/token）。
请求先校验格式/凭证/回调地址再扣限流，无效请求不烧全局/IP 配额；限流扣取顺序为 per-IP -> per-token -> 全局，全局额度最后扣，per-* 校验失败不烧全局额度，全局扣取失败退还已扣 per-* 额度；D1
`rate_limits` 过期行机会式清理（超过 2 小时删除），上游响应体 64KB 有界读取。
无论绑哪种存储，都建议再在 Cloudflare 面板给该 Worker 加一条 Rate Limiting / WAF 规则兜底。
注意：`wrangler.toml` 里 D1 绑定默认注释，但 `REQUIRE_D1_RATE_LIMIT = "true"` 时
未绑 D1 代换口直接 503 `rate_limit_backend_required` fail-closed（不退回内存限流
放大限额）。合并/部署前必须先建 D1、把 `database_id` 写回 `wrangler.toml` 并取消
绑定注释，部署后 `curl /health` 确认 `rate_backend: "d1"`。仓库部署会以
`wrangler.toml` 为准覆盖面板绑定，所以 database_id 必须写回仓库、不能只在面板绑。

启用 D1 限流（确切步骤，顺序不要反）：

```bash
cd cloudflare/gitee-oauth-proxy
npx wrangler login
npx wrangler d1 create hulicode-gitee-oauth
# 记下输出的 database_id，把 wrangler.toml 末尾注释的
# [[d1_databases]] 四行取消注释并填入：
#   [[d1_databases]]
#   binding = "DB"
#   database_name = "hulicode-gitee-oauth"
#   database_id = "<上一步输出的 id>"
# （database_id 必须写回仓库：只在面板绑定会被下次部署覆盖掉）
npx wrangler d1 execute hulicode-gitee-oauth --remote --file=./schema.sql
npx wrangler secret put GITEE_CLIENT_SECRET
npx wrangler deploy
curl https://gitee-oauth.huliaiya.icu/health
curl https://hulicode-gitee-oauth.huli-1ec.workers.dev/health
# 两入口都应 ok=true、rate_backend="d1"、d1_bound=true、
# 两入口 version 一致、legacy_exchange_allowed=false、rate_limit_pepper_configured=true、warnings=[]
```

**部署前 vars/secrets 对账（必做）**：`wrangler deploy` 会以 `wrangler.toml` 的 `[vars]` **覆盖**面板同名变量、并以 toml 的绑定为准覆盖面板绑定。部署前逐项核对 `[vars]` 全部键与线上实际值：`GITEE_CLIENT_ID`（必须与 secret 对应同一 Gitee 应用）、`RATE_LIMIT_IP_PER_MINUTE`、`RATE_LIMIT_TOKEN_PER_MINUTE`、`RATE_LIMIT_GLOBAL_PER_MINUTE`、`RATE_LIMIT_GLOBAL_PER_HOUR`、`REQUIRE_D1_RATE_LIMIT`（应 `"true"`）、`ALLOW_LEGACY_EXCHANGE`（应 `"false"`）与 `ALLOW_LEGACY_EXCHANGE_UNTIL`（应为空；过渡期临时开启须设未来 31 天内期限、新 App 全量后改回关闭并清空）、`TURNSTILE_EXPECTED_HOSTNAMES/ACTIONS`（未启用 Turnstile 时保持空、且不配 secret）、`UPSTREAM_TIMEOUT_MS`；想保留面板值先写回 toml。secret 核对名称：`GITEE_CLIENT_SECRET` 必配，`RATE_LIMIT_PEPPER` 必配（至少 16 字符，未配代换口 503），`TURNSTILE_SECRET_KEY` 当前不得配。双入口（自有域名 + workers.dev）面板 WAF / Rate Limiting 规则两个 hostname 都要配；Worker 拒绝非 https 请求（本地调试除外），面板同时开 Always Use HTTPS。

## 部署

先完成上节 D1 绑定步骤（建 D1、写回 `database_id`、跑 `schema.sql`），再：

```bash
cd cloudflare/gitee-oauth-proxy
npm i -g wrangler        # 或 npx wrangler
wrangler login
wrangler secret put GITEE_CLIENT_SECRET   # 粘贴 Gitee 应用详情页的 Client Secret
wrangler deploy
curl https://gitee-oauth.huliaiya.icu/health   # ok=true 且 warnings=[]
```

已部署地址 `https://hulicode-gitee-oauth.huli-1ec.workers.dev` 已填进 App 代码常量
`GitOAuth.DEFAULT_GITEE_PROXY_URL`（也可在 App 的 Gitee 一键授权配置里改「代换地址」）。
Gitee 一键授权不用再填 Secret；
代换不可用时 App 自动回退本机 Secret 流程。

注意：`wrangler.toml` 里的 `GITEE_CLIENT_ID` 必须与 Secret 对应同一个 Gitee 应用，
且该应用回调地址为 `http://127.0.0.1:53682/oauth/gitee/callback`。
生产 D1 `hulicode-gitee-oauth` 已创建、已执行 `schema.sql` 并在 `wrangler.toml` 绑定 `DB`。
