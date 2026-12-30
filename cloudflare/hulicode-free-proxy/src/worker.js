// hulicode 免费模型免鉴权代理（Cloudflare Worker）
//
// 背景：免费网关 aiapi.huliaiya.icu 是 New API，/v1/* 必须带令牌，
// 软件空 Key 直连返回 401 Invalid token。共享令牌绝不能写进客户端
// （APK 可提取），改为本 Worker 在服务端注入。同一域名同时是付费
// 网关入口（SVIP 等自备 Key 可调更多模型），路由绑 /v1/* 后必须
// 按客户端是否带凭据分流，否则付费 Key 会被免费令牌顶掉、拉模型
// 只剩 huli-free：
// - 带自备凭据（Authorization / x-api-key / x-goog-api-key /
//   api-key 非空）：只放行生成与模型类端点白名单（见
//   isPaidEndpointAllowed），其余 403；白名单内原样透传回源
//   New API，不注入免费令牌、不锁模型，拉模型返回该 Key 实际
//   可用的全部模型；凭据真伪与额度由 New API 判定。
// - 不带凭据：免费通道，注入环境密钥，只放行免费模型 huli-free
//   与只读模型列表，其余一律拒绝；并按 IP 限流防刷（见下）。
//
// 免费防刷（免鉴权入口任何人都能打，必须有服务端闸）：
// - 按 cf-connecting-ip 每分钟限流（默认 20/min，含模型列表），
//   每 IP 每日生成额度（默认 1000 次，上海时区日期，与软件侧
//   口径一致；只计 chat/responses 生成请求，模型列表不占日额度），
//   全局每日生成上限（默认 20000，env 可配，0=关闭）。超限 429
//   并带 Retry-After。IP 只以 SHA-256 摘要进计数键，不存原文。
// - 计数存储优先级：D1 绑定 FREE_RATE_LIMIT_DB（UPSERT 原子
//   自增，多 isolate 精确）> KV 绑定 FREE_RATE_LIMIT_KV
//   （读-改-写非原子、且同键写入有节流，只作尽力而为）>
//   全局内存 Map（单 isolate 内有效，多 isolate/重启即重置，
//   仅兜底）。生产应绑 D1，绑定示例见 wrangler.toml 注释与
//   README；存储故障时回退内存计数，不因计数后端挂掉而放行
//   无限刷、也不直接拒绝正常用户。
// - 请求体上限 8MB（按 UTF-8 字节计），max_tokens /
//   max_completion_tokens / max_output_tokens 上限 640000
//   （免费模型输出上限的产品口径，超限钳到上限），n 钳到 1，
//   tools/functions 超过 128 个直接 400（截断会悄悄弄丢工具）。
//
// 查询串一律不转发回源（免费与付费都不带）：上游不需要它，
// 带上只会给参数走私留口子；凭据也只认请求头，不认 ?key=。
// /health 只回 { ok: true }，不暴露令牌是否已配置等内部状态。
//
// 部署（控制台/wrangler，密钥只放 Worker 环境，不进仓库）：
//   wrangler secret put FREE_GATEWAY_TOKEN   # New API 里 huli-free 的令牌
//   wrangler deploy                          # 路由见 wrangler.toml
// 部署后软件空 Key 即可用；未部署前免费模型仍会 401。

const FREE_MODEL = "huli-free";
const MAX_BODY_BYTES = 8 * 1024 * 1024;
const MAX_OUTPUT_TOKENS = 640000;
const MAX_TOOLS = 128;

const DEFAULT_PER_MINUTE_LIMIT = 20;
const DEFAULT_DAILY_LIMIT = 1000;
const DEFAULT_GLOBAL_DAILY_LIMIT = 20000;

