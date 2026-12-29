// hulicode 免费模型免鉴权代理（Cloudflare Worker）
//
// 背景：免费网关 aiapi.huliaiya.icu 是 New API，/v1/* 必须带令牌，
// 软件空 Key 直连返回 401 Invalid token。共享令牌绝不能写进客户端
// （APK 可提取），改为本 Worker 在服务端注入：
// - 路由绑 aiapi.huliaiya.icu/v1/*，拦截后注入环境密钥再回源；
// - 只放行免费模型 huli-free 与只读模型列表，其余一律拒绝；
// - 客户端自带的 Authorization 一律剥离，不转发任何用户凭据。
//
// 部署（控制台/wrangler，密钥只放 Worker 环境，不进仓库）：
//   wrangler secret put FREE_GATEWAY_TOKEN   # New API 里 huli-free 的令牌
//   wrangler deploy                          # 路由见 wrangler.toml
// 部署后软件空 Key 即可用；未部署前免费模型仍会 401。

const FREE_MODEL = "huli-free";
const MAX_BODY_BYTES = 32 * 1024 * 1024;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (path === "/health") {
      return json({ ok: true, model: FREE_MODEL, tokenConfigured: Boolean(env.FREE_GATEWAY_TOKEN) });
    }
    if (!env.FREE_GATEWAY_TOKEN) {
      return json({ error: { message: "free proxy token not configured", type: "free_proxy_error" } }, 503);
    }

    const isModels = request.method === "GET" && path === "/v1/models";
    const isChat = request.method === "POST" &&
      (path === "/v1/chat/completions" || path === "/v1/responses");
    if (!isModels && !isChat) {
      return json({ error: { message: "only free model endpoints are allowed", type: "free_proxy_error" } }, 403);
    }

    let body = null;
    if (isChat) {
      const text = await request.text();
      if (text.length > MAX_BODY_BYTES) {
        return json({ error: { message: "request too large", type: "free_proxy_error" } }, 413);
      }
      let parsed;
      try { parsed = JSON.parse(text); } catch {
        return json({ error: { message: "invalid json", type: "free_proxy_error" } }, 400);
      }
      // 模型锁定：不许借免费代理调其它模型。
      if (parsed.model !== FREE_MODEL) {
        return json({ error: { message: "only huli-free is allowed", type: "free_proxy_error" } }, 403);
      }
      body = text;
    }

    const headers = new Headers();
    headers.set("Authorization", `Bearer ${env.FREE_GATEWAY_TOKEN}`);
    headers.set("Content-Type", "application/json");
    const accept = request.headers.get("Accept");
    if (accept) headers.set("Accept", accept);

    // 回源同一域名：Worker 子请求不重新触发路由，直接到源站 New API。
    const upstream = await fetch(url.toString(), {
      method: request.method,
      headers,
      body,
    });
    const responseHeaders = new Headers(upstream.headers);
    responseHeaders.delete("set-cookie");
    return new Response(upstream.body, {
      status: upstream.status,
      statusText: upstream.statusText,
      headers: responseHeaders,
    });
  },
};

function json(value, status = 200) {
  return new Response(JSON.stringify(value), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}
