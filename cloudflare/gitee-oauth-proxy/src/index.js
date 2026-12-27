// HuliCode Gitee OAuth 代换 Worker。
// Gitee 换 token 必须带 client_secret，secret 只存 Worker 环境变量（加密），
// 绝不进代码仓库、绝不下发到 App。App 只把一次性授权码 / refresh token
// 发到这里，Worker 带 secret 向 Gitee 换令牌并原样返回。
// 不记录 code / token / secret 日志。

const GITEE_TOKEN_URL = "https://gitee.com/oauth/token";
const EXPECTED_REDIRECT_URI = "http://127.0.0.1:53682/oauth/gitee/callback";
const MAX_BODY_BYTES = 4096;
// 基本限流：同一 IP 每分钟最多 20 次（内存计数，单 isolate 内有效，
// 只作滥用防护；Cloudflare 面板可再加 Rate Limiting 规则）。
const RATE_LIMIT = 20;
const RATE_WINDOW_MS = 60_000;
const hits = new Map();

function json(status, obj) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store" },
  });
}

function rateLimited(ip) {
  const now = Date.now();
  const arr = (hits.get(ip) || []).filter((t) => now - t < RATE_WINDOW_MS);
  arr.push(now);
  hits.set(ip, arr);
  if (hits.size > 10000) hits.clear();
  return arr.length > RATE_LIMIT;
}

async function exchange(env, params) {
  const form = new URLSearchParams({
    client_id: env.GITEE_CLIENT_ID,
    client_secret: env.GITEE_CLIENT_SECRET,
    ...params,
  });
  const resp = await fetch(GITEE_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
    body: form.toString(),
  });
  const text = await resp.text();
  // 原样透传 Gitee 的状态码与 JSON（access_token / refresh_token / error）。
  return new Response(text, {
    status: resp.status,
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store" },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method !== "POST" || !["/gitee/token", "/gitee/refresh"].includes(url.pathname)) {
      return json(404, { error: "not_found" });
    }
    // 只允许无 Origin 的原生 App 请求；浏览器跨站请求一律拒绝（无 CORS 头）。
    if (request.headers.get("Origin")) return json(403, { error: "origin_not_allowed" });
    if (!env.GITEE_CLIENT_ID || !env.GITEE_CLIENT_SECRET) {
      return json(500, { error: "proxy_not_configured" });
    }
    const ip = request.headers.get("CF-Connecting-IP") || "unknown";
    if (rateLimited(ip)) return json(429, { error: "rate_limited" });
    const len = Number(request.headers.get("Content-Length") || 0);
    if (len > MAX_BODY_BYTES) return json(413, { error: "body_too_large" });
    let body;
    try {
      body = await request.json();
    } catch {
      return json(400, { error: "invalid_json" });
    }
    if (url.pathname === "/gitee/token") {
      const code = typeof body.code === "string" ? body.code.trim() : "";
      if (!code || code.length > 512) return json(400, { error: "invalid_code" });
      // 回调地址固定校验，防把代换当成任意应用的换码通道。
      if (body.redirect_uri !== EXPECTED_REDIRECT_URI) {
        return json(400, { error: "invalid_redirect_uri" });
      }
      return exchange(env, {
        grant_type: "authorization_code",
        code,
        redirect_uri: EXPECTED_REDIRECT_URI,
      });
    }
    const refreshToken = typeof body.refresh_token === "string" ? body.refresh_token.trim() : "";
    if (!refreshToken || refreshToken.length > 512) {
      return json(400, { error: "invalid_refresh_token" });
    }
    return exchange(env, { grant_type: "refresh_token", refresh_token: refreshToken });
  },
};