// 内存兜底计数：key -> { count, expiresAtSec }。只在单个 isolate
// 内有效，isolate 回收/扩容后计数不共享，所以只是尽力而为。
const memoryCounters = new Map();
let d1ReadyPromise = null;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (path === "/health") {
      return json({ ok: true });
    }

    // 付费通道：客户端带了自备 Key 就透传，绝不用免费令牌覆盖。
    // 空 Bearer / 空 x-api-key 等视为没带凭据，仍走下面的免费通道。
    // 透传只限生成与模型端点白名单，其余端点带 Key 也不放行，
    // 避免借本域名把管理类接口暴露在 Worker 路由之后。
    if (hasClientCredential(request.headers)) {
      if (!isPaidEndpointAllowed(request.method, path)) {
        return json(
          { error: { message: "endpoint not allowed", type: "free_proxy_error" } },
          403,
        );
      }
      return passthrough(request, url.origin, path);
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

    // Content-Length 已超限就不用读体了；没声明或谎报的在读完后
    // 按实际字节数再查一次。
    const declaredLength = Number(request.headers.get("Content-Length"));
    if (Number.isFinite(declaredLength) && declaredLength > MAX_BODY_BYTES) {
      return json({ error: { message: "request too large", type: "free_proxy_error" } }, 413);
    }

    // 每分钟限流在读请求体之前：刷子的大包不该先把内存吃掉。
    const ipHash = await hashIp(clientIp(request.headers));
    const minuteLimit = envLimit(env, "FREE_PER_MINUTE_LIMIT", DEFAULT_PER_MINUTE_LIMIT);
    const minuteCheck = await checkLimit(env, `m:${ipHash}:${minuteBucket()}`, minuteLimit, minuteBucketExpirySec());
    if (!minuteCheck.allowed) {
      return tooManyRequests("rate limit exceeded, slow down", secondsToNextMinute());
    }

    let body = null;
    if (isChat) {
      const text = await request.text();
      if (new TextEncoder().encode(text).byteLength > MAX_BODY_BYTES) {
        return json({ error: { message: "request too large", type: "free_proxy_error" } }, 413);
      }
      let parsed;
      try { parsed = JSON.parse(text); } catch {
        return json({ error: { message: "invalid json", type: "free_proxy_error" } }, 400);
      }
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return json({ error: { message: "invalid json", type: "free_proxy_error" } }, 400);
      }
      // 模型锁定：不许借免费代理调其它模型。
      if (parsed.model !== FREE_MODEL) {
        return json({ error: { message: "only huli-free is allowed", type: "free_proxy_error" } }, 403);
      }
      const capped = capGenerationParams(parsed);
      if (capped.error) {
        return json({ error: { message: capped.error, type: "free_proxy_error" } }, 400);
      }
      body = capped.changed ? JSON.stringify(parsed) : text;

      // 每日额度在参数校验通过后才扣：无效请求只占分钟限流，
      // 不烧正常用户的日额度；全局上限最后查，IP 已超限时
      // 不再占用全局计数。
      const dailyLimit = envLimit(env, "FREE_DAILY_LIMIT", DEFAULT_DAILY_LIMIT);
      const dailyCheck = await checkLimit(
        env,
        `d:${ipHash}:${shanghaiDate()}`,
        dailyLimit,
        shanghaiDayExpirySec(),
      );
      if (!dailyCheck.allowed) {
        return tooManyRequests("daily free quota exceeded for this IP", secondsToShanghaiMidnight());
      }
      const globalLimit = envLimit(env, "FREE_GLOBAL_DAILY_LIMIT", DEFAULT_GLOBAL_DAILY_LIMIT);
      const globalCheck = await checkLimit(
        env,
        `g:${shanghaiDate()}`,
        globalLimit,
        shanghaiDayExpirySec(),
      );
      if (!globalCheck.allowed) {
        return tooManyRequests("daily free quota exceeded", secondsToShanghaiMidnight());
      }
    }

    const headers = new Headers();
    headers.set("Authorization", `Bearer ${env.FREE_GATEWAY_TOKEN}`);
    headers.set("Content-Type", "application/json");
    const accept = request.headers.get("Accept");
    if (accept) headers.set("Accept", accept);

    // 回源同一域名、只带路径不带查询串：Worker 子请求不重新
    // 触发路由，直接到源站 New API。
    const upstream = await fetch(new URL(path, url.origin).toString(), {
      method: request.method,
      headers,
      body,
    });
    return stripSetCookie(upstream);
  },
};

/**
 * 免费生成参数上限：输出 token 钳到产品上限 640000、n 钳到 1；
 * tools/functions 超量直接报错（静默截断会让模型调不到工具，
 * 比明确 400 更难查）。返回是否改动了请求体。
 */
function capGenerationParams(parsed) {
  let changed = false;
  for (const field of ["max_tokens", "max_completion_tokens", "max_output_tokens"]) {
    if (typeof parsed[field] === "number" && parsed[field] > MAX_OUTPUT_TOKENS) {
      parsed[field] = MAX_OUTPUT_TOKENS;
      changed = true;
    }
  }
  if (typeof parsed.n === "number" && parsed.n > 1) {
    parsed.n = 1;
    changed = true;
  }
  for (const field of ["tools", "functions"]) {
    if (Array.isArray(parsed[field]) && parsed[field].length > MAX_TOOLS) {
      return { error: `too many ${field}, max ${MAX_TOOLS}` };
    }
  }
  return { changed };
}

/** 客户端是否带了非空自备凭据（任一常见鉴权头）。 */
function hasClientCredential(headers) {
  const authorization = (headers.get("Authorization") || "").trim();
  if (authorization) {
    const bearer = /^Bearer(?:\s+(.+))?$/i.exec(authorization);
    // "Bearer" 后面没令牌不算带凭据；其它形态（Basic 等）原样透传给源站判定。
    if (!bearer || (bearer[1] || "").trim()) return true;
  }
  for (const name of ["x-api-key", "x-goog-api-key", "api-key", "api_key"]) {
    if ((headers.get(name) || "").trim()) return true;
  }
  return false;
}

