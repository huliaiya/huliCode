# HuliCode Gitee OAuth 代换 Worker

Gitee 官方只有授权码模式，换 token 必须带 `client_secret`，且无设备码/PKCE。
Secret 写进 App 会被拆包提取，所以放在这个 Cloudflare Worker 的加密环境变量里：
App 把一次性授权码（或 refresh token）发给 Worker，Worker 带 secret 向
`https://gitee.com/oauth/token` 换令牌并原样返回。授权码/令牌会经过 Worker，
Worker 不记录任何 code/token 日志。

## 接口

- `POST /gitee/token`，JSON：`{"code": "...", "redirect_uri": "http://127.0.0.1:53682/oauth/gitee/callback"}`
- `POST /gitee/refresh`，JSON：`{"refresh_token": "..."}`

只接受无 `Origin` 的原生请求（浏览器跨站拒绝），同 IP 每分钟限 20 次。

## 部署

```bash
cd cloudflare/gitee-oauth-proxy
npm i -g wrangler        # 或 npx wrangler
wrangler login
wrangler secret put GITEE_CLIENT_SECRET   # 粘贴 Gitee 应用详情页的 Client Secret
wrangler deploy
```

部署后得到地址如 `https://hulicode-gitee-oauth.<你的子域>.workers.dev`，
把它填进 App 代码常量 `GitOAuth.DEFAULT_GITEE_PROXY_URL`（或在 App 的
Gitee 一键授权配置里手动填「代换地址」）。填好后 Gitee 一键授权不用再填 Secret；
代换不可用时 App 自动回退本机 Secret 流程。

注意：`wrangler.toml` 里的 `GITEE_CLIENT_ID` 必须与 Secret 对应同一个 Gitee 应用，
且该应用回调地址为 `http://127.0.0.1:53682/oauth/gitee/callback`。
