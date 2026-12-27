// HuliCode Gitee OAuth 代换 Worker。
// Gitee 换 token 必须带 client_secret，secret 只存 Worker 环境变量（加密），
// 绝不进代码仓库、绝不下发到 App。App 只把一次性授权码 / refresh token
// 发到这里，Worker 带 secret 向 Gitee 换令牌并原样返回。
// 不记录 code / token / secret 日志。
//
// 这是无鉴权口，限流是主要防线（防把代换当任意应用换码通道、刷 Gitee 配额）：
// - 优先 D1 原子条件更新限流（绑定名 DB，见 README；表不存在会自动建）；
// - 其次 KV（绑定名 RATE_LIMIT_KV，读-改-写非原子、最终一致，只作次选）；
// - 都没绑定时退回单 isolate 内存计数（多 isolate 下实际限额会放大，
//   部署时应绑 D1，或在 Cloudflare 面板加 Rate Limiting / WAF 规则兜底）。
// 限流维度：同 IP 每分钟、同一 code/refresh_token 哈希每分钟、全局每分钟。
// 扣取顺序 per-IP -> per-token -> 全局：全局额度最后扣，per-* 校验失败
// 不烧全局额度（防单 IP 垃圾请求耗尽全局代换额度）；全局扣取失败时
// 退还先前已扣的 per-* 额度。
// 请求先做格式/回调校验再扣限流，无效请求不烧全局/IP 配额；rate_limits
// 过期行机会式清理（概率触发），防轮换凭证制造海量行只增不删。

const GITEE_TOKEN_URL = "https://gitee.com/oauth/token";
const EXPECTED_REDIRECT_URI = "http://127.0.0.1:53682/oauth/gitee/callback";
const MAX_BODY_BYTES = 4096;
const RATE_WINDOW_MS = 60_000;

const memoryBuckets = new Map();

function parsePositiveInt(value, fallback) {
  const parsed = Number.parseInt(String(value ?? ""), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function ipLimitPerMinute(env) {
  return parsePositiveInt(env.RATE_LIMIT_IP_PER_MINUTE, 10);
}

function tokenLimitPerMinute(env) {
  return parsePositiveInt(env.RATE_LIMIT_TOKEN_PER_MINUTE, 5);
}

function globalLimitPerMinute(env) {
  return parsePositiveInt(env.RATE_LIMIT_GLOBAL_PER_MINUTE, 600);
}

function upstreamTimeoutMs(env) {
  return parsePositiveInt(env.UPSTREAM_TIMEOUT_MS, 15_000);
}

function json(status, obj, headers = {}) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json",
      "Cache-Control": "no-store",
      ...headers,
    },
  });
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(text),
  );
  return [...new Uint8Array(digest)]
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

function changesOf(result) {
  if (result && result.meta && typeof result.meta.changes === "number") {
    return result.meta.changes;
  }
  if (result && typeof result.changes === "number") return result.changes;
  return null;
}

async function claimD1(env, key, windowStart, limit, now) {
  const statement = () =>
    env.DB.prepare(
      `INSERT INTO rate_limits (key, window_start, count, updated_at)
       VALUES (?, ?, 1, ?)
       ON CONFLICT(key, window_start) DO UPDATE
          SET count = count + 1, updated_at = excluded.updated_at
        WHERE rate_limits.count < ?`,
    ).bind(key, windowStart, now, limit);
  try {
    return changesOf(await statement().run()) === 1;
  } catch (error) {
    const message = String((error && error.message) || error || "");
    if (!/no such table/i.test(message) || !message.includes("rate_limits")) {
      throw error;
    }
    // 绑了 D1 但没跑 schema 时自动建表后重试一次。
    await env.DB.prepare(
      `CREATE TABLE IF NOT EXISTS rate_limits (
         key TEXT NOT NULL,
         window_start INTEGER NOT NULL,
         count INTEGER NOT NULL DEFAULT 0,
         updated_at INTEGER NOT NULL,
         PRIMARY KEY (key, window_start)
       )`,
    ).run();
    return changesOf(await statement().run()) === 1;
  }
}

