// hulicode 免费模型免鉴权代理（Cloudflare Worker）
//
// 背景：免费网关 aiapi.huliaiya.icu 是 New API，/v1/* 必须带令牌，
// 软件空 Key 直连返回 401 Invalid token。共享令牌绝不能写进客户端
// （APK 可提取），改为本 Worker 在服务端注入。同一域名同时是付费
// 网关入口（SVIP 等自备 Key 可调更多模型），路由绑 /v1/* 后必须
// 按客户端是否带凭据分流，否则付费 Key 会被免费令牌顶掉、拉模型
// 只剩 huli-free：
// - 带自备凭据（Authorization / x-api-key 非空）：原样透传回源
//   New API，不注入免费令牌、不锁模型、不限制端点，拉模型返回
//   该 Key 实际可用的全部模型；凭据真伪与额度由 New API 判定。
// - 不带凭据：免费通道，注入环境密钥，只放行免费模型 huli-free
//   与只读模型列表，其余一律拒绝。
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
      return json({
        ok: true,
        model: FREE_MODEL,
        tokenConfigured: Boolean(env.FREE_GATEWAY_TOKEN),
        paidPassthrough: true,
      });
    }

    // 付费通道：客户端带了自备 Key 就原样透传，绝不用免费令牌覆盖。
    // 空 Bearer / 空 x-api-key 视为没带凭据，仍走下面的免费通道。
    if (hasClientCredential(request.headers)) {
      return passthrough(request);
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
    return stripSetCookie(upstream);
  },
};

/** 客户端是否带了非空自备凭据（Bearer 令牌或 x-api-key）。 */
function hasClientCredential(headers) {
  const authorization = (headers.get("Authorization") || "").trim();
  if (authorization) {
    const bearer = /^Bearer(?:\s+(.+))?$/i.exec(authorization);
    // "Bearer" 后面没令牌不算带凭据；其它形态（Basic 等）原样透传给源站判定。
    if (!bearer || (bearer[1] || "").trim()) return true;
  }
  return Boolean((headers.get("x-api-key") || "").trim());
}

/**
 * 付费透传：方法、路径、查询、请求体与鉴权头原样回源同一域名。
 * 只剥离逐跳头、Cookie 与 Cloudflare 注入头（cf-*），不注入免费令牌，
 * 不锁模型与端点——SVIP 等 Key 拉模型/调用范围完全由 New API 按
 * 该令牌的权限返回。回源目标固定为本域名，不构成开放代理。
 */
async function passthrough(request) {
  const headers = new Headers();
  for (const [name, value] of request.headers) {
    const lower = name.toLowerCase();
    if (
      lower === "host" ||
      lower === "content-length" ||
      lower === "connection" ||
      lower === "cookie" ||
      lower.startsWith("cf-") ||
      lower.startsWith("x-forwarded-")
    ) {
      continue;
    }
    headers.set(name, value);
  }
  // 克隆原请求只换过滤后的头：方法/路径/查询/流式请求体原样保留，
  // 大上下文与图片请求不整包读入内存。子请求回源同域名不重触发路由。
  const upstream = await fetch(new Request(request, { headers, redirect: "manual" }));
  return stripSetCookie(upstream);
}

function stripSetCookie(upstream) {
  const responseHeaders = new Headers(upstream.headers);
  responseHeaders.delete("set-cookie");
  return new Response(upstream.body, {
    status: upstream.status,
    statusText: upstream.statusText,
    headers: responseHeaders,
  });
}

function json(value, status = 200) {
  return new Response(JSON.stringify(value), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}
