# hulicode 免费模型免鉴权代理

免费网关 `aiapi.huliaiya.icu`（New API）的 `/v1/*` 必须带令牌，软件空 Key 直连返回 401。本 Worker 绑 `aiapi.huliaiya.icu/v1/*` 路由，在服务端注入令牌后回源，软件保持空 Key、不用用户填 Key，共享令牌不进客户端。

## 部署

1. 在 New API 后台为免费模型 `huli-free` 建一个专用令牌（只开该模型、设额度/限流）。
2. `wrangler secret put FREE_GATEWAY_TOKEN` 填入该令牌（只放 Worker 环境，不进仓库、不发聊天）。
3. `wrangler deploy`，确认路由 `aiapi.huliaiya.icu/v1/*` 生效。
4. 验证：空 Key 请求 `POST https://aiapi.huliaiya.icu/v1/chat/completions`（model `huli-free`）应正常返回；调其它模型应被本 Worker 拒绝。

## 口径

- 只放行 `GET /v1/models` 与 `POST /v1/chat/completions`、`/v1/responses`，且模型必须正是 `huli-free`。
- 客户端自带 Authorization 一律剥离，不转发用户凭据。
- 软件侧每天 1000 次硬限制与并发 2 不变；服务端令牌额度/限流是第二道闸。