/**
 * 付费透传端点白名单：只放行模型列表与生成类端点。
 * 管理、账单、文件、微调等端点一律 403（那些不该经本 Worker）。
 * 编码斜杠/反斜杠与 .. 段直接拒绝，防路径走私绕过白名单。
 */
function isPaidEndpointAllowed(method, path) {
  if (/%2f|%5c/i.test(path) || path.split("/").includes("..")) return false;
  if (method === "GET") {
    return path === "/v1/models" || /^\/v1\/models\/[^/]+$/.test(path);
  }
  if (method !== "POST") return false;
  return (
    path === "/v1/chat/completions" ||
    path === "/v1/responses" ||
    path === "/v1/completions" ||
    path === "/v1/embeddings" ||
    path === "/v1/moderations" ||
    path === "/v1/messages" ||
    path === "/v1/messages/count_tokens" ||
    path === "/v1/images/generations" ||
    path === "/v1/images/edits" ||
    path === "/v1/images/variations" ||
    path === "/v1/audio/transcriptions" ||
    path === "/v1/audio/translations" ||
    path === "/v1/audio/speech"
  );
}

/**
 * 付费透传：方法、路径、请求体与鉴权头原样回源同一域名，
 * 查询串不转发。只剥离逐跳头、Cookie 与 Cloudflare 注入头
 * （cf-*、x-forwarded-*），不注入免费令牌、不锁模型——SVIP 等
 * Key 拉模型/调用范围由 New API 按该令牌的权限返回，端点范围
 * 由上面的白名单限定。回源目标固定为本域名，不构成开放代理。
 */
async function passthrough(request, origin, path) {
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
  // 流式请求体原样转发，大上下文与图片请求不整包读入内存。
  // duplex 只在 Node/undici 里是流式 body 的必填项，Workers
  // 不需要；先带上构造，运行时拒绝再退回不带 duplex 的构造。
  const target = new URL(path, origin).toString();
  const hasBody = request.method !== "GET" && request.method !== "HEAD" && request.body;
  let upstreamRequest;
  try {
    upstreamRequest = new Request(target, {
      method: request.method,
      headers,
      body: hasBody ? request.body : undefined,
      duplex: hasBody ? "half" : undefined,
      redirect: "manual",
    });
  } catch {
    upstreamRequest = new Request(target, {
      method: request.method,
      headers,
      body: hasBody ? request.body : undefined,
      redirect: "manual",
    });
  }
  const upstream = await fetch(upstreamRequest);
  return stripSetCookie(upstream);
}

// ---- 免费限流计数 ----

/** env 限额解析：未配置用默认值，0 表示关闭该项，非法值回退默认。 */
function envLimit(env, name, fallback) {
  const raw = env[name];
  if (raw === undefined || raw === null || raw === "") return fallback;
  const value = Number(raw);
  if (!Number.isFinite(value) || value < 0) return fallback;
  return Math.floor(value);
}

/**
 * 自增一个计数桶并判断是否超限。limit 为 0 时不计数直接放行
 * （省一次存储写入）。超限的请求也已计数，刷子不会因为被拒
 * 就把计数顶回去。
 */
async function checkLimit(env, key, limit, expiresAtSec) {
  if (limit <= 0) return { allowed: true, count: 0 };
  const count = await incrementCounter(env, key, expiresAtSec);
  return { allowed: count <= limit, count };
}

async function incrementCounter(env, key, expiresAtSec) {
  const db = env.FREE_RATE_LIMIT_DB || env.FREE_RATE_LIMIT_D1;
  if (db && typeof db.prepare === "function") {
    try {
      return await incrementD1(db, key, expiresAtSec);
    } catch {
      // D1 故障回退内存计数（尽力而为），不整站拒绝免费用户。
      return incrementMemory(key, expiresAtSec);
    }
  }
  const kv = env.FREE_RATE_LIMIT_KV;
  if (kv && typeof kv.get === "function" && typeof kv.put === "function") {
    try {
      return await incrementKv(kv, key, expiresAtSec);
    } catch {
      return incrementMemory(key, expiresAtSec);
    }
  }
  return incrementMemory(key, expiresAtSec);
}