async function claimKv(env, key, windowStart, limit) {
  // KV 非原子：并发下可能多放行少量请求，D1 才是原子方案。
  const kvKey = `${key}:${windowStart}`;
  const current = Number.parseInt(
    (await env.RATE_LIMIT_KV.get(kvKey)) || "0",
    10,
  );
  if (Number.isFinite(current) && current >= limit) return false;
  await env.RATE_LIMIT_KV.put(kvKey, String((current || 0) + 1), {
    expirationTtl: 180,
  });
  return true;
}

const MEMORY_BUCKET_CAP = 10000;
function claimMemory(key, windowStart, limit) {
  const bucketKey = `${key}:${windowStart}`;
  // 确定性淘汰过期窗口（不靠概率）；当前窗口桶数达上限时新标识
  // fail-closed 拒绝，防轮换 IP/凭证把内存 Map 撑爆。内存限流只是
  // 无 D1/KV 时的兜底，多 isolate 下限额仍会放大，部署应绑 D1。
  if (memoryBuckets.size > 1000) {
    for (const [k, bucket] of memoryBuckets) {
      if (bucket.windowStart < windowStart) memoryBuckets.delete(k);
    }
  }
  let bucket = memoryBuckets.get(bucketKey);
  if (!bucket) {
    if (memoryBuckets.size >= MEMORY_BUCKET_CAP) return false;
    bucket = { windowStart, count: 0 };
    memoryBuckets.set(bucketKey, bucket);
  }
  if (bucket.count >= limit) return false;
  bucket.count += 1;
  return true;
}

// IPv6 按 /64 前缀归一，防轮换低 64 位地址绕过 per-IP 限流。
function normalizeIp(raw) {
  const value = String(raw || "unknown").trim().toLowerCase();
  if (!value.includes(":")) return value;
  const [head, tail] = value.split("::");
  const headParts = head ? head.split(":").filter(Boolean) : [];
  const tailParts = tail ? tail.split(":").filter(Boolean) : [];
  const missing = Math.max(0, 8 - headParts.length - tailParts.length);
  const parts = [...headParts, ...Array(missing).fill("0"), ...tailParts]
    .slice(0, 4)
    .map((part) => part.replace(/^0+(?=.)/, ""));
  while (parts.length < 4) parts.push("0");
  return `${parts.join(":")}::/64`;
}

// 原子（D1）/近似（KV、内存）限流抢占；存储故障时 fail-closed 返回 false 由调用方 429/503。
async function claimRateLimit(env, scope, identifier, limit) {
  const now = Date.now();
  const windowStart = Math.floor(now / RATE_WINDOW_MS) * RATE_WINDOW_MS;
  const retryAfterSec = Math.max(
    1,
    Math.ceil((windowStart + RATE_WINDOW_MS - now) / 1000),
  );
  const key = `${scope}:${await sha256Hex(`${scope}:${identifier}`)}`;
  let ok;
  if (env.DB && typeof env.DB.prepare === "function") {
    ok = await claimD1(env, key, windowStart, limit, now);
  } else if (env.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    ok = await claimKv(env, key, windowStart, limit);
  } else {
    ok = claimMemory(key, windowStart, limit);
  }
  return { ok, retryAfterSec, key, windowStart };
}

