// HuliCode Gitee OAuth 代换 Worker。
// Gitee 换 token 必须带 client_secret，secret 只存 Worker 环境变量（加密），
// 绝不进代码仓库、绝不下发到 App。App 只把一次性授权码 / refresh token
// 发到这里，Worker 带 secret 向 Gitee 换令牌并原样返回。
// 不记录 code / token / secret 日志。
//
// 本机秘密意图：App 每次授权随机生成一次性秘密，先登记秘密与 state 的
// SHA-256 摘要（POST /gitee/intent，10 分钟过期），代换请求必须带
// intent_id + 秘密原文（+ state），校验摘要一致并原子消费意图后才代换。
// 本机恶意应用抢占回环端口窃取 code 时没有秘密，无法直接经代换口换 token。
// 残留（明示，架构级）：意图登记本身无鉴权，攻击者若在窃取 code 后
// 自行登记新意图（自选秘密）仍可代换——Gitee 无 PKCE 时服务端无法
// 把 code 与原授权请求密码学绑定，也无法区分「App 登记」与「攻击者
// 登记」。本机制消除的是「拿到 code 即可无条件代换」，并配合 code
// 一次性+短时效、refresh token 保密、下方多维限流与面板 WAF。
// 已收紧：local_secret 至少 32 位高熵、授权码代换的意图必须绑定
// state_hash（登记时没带 state_hash 的意图不能换 code，只能用于
// refresh 的无 state 流程）、意图登记限流。限流防刷 Gitee 配额：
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
// Worker 版本标识：双入口（自有域名 + workers.dev）部署后逐入口
// curl /health 核对 version 一致且 legacy_exchange_allowed=false，
// 防旧入口仍跑无意图旧版被轮换重试绕过意图校验。
const WORKER_VERSION = "2026-12-30-intent-pepper-v2";

const memoryBuckets = new Map();
const memoryIntents = new Map();
const INTENT_TTL_MS = 10 * 60_000;
const MEMORY_INTENT_CAP = 10_000;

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
      "X-Content-Type-Options": "nosniff",
      "Referrer-Policy": "no-referrer",
      "X-Frame-Options": "DENY",
      "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'",
      ...headers,
    },
  });
}

function invalidNumericEnvVars(env) {
  return [
    "RATE_LIMIT_IP_PER_MINUTE", "RATE_LIMIT_TOKEN_PER_MINUTE",
    "RATE_LIMIT_GLOBAL_PER_MINUTE", "RATE_LIMIT_GLOBAL_PER_HOUR",
    "UPSTREAM_TIMEOUT_MS",
  ].filter((name) => {
    const value = env[name];
    if (value === undefined || value === null || value === "") return false;
    return !/^[1-9][0-9]*$/.test(String(value).trim());
  });
}

function globalHourLimit(env) {
  return parsePositiveInt(env.RATE_LIMIT_GLOBAL_PER_HOUR, 10_000);
}