/** D1 原子自增：单条 UPSERT ... RETURNING，多 isolate 精确。 */
async function incrementD1(db, key, expiresAtSec) {
  if (!d1ReadyPromise) {
    d1ReadyPromise = db
      .prepare(
        "CREATE TABLE IF NOT EXISTS free_rate_limit " +
          "(bucket TEXT PRIMARY KEY, count INTEGER NOT NULL, expires_at INTEGER NOT NULL)",
      )
      .run()
      .catch((error) => {
        d1ReadyPromise = null;
        throw error;
      });
  }
  await d1ReadyPromise;
  const row = await db
    .prepare(
      "INSERT INTO free_rate_limit (bucket, count, expires_at) VALUES (?1, 1, ?2) " +
        "ON CONFLICT(bucket) DO UPDATE SET count = count + 1, expires_at = excluded.expires_at " +
        "RETURNING count",
    )
    .bind(key, expiresAtSec)
    .first();
  const count = Number(row && row.count);
  // 全局日计数每天第一次自增时顺手清过期桶，避免分钟桶无限堆积。
  if (key.startsWith("g:") && count === 1) {
    try {
      await db
        .prepare("DELETE FROM free_rate_limit WHERE expires_at < ?1")
        .bind(Math.floor(Date.now() / 1000))
        .run();
    } catch {
      // 清理失败不影响本次请求，下一个上海日再清。
    }
  }
  return Number.isFinite(count) && count > 0 ? count : 1;
}

/**
 * KV 计数：读-改-写非原子，并发下会少计；同键写入还有平台
 * 节流。只作没有 D1 时的尽力而为，精确限流请绑 D1。
 */
async function incrementKv(kv, key, expiresAtSec) {
  const current = Number(await kv.get(key));
  const count = (Number.isFinite(current) && current > 0 ? Math.floor(current) : 0) + 1;
  const ttl = Math.max(60, expiresAtSec - Math.floor(Date.now() / 1000));
  await kv.put(key, String(count), { expirationTtl: ttl });
  return count;
}

function incrementMemory(key, expiresAtSec) {
  const nowSec = Math.floor(Date.now() / 1000);
  if (memoryCounters.size > 5000) {
    for (const [k, v] of memoryCounters) {
      if (v.expiresAtSec <= nowSec) memoryCounters.delete(k);
    }
  }
  const existing = memoryCounters.get(key);
  if (!existing || existing.expiresAtSec <= nowSec) {
    memoryCounters.set(key, { count: 1, expiresAtSec });
    return 1;
  }
  existing.count += 1;
  existing.expiresAtSec = Math.max(existing.expiresAtSec, expiresAtSec);
  return existing.count;
}

/** 客户端 IP：只信 Cloudflare 注入的 cf-connecting-ip，不信可伪造的转发头。 */
function clientIp(headers) {
  const ip = (headers.get("cf-connecting-ip") || "").trim().toLowerCase();
  // 长度与字符集校验，异常值统一归到 unknown 桶一起限流。
  if (ip.length > 0 && ip.length <= 64 && /^[0-9a-f:.]+$/.test(ip)) return ip;
  return "unknown";
}

/** IP 只以摘要进计数键，KV/D1/内存里都不存原文。 */
async function hashIp(ip) {
  try {
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(ip));
    return [...new Uint8Array(digest)]
      .slice(0, 16)
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
  } catch {
    // 极少数无 WebCrypto 的运行时：FNV-1a 兜底，仅作分桶用。
    let hash = 0x811c9dc5;
    for (let i = 0; i < ip.length; i++) {
      hash ^= ip.charCodeAt(i);
      hash = Math.imul(hash, 0x01000193) >>> 0;
    }
    return hash.toString(16).padStart(8, "0");
  }
}

// 上海时区无夏令时，UTC+8 固定偏移即可，不必引入时区库。
function shanghaiDate(now = Date.now()) {
  return new Date(now + 8 * 3600 * 1000).toISOString().slice(0, 10);
}

function shanghaiDayExpirySec(now = Date.now()) {
  const [year, month, day] = shanghaiDate(now).split("-").map(Number);
  // 次日上海 0 点 = 次日 UTC 0 点 - 8 小时；多留 1 小时缓冲防边界竞态。
  return Math.floor(Date.UTC(year, month - 1, day + 1) / 1000) - 8 * 3600 + 3600;
}

function secondsToShanghaiMidnight(now = Date.now()) {
  return Math.max(1, shanghaiDayExpirySec(now) - 3600 - Math.floor(now / 1000));
}

function minuteBucket(now = Date.now()) {
  return Math.floor(now / 60000);
}

function minuteBucketExpirySec(now = Date.now()) {
  // 本分钟结束后再留 60 秒缓冲，过期桶自然失效。
  return (minuteBucket(now) + 1) * 60 + 60;
}

function secondsToNextMinute(now = Date.now()) {
  return Math.max(1, 60 - Math.floor((now % 60000) / 1000));
}

function tooManyRequests(message, retryAfterSec) {
  return json(
    { error: { message, type: "rate_limit_error" } },
    429,
    { "Retry-After": String(retryAfterSec) },
  );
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

function json(value, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(value), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", ...extraHeaders },
  });
}