// 退还一次已扣限流额度（后续校验失败时用），best-effort。
async function releaseRateLimit(env, claim) {
  if (!claim || !claim.ok || !claim.key) return;
  claim.ok = false;
  try {
    if (env.DB && typeof env.DB.prepare === "function") {
      await env.DB.prepare(
        `UPDATE rate_limits SET count = MAX(count - 1, 0), updated_at = ?
          WHERE key = ? AND window_start = ?`,
      )
        .bind(Date.now(), claim.key, claim.windowStart)
        .run();
    } else if (env.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
      const kvKey = `${claim.key}:${claim.windowStart}`;
      const current = Number.parseInt(
        (await env.RATE_LIMIT_KV.get(kvKey)) || "0",
        10,
      );
      if (Number.isFinite(current) && current > 0) {
        await env.RATE_LIMIT_KV.put(kvKey, String(current - 1), {
          expirationTtl: 180,
        });
      }
    } else {
      const bucket = memoryBuckets.get(`${claim.key}:${claim.windowStart}`);
      if (bucket && bucket.count > 0) bucket.count -= 1;
    }
  } catch {
    // 退还失败不掩盖原始限流结果。
  }
}

// 机会式清理过期限流行（D1 路径；KV 靠 TTL、内存靠窗口淘汰）。
function scheduleRateLimitCleanup(env, ctx) {
  if (!env.DB || typeof env.DB.prepare !== "function") return;
  if (!ctx || typeof ctx.waitUntil !== "function") return;
  // 确定性节流：每 isolate 至多每分钟清理一次。
  const nowMs = Date.now();
  if (nowMs - (scheduleRateLimitCleanup.lastAt || 0) < 60_000) return;
  scheduleRateLimitCleanup.lastAt = nowMs;
  ctx.waitUntil(
    env.DB.prepare("DELETE FROM rate_limits WHERE window_start < ?")
      .bind(Date.now() - 2 * 60 * 60 * 1000)
      .run()
      .catch(() => {}),
  );
}

function rateLimitedResponse(claim) {
  return json(
    429,
    { error: "rate_limited" },
    { "Retry-After": String(claim.retryAfterSec) },
  );
}

// 按实际字节数限长读取请求体（Content-Length 可伪造/缺失）。
async function readBodyBytes(request, limit) {
  const rawLength = request.headers.get("Content-Length");
  if (rawLength) {
    const length = Number.parseInt(rawLength, 10);
    if (Number.isFinite(length) && length > limit) return null;
  }
  if (!request.body) return new Uint8Array(0);
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > limit) {
      await reader.cancel().catch(() => {});
      return null;
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return bytes;
}

