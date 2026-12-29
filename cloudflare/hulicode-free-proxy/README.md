# hulicode 免费模型免鉴权代理

免费网关 `aiapi.huliaiya.icu`（New API）的 `/v1/*` 必须带令牌，软件空 Key 直连返回 401。本 Worker 绑 `aiapi.huliaiya.icu/v1/*` 路由，按客户端是否带凭据分流：

- **不带凭据（免费通道）**：服务端注入免费令牌后回源，软件保持空 Key、不用用户填 Key，共享令牌不进客户端；只放行免费模型。
- **带自备凭据（付费通道，SVIP 等）**：Authorization / x-api-key 原样透传回源 New API，不注入免费令牌、不锁模型、不限制端点。新建自定义渠道填付费 Key 拉模型，返回的是该 Key 实际可用的全部模型，而不是只有 `huli-free`。

## 部署

1. 在 New API 后台为免费模型 `huli-free` 建一个专用令牌（只开该模型、设额度/限流）。
2. `wrangler secret put FREE_GATEWAY_TOKEN` 填入该令牌（只放 Worker 环境，不进仓库、不发聊天）。
3. `wrangler deploy`，确认路由 `aiapi.huliaiya.icu/v1/*` 生效。**改完本 Worker 必须重新部署，线上旧版会继续剥掉付费 Key、只返回免费模型。**
4. 验证：
   - 空 Key 请求 `POST https://aiapi.huliaiya.icu/v1/chat/completions`（model `huli-free`）应正常返回；空 Key 调其它模型应被本 Worker 拒绝。
   - 带付费 Key 请求 `GET https://aiapi.huliaiya.icu/v1/models` 应返回该 Key 的全部模型；带付费 Key 调付费模型应正常返回。

## 口径

- 免费通道只放行 `GET /v1/models` 与 `POST /v1/chat/completions`、`/v1/responses`，且模型必须正是 `huli-free`。
- 付费透传只回源同一域名（不构成开放代理），剥离逐跳头、Cookie 与 `cf-*` 头；凭据真伪、模型范围与额度由 New API 按该令牌判定。
- 软件侧免费每天 1000 次硬限制与并发 2 不变；服务端令牌额度/限流是第二道闸。付费通道不计免费额度。
