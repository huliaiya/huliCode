# hulicode 免费模型免鉴权代理

免费网关 `aiapi.huliaiya.icu`（New API）的 `/v1/*` 必须带令牌，软件空 Key 直连返回 401。本 Worker 绑 `aiapi.huliaiya.icu/v1/*` 路由，按客户端是否带凭据分流：

- **不带凭据（免费通道）**：服务端注入免费令牌后回源，软件保持空 Key、不用用户填 Key，共享令牌不进客户端；只放行免费模型，并按 IP 限流防刷（见「免费防刷」）。
- **带自备凭据（付费通道，SVIP 等）**：Authorization / x-api-key / x-goog-api-key / api-key 原样透传回源 New API，不注入免费令牌、不锁模型，但只放行生成与模型类端点白名单（见「口径」）。新建自定义渠道填付费 Key 拉模型，返回的是该 Key 实际可用的全部模型，而不是只有 `huli-free`。

## 部署

1. 在 New API 后台为免费模型 `huli-free` 建一个专用令牌（只开该模型、设额度/限流）。
2. `wrangler secret put FREE_GATEWAY_TOKEN` 填入该令牌（只放 Worker 环境，不进仓库、不发聊天）。
3. **生产建议绑 D1 做精确限流计数**（见下），不绑也能跑，但计数只在单 isolate 内存里、多 isolate 不精确。
4. `wrangler deploy`，确认路由 `aiapi.huliaiya.icu/v1/*` 生效。**改完本 Worker 必须重新部署，线上旧版会继续按旧口径放行。**
5. 验证：
   - 空 Key 请求 `POST https://aiapi.huliaiya.icu/v1/chat/completions`（model `huli-free`）应正常返回；空 Key 调其它模型应被本 Worker 拒绝。
   - 带付费 Key 请求 `GET https://aiapi.huliaiya.icu/v1/models` 应返回该 Key 的全部模型；带付费 Key 调付费模型应正常返回；带付费 Key 打白名单外端点（如 `/v1/files`）应被本 Worker 403。
   - 同一 IP 快速连打免费端点超过每分钟上限应返回 429 并带 `Retry-After`。

## 免费防刷

免鉴权入口任何人都能打，软件侧的每天 1000 次限制挡不住绕过软件直连的人，所以服务端自己设闸：

- **每分钟限流**：按 `cf-connecting-ip`（只信 Cloudflare 注入的这个头，不信可伪造的转发头），默认 **20 次/分钟/IP**，含模型列表，在读请求体之前判定。
- **每 IP 每日额度**：默认 **1000 次/天/IP**（上海时区日期，与软件侧口径一致），只计 `chat/completions`、`responses` 生成请求，模型列表不占日额度；参数校验通过后才扣，无效请求不烧日额度。
- **全局每日上限**：默认 **20000 次/天**（全部免费生成请求合计），保护免费令牌额度不被单日刷穿。
- 超限返回 **429**（`type: rate_limit_error`）并带 `Retry-After` 秒数。IP 只以 SHA-256 摘要进入计数键，不存原文。
- 限额都可用 env 调整（`wrangler.toml` 的 `[vars]` 或控制台变量），`0` 表示关闭该项：
  - `FREE_PER_MINUTE_LIMIT`（默认 20）
  - `FREE_DAILY_LIMIT`（默认 1000）
  - `FREE_GLOBAL_DAILY_LIMIT`（默认 20000）

### 计数存储（生产应绑 D1）

优先级：**D1 > KV > 内存**。

- **D1（推荐，精确）**：绑定名 `FREE_RATE_LIMIT_DB`。计数用单条 UPSERT 原子自增，多 isolate 共享同一计数；表 `free_rate_limit` 首次请求时自动建，过期桶在每个上海日第一次全局计数时顺手清理。
- **KV（尽力而为）**：绑定名 `FREE_RATE_LIMIT_KV`。KV 读-改-写不是原子的，并发下会少计，同键写入还有平台节流，只适合没有 D1 时的过渡。
- **内存（兜底）**：什么都不绑时用全局 Map。只在单个 isolate 内有效，isolate 扩容/回收后计数不共享、会重置，只能挡住最粗暴的单点连打，**不能当生产限流**。
- D1/KV 故障时自动回退内存计数，不因计数后端挂掉而整站拒绝免费用户，也不放行无限刷。

绑定示例（取消 `wrangler.toml` 里对应注释并填真实 ID；建库/建命名空间用 `wrangler d1 create hulicode-free-rate-limit` / `wrangler kv namespace create FREE_RATE_LIMIT_KV`）：

```toml
[[d1_databases]]
binding = "FREE_RATE_LIMIT_DB"
database_name = "hulicode-free-rate-limit"
database_id = "<wrangler d1 create 输出的 id>"

# 或（不如 D1 精确，二选一即可，两个都绑时用 D1）
# [[kv_namespaces]]
# binding = "FREE_RATE_LIMIT_KV"
# id = "<wrangler kv namespace create 输出的 id>"
```

注意 NAT/校园网/公司出口下多用户共用一个 IP，会共享每分钟与每日额度；20/min 对正常软件使用（并发 2）足够宽，误伤时先调 `FREE_PER_MINUTE_LIMIT` 再考虑放宽日额度。

## 口径

- 免费通道只放行 `GET /v1/models` 与 `POST /v1/chat/completions`、`/v1/responses`，且模型必须正是 `huli-free`。
- 免费请求体上限 **8MB**（按 UTF-8 字节计，超限 413）；`max_tokens` / `max_completion_tokens` / `max_output_tokens` 上限 **640000**（免费模型输出上限的产品口径，超限钳到上限不报错）；`n` 钳到 1；`tools` / `functions` 超过 **128** 个返回 400（不静默截断）。
- 付费透传端点白名单：`GET /v1/models`、`GET /v1/models/{id}`、`POST /v1/chat/completions`、`/v1/responses`、`/v1/completions`、`/v1/embeddings`、`/v1/moderations`、`/v1/messages`、`/v1/messages/count_tokens`、`/v1/images/generations`、`/v1/images/edits`、`/v1/images/variations`、`/v1/audio/transcriptions`、`/v1/audio/translations`、`/v1/audio/speech`。其余端点（含管理、账单、文件、微调）带 Key 也 403。
- 凭据只认请求头：`Authorization`（非空 Bearer 或其它形态）、`x-api-key`、`x-goog-api-key`、`api-key`、`api_key`，任一非空即走付费通道；空值视为没带凭据走免费通道。不认 `?key=` 之类查询串凭据。
- **查询串一律不转发回源**（免费与付费都不带）；付费透传只回源同一域名（不构成开放代理），剥离逐跳头、Cookie 与 `cf-*` / `x-forwarded-*` 头；凭据真伪、模型范围与额度由 New API 按该令牌判定。
- `/health` 只回 `{ "ok": true }`，不暴露令牌是否已配置等内部状态。（当前路由只绑 `/v1/*`，`/health` 线上并不可达，仅本地/加路由后可用。）
- 软件侧免费每天 1000 次硬限制与并发 2 不变；服务端 IP 限流与令牌额度是后面的闸。付费通道不计免费额度。