async function exchange(env, params) {
  const form = new URLSearchParams({
    client_id: env.GITEE_CLIENT_ID,
    client_secret: env.GITEE_CLIENT_SECRET,
    ...params,
  });
  const controller = new AbortController();
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    controller.abort();
  }, upstreamTimeoutMs(env));
  let resp;
  try {
    resp = await fetch(GITEE_TOKEN_URL, {
      method: "POST",
      headers: {
        "Content-Type": "application/x-www-form-urlencoded",
        Accept: "application/json",
      },
      body: form.toString(),
      signal: controller.signal,
    });
  } catch {
    clearTimeout(timer);
    return timedOut
      ? json(504, { error: "upstream_timeout" })
      : json(502, { error: "upstream_unavailable" });
  }
  // 上游响应体有界读取（64KB + 同一超时计时），不无限缓冲。
  let text = "";
  try {
    if (resp.body) {
      const reader = resp.body.getReader();
      const decoder = new TextDecoder();
      let total = 0;
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        total += value.byteLength;
        if (total > 64 * 1024) {
          await reader.cancel().catch(() => {});
          return json(502, { error: "upstream_error" });
        }
        text += decoder.decode(value, { stream: true });
      }
      text += decoder.decode();
    }
  } catch {
    return timedOut
      ? json(504, { error: "upstream_timeout" })
      : json(502, { error: "upstream_unavailable" });
  } finally {
    clearTimeout(timer);
  }
  // Gitee 的 JSON（access_token / refresh_token / error）原样透传状态码与正文；
  // 非 JSON 正文不透传，归一化为明确错误码。
  let parsed = null;
  try {
    parsed = JSON.parse(text);
  } catch {
    parsed = null;
  }
  if (parsed && typeof parsed === "object") {
    return new Response(text, {
      status: resp.status,
      headers: {
        "Content-Type": "application/json",
        "Cache-Control": "no-store",
      },
    });
  }
  return json(resp.status >= 500 ? 502 : resp.status, {
    error: "upstream_error",
  });
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    if (
      request.method !== "POST" ||
      !["/gitee/token", "/gitee/refresh"].includes(url.pathname)
    ) {
      return json(404, { error: "not_found" });
    }
    // 只允许无 Origin 的原生 App 请求；浏览器跨站请求一律拒绝（无 CORS 头）。
    if (request.headers.get("Origin")) {
      return json(403, { error: "origin_not_allowed" });
    }
    if (!env.GITEE_CLIENT_ID || !env.GITEE_CLIENT_SECRET) {
      return json(500, { error: "proxy_not_configured" });
    }
    // 先校验请求格式/凭证/回调地址，再扣限流：无效请求不烧全局/IP 配额，
    // 防用垃圾请求 DoS 正常登录。请求体已按 4KB 限长，校验成本低。
    const bodyBytes = await readBodyBytes(request, MAX_BODY_BYTES).catch(
      () => null,
    );
    if (bodyBytes === null) return json(413, { error: "body_too_large" });
    let body;
    try {
      body = JSON.parse(new TextDecoder().decode(bodyBytes));
      if (!body || typeof body !== "object" || Array.isArray(body)) {
        throw new Error("not an object");
      }
    } catch {
      return json(400, { error: "invalid_json" });
    }
    const isTokenExchange = url.pathname === "/gitee/token";
    const credential = isTokenExchange
      ? typeof body.code === "string"
        ? body.code.trim()
        : ""
      : typeof body.refresh_token === "string"
        ? body.refresh_token.trim()
        : "";
    if (!credential || credential.length > 512) {
      return json(400, {
        error: isTokenExchange ? "invalid_code" : "invalid_refresh_token",
      });
    }
    if (isTokenExchange && body.redirect_uri !== EXPECTED_REDIRECT_URI) {
      return json(400, { error: "invalid_redirect_uri" });
    }
    const ip = normalizeIp(request.headers.get("CF-Connecting-IP"));
    const perClaims = [];
    try {
      const ipClaim = await claimRateLimit(
        env,
        "gitee_ip_minute",
        ip,
        ipLimitPerMinute(env),
      );
      if (!ipClaim.ok) return rateLimitedResponse(ipClaim);
      perClaims.push(ipClaim);
      // 同一授权码/refresh token 每分钟尝试上限，防重放锤击（只存哈希）。
      const tokenClaim = await claimRateLimit(
        env,
        isTokenExchange ? "gitee_code_minute" : "gitee_refresh_minute",
        credential,
        tokenLimitPerMinute(env),
      );
      if (!tokenClaim.ok) {
        for (const claim of perClaims) await releaseRateLimit(env, claim);
        return rateLimitedResponse(tokenClaim);
      }
      perClaims.push(tokenClaim);
      // 全局额度最后扣：per-IP/per-token 失败不烧全局。
      const globalClaim = await claimRateLimit(
        env,
        "gitee_global_minute",
        "global",
        globalLimitPerMinute(env),
      );
      if (!globalClaim.ok) {
        for (const claim of perClaims) await releaseRateLimit(env, claim);
        return rateLimitedResponse(globalClaim);
      }
    } catch {
      for (const claim of perClaims) await releaseRateLimit(env, claim);
      // 限流存储故障 fail-closed，不无限制放行代换。
      return json(503, { error: "rate_limit_unavailable" });
    }
    scheduleRateLimitCleanup(env, ctx);
    if (isTokenExchange) {
      return exchange(env, {
        grant_type: "authorization_code",
        code: credential,
        redirect_uri: EXPECTED_REDIRECT_URI,
      });
    }
    return exchange(env, {
      grant_type: "refresh_token",
      refresh_token: credential,
    });
  },
};