function rateBackend(env) {
  if (env.DB && typeof env.DB.prepare === "function") return "d1";
  if (env.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") return "kv";
  return "memory";
}

// 结构化观测日志：只记事件/路径/状态/限流后端，不记 IP/code/token。
function logEvent(path, status, env) {
  console.log(JSON.stringify({
    event: "gitee_proxy", path, status, rate_backend: rateBackend(env),
  }));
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

function isHexHash(value) {
  return typeof value === "string" && /^[0-9a-f]{64}$/.test(value);
}

// 布尔 env 严格解析：只认 "true"/"false"；写错按安全侧处理
// （legacy 关闭、D1 要求开启）。
function parseEnvBool(env, name, fallback) {
  const value = env[name];
  if (value === undefined || value === null || String(value).trim() === "") {
    return fallback;
  }
  const text = String(value).trim().toLowerCase();
  if (text === "true") return true;
  if (text === "false") return false;
  return null;
}
// legacy 过渡开关必须带期限：ALLOW_LEGACY_EXCHANGE=true 且
// ALLOW_LEGACY_EXCHANGE_UNTIL 为未来 31 天内的 ISO 时间才生效；
// 缺期限/写错/已过期/期限过远一律按关闭处理（fail-closed），
// 防止过渡开关被打开后无限期遗忘、代换口长期无鉴权。
const LEGACY_EXCHANGE_MAX_WINDOW_MS = 31 * 24 * 60 * 60 * 1000;
function legacyExchangeState(env, now = Date.now()) {
  if (parseEnvBool(env, "ALLOW_LEGACY_EXCHANGE", false) !== true) {
    return { configured: false, allowed: false, until: null };
  }
  const raw = String(env.ALLOW_LEGACY_EXCHANGE_UNTIL || "").trim();
  const untilMs = raw ? Date.parse(raw) : NaN;
  const allowed = Number.isFinite(untilMs) &&
    untilMs > now &&
    untilMs - now <= LEGACY_EXCHANGE_MAX_WINDOW_MS;
  return {
    configured: true,
    allowed,
    until: Number.isFinite(untilMs) ? new Date(untilMs).toISOString() : null,
  };
}
function allowLegacyExchange(env) {
  return legacyExchangeState(env).allowed;
}
function requireD1RateLimit(env) {
  return parseEnvBool(env, "REQUIRE_D1_RATE_LIMIT", true) !== false;
}
// 限流键 pepper 必填（默认要求）：无 pepper 时 IP/token 的 SHA-256
// 键可被枚举反查。部署前 wrangler secret put RATE_LIMIT_PEPPER
// （至少 16 字符随机串）；显式 REQUIRE_RATE_LIMIT_PEPPER=false
// 只供本地测试，生产禁止。
function pepperConfigured(env) {
  return typeof env.RATE_LIMIT_PEPPER === "string" &&
    env.RATE_LIMIT_PEPPER.trim().length >= 16;
}
function requirePepper(env) {
  return parseEnvBool(env, "REQUIRE_RATE_LIMIT_PEPPER", true) !== false;
}

async function ensureIntentTable(env) {
  await env.DB.prepare(
    `CREATE TABLE IF NOT EXISTS oauth_intents (
       id_hash TEXT PRIMARY KEY,
       secret_hash TEXT NOT NULL,
       state_hash TEXT NOT NULL DEFAULT '',
       expires_at INTEGER NOT NULL,
       used INTEGER NOT NULL DEFAULT 0
     )`,
  ).run();
}

// 登记一次性意图：只存 intent_id/秘密/state 的哈希，不落明文。
const INTENT_GLOBAL_CAP = 10_000;
async function storeIntent(env, idHash, secretHash, stateHash, expiresAt) {
  if (env.DB && typeof env.DB.prepare === "function") {
    const now = Date.now();
    const insert = () =>
      env.DB.prepare(
        `INSERT INTO oauth_intents (id_hash, secret_hash, state_hash, expires_at, used)
         SELECT ?, ?, ?, ?, 0
          WHERE (SELECT COUNT(*) FROM oauth_intents
                  WHERE used = 0 AND expires_at > ?) < ?`,
      ).bind(idHash, secretHash, stateHash, expiresAt, now, INTENT_GLOBAL_CAP)
        .run();
    try {
      // 登记时顺带清理过期/已用意图，防无鉴权登记把表刷爆；
      // 全局未过期意图达上限时条件插入不落行并报错（fail-closed）。
      await env.DB.prepare(
        "DELETE FROM oauth_intents WHERE expires_at <= ? OR used = 1",
      ).bind(now).run().catch(() => {});
      const result = await insert();
      if (changesOf(result) !== 1) throw new Error("intent_capacity");
    } catch (error) {
      const message = String((error && error.message) || error || "");
      if (!/no such table/i.test(message) || !message.includes("oauth_intents")) throw error;
      await ensureIntentTable(env);
      const result = await insert();
      if (changesOf(result) !== 1) throw new Error("intent_capacity");
    }
    return;
  }
  if (env.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.put === "function") {
    await env.RATE_LIMIT_KV.put(
      `intent:${idHash}`,
      JSON.stringify({ secretHash, stateHash, expiresAt }),
      { expirationTtl: Math.ceil(INTENT_TTL_MS / 1000) },
    );
    return;
  }
  const now = Date.now();
  for (const [key, value] of memoryIntents) {
    if (value.expiresAt <= now) memoryIntents.delete(key);
  }
  if (memoryIntents.size >= MEMORY_INTENT_CAP) {
    throw new Error("intent_capacity");
  }
  memoryIntents.set(idHash, { secretHash, stateHash, expiresAt });
}

// 原子消费意图：摘要一致、未过期、未使用才放行，且只能用一次。
// requireState=true（授权码代换）：意图登记时必须已绑定 state_hash
// 且与本次 state 一致，state_hash 为空的意图直接拒绝，堵住
// 「登记时不带 state、代换时跳过绑定」。refresh 无 state：
// 只接受登记时同样无 state_hash 的意图，防 token 意图串用。
async function consumeIntent(env, intentId, secretHash, stateHash, requireState) {
  const idHash = await sha256Hex(intentId);
  const now = Date.now();
  if (env.DB && typeof env.DB.prepare === "function") {
    // 原子消费即删除：用完不留行，表不只增不删。
    const update = () =>
      env.DB.prepare(
        `DELETE FROM oauth_intents
          WHERE id_hash = ? AND secret_hash = ? AND used = 0 AND expires_at > ?
            AND state_hash = ?`,
      ).bind(idHash, secretHash, now, requireState ? stateHash : "").run();
    try {
      return changesOf(await update()) === 1;
    } catch (error) {
      const message = String((error && error.message) || error || "");
      if (!/no such table/i.test(message) || !message.includes("oauth_intents")) throw error;
      await ensureIntentTable(env);
      return changesOf(await update()) === 1;
    }
  }
  if (env.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    const key = `intent:${idHash}`;
    const raw = await env.RATE_LIMIT_KV.get(key);
    if (!raw) return false;
    // KV 非原子：先删再校验，缩小并发重放窗口（D1 才是原子方案）。
    if (typeof env.RATE_LIMIT_KV.delete === "function") {
      await env.RATE_LIMIT_KV.delete(key);
    }
    let record = null;
    try {
      record = JSON.parse(raw);
    } catch {
      return false;
    }
    return record.secretHash === secretHash && record.expiresAt > now &&
      record.stateHash === (requireState ? stateHash : "");
  }
  const record = memoryIntents.get(idHash);
  if (!record) return false;
  memoryIntents.delete(idHash);
  return record.secretHash === secretHash && record.expiresAt > now &&
    record.stateHash === (requireState ? stateHash : "");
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
    await env.DB.prepare(
      `CREATE INDEX IF NOT EXISTS idx_rate_limits_window_start
         ON rate_limits(window_start)`,
    ).run();
    return changesOf(await statement().run()) === 1;
  }
}

async function claimKv(env, key, windowStart, limit) {
  // KV 非原子：并发下可能多放行少量请求，D1 才是原子方案。
  const kvKey = `${key}:${windowStart}`;
  const raw = await env.RATE_LIMIT_KV.get(kvKey);
  const current = raw === null || raw === undefined ? 0 : Number.parseInt(raw, 10);
  // 桶值损坏（NaN/负数）fail-closed，不重置计数放行。
  if (!Number.isFinite(current) || current < 0 || current >= limit) return false;
  await env.RATE_LIMIT_KV.put(kvKey, String(current + 1), {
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

// IPv6 展开为 8 组（处理 :: 压缩与 ::ffff:1.2.3.4 嵌入式 IPv4），
// 非法返回 null；限流按 /64 前缀归一，防轮换低 64 位绕过。
function expandIpv6(value) {
  let text = value;
  const v4 = /(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(text);
  if (v4) {
    const octets = v4.slice(1).map(Number);
    if (octets.some((n) => n > 255)) return null;
    const hi = ((octets[0] << 8) | octets[1]).toString(16);
    const lo = ((octets[2] << 8) | octets[3]).toString(16);
    text = `${text.slice(0, v4.index)}${hi}:${lo}`;
    if (text.endsWith("::")) text = `${text}0`;
  }
  const halves = text.split("::");
  if (halves.length > 2) return null;
  const head = halves[0] ? halves[0].split(":") : [];
  const tail = halves.length === 2 && halves[1] ? halves[1].split(":") : [];
  if (halves.length === 1 && head.length !== 8) return null;
  const missing = 8 - head.length - tail.length;
  if (missing < 0 || (halves.length === 2 && missing < 1)) return null;
  const parts = [...head, ...Array(missing).fill("0"), ...tail];
  if (parts.some((part) => !/^[0-9a-f]{1,4}$/.test(part))) return null;
  return parts.map((part) => part.replace(/^0+(?=.)/, ""));
}

function normalizeIp(raw) {
  const value = String(raw || "unknown").trim().toLowerCase().split("%")[0];
  if (!value.includes(":")) return value;
  const parts = expandIpv6(value);
  if (!parts) return "invalid-ip";
  if (parts.slice(0, 5).every((part) => part === "0") && parts[5] === "ffff") {
    const hi = Number.parseInt(parts[6], 16);
    const lo = Number.parseInt(parts[7], 16);
    return `${hi >> 8}.${hi & 255}.${lo >> 8}.${lo & 255}`;
  }
  return `${parts.slice(0, 4).join(":")}::/64`;
}

function rawIp(raw) {
  const value = String(raw || "").trim().toLowerCase().split("%")[0];
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(value)) {
    return value.split(".").every((part) => Number(part) <= 255) ? value : null;
  }
  if (value.includes(":") && /^[0-9a-f:.]+$/.test(value)) return value;
  return null;
}

// 原子（D1）/近似（KV、内存）限流抢占；存储故障时 fail-closed 返回 false 由调用方 429/503。
async function rateLimitKey(env, scope, identifier) {
  const pepper =
    typeof env.RATE_LIMIT_PEPPER === "string" ? env.RATE_LIMIT_PEPPER.trim() : "";
  return `${scope}:${await sha256Hex(`${scope}:${pepper}:${identifier}`)}`;
}

async function claimRateLimit(env, scope, identifier, limit, windowMs = RATE_WINDOW_MS) {
  const now = Date.now();
  const windowStart = Math.floor(now / windowMs) * windowMs;
  const retryAfterSec = Math.max(
    1,
    Math.ceil((windowStart + windowMs - now) / 1000),
  );
  const key = await rateLimitKey(env, scope, identifier);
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

// D1 只读预检全局桶是否已满：已满直接 429，不扣 per-* 再退还刷写。
async function peekGlobalFull(env, scope, limit, windowMs = RATE_WINDOW_MS) {
  if (!env.DB || typeof env.DB.prepare !== "function") return false;
  const windowStart = Math.floor(Date.now() / windowMs) * windowMs;
  const key = await rateLimitKey(env, scope, "global");
  const row = await env.DB.prepare(
    "SELECT count FROM rate_limits WHERE key = ? AND window_start = ?",
  )
    .bind(key, windowStart)
    .first()
    .catch(() => null);
  return Boolean(row) && Number(row.count) >= limit;
}

// 退还一次已扣限流额度（后续校验失败时用），best-effort；减到 0 删行/删桶。
async function releaseRateLimit(env, claim) {
  if (!claim || !claim.ok || !claim.key) return;
  claim.ok = false;
  try {
    if (env.DB && typeof env.DB.prepare === "function") {
      const deleted = await env.DB.prepare(
        `DELETE FROM rate_limits
          WHERE key = ? AND window_start = ? AND count <= 1`,
      )
        .bind(claim.key, claim.windowStart)
        .run();
      if (changesOf(deleted) !== 1) {
        await env.DB.prepare(
          `UPDATE rate_limits SET count = MAX(count - 1, 0), updated_at = ?
            WHERE key = ? AND window_start = ?`,
        )
          .bind(Date.now(), claim.key, claim.windowStart)
          .run();
      }
    } else if (env.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
      const kvKey = `${claim.key}:${claim.windowStart}`;
      const current = Number.parseInt(
        (await env.RATE_LIMIT_KV.get(kvKey)) || "0",
        10,
      );
      if (Number.isFinite(current) && current > 1) {
        await env.RATE_LIMIT_KV.put(kvKey, String(current - 1), {
          expirationTtl: 180,
        });
      } else if (typeof env.RATE_LIMIT_KV.delete === "function") {
        await env.RATE_LIMIT_KV.delete(kvKey);
      }
    } else {
      const bucketKey = `${claim.key}:${claim.windowStart}`;
      const bucket = memoryBuckets.get(bucketKey);
      if (bucket && bucket.count > 1) bucket.count -= 1;
      else memoryBuckets.delete(bucketKey);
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
    (async () => {
      await env.DB.prepare("DELETE FROM rate_limits WHERE window_start < ?")
        .bind(Date.now() - 2 * 60 * 60 * 1000)
        .run()
        .catch(() => {});
      await env.DB.prepare(
        "DELETE FROM rate_limits WHERE count = 0 AND window_start < ?",
      )
        .bind(Date.now() - 10 * 60 * 1000)
        .run()
        .catch(() => {});
      await env.DB.prepare(
        "DELETE FROM oauth_intents WHERE expires_at <= ? OR used = 1",
      )
        .bind(Date.now())
        .run()
        .catch(() => {});
    })(),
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

// 上游瞬时故障（连接被重置、上游 5xx）在这里退避重试：重试发生在同一次
// 代换请求内，不重复扣限流额度，也比让 App 整单重发更省。超时不重试
// （单次已等满上游超时，再叠加会超过 App 的读超时）；业务错误（4xx）
// 与 3xx 不重试。授权码一次性的残留同 App 侧：若上游其实已处理只是
// 响应丢了，重试会拿到 invalid_grant，用户重新授权即可，不会误报成功。
async function exchange(env, params, { retry = true } = {}) {
  let last = null;
  const maxAttempts = retry ? 3 : 1;
  for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
    last = await exchangeOnce(env, params);
    if (!last.retryable || attempt === maxAttempts - 1) return last.response;
    const backoffMs = 300 * (attempt + 1) + Math.floor(Math.random() * 200);
    await new Promise((resolve) => setTimeout(resolve, backoffMs));
  }
  return last.response;
}

async function exchangeOnce(env, params) {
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
      // 不跟随重定向：3xx 若跟随会把带 client_secret 的表单转发到
      // 重定向目标；Gitee token 接口不应重定向，3xx 按上游异常处理。
      redirect: "manual",
    });
  } catch {
    clearTimeout(timer);
    return timedOut
      ? { response: json(504, { error: "upstream_timeout" }), retryable: false }
      : { response: json(502, { error: "upstream_unavailable" }), retryable: true };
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
          return { response: json(502, { error: "upstream_error" }), retryable: false };
        }
        text += decoder.decode(value, { stream: true });
      }
      text += decoder.decode();
    }
  } catch {
    return timedOut
      ? { response: json(504, { error: "upstream_timeout" }), retryable: false }
      : { response: json(502, { error: "upstream_unavailable" }), retryable: true };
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
    // 上游异常状态码（3xx/超出 200-599）不透传，归一化 502，
    // 避免 Response 构造抛错或把重定向当成功。
    const status =
      resp.status >= 200 && resp.status < 300 ? resp.status
      : resp.status >= 400 && resp.status < 500 ? resp.status
      : 502;
    return {
      response: new Response(text, {
        status,
        headers: {
          "Content-Type": "application/json",
          "Cache-Control": "no-store",
          "X-Content-Type-Options": "nosniff",
        },
      }),
      retryable: resp.status >= 500,
    };
  }
  return {
    response: json(502, { error: "upstream_error" }),
    retryable: resp.status >= 500,
  };
}

// Turnstile 可选：配置 TURNSTILE_SECRET_KEY 后请求必须带 turnstile_token
// 且 hostname/action 清单必须同时配置（清单为空 fail-closed）。当前 App
// 未传 token，保持未配置；启用前先发 App 版本支持传 token。
async function verifyTurnstileIfConfigured(env, body, request) {
  if (!env.TURNSTILE_SECRET_KEY) return null;
  const hostnames = String(env.TURNSTILE_EXPECTED_HOSTNAMES || "")
    .split(",").map((v) => v.trim().toLowerCase()).filter(Boolean);
  const actions = String(env.TURNSTILE_EXPECTED_ACTIONS || "")
    .split(",").map((v) => v.trim().toLowerCase()).filter(Boolean);
  if (!hostnames.length || !actions.length) {
    return json(503, { error: "turnstile_misconfigured" });
  }
  const token =
    typeof body.turnstile_token === "string" ? body.turnstile_token.trim() : "";
  if (!token) return json(403, { error: "turnstile_required" });
  const form = new URLSearchParams({
    secret: env.TURNSTILE_SECRET_KEY,
    response: token,
  });
  const ip = rawIp(request.headers.get("CF-Connecting-IP"));
  if (ip) form.set("remoteip", ip);
  let data = null;
  try {
    const resp = await fetch(
      "https://challenges.cloudflare.com/turnstile/v0/siteverify",
      { method: "POST", body: form, signal: AbortSignal.timeout(10_000) },
    );
    data = await resp.json().catch(() => null);
    if (!resp.ok) data = null;
  } catch {
    return json(502, { error: "turnstile_unavailable" });
  }
  if (
    !data || data.success !== true ||
    !hostnames.includes(String(data.hostname || "").toLowerCase()) ||
    !actions.includes(String(data.action || "").toLowerCase())
  ) {
    return json(403, { error: "turnstile_failed" });
  }
  return null;
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/health") {
      const backend = rateBackend(env);
      const d1Required = requireD1RateLimit(env);
      const turnstile = Boolean(env.TURNSTILE_SECRET_KEY);
      const turnstileLists = Boolean(
        String(env.TURNSTILE_EXPECTED_HOSTNAMES || "").trim() &&
        String(env.TURNSTILE_EXPECTED_ACTIONS || "").trim(),
      );
      const legacyState = legacyExchangeState(env);
      const legacy = legacyState.allowed;
      const configValid = invalidNumericEnvVars(env).length === 0;
      const configured =
        Boolean(env.GITEE_CLIENT_ID && env.GITEE_CLIENT_SECRET) &&
        configValid &&
        (!requirePepper(env) || pepperConfigured(env)) &&
        (!d1Required || backend === "d1") &&
        // 配了 Turnstile secret 却没配清单：代换全 503，不算就绪。
        (!turnstile || turnstileLists);
      // warnings 与 ok 挂钩：任一 warning 非空 ok=false（503），
      // 验收/监控只看 ok/ready 即可，不必再逐项看 warnings——此前
      // legacy 开启/D1 未绑时 ok 仍为 true，验收易误判全绿。
      // legacy 过渡期有意开启时 health 会报 503，属预期告警，
      // 代换口本身不受影响；过渡结束改回 false 即恢复。
      const warnings = [
        ...(legacy ? ["legacy_exchange_allowed"] : []),
        ...(legacyState.configured && !legacy
          ? ["legacy_exchange_misconfigured_or_expired"] : []),
        ...(backend !== "d1" ? ["d1_not_bound"] : []),
        ...(turnstile && !turnstileLists
          ? ["turnstile_secret_without_lists"] : []),
        ...(turnstile ? ["turnstile_enabled_app_must_send_token"] : []),
        // Turnstile 未启用是已知残余：App 尚不发送 turnstile_token，
        // 强行配置 secret 会让代换全挂；health 明示状态但不因此 503，
        // 待 App 支持后配置 secret+清单并把此项升级为 warning。
        ...(requirePepper(env) && !pepperConfigured(env)
          ? ["rate_limit_pepper_not_configured"] : []),
        ...(!configValid ? ["invalid_numeric_env"] : []),
      ];
      const ok = configured && warnings.length === 0;
      return json(ok ? 200 : 503, {
        ok,
        // ready 与 ok 同口径（配置齐全且 warnings 清零），供验收脚本
        // 显式判定，避免只看 200/ok 漏掉 warning。
        ready: ok,
        version: WORKER_VERSION,
        intent_required: !legacy,
        rate_limit_pepper_configured: pepperConfigured(env),
        turnstile_enabled: turnstile,
        rate_backend: backend,
        d1_bound: backend === "d1",
        d1_required: d1Required,
        legacy_exchange_allowed: legacy,
        legacy_exchange_until: legacyState.until,
        turnstile,
        turnstile_lists_configured: turnstileLists,
        config_valid: configValid,
        warnings,
      });
    }
    if (
      request.method !== "POST" ||
      !["/gitee/token", "/gitee/refresh", "/gitee/intent"].includes(url.pathname)
    ) {
      return json(404, { error: "not_found" });
    }
    // http 入口收紧：除本地调试外只接受 https（code/refresh
    // token 不走明文）；Cloudflare 侧同时开 Always Use HTTPS。
    if (url.protocol !== "https:" &&
        url.hostname !== "localhost" && url.hostname !== "127.0.0.1") {
      return json(400, { error: "https_required" });
    }
    // 只允许无 Origin 的原生 App 请求；浏览器跨站请求一律拒绝（无 CORS 头）。
    if (request.headers.get("Origin")) {
      return json(403, { error: "origin_not_allowed" });
    }
    if (requirePepper(env) && !pepperConfigured(env)) {
      return json(503, { error: "rate_limit_pepper_not_configured" });
    }
    if (!env.GITEE_CLIENT_ID || !env.GITEE_CLIENT_SECRET) {
      return json(500, { error: "proxy_not_configured" });
    }
    if (invalidNumericEnvVars(env).length > 0) {
      return json(500, { error: "proxy_not_configured" });
    }
    // REQUIRE_D1_RATE_LIMIT=true（wrangler.toml 默认）时未绑 D1 直接
    // 503，不退回内存限流多 isolate 放大；合并/部署前先建 D1 并把
    // database_id 写回 wrangler.toml（见 README）。
    if (requireD1RateLimit(env) && rateBackend(env) !== "d1") {
      logEvent(url.pathname, 503, env);
      return json(503, { error: "rate_limit_backend_required" });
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
    if (url.pathname === "/gitee/intent") {
      const secretHash = typeof body.secret_hash === "string" ? body.secret_hash.trim().toLowerCase() : "";
      const stateHash = typeof body.state_hash === "string" ? body.state_hash.trim().toLowerCase() : "";
      if (!isHexHash(secretHash) || (stateHash && !isHexHash(stateHash))) {
        return json(400, { error: "invalid_intent" });
      }
      // secret_hash 必须是高熵秘密的哈希：全零/重复字节等弱哈希
      // 对应的秘密可猜，拒绝登记（App 用 32 字节随机秘密）。
      if (/^(..)\1{31}$/.test(secretHash) ||
          new Set(secretHash).size < 8) {
        return json(400, { error: "invalid_intent" });
      }
      const turnstileError = await verifyTurnstileIfConfigured(env, body, request);
      if (turnstileError) return turnstileError;
      try {
        const ipClaim = await claimRateLimit(
          env,
          "gitee_intent_ip_minute",
          normalizeIp(request.headers.get("CF-Connecting-IP")),
          // 意图登记无鉴权：同 IP 每分钟上限为代换口 2 倍（默认
          // 20，给失败重试留量），不再放宽 3 倍。
          ipLimitPerMinute(env) * 2,
        );
        if (!ipClaim.ok) return rateLimitedResponse(ipClaim);
        const globalIntentClaim = await claimRateLimit(
          env, "gitee_intent_global_minute", "global",
          globalLimitPerMinute(env),
        );
        if (!globalIntentClaim.ok) {
          await releaseRateLimit(env, ipClaim);
          return rateLimitedResponse(globalIntentClaim);
        }
        const intentBytes = new Uint8Array(32);
        crypto.getRandomValues(intentBytes);
        const intentId = [...intentBytes]
          .map((byte) => byte.toString(16).padStart(2, "0"))
          .join("");
        await storeIntent(
          env,
          await sha256Hex(intentId),
          secretHash,
          stateHash,
          Date.now() + INTENT_TTL_MS,
        );
        logEvent(url.pathname, 200, env);
        return json(200, { intent_id: intentId, expires_in: INTENT_TTL_MS / 1000 });
      } catch {
        return json(503, { error: "intent_unavailable" });
      }
    }
    const isTokenExchange = url.pathname === "/gitee/token";
    const credential = isTokenExchange
      ? typeof body.code === "string"
        ? body.code.trim()
        : ""
      : typeof body.refresh_token === "string"
        ? body.refresh_token.trim()
        : "";
    if (
      !credential || credential.length > 512 ||
      /[\s\u0000-\u001f\u007f]/.test(credential)
    ) {
      return json(400, {
        error: isTokenExchange ? "invalid_code" : "invalid_refresh_token",
      });
    }
    if (isTokenExchange && body.redirect_uri !== EXPECTED_REDIRECT_URI) {
      return json(400, { error: "invalid_redirect_uri" });
    }
    const turnstileError = await verifyTurnstileIfConfigured(env, body, request);
    if (turnstileError) return turnstileError;
    // 本机秘密校验：无意图/秘密不符/意图已用或过期一律拒绝代换。
    // ALLOW_LEGACY_EXCHANGE=true 仅供新旧 App 与 Worker 协调部署过渡期，
    // 过渡完成后必须关闭，否则代换口回到无鉴权状态。
    const intentId = typeof body.intent_id === "string" ? body.intent_id.trim() : "";
    const localSecret = typeof body.local_secret === "string" ? body.local_secret : "";
    let pendingIntent = null;
    if (!intentId && !localSecret && allowLegacyExchange(env)) {
      // 过渡期旧 App 无秘密代换（默认关，见 wrangler.toml）。
    } else {
      const state = typeof body.state === "string" ? body.state : "";
      if (
        !/^[0-9a-f]{64}$/.test(intentId) ||
        // 本机秘密至少 32 位且字符多样（App 为 32 字节随机
        // base64url，43 位）：短秘密可猜，登记了也不放行。
        localSecret.length < 32 || localSecret.length > 256 ||
        new Set(localSecret).size < 12 ||
        /[\s\u0000-\u001f\u007f]/.test(localSecret) ||
        (isTokenExchange && !state)
      ) {
        return json(403, { error: "local_secret_required" });
      }
      // 先只校验格式，意图消费放到限流通过之后：被限流拒绝的请求
      // 不烧意图，用户稍后可直接重试，不必重新走授权。
      pendingIntent = {
        intentId,
        secretHash: await sha256Hex(localSecret),
        stateHash: state ? await sha256Hex(state) : "",
      };
    }
    const ip = normalizeIp(request.headers.get("CF-Connecting-IP"));
    const perClaims = [];
    // token/refresh 全局额度分池（互不烧对方），且全局小时熔断兜底
    // 分布式垃圾；D1 预检已满直接 429，不扣 per-* 再退还。
    const globalScope = isTokenExchange
      ? "gitee_global_token_minute"
      : "gitee_global_refresh_minute";
    const globalHourScope = isTokenExchange
      ? "gitee_global_token_hour"
      : "gitee_global_refresh_hour";
    if (
      (await peekGlobalFull(env, globalScope, globalLimitPerMinute(env))) ||
      (await peekGlobalFull(env, globalHourScope, globalHourLimit(env), 60 * 60 * 1000))
    ) {
      return json(429, { error: "rate_limited" }, { "Retry-After": "60" });
    }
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
        globalScope,
        "global",
        globalLimitPerMinute(env),
      );
      if (!globalClaim.ok) {
        for (const claim of perClaims) await releaseRateLimit(env, claim);
        return rateLimitedResponse(globalClaim);
      }
      perClaims.push(globalClaim);
      const globalHourClaim = await claimRateLimit(
        env,
        globalHourScope,
        "global",
        globalHourLimit(env),
        60 * 60 * 1000,
      );
      if (!globalHourClaim.ok) {
        for (const claim of perClaims) await releaseRateLimit(env, claim);
        return rateLimitedResponse(globalHourClaim);
      }
    } catch {
      for (const claim of perClaims) await releaseRateLimit(env, claim);
      // 限流存储故障 fail-closed，不无限制放行代换。
      return json(503, { error: "rate_limit_unavailable" });
    }
    if (pendingIntent) {
      let consumed = false;
      try {
        consumed = await consumeIntent(
          env, pendingIntent.intentId,
          pendingIntent.secretHash, pendingIntent.stateHash,
          isTokenExchange,
        );
      } catch {
        for (const claim of perClaims) await releaseRateLimit(env, claim);
        return json(503, { error: "intent_unavailable" });
      }
      if (!consumed) {
        for (const claim of perClaims) await releaseRateLimit(env, claim);
        return json(403, { error: "local_secret_mismatch" });
      }
    }
    scheduleRateLimitCleanup(env, ctx);
    const result = isTokenExchange
      ? await exchange(env, {
          grant_type: "authorization_code",
          code: credential,
          redirect_uri: EXPECTED_REDIRECT_URI,
        })
      : await exchange(env, {
          grant_type: "refresh_token",
          refresh_token: credential,
        }, { retry: false });
    logEvent(url.pathname, result.status, env);
    return result;
  },
};
