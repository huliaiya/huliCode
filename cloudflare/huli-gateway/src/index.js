// huli 公益站账号网关：账号、令牌、额度与 OpenAI 兼容上游代理。
// 安全约定：
// - 上游密钥只从环境变量读取；账号令牌只存 SHA-256 哈希；
// - GitHub 登录只按 github_id 查号，绝不按已验证邮箱自动合并/接管已有邮箱账号
//   （冲突只返回 bind_hint 提示走绑定流程）；公开资料邮箱永不作任何依据；
// - 邮箱验证码存 v2 格式哈希：随机盐 + 可选 EMAIL_CODE_PEPPER（secret），明文不落库；
// - 验证码尝试/消费、发送与各类限流、额度预扣都用 D1 条件更新并检查 changes，防并发绕过；
// - 对话按 token 预扣（输入估算 + 输出上限），成功后按上游 usage 结算差额，
//   上游失败/超时退还预扣；模型走白名单，max_tokens 有上限；
// - 双向绑定两步确认：邮箱账号绑 GitHub（已登录 + GitHub 令牌）、GitHub 账号绑
//   邮箱（已登录 + 邮箱验证码）发起时只建待确认单并返回合并预览（两账号今日
//   用量、保留方向选项），/auth/bind/confirm 确认后才在 D1 batch 事务里合并并
//   写审计表；未确认/已取消/已过期不合并。邮箱冲突由用户选保留哪个账号
//   （keep_account_id），用量相加封顶每日额度、撤销被合并账号令牌；不提供解绑；
// - 不记录对话内容、令牌或验证码日志。

const AUTH_BODY_LIMIT = 64 * 1024;
const CHAT_BODY_LIMIT = 10 * 1024 * 1024;
const ERROR_BODY_LIMIT = 64 * 1024;
const EMAIL_CODE_TTL_MS = 10 * 60 * 1000;
const EMAIL_CODE_MAX_ATTEMPTS = 5;
// 注册/登录门槛（加严）：同邮箱每小时 3 次、60 秒冷却；同 IP 每小时 10 次。
const EMAIL_REQUEST_LIMIT_PER_HOUR = 3;
const EMAIL_IP_LIMIT_PER_HOUR = 10;
const EMAIL_RESEND_COOLDOWN_MS = 60 * 1000;
const EMAIL_VERIFY_IP_LIMIT_PER_HOUR = 30;
const GITHUB_AUTH_IP_LIMIT_PER_HOUR = 60;
const GITHUB_TOKEN_LIMIT_PER_HOUR = 20;
const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;
// 待确认绑定单有效期：与邮箱验证码同为 10 分钟，过期未确认不合并、需重新发起。
const BIND_REQUEST_TTL_MS = 10 * 60 * 1000;

// D1 rate_limits 表未迁移时的内存兜底（单 isolate）；正常部署应先跑 schema.sql。
const memoryRateBuckets = new Map();
// 上游模型白名单缓存（未配置 ALLOWED_MODELS 时从上游 /models 拉取）。
let upstreamModelsCache = null; // { ids: Set<string>, fetchedAt: number }
const UPSTREAM_MODELS_CACHE_MS = 5 * 60 * 1000;

class ApiError extends Error {
  constructor(status, message, type, code, headers = {}) {
    super(message);
    this.status = status;
    this.type = type;
    this.code = code;
    this.headers = headers;
  }
}

function jsonResponse(data, status = 200, headers = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...headers,
    },
  });
}

function errorResponse(status, message, type, code, headers = {}) {
  return jsonResponse({ error: { message, type, code } }, status, headers);
}

function parsePositiveInt(value, fallback) {
  const parsed = Number.parseInt(String(value ?? ""), 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function dailyLimit(env) {
  return parsePositiveInt(env.DAILY_REQUEST_LIMIT, 500);
}

function dailyTokenLimit(env) {
  return parsePositiveInt(env.DAILY_TOKEN_LIMIT, 5_000_000);
}

function minuteLimit(env) {
  return parsePositiveInt(env.RATE_LIMIT_PER_MINUTE, 20);
}

function tokenTtlDays(env) {
  return parsePositiveInt(env.TOKEN_TTL_DAYS, 30);
}

function maxActiveTokens(env) {
  return parsePositiveInt(env.TOKEN_MAX_ACTIVE, 1);
}

function maxOutputTokens(env) {
  return parsePositiveInt(env.MAX_OUTPUT_TOKENS, 16384);
}

function upstreamTimeoutMs(env) {
  return parsePositiveInt(env.UPSTREAM_TIMEOUT_MS, 240_000);
}

function registrationIpDailyLimit(env) {
  return parsePositiveInt(env.REGISTRATION_IP_DAILY_LIMIT, 10);
}

function mailConfigured(env) {
  return Boolean(env.MAIL_API_URL && env.MAIL_API_KEY && env.MAIL_FROM);
}

function upstreamConfigured(env) {
  return Boolean(env.UPSTREAM_BASE_URL && env.UPSTREAM_API_KEY);
}

function allowedModelsFromEnv(env) {
  const raw = typeof env.ALLOWED_MODELS === "string" ? env.ALLOWED_MODELS : "";
  const ids = raw
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean);
  return ids.length ? new Set(ids) : null;
}

// 按北京时间（UTC+8，无夏令时）计算自然日与下一次重置时间。
function beijingDay(nowMs = Date.now()) {
  const shifted = new Date(nowMs + 8 * 60 * 60 * 1000);
  const day = shifted.toISOString().slice(0, 10);
  const nextMidnightShifted = Date.UTC(
    shifted.getUTCFullYear(),
    shifted.getUTCMonth(),
    shifted.getUTCDate() + 1,
  );
  const resetAtMs = nextMidnightShifted - 8 * 60 * 60 * 1000;
  return { day, resetAtMs };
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

function randomToken() {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  const base64 = btoa(String.fromCharCode(...bytes))
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replaceAll("=", "");
  return `huli_${base64}`;
}

function randomEmailCode() {
  // 拒绝采样避免取模偏差（2^32 不是 10^6 的整数倍）。
  const limit = Math.floor(0x100000000 / 1000000) * 1000000;
  const values = new Uint32Array(1);
  do {
    crypto.getRandomValues(values);
  } while (values[0] >= limit);
  return String(values[0] % 1000000).padStart(6, "0");
}

function randomSaltHex() {
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  return [...bytes].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

// 验证码哈希 v2：随机盐存于 code_hash 字段内（v2:<salt>:<hash>），无需改表结构；
// 若配置 EMAIL_CODE_PEPPER（secret），再混入 pepper，数据库泄露也无法离线爆破 6 位码。
// 旧格式（无盐 sha256(email:code)）只在部署前已发出、10 分钟内未过期的码上兼容校验。
async function hashEmailCodeV2(env, email, code, salt) {
  const pepper = typeof env.EMAIL_CODE_PEPPER === "string" ? env.EMAIL_CODE_PEPPER : "";
  return sha256Hex(`v2:${pepper}:${salt}:${email}:${code}`);
}

async function buildStoredEmailCodeHash(env, email, code) {
  const salt = randomSaltHex();
  const hash = await hashEmailCodeV2(env, email, code, salt);
  return `v2:${salt}:${hash}`;
}

async function verifyStoredEmailCodeHash(env, email, code, stored) {
  if (typeof stored !== "string") return false;
  if (stored.startsWith("v2:")) {
    const parts = stored.split(":");
    if (parts.length !== 3) return false;
    const candidate = await hashEmailCodeV2(env, email, code, parts[1]);
    return constantTimeEqual(candidate, parts[2]);
  }
  // 兼容部署前已发出的旧码（最长再活 10 分钟）；新码一律 v2 加盐。
  const legacy = await sha256Hex(`${email}:${code}`);
  return constantTimeEqual(legacy, stored);
}

// 验证码邮件：HTML 版用表格布局 + 内联样式（兼容各邮箱客户端，不依赖外部图片/字体），
// 小狐狸品牌橙色调；同时保留纯文本版兜底，不支持 HTML 的客户端也能读。
function buildVerificationEmail(code) {
  const safeCode = String(code).replace(/[^0-9]/g, "");
  const subject = "huli 登录验证码";
  const text = [
    "你好，",
    "",
    `你的 huli 登录验证码是：${safeCode}`,
    "",
    "验证码 10 分钟内有效，请勿转发给任何人。",
    "如非本人操作，请忽略本邮件，你的账号不会受到影响。",
    "",
    "—— huli 公益站",
  ].join("\n");
  const html = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="light">
<title>${subject}</title>
</head>
<body style="margin:0;padding:0;background-color:#fdf3e7;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif;">
<div style="display:none;max-height:0;overflow:hidden;mso-hide:all;">你的 huli 登录验证码是 ${safeCode}，10 分钟内有效。</div>
<table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="background-color:#fdf3e7;padding:32px 16px;">
  <tr>
    <td align="center">
      <table role="presentation" width="560" cellpadding="0" cellspacing="0" style="max-width:560px;width:100%;background-color:#ffffff;border-radius:20px;overflow:hidden;box-shadow:0 12px 32px rgba(154,52,18,0.12);">
        <tr>
          <td style="background-color:#ea580c;background-image:linear-gradient(135deg,#f59e0b 0%,#f97316 45%,#ea580c 100%);padding:28px 36px;">
            <table role="presentation" cellpadding="0" cellspacing="0">
              <tr>
                <td style="vertical-align:middle;">
                  <div style="font-size:22px;font-weight:800;color:#ffffff;letter-spacing:0.5px;line-height:1.2;">huli</div>
                  <div style="font-size:12px;color:#ffedd5;line-height:1.4;">公益站账号</div>
                </td>
              </tr>
            </table>
          </td>
        </tr>
        <tr>
          <td style="padding:34px 36px 8px 36px;">
            <div style="font-size:20px;font-weight:700;color:#292524;line-height:1.4;">登录验证码</div>
            <p style="margin:12px 0 0 0;font-size:14px;color:#78716c;line-height:1.7;">你好，你正在登录 huli 公益站账号。请在登录页面输入下面的验证码完成验证：</p>
          </td>
        </tr>
        <tr>
          <td style="padding:22px 36px 6px 36px;">
            <table role="presentation" width="100%" cellpadding="0" cellspacing="0">
              <tr>
                <td align="center" style="background-color:#fff7ed;border:1.5px dashed #fdba74;border-radius:16px;padding:24px 12px;">
                  <div style="font-family:'SF Mono',Consolas,'Courier New',monospace;font-size:42px;font-weight:800;letter-spacing:12px;color:#9a3412;line-height:1.1;text-indent:12px;">${safeCode}</div>
                  <div style="margin-top:10px;font-size:12px;color:#c2703d;">10 分钟内有效 · 请勿转发给任何人</div>
                </td>
              </tr>
            </table>
          </td>
        </tr>
        <tr>
          <td style="padding:18px 36px 30px 36px;">
            <p style="margin:0;font-size:13px;color:#a8a29e;line-height:1.7;">如果这不是你本人的操作，请直接忽略本邮件，你的账号不会受到影响。huli 工作人员不会向你索要验证码。</p>
          </td>
        </tr>
        <tr>
          <td style="background-color:#fafaf9;border-top:1px solid #f5f5f4;padding:18px 36px;">
            <div style="font-size:12px;color:#a8a29e;line-height:1.6;">此邮件由 huli 公益站系统自动发送，请勿直接回复。</div>
          </td>
        </tr>
      </table>
      <div style="margin-top:18px;font-size:12px;color:#d6c7b8;">huli · 让免费模型触手可及</div>
    </td>
  </tr>
</table>
</body>
</html>`;
  return { subject, text, html };
}

function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function normalizeEmail(value) {
  return typeof value === "string" ? value.trim().toLowerCase() : "";
}

function isValidEmail(email) {
  return email.length <= 254 && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email);
}

function publicAccount(account) {
  return {
    id: account.id,
    display_name: account.display_name || null,
    email: account.email || null,
    avatar_url: account.avatar_url || null,
    provider: account.provider,
    github_bound: Boolean(account.github_id),
    email_bound: Boolean(account.email),
  };
}

function clientIp(request) {
  // Cloudflare 边缘写入并覆盖此头；本地开发无此头时返回 null（跳过 IP 限流）。
  const ip = request.headers.get("CF-Connecting-IP");
  return ip && ip.trim() ? ip.trim() : null;
}

function changesOf(result) {
  if (result && result.meta && typeof result.meta.changes === "number") {
    return result.meta.changes;
  }
  if (result && typeof result.changes === "number") return result.changes;
  return null;
}

function isMissingTableError(error, table) {
  const message = String((error && error.message) || error || "");
  return /no such table/i.test(message) && message.includes(table);
}

function isMissingColumnError(error, column) {
  const message = String((error && error.message) || error || "");
  // SELECT 报 "no such column: tokens"，INSERT 列清单报 "has no column named tokens"。
  return (
    (/no such column/i.test(message) || /has no column named/i.test(message)) &&
    message.includes(column)
  );
}

function isUniqueConstraintError(error) {
  return /unique constraint/i.test(String((error && error.message) || error || ""));
}

// 原子限流：D1 条件 upsert（count<limit 才 +1），并发下只有一个能抢到最后一个名额。
// 固定窗口（窗口边界最多 2 倍突发，可接受）；标识符只存哈希，不落邮箱/IP 明文。
// rate_limits 表未迁移时退回单 isolate 内存计数（部署顺序应先跑 schema.sql）。
async function claimRateLimit(env, ctx, scope, identifier, limit, windowMs) {
  const now = Date.now();
  const windowStart = Math.floor(now / windowMs) * windowMs;
  const retryAfterSec = Math.max(
    1,
    Math.ceil((windowStart + windowMs - now) / 1000),
  );
  const key = `${scope}:${await sha256Hex(`${scope}:${identifier}`)}`;
  try {
    const result = await env.DB.prepare(
      `INSERT INTO rate_limits (key, window_start, count, updated_at)
       VALUES (?, ?, 1, ?)
       ON CONFLICT(key, window_start) DO UPDATE
          SET count = count + 1, updated_at = excluded.updated_at
        WHERE rate_limits.count < ?`,
    )
      .bind(key, windowStart, now, limit)
      .run();
    const changes = changesOf(result);
    if (changes === null) {
      // D1 正常返回 meta.changes；拿不到时查当前计数兜底判断。
      const row = await env.DB.prepare(
        "SELECT count FROM rate_limits WHERE key = ? AND window_start = ?",
      )
        .bind(key, windowStart)
        .first();
      return { ok: Boolean(row) && Number(row.count) <= limit, retryAfterSec };
    }
    if (ctx && typeof ctx.waitUntil === "function" && Math.random() < 0.005) {
      ctx.waitUntil(
        env.DB.prepare("DELETE FROM rate_limits WHERE window_start < ?")
          .bind(now - 2 * DAY_MS)
          .run()
          .catch(() => {}),
      );
    }
    return { ok: changes > 0, retryAfterSec };
  } catch (error) {
    if (!isMissingTableError(error, "rate_limits")) {
      // 限流存储故障时 fail-closed，避免无限制放行。
      throw new ApiError(
        503,
        "服务暂时不可用，请稍后重试",
        "api_error",
        "rate_limit_unavailable",
      );
    }
    const bucketKey = `${key}:${windowStart}`;
    if (memoryRateBuckets.size > 10000) {
      for (const [k, bucket] of memoryRateBuckets) {
        if (bucket.windowStart < windowStart) memoryRateBuckets.delete(k);
      }
    }
    let bucket = memoryRateBuckets.get(bucketKey);
    if (!bucket) {
      bucket = { windowStart, count: 0 };
      memoryRateBuckets.set(bucketKey, bucket);
    }
    if (bucket.count >= limit) return { ok: false, retryAfterSec };
    bucket.count += 1;
    return { ok: true, retryAfterSec };
  }
}

async function enforceRateLimit(env, ctx, scope, identifier, limit, windowMs, error) {
  const claim = await claimRateLimit(env, ctx, scope, identifier, limit, windowMs);
  if (!claim.ok) {
    throw new ApiError(error.status, error.message, error.type, error.code, {
      "Retry-After": String(claim.retryAfterSec),
    });
  }
  return claim;
}

// 新账号注册门槛：同 IP 每日新建账号上限（已有账号登录不受影响）。
async function enforceRegistrationLimit(env, ctx, request) {
  const ip = clientIp(request);
  if (!ip) return;
  await enforceRateLimit(
    env,
    ctx,
    "register_ip_day",
    ip,
    registrationIpDailyLimit(env),
    DAY_MS,
    {
      status: 429,
      message: "该网络今日注册账号过多，请明天再试或换个网络",
      type: "rate_limit_error",
      code: "registration_rate_limited",
    },
  );
}

// Turnstile 可选：配置 TURNSTILE_SECRET_KEY 后，邮箱发码与 GitHub 登录必须带
// turnstile_token 并通过校验；未配置则不阻断现有登录（只靠限流）。
// 注意：App 发版支持传 token 之前不要配置 secret，否则现有 App 登录会被拦。
async function verifyTurnstileIfConfigured(env, body, request) {
  if (!env.TURNSTILE_SECRET_KEY) return;
  const token =
    typeof body.turnstile_token === "string"
      ? body.turnstile_token.trim()
      : typeof body.cf_turnstile_response === "string"
        ? body.cf_turnstile_response.trim()
        : "";
  if (!token) {
    throw new ApiError(
      403,
      "请先完成人机验证",
      "invalid_request_error",
      "turnstile_required",
    );
  }
  let response;
  try {
    const form = new URLSearchParams({
      secret: env.TURNSTILE_SECRET_KEY,
      response: token,
    });
    const ip = clientIp(request);
    if (ip) form.set("remoteip", ip);
    response = await fetchWithTimeout(
      "https://challenges.cloudflare.com/turnstile/v0/siteverify",
      { method: "POST", body: form },
      10_000,
    );
  } catch {
    throw new ApiError(
      502,
      "人机验证服务暂时不可用，请稍后重试",
      "api_error",
      "turnstile_unavailable",
    );
  }
  const data = await response.json().catch(() => null);
  if (!response.ok || !data || data.success !== true) {
    throw new ApiError(
      403,
      "人机验证未通过，请重试",
      "invalid_request_error",
      "turnstile_failed",
    );
  }
}

function checkContentLength(request, limit) {
  const raw = request.headers.get("Content-Length");
  if (!raw) return;
  const length = Number.parseInt(raw, 10);
  if (Number.isFinite(length) && length > limit) {
    throw new ApiError(
      413,
      "请求体过大，请缩小后重试",
      "invalid_request_error",
      "request_too_large",
    );
  }
}

// 按实际字节数限长读取（Content-Length 可伪造/缺失，chunked 也要拦住），
// 超限立即取消流，不把整个大包读进内存。
async function readBodyBytes(request, limit) {
  checkContentLength(request, limit);
  if (!request.body) return new Uint8Array(0);
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > limit) {
        await reader.cancel().catch(() => {});
        throw new ApiError(
          413,
          "请求体过大，请缩小后重试",
          "invalid_request_error",
          "request_too_large",
        );
      }
      chunks.push(value);
    }
  } catch (error) {
    if (error instanceof ApiError) throw error;
    throw new ApiError(400, "请求体读取失败", "invalid_request_error", "invalid_body");
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return bytes;
}

function parseJsonObject(bytes) {
  const text = new TextDecoder().decode(bytes);
  if (!text.trim()) return {};
  try {
    const parsed = JSON.parse(text);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new Error("not an object");
    }
    return parsed;
  } catch {
    throw new ApiError(
      400,
      "请求体不是有效的 JSON",
      "invalid_request_error",
      "invalid_json",
    );
  }
}

async function readJsonBody(request, limit = AUTH_BODY_LIMIT) {
  return parseJsonObject(await readBodyBytes(request, limit));
}

// 带超时的 fetch：超时只管到响应头（流式正文可继续），区分超时/客户端断开/网络错误。
async function fetchWithTimeout(url, options = {}, timeoutMs, externalSignal) {
  const controller = new AbortController();
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    controller.abort();
  }, timeoutMs);
  const onExternalAbort = () => controller.abort();
  if (externalSignal) {
    if (externalSignal.aborted) controller.abort();
    else {
      externalSignal.addEventListener("abort", onExternalAbort, { once: true });
    }
  }
  try {
    return await fetch(url, { ...options, signal: controller.signal });
  } catch (cause) {
    const error = new Error("fetch failed");
    error.kind = timedOut
      ? "timeout"
      : externalSignal && externalSignal.aborted
        ? "aborted"
        : "network";
    error.cause = cause;
    throw error;
  } finally {
    clearTimeout(timer);
    if (externalSignal) {
      externalSignal.removeEventListener("abort", onExternalAbort);
    }
  }
}

// 有界读取响应文本（错误体/非流式正文），超限或超时截断并标记。
async function readResponseTextBounded(response, limit, timeoutMs) {
  if (!response.body) return { text: "", truncated: false };
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let text = "";
  let total = 0;
  let truncated = false;
  const deadline = Date.now() + timeoutMs;
  try {
    for (;;) {
      const remaining = deadline - Date.now();
      if (remaining <= 0) {
        truncated = true;
        await reader.cancel().catch(() => {});
        break;
      }
      let timer = null;
      const result = await Promise.race([
        reader.read(),
        new Promise((resolve) => {
          timer = setTimeout(() => resolve({ timeout: true }), remaining);
        }),
      ]);
      if (timer) clearTimeout(timer);
      if (result.timeout) {
        truncated = true;
        await reader.cancel().catch(() => {});
        break;
      }
      if (result.done) break;
      total += result.value.byteLength;
      if (total > limit) {
        truncated = true;
        await reader.cancel().catch(() => {});
        break;
      }
      text += decoder.decode(result.value, { stream: true });
    }
  } catch {
    truncated = true;
  }
  text += decoder.decode();
  return { text, truncated };
}

// 签发新令牌并撤销旧令牌（默认只保留最新 1 个，TOKEN_MAX_ACTIVE 可调）。
// batch 在 D1 内是单个事务，避免并发登录互相撤销或留下多个有效令牌。
async function issueToken(env, account) {
  const token = randomToken();
  const tokenHash = await sha256Hex(token);
  const now = Date.now();
  const expiresAt = now + tokenTtlDays(env) * DAY_MS;
  const keepOthers = Math.max(0, maxActiveTokens(env) - 1);
  const revokeOld = env.DB.prepare(
    `UPDATE tokens SET revoked_at = ?
      WHERE account_id = ? AND revoked_at IS NULL
        AND id NOT IN (
          SELECT id FROM tokens
           WHERE account_id = ? AND revoked_at IS NULL AND expires_at > ?
           ORDER BY created_at DESC
           LIMIT ?
        )`,
  ).bind(now, account.id, account.id, now, keepOthers);
  const insertNew = env.DB.prepare(
    `INSERT INTO tokens (id, account_id, token_hash, created_at, expires_at, revoked_at, last_used_at)
     VALUES (?, ?, ?, ?, ?, NULL, NULL)`,
  ).bind(crypto.randomUUID(), account.id, tokenHash, now, expiresAt);
  if (typeof env.DB.batch === "function") {
    await env.DB.batch([revokeOld, insertNew]);
  } else {
    await revokeOld.run();
    await insertNew.run();
  }
  return {
    token,
    expires_at: new Date(expiresAt).toISOString(),
    account: publicAccount(account),
  };
}

async function requireAccount(request, env, ctx) {
  const authorization = request.headers.get("Authorization") || "";
  const match = /^Bearer\s+(.+)$/i.exec(authorization.trim());
  if (!match) {
    throw new ApiError(
      401,
      "未登录或登录已失效，请重新登录",
      "authentication_error",
      "invalid_token",
    );
  }
  const tokenHash = await sha256Hex(match[1].trim());
  const row = await env.DB.prepare(
    `SELECT a.id AS account_id, a.github_id, a.display_name, a.email, a.avatar_url, a.provider,
            t.id AS token_id, t.expires_at AS token_expires_at, t.last_used_at
       FROM tokens t
       JOIN accounts a ON a.id = t.account_id
      WHERE t.token_hash = ? AND t.revoked_at IS NULL AND t.expires_at > ?`,
  )
    .bind(tokenHash, Date.now())
    .first();
  if (!row) {
    throw new ApiError(
      401,
      "未登录或登录已失效，请重新登录",
      "authentication_error",
      "invalid_token",
    );
  }
  const now = Date.now();
  if (!row.last_used_at || now - row.last_used_at > 60 * 60 * 1000) {
    const update = env.DB.prepare(
      "UPDATE tokens SET last_used_at = ? WHERE id = ?",
    )
      .bind(now, row.token_id)
      .run()
      .catch(() => {});
    if (ctx && typeof ctx.waitUntil === "function") ctx.waitUntil(update);
  }
  return {
    account: {
      id: row.account_id,
      github_id: row.github_id,
      display_name: row.display_name,
      email: row.email,
      avatar_url: row.avatar_url,
      provider: row.provider,
    },
    tokenId: row.token_id,
  };
}

async function getUsageToday(env, accountId, day) {
  try {
    const row = await env.DB.prepare(
      "SELECT count, tokens FROM usage_daily WHERE account_id = ? AND day = ?",
    )
      .bind(accountId, day)
      .first();
    return {
      count: row ? Number(row.count) || 0 : 0,
      tokens: row ? Number(row.tokens) || 0 : 0,
    };
  } catch (error) {
    if (!isMissingColumnError(error, "tokens")) throw error;
    const row = await env.DB.prepare(
      "SELECT count FROM usage_daily WHERE account_id = ? AND day = ?",
    )
      .bind(accountId, day)
      .first();
    return { count: row ? Number(row.count) || 0 : 0, tokens: 0 };
  }
}

// ===== 双向绑定（两步确认）共用逻辑 =====
// 发起绑定（bind/github、bind/email）只验证对方身份（GitHub 令牌 / 邮箱验证码）
// 并落一张 bind_requests 待确认单 + 返回合并预览，不改任何账号；确认
// （bind/confirm）才在单个 D1 batch 事务里合并并写 account_bind_audit。
// bind_requests / account_bind_audit 未迁移时绑定 fail-closed 返回 503，
// 绝不退回旧的立即合并（部署前先跑 schema.sql）。

function bindUnavailableError() {
  return new ApiError(
    503,
    "账号绑定暂时不可用，请稍后重试",
    "api_error",
    "bind_unavailable",
  );
}

function isMissingBindTableError(error) {
  return (
    isMissingTableError(error, "bind_requests") ||
    isMissingTableError(error, "account_bind_audit")
  );
}

async function getAccountById(env, accountId) {
  if (!accountId) return null;
  return env.DB.prepare("SELECT * FROM accounts WHERE id = ?")
    .bind(accountId)
    .first();
}

function usageTodayView(usage) {
  return { count: usage.count, tokens: usage.tokens };
}

// 合并后今日用量预览：两账号相加并封顶每日额度（请求数与 token 都封顶）。
function mergedUsagePreview(env, initiatorUsage, otherUsage) {
  const limit = dailyLimit(env);
  const tokenLimit = dailyTokenLimit(env);
  const rawCount = initiatorUsage.count + (otherUsage ? otherUsage.count : 0);
  const rawTokens =
    initiatorUsage.tokens + (otherUsage ? otherUsage.tokens : 0);
  return {
    count: Math.min(rawCount, limit),
    tokens: Math.min(rawTokens, tokenLimit),
    daily_limit: limit,
    daily_token_limit: tokenLimit,
    capped: rawCount > limit || rawTokens > tokenLimit,
  };
}

// 保留 survivor 时合并后账号的邮箱：优先 survivor 自己的邮箱（另一邮箱释放，
// 之后用它登录会新建账号）；survivor 无邮箱时用对方/目标邮箱完成绑定。
function resultingEmail(survivor, other, targetEmail) {
  return (
    survivor.email ||
    (other ? other.email : null) ||
    targetEmail ||
    null
  );
}

function resultingGithubId(initiator, other, targetGithubId) {
  return initiator.github_id || (other ? other.github_id : null) || targetGithubId || null;
}

// 合并预览：两账号资料与今日用量、合并后封顶用量、保留方向选项。
// keep_options 每项给出选它时合并后邮箱与是否新发令牌（保留对方账号时
// 当前令牌随被合并账号撤销，确认响应会带新令牌，App 必须替换保存）。
function buildBindPreview(env, { kind, initiator, other, initiatorUsage, otherUsage, target }) {
  const targetEmail = kind === "email" ? target.email : null;
  const targetGithubId = kind === "github" ? target.github_id : null;
  const keepCandidates = other ? [initiator, other] : [initiator];
  const emailConflict = Boolean(
    other &&
      initiator.email &&
      other.email &&
      initiator.email !== other.email,
  ) || Boolean(
    kind === "github" &&
      initiator.email &&
      target.verified_email &&
      target.verified_email !== initiator.email &&
      !(target.verified_emails || []).includes(initiator.email),
  );
  return {
    kind,
    initiator: {
      account: publicAccount(initiator),
      usage_today: usageTodayView(initiatorUsage),
    },
    other: other
      ? {
          account: publicAccount(other),
          usage_today: usageTodayView(otherUsage),
        }
      : null,
    target,
    email_conflict: emailConflict,
    requires_keep_choice: Boolean(other),
    merged_usage_today: mergedUsagePreview(env, initiatorUsage, otherUsage),
    keep_options: keepCandidates.map((candidate) => {
      const email = resultingEmail(
        candidate,
        candidate.id === initiator.id ? other : initiator,
        targetEmail,
      );
      return {
        account_id: candidate.id,
        role: candidate.id === initiator.id ? "initiator" : "other",
        resulting_email: email,
        resulting_github_bound: Boolean(
          resultingGithubId(initiator, other, targetGithubId),
        ),
        resulting_email_bound: Boolean(email),
        new_token_issued: candidate.id !== initiator.id,
      };
    }),
  };
}

// 落待确认单：同一发起账号旧的待确认单先作废，避免多张预览并存被逐个确认。
async function createBindRequest(env, { initiator, kind, targetGithubId, targetEmail, other, targetDisplayName, targetAvatarUrl }) {
  const now = Date.now();
  const bindId = crypto.randomUUID();
  const expiresAt = now + BIND_REQUEST_TTL_MS;
  try {
    await env.DB.prepare(
      `UPDATE bind_requests SET status = 'cancelled'
        WHERE initiator_account_id = ? AND status = 'pending'`,
    )
      .bind(initiator.id)
      .run();
    await env.DB.prepare(
      `INSERT INTO bind_requests
         (id, initiator_account_id, kind, target_github_id, target_email,
          other_account_id, target_display_name, target_avatar_url,
          status, created_at, expires_at, confirmed_at, keep_account_id)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?, NULL, NULL)`,
    )
      .bind(
        bindId,
        initiator.id,
        kind,
        targetGithubId || null,
        targetEmail || null,
        other ? other.id : null,
        targetDisplayName || null,
        targetAvatarUrl || null,
        now,
        expiresAt,
      )
      .run();
  } catch (error) {
    if (isMissingBindTableError(error)) throw bindUnavailableError();
    throw error;
  }
  return { bindId, expiresAt };
}

function pendingBindResponse({ bindId, expiresAt, kind, initiator, preview }) {
  return jsonResponse({
    ok: true,
    status: "pending_confirmation",
    bind_id: bindId,
    kind,
    expires_at: new Date(expiresAt).toISOString(),
    merged: false,
    already_bound: false,
    account: publicAccount(initiator),
    preview,
  });
}

function alreadyBoundResponse(account) {
  return jsonResponse({
    ok: true,
    status: "already_bound",
    merged: false,
    already_bound: true,
    account: publicAccount(account),
  });
}

// 只认 GitHub 已验证邮箱：/user 的公开资料邮箱可能未验证（甚至填的是别人邮箱），
// 绝不拿它合并/接管账号；令牌无邮箱权限时返回空，按 github_id 独立建号。
// 已验证邮箱仅用于：新账号填邮箱（未被占用时）、冲突提示、绑定预览展示。
async function fetchGithubVerifiedEmailInfo(githubToken) {
  const empty = { emails: [], primaryEmail: null };
  try {
    const response = await fetchWithTimeout(
      "https://api.github.com/user/emails",
      {
        headers: {
          Authorization: `Bearer ${githubToken}`,
          Accept: "application/vnd.github+json",
          "User-Agent": "huli-gateway",
        },
      },
      15_000,
    );
    if (!response.ok) return empty;
    const emails = await response.json().catch(() => null);
    if (!Array.isArray(emails)) return empty;
    const verified = emails.filter(
      (item) =>
        item && item.verified === true && isValidEmail(normalizeEmail(item.email)),
    );
    const normalized = [
      ...new Set(verified.map((item) => normalizeEmail(item.email))),
    ];
    const primary = verified.find((item) => item.primary);
    return {
      emails: normalized,
      primaryEmail: primary
        ? normalizeEmail(primary.email)
        : normalized[0] || null,
    };
  } catch {
    return empty;
  }
}

// 用 GitHub 令牌换 GitHub 用户信息（登录与绑定共用）；失败抛明确错误码。
async function fetchGithubUser(githubToken) {
  let response;
  try {
    response = await fetchWithTimeout(
      "https://api.github.com/user",
      {
        headers: {
          Authorization: `Bearer ${githubToken}`,
          Accept: "application/vnd.github+json",
          "User-Agent": "huli-gateway",
        },
      },
      15_000,
    );
  } catch {
    throw new ApiError(
      502,
      "无法连接 GitHub 验证服务，请稍后重试",
      "api_error",
      "github_unavailable",
    );
  }
  if (response.status === 401 || response.status === 403) {
    throw new ApiError(
      401,
      "GitHub 令牌无效或已过期，请重新登录",
      "authentication_error",
      "invalid_github_token",
    );
  }
  if (!response.ok) {
    throw new ApiError(
      502,
      "GitHub 验证服务异常，请稍后重试",
      "api_error",
      "github_unavailable",
    );
  }
  const user = await response.json().catch(() => null);
  if (!user || !Number.isFinite(Number(user.id))) {
    throw new ApiError(
      502,
      "GitHub 返回的用户信息异常，请稍后重试",
      "api_error",
      "github_unavailable",
    );
  }
  return user;
}

// 普通 GitHub 登录只按 github_id 查号：已验证邮箱命中已有邮箱账号时
// 不自动合并、不接管、不改绑——GitHub 账号独立存在（邮箱被占用则不填），
// 响应带 bind_hint 提示登录后走绑定流程两步确认合并。
async function handleGithubAuth(request, env, ctx) {
  const body = await readJsonBody(request);
  const githubToken =
    typeof body.github_token === "string" ? body.github_token.trim() : "";
  if (!githubToken) {
    throw new ApiError(
      400,
      "缺少 GitHub 令牌",
      "invalid_request_error",
      "missing_github_token",
    );
  }
  await verifyTurnstileIfConfigured(env, body, request);
  const rateError = {
    status: 429,
    message: "登录尝试过于频繁，请稍后再试",
    type: "rate_limit_error",
    code: "auth_rate_limited",
  };
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "github_auth_ip_hour", ip,
      GITHUB_AUTH_IP_LIMIT_PER_HOUR, HOUR_MS, rateError,
    );
  }
  await enforceRateLimit(
    env, ctx, "github_token_hour", githubToken,
    GITHUB_TOKEN_LIMIT_PER_HOUR, HOUR_MS, rateError,
  );

  const user = await fetchGithubUser(githubToken);
  const githubId = Number(user.id);
  // 邮箱只取 verified 的；user.email（公开资料）一律不用。
  const verifiedInfo = await fetchGithubVerifiedEmailInfo(githubToken);
  const displayName = user.name || user.login || "huli 用户";
  const avatarUrl = typeof user.avatar_url === "string" ? user.avatar_url : null;
  const now = Date.now();

  let account = await env.DB.prepare(
    "SELECT * FROM accounts WHERE github_id = ?",
  )
    .bind(githubId)
    .first();

  // 已验证邮箱被其他账号占用 = 存在可绑定的邮箱账号：只提示，不合并。
  // 占用者就是本账号时不算冲突。
  let conflictEmail = null;
  let freeVerifiedEmail = null;
  if (verifiedInfo.emails.length) {
    const placeholders = verifiedInfo.emails.map(() => "?").join(", ");
    const { results } = await env.DB.prepare(
      `SELECT id, email FROM accounts WHERE email IN (${placeholders})`,
    )
      .bind(...verifiedInfo.emails)
      .all();
    const owners = new Map((results || []).map((row) => [row.email, row.id]));
    // 优先主邮箱判断冲突与填邮箱，其次其他已验证邮箱。
    const ordered = [
      ...(verifiedInfo.primaryEmail ? [verifiedInfo.primaryEmail] : []),
      ...verifiedInfo.emails.filter((email) => email !== verifiedInfo.primaryEmail),
    ];
    for (const email of ordered) {
      const ownerId = owners.get(email);
      if (ownerId && (!account || ownerId !== account.id)) {
        if (!conflictEmail) conflictEmail = email;
      } else if (!freeVerifiedEmail) {
        freeVerifiedEmail = email;
      }
    }
  }
  const bindHint = conflictEmail
    ? {
        type: "email_account_exists",
        email: conflictEmail,
        suggested_action: "bind",
        message:
          "该 GitHub 已验证邮箱已有邮箱账号，未自动合并；如需合并，请登录后通过绑定流程确认",
      }
    : null;

  if (account) {
    // 只补缺失资料：已有昵称/头像/邮箱保留（合并后保留账号的资料优先，
    // 普通登录不覆盖）；邮箱仅在本账号为空且已验证邮箱未被占用时填入，
    // 已有邮箱与 GitHub 已验证邮箱不同也不改绑。
    const nextDisplayName = account.display_name || displayName;
    const nextAvatarUrl = account.avatar_url || avatarUrl;
    const nextEmail = account.email || freeVerifiedEmail || null;
    let appliedEmail = nextEmail;
    try {
      await env.DB.prepare(
        `UPDATE accounts
            SET email = ?, display_name = ?, avatar_url = ?, updated_at = ?
          WHERE id = ?`,
      )
        .bind(nextEmail, nextDisplayName, nextAvatarUrl, now, account.id)
        .run();
    } catch (error) {
      if (!isUniqueConstraintError(error)) throw error;
      // 并发下邮箱刚被占用：不填邮箱重试，其余资料照常补齐。
      appliedEmail = account.email || null;
      await env.DB.prepare(
        `UPDATE accounts
            SET display_name = ?, avatar_url = ?, updated_at = ?
          WHERE id = ?`,
      )
        .bind(nextDisplayName, nextAvatarUrl, now, account.id)
        .run();
    }
    account = {
      ...account,
      email: appliedEmail,
      display_name: nextDisplayName,
      avatar_url: nextAvatarUrl,
    };
  } else {
    await enforceRegistrationLimit(env, ctx, request);
    account = {
      id: crypto.randomUUID(),
      github_id: githubId,
      // 已验证邮箱被已有邮箱账号占用时留空，绝不接管该邮箱。
      email: freeVerifiedEmail,
      display_name: displayName,
      avatar_url: avatarUrl,
      provider: "github",
    };
    try {
      await env.DB.prepare(
        `INSERT INTO accounts (id, github_id, email, display_name, avatar_url, provider, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, 'github', ?, ?)`,
      )
        .bind(
          account.id,
          account.github_id,
          account.email,
          account.display_name,
          account.avatar_url,
          now,
          now,
        )
        .run();
    } catch (error) {
      if (!isUniqueConstraintError(error)) throw error;
      // 并发首登撞唯一约束：先回查 github_id 已建账号；
      // 若只是邮箱刚被占用，改以空邮箱建号（冲突走 bind_hint 提示绑定）。
      const existing = await env.DB.prepare(
        "SELECT * FROM accounts WHERE github_id = ?",
      )
        .bind(githubId)
        .first();
      if (existing) {
        account = existing;
      } else if (account.email) {
        if (!conflictEmail) conflictEmail = account.email;
        account = { ...account, id: crypto.randomUUID(), email: null };
        await env.DB.prepare(
          `INSERT INTO accounts (id, github_id, email, display_name, avatar_url, provider, created_at, updated_at)
           VALUES (?, ?, NULL, ?, ?, 'github', ?, ?)`,
        )
          .bind(
            account.id,
            account.github_id,
            account.display_name,
            account.avatar_url,
            now,
            now,
          )
          .run();
      } else {
        throw new ApiError(
          409,
          "账号创建冲突，请重试登录",
          "invalid_request_error",
          "account_conflict",
        );
      }
    }
  }

  const session = await issueToken(env, account);
  const hint =
    bindHint ||
    (conflictEmail
      ? {
          type: "email_account_exists",
          email: conflictEmail,
          suggested_action: "bind",
          message:
            "该 GitHub 已验证邮箱已有邮箱账号，未自动合并；如需合并，请登录后通过绑定流程确认",
        }
      : null);
  return jsonResponse(hint ? { ...session, bind_hint: hint } : session);
}

// 发起绑定 GitHub（两步确认第一步）：已登录账号 + GitHub 令牌验证身份后
// 只落待确认单并返回合并预览，不绑定、不合并；确认走 /auth/bind/confirm。
// 不再要求 GitHub 已验证邮箱与主账号邮箱一致：两边身份都已证明，邮箱
// 不一致时在预览里标 email_conflict，由用户选保留哪个账号/合并方向。
// 已绑其他 GitHub 时 409，不提供解绑/换绑。
async function handleBindGithub(request, env, ctx) {
  const { account: primary } = await requireAccount(request, env, ctx);
  const body = await readJsonBody(request);
  const githubToken =
    typeof body.github_token === "string" ? body.github_token.trim() : "";
  if (!githubToken) {
    throw new ApiError(
      400,
      "缺少 GitHub 令牌",
      "invalid_request_error",
      "missing_github_token",
    );
  }
  const rateError = {
    status: 429,
    message: "绑定尝试过于频繁，请稍后再试",
    type: "rate_limit_error",
    code: "auth_rate_limited",
  };
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "bind_github_ip_hour", ip, 20, HOUR_MS, rateError,
    );
  }
  await enforceRateLimit(
    env, ctx, "bind_github_account_hour", primary.id, 10, HOUR_MS, rateError,
  );
  await enforceRateLimit(
    env, ctx, "github_token_hour", githubToken,
    GITHUB_TOKEN_LIMIT_PER_HOUR, HOUR_MS, rateError,
  );

  const user = await fetchGithubUser(githubToken);
  const githubId = Number(user.id);

  if (primary.github_id && Number(primary.github_id) === githubId) {
    return alreadyBoundResponse(primary);
  }
  if (primary.github_id) {
    throw new ApiError(
      409,
      "当前账号已绑定其他 GitHub 账号，不能换绑",
      "invalid_request_error",
      "github_already_bound",
    );
  }

  const verifiedInfo = await fetchGithubVerifiedEmailInfo(githubToken);
  const other = await env.DB.prepare(
    "SELECT * FROM accounts WHERE github_id = ?",
  )
    .bind(githubId)
    .first();
  const { day } = beijingDay();
  const initiatorUsage = await getUsageToday(env, primary.id, day);
  const otherUsage = other ? await getUsageToday(env, other.id, day) : null;
  const targetDisplayName = user.name || user.login || null;
  const targetAvatarUrl =
    typeof user.avatar_url === "string" ? user.avatar_url : null;
  const preview = buildBindPreview(env, {
    kind: "github",
    initiator: primary,
    other: other || null,
    initiatorUsage,
    otherUsage,
    target: {
      github_id: githubId,
      display_name: targetDisplayName,
      avatar_url: targetAvatarUrl,
      verified_email: verifiedInfo.primaryEmail,
      verified_emails: verifiedInfo.emails,
    },
  });
  const { bindId, expiresAt } = await createBindRequest(env, {
    initiator: primary,
    kind: "github",
    targetGithubId: githubId,
    other: other || null,
    targetDisplayName,
    targetAvatarUrl,
  });
  return pendingBindResponse({
    bindId,
    expiresAt,
    kind: "github",
    initiator: primary,
    preview,
  });
}

// 绑定邮箱前的冲突预检（发码与验码共用，预检失败不发码、不烧验证码）：
// - 目标邮箱已有账号且两账号绑了不同 GitHub：合并会丢一个 GitHub，拒绝；
// - 目标邮箱无账号但当前账号已有不同邮箱：属换绑邮箱，拒绝（不提供换绑）；
// - 目标邮箱已有账号（邮箱冲突）：允许发起，预览里由用户选保留方向。
async function checkBindEmailConflicts(env, primary, email) {
  const other = await env.DB.prepare(
    "SELECT * FROM accounts WHERE email = ?",
  )
    .bind(email)
    .first();
  if (other && other.id !== primary.id) {
    if (
      primary.github_id &&
      other.github_id &&
      Number(primary.github_id) !== Number(other.github_id)
    ) {
      throw new ApiError(
        409,
        "两个账号已绑定不同的 GitHub 账号，不能合并",
        "invalid_request_error",
        "account_conflict",
      );
    }
    return other;
  }
  if (!other && primary.email && primary.email !== email) {
    throw new ApiError(
      409,
      "当前账号已绑定其他邮箱，不能换绑",
      "invalid_request_error",
      "email_already_bound",
    );
  }
  return null;
}

// 发起绑邮箱第一步（发码）：已登录账号请求向目标邮箱发送验证码。
// 与登录发码共用同一验证码池与限流；已登录态本身是第一重身份证明，
// 不再要求 Turnstile。目标邮箱就是当前账号邮箱时直接 already_bound。
async function handleBindEmailRequest(request, env, ctx) {
  const { account: primary } = await requireAccount(request, env, ctx);
  const body = await readJsonBody(request);
  const email = normalizeEmail(body.email);
  if (!isValidEmail(email)) {
    throw new ApiError(
      400,
      "邮箱格式不正确",
      "invalid_request_error",
      "invalid_email",
    );
  }
  if (primary.email === email) {
    return alreadyBoundResponse(primary);
  }
  if (!mailConfigured(env)) {
    throw new ApiError(
      501,
      "邮箱绑定尚未配置邮件发送服务，请联系管理员",
      "api_error",
      "mail_not_configured",
    );
  }
  await checkBindEmailConflicts(env, primary, email);
  await enforceRateLimit(
    env, ctx, "bind_email_account_hour", primary.id, 10, HOUR_MS,
    {
      status: 429,
      message: "绑定尝试过于频繁，请稍后再试",
      type: "rate_limit_error",
      code: "auth_rate_limited",
    },
  );
  return jsonResponse(await sendEmailCode(env, ctx, request, email));
}

// 发起绑定邮箱（两步确认第一步）：已登录账号 + 邮箱验证码验证后只落
// 待确认单并返回合并预览，不绑定、不合并；确认走 /auth/bind/confirm。
async function handleBindEmail(request, env, ctx) {
  const { account: primary } = await requireAccount(request, env, ctx);
  const body = await readJsonBody(request);
  const email = normalizeEmail(body.email);
  const code = typeof body.code === "string" ? body.code.trim() : "";
  if (!isValidEmail(email)) {
    throw new ApiError(
      400,
      "邮箱格式不正确",
      "invalid_request_error",
      "invalid_email",
    );
  }
  if (!/^\d{6}$/.test(code)) {
    throw new ApiError(
      400,
      "验证码不正确，请重新输入",
      "invalid_request_error",
      "invalid_code",
    );
  }
  if (primary.email === email) {
    return alreadyBoundResponse(primary);
  }
  // 冲突预检在验码前：冲突时不消费验证码，用户改选后可复用（有效期内）。
  await checkBindEmailConflicts(env, primary, email);
  const rateError = {
    status: 429,
    message: "绑定尝试过于频繁，请稍后再试",
    type: "rate_limit_error",
    code: "auth_rate_limited",
  };
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "email_verify_ip_hour", ip,
      EMAIL_VERIFY_IP_LIMIT_PER_HOUR, HOUR_MS,
      { status: 429, message: "验证尝试过于频繁，请稍后再试", type: "rate_limit_error", code: "too_many_attempts" },
    );
  }
  await enforceRateLimit(
    env, ctx, "bind_email_account_hour", primary.id, 10, HOUR_MS, rateError,
  );

  await verifyAndConsumeEmailCode(env, email, code);

  // 验码后重查对方账号（并发下可能刚被创建/合并），以最新状态生成预览。
  const other = await checkBindEmailConflicts(env, primary, email);
  const { day } = beijingDay();
  const initiatorUsage = await getUsageToday(env, primary.id, day);
  const otherUsage = other ? await getUsageToday(env, other.id, day) : null;
  const preview = buildBindPreview(env, {
    kind: "email",
    initiator: primary,
    other,
    initiatorUsage,
    otherUsage,
    target: { email },
  });
  const { bindId, expiresAt } = await createBindRequest(env, {
    initiator: primary,
    kind: "email",
    targetEmail: email,
    other,
  });
  return pendingBindResponse({
    bindId,
    expiresAt,
    kind: "email",
    initiator: primary,
    preview,
  });
}

// 确认绑定（两步确认第二步）：校验待确认单与两账号当前状态后，单个 D1
// batch 事务内完成：抢占待确认单、用量相加封顶、撤销并删除被合并账号
// 令牌与账号、保留账号写入最终 github_id/邮箱、写审计表。batch 内每条
// 合并语句都以「待确认单已被本次确认抢占」为守卫，抢占失败（已确认/
// 已取消/过期/账号状态变化）时整批无副作用。保留对方账号时当前令牌随
// 被合并账号撤销，响应带新令牌；保留发起账号时当前令牌继续有效。
async function handleBindConfirm(request, env, ctx) {
  const { account: initiator } = await requireAccount(request, env, ctx);
  const body = await readJsonBody(request);
  const bindId = typeof body.bind_id === "string" ? body.bind_id.trim() : "";
  const keepAccountId =
    typeof body.keep_account_id === "string" && body.keep_account_id.trim()
      ? body.keep_account_id.trim()
      : null;
  if (!bindId) {
    throw new ApiError(
      400,
      "缺少绑定确认单号，请重新发起绑定",
      "invalid_request_error",
      "missing_bind_id",
    );
  }
  const rateError = {
    status: 429,
    message: "绑定尝试过于频繁，请稍后再试",
    type: "rate_limit_error",
    code: "auth_rate_limited",
  };
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "bind_confirm_ip_hour", ip, 20, HOUR_MS, rateError,
    );
  }
  await enforceRateLimit(
    env, ctx, "bind_confirm_account_hour", initiator.id, 20, HOUR_MS, rateError,
  );

  let bindRow;
  try {
    bindRow = await env.DB.prepare(
      "SELECT * FROM bind_requests WHERE id = ? AND initiator_account_id = ?",
    )
      .bind(bindId, initiator.id)
      .first();
  } catch (error) {
    if (isMissingBindTableError(error)) throw bindUnavailableError();
    throw error;
  }
  if (!bindRow) {
    throw new ApiError(
      404,
      "绑定确认单不存在，请重新发起绑定",
      "invalid_request_error",
      "bind_not_found",
    );
  }
  const now = Date.now();
  if (bindRow.status === "confirmed") {
    throw new ApiError(
      409,
      "该绑定已确认完成，请勿重复提交",
      "invalid_request_error",
      "bind_already_confirmed",
    );
  }
  if (bindRow.status === "cancelled") {
    throw new ApiError(
      409,
      "该绑定已取消，请重新发起绑定",
      "invalid_request_error",
      "bind_cancelled",
    );
  }
  if (bindRow.status !== "pending" || bindRow.expires_at <= now) {
    await env.DB.prepare(
      `UPDATE bind_requests SET status = 'expired'
        WHERE id = ? AND status = 'pending'`,
    )
      .bind(bindId)
      .run()
      .catch(() => {});
    throw new ApiError(
      410,
      "绑定确认已过期，请重新发起绑定",
      "invalid_request_error",
      "bind_expired",
    );
  }

  const other = bindRow.other_account_id
    ? await getAccountById(env, bindRow.other_account_id)
    : null;
  if (bindRow.other_account_id && !other) {
    throw new ApiError(
      409,
      "对方账号状态已变化，请重新发起绑定",
      "invalid_request_error",
      "bind_conflict",
    );
  }
  if (other && !keepAccountId) {
    throw new ApiError(
      400,
      "请选择保留哪个账号后再确认合并",
      "invalid_request_error",
      "keep_account_required",
    );
  }
  const keepId = keepAccountId || initiator.id;
  if (keepId !== initiator.id && (!other || keepId !== other.id)) {
    throw new ApiError(
      400,
      "保留账号选择不正确，请重新确认",
      "invalid_request_error",
      "invalid_keep_account",
    );
  }
  const survivor = keepId === initiator.id ? initiator : other;
  const merged = other ? (keepId === initiator.id ? other : initiator) : null;

  // 确认时复核两账号身份未变化（预览之后被其他流程绑定/合并则拒绝，
  // 要求重新发起看新预览），不按过期预览合并。
  if (bindRow.kind === "github") {
    if (initiator.github_id) {
      throw new ApiError(
        409,
        "当前账号已绑定 GitHub 账号，不能换绑",
        "invalid_request_error",
        "github_already_bound",
      );
    }
    if (other && Number(other.github_id) !== Number(bindRow.target_github_id)) {
      throw new ApiError(
        409,
        "对方账号状态已变化，请重新发起绑定",
        "invalid_request_error",
        "bind_conflict",
      );
    }
    if (!other) {
      const appeared = await env.DB.prepare(
        "SELECT id FROM accounts WHERE github_id = ?",
      )
        .bind(bindRow.target_github_id)
        .first();
      if (appeared) {
        throw new ApiError(
          409,
          "该 GitHub 已有账号，请重新发起绑定确认合并",
          "invalid_request_error",
          "bind_conflict",
        );
      }
    }
  } else {
    if (other && other.email !== bindRow.target_email) {
      throw new ApiError(
        409,
        "对方账号状态已变化，请重新发起绑定",
        "invalid_request_error",
        "bind_conflict",
      );
    }
    if (
      other &&
      initiator.github_id &&
      other.github_id &&
      Number(initiator.github_id) !== Number(other.github_id)
    ) {
      throw new ApiError(
        409,
        "两个账号已绑定不同的 GitHub 账号，不能合并",
        "invalid_request_error",
        "account_conflict",
      );
    }
    if (!other) {
      const appeared = await env.DB.prepare(
        "SELECT id FROM accounts WHERE email = ?",
      )
        .bind(bindRow.target_email)
        .first();
      if (appeared) {
        throw new ApiError(
          409,
          "该邮箱已有账号，请重新发起绑定确认合并",
          "invalid_request_error",
          "bind_conflict",
        );
      }
      if (initiator.email && initiator.email !== bindRow.target_email) {
        throw new ApiError(
          409,
          "当前账号已绑定其他邮箱，不能换绑",
          "invalid_request_error",
          "email_already_bound",
        );
      }
    }
  }

  const finalGithubId = resultingGithubId(
    initiator,
    other,
    bindRow.kind === "github" ? Number(bindRow.target_github_id) : null,
  );
  const finalEmail = resultingEmail(
    survivor,
    merged,
    bindRow.kind === "email" ? bindRow.target_email : null,
  );
  // 资料保留 survivor 优先（本地头像优先由 App 侧保证，服务端不拿对方/
  // GitHub 头像覆盖保留账号已有头像），缺失时才用对方或 GitHub 资料补。
  const finalDisplayName =
    survivor.display_name ||
    (merged ? merged.display_name : null) ||
    bindRow.target_display_name ||
    null;
  const finalAvatarUrl =
    survivor.avatar_url ||
    (merged ? merged.avatar_url : null) ||
    bindRow.target_avatar_url ||
    null;

  const { day } = beijingDay();
  const initiatorUsage = await getUsageToday(env, initiator.id, day);
  const otherUsage = other ? await getUsageToday(env, other.id, day) : null;
  const mergedUsage = mergedUsagePreview(env, initiatorUsage, otherUsage);
  const targetEmailHash = bindRow.target_email
    ? await sha256Hex(`bind-target-email:${bindRow.target_email}`)
    : null;
  const limit = dailyLimit(env);
  const tokenLimit = dailyTokenLimit(env);

  const buildBatch = (legacy) => {
    // 抢占守卫：待确认单仍 pending 未过期，且两账号 github_id/邮箱与
    // 确认时复核的一致（无对方账号时目标身份仍无人占用）。
    const otherGuard = other
      ? "AND EXISTS (SELECT 1 FROM accounts WHERE id = ? AND github_id IS ? AND email IS ?)"
      : bindRow.kind === "github"
        ? "AND NOT EXISTS (SELECT 1 FROM accounts WHERE github_id = ?)"
        : "AND NOT EXISTS (SELECT 1 FROM accounts WHERE email = ?)";
    const claimBinds = other
      ? [now, keepId, bindId, initiator.id, now,
         initiator.id, initiator.github_id || null, initiator.email || null,
         other.id, other.github_id || null, other.email || null]
      : [now, keepId, bindId, initiator.id, now,
         initiator.id, initiator.github_id || null, initiator.email || null,
         bindRow.kind === "github"
           ? Number(bindRow.target_github_id)
           : bindRow.target_email];
    const claim = env.DB.prepare(
      `UPDATE bind_requests
          SET status = 'confirmed', confirmed_at = ?, keep_account_id = ?
        WHERE id = ? AND initiator_account_id = ?
          AND status = 'pending' AND expires_at > ?
          AND EXISTS (SELECT 1 FROM accounts
                       WHERE id = ? AND github_id IS ? AND email IS ?)
          ${otherGuard}`,
    ).bind(...claimBinds);
    // 后续语句守卫：只在本次确认抢占成功时执行（confirmed_at 为本次时间）。
    const guard =
      "EXISTS (SELECT 1 FROM bind_requests WHERE id = ? AND status = 'confirmed' AND confirmed_at = ?)";
    const statements = [claim];
    if (merged) {
      // 用量按天相加并封顶每日额度（请求数 500 / token 500 万，env 可调）。
      const mergeUsage = legacy
        ? env.DB.prepare(
            `INSERT INTO usage_daily (account_id, day, count, updated_at)
             SELECT ?, day, MIN(count, ?), ? FROM usage_daily
              WHERE account_id = ? AND ${guard}
             ON CONFLICT(account_id, day) DO UPDATE
                SET count = MIN(count + excluded.count, ?),
                    updated_at = excluded.updated_at`,
          ).bind(survivor.id, limit, now, merged.id, bindId, now, limit)
        : env.DB.prepare(
            `INSERT INTO usage_daily (account_id, day, count, tokens, updated_at)
             SELECT ?, day, MIN(count, ?), MIN(tokens, ?), ? FROM usage_daily
              WHERE account_id = ? AND ${guard}
             ON CONFLICT(account_id, day) DO UPDATE
                SET count = MIN(count + excluded.count, ?),
                    tokens = MIN(tokens + excluded.tokens, ?),
                    updated_at = excluded.updated_at`,
          ).bind(
            survivor.id, limit, tokenLimit, now, merged.id, bindId, now,
            limit, tokenLimit,
          );
      statements.push(
        mergeUsage,
        env.DB.prepare(
          `DELETE FROM usage_daily WHERE account_id = ? AND ${guard}`,
        ).bind(merged.id, bindId, now),
        // 撤销被合并账号全部令牌后删除其令牌与账号行，释放唯一约束。
        env.DB.prepare(
          `UPDATE tokens SET revoked_at = ?
            WHERE account_id = ? AND revoked_at IS NULL AND ${guard}`,
        ).bind(now, merged.id, bindId, now),
        env.DB.prepare(
          `DELETE FROM tokens WHERE account_id = ? AND ${guard}`,
        ).bind(merged.id, bindId, now),
        env.DB.prepare(
          `DELETE FROM accounts WHERE id = ? AND ${guard}`,
        ).bind(merged.id, bindId, now),
      );
    }
    statements.push(
      // 作废涉及发起/被合并账号的其他待确认单，防旧预览再被确认。
      env.DB.prepare(
        `UPDATE bind_requests SET status = 'cancelled'
          WHERE id <> ? AND status = 'pending'
            AND (initiator_account_id = ? OR other_account_id = ?)
            AND ${guard}`,
      ).bind(bindId, initiator.id, merged ? merged.id : initiator.id, bindId, now),
      env.DB.prepare(
        `UPDATE accounts
            SET github_id = ?, email = ?, display_name = ?, avatar_url = ?,
                updated_at = ?
          WHERE id = ? AND ${guard}`,
      ).bind(
        finalGithubId, finalEmail, finalDisplayName, finalAvatarUrl, now,
        survivor.id, bindId, now,
      ),
      // 审计：谁发起、保留谁、合并谁、目标身份、两账号与合并后今日用量、
      // 时间；不记任何令牌/验证码，目标邮箱只记哈希。bind_id 唯一防重记。
      env.DB.prepare(
        `INSERT INTO account_bind_audit
           (id, bind_id, kind, initiator_account_id, survivor_account_id,
            merged_account_id, target_github_id, target_email_hash,
            initiator_count, initiator_tokens, other_count, other_tokens,
            merged_count, merged_tokens, created_at)
         SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
          WHERE ${guard}
            AND EXISTS (SELECT 1 FROM accounts
                         WHERE id = ? AND github_id IS ? AND email IS ?)`,
      ).bind(
        crypto.randomUUID(), bindId, bindRow.kind, initiator.id, survivor.id,
        merged ? merged.id : null,
        bindRow.target_github_id ? Number(bindRow.target_github_id) : null,
        targetEmailHash,
        initiatorUsage.count, initiatorUsage.tokens,
        otherUsage ? otherUsage.count : 0,
        otherUsage ? otherUsage.tokens : 0,
        mergedUsage.count, mergedUsage.tokens, now,
        bindId, now,
        survivor.id, finalGithubId, finalEmail,
      ),
    );
    return statements;
  };

  let results;
  try {
    results = await env.DB.batch(buildBatch(false));
  } catch (error) {
    if (isMissingBindTableError(error)) throw bindUnavailableError();
    if (isUniqueConstraintError(error)) {
      throw new ApiError(
        409,
        "账号状态已变化，请重新发起绑定",
        "invalid_request_error",
        "bind_conflict",
      );
    }
    if (!isMissingColumnError(error, "tokens")) throw error;
    // usage_daily.tokens 未迁移时按旧结构合并（只加请求次数，仍封顶）。
    try {
      results = await env.DB.batch(buildBatch(true));
    } catch (legacyError) {
      if (isMissingBindTableError(legacyError)) throw bindUnavailableError();
      if (isUniqueConstraintError(legacyError)) {
        throw new ApiError(
          409,
          "账号状态已变化，请重新发起绑定",
          "invalid_request_error",
          "bind_conflict",
        );
      }
      throw legacyError;
    }
  }
  if (!results || changesOf(results[0]) !== 1) {
    // 抢占失败：整批守卫使合并语句全部无副作用，按最新状态给明确错误。
    const fresh = await env.DB.prepare(
      "SELECT status FROM bind_requests WHERE id = ?",
    )
      .bind(bindId)
      .first()
      .catch(() => null);
    if (fresh && fresh.status === "confirmed") {
      throw new ApiError(
        409,
        "该绑定已确认完成，请勿重复提交",
        "invalid_request_error",
        "bind_already_confirmed",
      );
    }
    if (fresh && fresh.status === "cancelled") {
      throw new ApiError(
        409,
        "该绑定已取消，请重新发起绑定",
        "invalid_request_error",
        "bind_cancelled",
      );
    }
    throw new ApiError(
      409,
      "账号状态已变化，请重新发起绑定",
      "invalid_request_error",
      "bind_conflict",
    );
  }

  const survivorAccount = {
    ...survivor,
    github_id: finalGithubId,
    email: finalEmail,
    display_name: finalDisplayName,
    avatar_url: finalAvatarUrl,
  };
  const usageAfter = await getUsageToday(env, survivor.id, day);
  const response = {
    ok: true,
    status: "confirmed",
    bind_id: bindId,
    kind: bindRow.kind,
    merged: Boolean(merged),
    already_bound: false,
    keep_account_id: survivor.id,
    merged_account_id: merged ? merged.id : null,
    account: publicAccount(survivorAccount),
    usage_today: {
      count: usageAfter.count,
      tokens: usageAfter.tokens,
      daily_limit: limit,
      daily_token_limit: tokenLimit,
    },
  };
  if (survivor.id !== initiator.id) {
    // 当前令牌已随被合并账号撤销：为保留账号新发令牌，App 必须替换保存。
    const session = await issueToken(env, survivorAccount);
    response.token = session.token;
    response.expires_at = session.expires_at;
    response.account = session.account;
  }
  return jsonResponse(response);
}

// 取消待确认绑定：未确认不合并，取消后该单不可再确认（需重新发起）。
async function handleBindCancel(request, env, ctx) {
  const { account: initiator } = await requireAccount(request, env, ctx);
  const body = await readJsonBody(request);
  const bindId = typeof body.bind_id === "string" ? body.bind_id.trim() : "";
  if (!bindId) {
    throw new ApiError(
      400,
      "缺少绑定确认单号",
      "invalid_request_error",
      "missing_bind_id",
    );
  }
  let result;
  try {
    result = await env.DB.prepare(
      `UPDATE bind_requests SET status = 'cancelled'
        WHERE id = ? AND initiator_account_id = ? AND status = 'pending'`,
    )
      .bind(bindId, initiator.id)
      .run();
  } catch (error) {
    if (isMissingBindTableError(error)) throw bindUnavailableError();
    throw error;
  }
  if (changesOf(result) === 1) {
    return jsonResponse({ ok: true, status: "cancelled", bind_id: bindId });
  }
  const row = await env.DB.prepare(
    "SELECT status FROM bind_requests WHERE id = ? AND initiator_account_id = ?",
  )
    .bind(bindId, initiator.id)
    .first()
    .catch(() => null);
  if (!row) {
    throw new ApiError(
      404,
      "绑定确认单不存在",
      "invalid_request_error",
      "bind_not_found",
    );
  }
  if (row.status === "confirmed") {
    throw new ApiError(
      409,
      "该绑定已确认完成，不能取消",
      "invalid_request_error",
      "bind_already_confirmed",
    );
  }
  // 已取消/已过期重复取消幂等返回当前状态。
  return jsonResponse({ ok: true, status: row.status, bind_id: bindId });
}

// 发送邮箱验证码（登录发码与绑邮箱发码共用）：发送限流原子抢占——60 秒
// 冷却（同时串行化同邮箱并发发码，防多码并存）、同邮箱每小时上限、同 IP
// 每小时上限；抢占失败直接 429，不发码。调用方负责 mailConfigured 检查
// 与 Turnstile（登录）/已登录态（绑邮箱）校验。
async function sendEmailCode(env, ctx, request, email) {
  const rateError = {
    status: 429,
    message: "验证码发送过于频繁，请稍后再试",
    type: "rate_limit_error",
    code: "email_rate_limited",
  };
  await enforceRateLimit(
    env, ctx, "email_code_cooldown", email, 1, EMAIL_RESEND_COOLDOWN_MS, rateError,
  );
  await enforceRateLimit(
    env, ctx, "email_code_hour", email,
    EMAIL_REQUEST_LIMIT_PER_HOUR, HOUR_MS, rateError,
  );
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "email_code_ip_hour", ip,
      EMAIL_IP_LIMIT_PER_HOUR, HOUR_MS, rateError,
    );
  }

  const now = Date.now();
  const code = randomEmailCode();
  const codeHash = await buildStoredEmailCodeHash(env, email, code);
  const codeId = crypto.randomUUID();
  // 新验证码发出后，旧验证码立即失效；唯一部分索引兜底保证同时只有一个有效码。
  await env.DB.prepare(
    "UPDATE email_codes SET consumed_at = ? WHERE email = ? AND consumed_at IS NULL",
  )
    .bind(now, email)
    .run();
  try {
    await env.DB.prepare(
      `INSERT INTO email_codes (id, email, code_hash, request_ip, attempts, created_at, expires_at, consumed_at)
       VALUES (?, ?, ?, ?, 0, ?, ?, NULL)`,
    )
      .bind(codeId, email, codeHash, ip, now, now + EMAIL_CODE_TTL_MS)
      .run();
  } catch (error) {
    if (isUniqueConstraintError(error)) {
      throw new ApiError(
        429,
        "验证码发送过于频繁，请稍后再试",
        "rate_limit_error",
        "email_rate_limited",
        { "Retry-After": "60" },
      );
    }
    throw error;
  }

  const mail = buildVerificationEmail(code);
  let mailResponse = null;
  try {
    mailResponse = await fetchWithTimeout(
      env.MAIL_API_URL,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${env.MAIL_API_KEY}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          from: env.MAIL_FROM,
          to: email,
          subject: mail.subject,
          text: mail.text,
          html: mail.html,
        }),
      },
      15_000,
    );
  } catch {
    mailResponse = null;
  }
  if (!mailResponse || !mailResponse.ok) {
    await env.DB.prepare(
      "UPDATE email_codes SET consumed_at = ? WHERE id = ?",
    )
      .bind(Date.now(), codeId)
      .run()
      .catch(() => {});
    throw new ApiError(
      502,
      "验证码邮件发送失败，请稍后重试",
      "api_error",
      "mail_send_failed",
    );
  }

  return {
    ok: true,
    expires_in: Math.floor(EMAIL_CODE_TTL_MS / 1000),
    cooldown_seconds: Math.floor(EMAIL_RESEND_COOLDOWN_MS / 1000),
    message: "验证码已发送，请查收邮箱",
  };
}

async function handleEmailRequest(request, env, ctx) {
  const body = await readJsonBody(request);
  const email = normalizeEmail(body.email);
  if (!isValidEmail(email)) {
    throw new ApiError(
      400,
      "邮箱格式不正确",
      "invalid_request_error",
      "invalid_email",
    );
  }
  if (!mailConfigured(env)) {
    throw new ApiError(
      501,
      "邮箱登录尚未配置邮件发送服务，请联系管理员或改用 GitHub 登录",
      "api_error",
      "mail_not_configured",
    );
  }
  await verifyTurnstileIfConfigured(env, body, request);
  return jsonResponse(await sendEmailCode(env, ctx, request, email));
}

// 校验并原子消费邮箱验证码（邮箱登录与绑邮箱共用）：尝试次数原子抢占，
// 并发爆破每码最多 5 次；beforeConsume 在校验通过、消费前执行（如注册
// 限流），其抛错时不消费验证码；消费用条件更新，并发重放只有一个成功。
async function verifyAndConsumeEmailCode(env, email, code, beforeConsume) {
  const row = await env.DB.prepare(
    `SELECT * FROM email_codes
      WHERE email = ? AND consumed_at IS NULL
      ORDER BY created_at DESC
      LIMIT 1`,
  )
    .bind(email)
    .first();
  const now = Date.now();
  if (!row) {
    throw new ApiError(
      400,
      "验证码不存在或已失效，请重新获取",
      "invalid_request_error",
      "invalid_code",
    );
  }
  if (row.expires_at <= now) {
    await env.DB.prepare(
      "UPDATE email_codes SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL",
    )
      .bind(now, row.id)
      .run()
      .catch(() => {});
    throw new ApiError(
      400,
      "验证码已过期，请重新获取",
      "invalid_request_error",
      "code_expired",
    );
  }

  const attemptClaim = await env.DB.prepare(
    `UPDATE email_codes SET attempts = attempts + 1
      WHERE id = ? AND consumed_at IS NULL AND expires_at > ? AND attempts < ?`,
  )
    .bind(row.id, now, EMAIL_CODE_MAX_ATTEMPTS)
    .run();
  if (changesOf(attemptClaim) !== 1) {
    const fresh = await env.DB.prepare(
      "SELECT attempts, expires_at, consumed_at FROM email_codes WHERE id = ?",
    )
      .bind(row.id)
      .first()
      .catch(() => null);
    if (fresh && !fresh.consumed_at && fresh.expires_at <= Date.now()) {
      throw new ApiError(
        400,
        "验证码已过期，请重新获取",
        "invalid_request_error",
        "code_expired",
      );
    }
    if (fresh && !fresh.consumed_at && Number(fresh.attempts) >= EMAIL_CODE_MAX_ATTEMPTS) {
      throw new ApiError(
        429,
        "验证码尝试次数过多，请重新获取",
        "rate_limit_error",
        "too_many_attempts",
      );
    }
    throw new ApiError(
      400,
      "验证码不存在或已失效，请重新获取",
      "invalid_request_error",
      "invalid_code",
    );
  }

  const matched = await verifyStoredEmailCodeHash(env, email, code, row.code_hash);
  if (!matched) {
    throw new ApiError(
      400,
      "验证码不正确，请重新输入",
      "invalid_request_error",
      "invalid_code",
    );
  }

  if (beforeConsume) await beforeConsume();
  const consume = await env.DB.prepare(
    `UPDATE email_codes SET consumed_at = ?
      WHERE id = ? AND consumed_at IS NULL AND expires_at > ?`,
  )
    .bind(Date.now(), row.id, Date.now())
    .run();
  if (changesOf(consume) !== 1) {
    throw new ApiError(
      400,
      "验证码不存在或已失效，请重新获取",
      "invalid_request_error",
      "invalid_code",
    );
  }
}

async function handleEmailVerify(request, env, ctx) {
  const body = await readJsonBody(request);
  const email = normalizeEmail(body.email);
  const code = typeof body.code === "string" ? body.code.trim() : "";
  if (!isValidEmail(email)) {
    throw new ApiError(
      400,
      "邮箱格式不正确",
      "invalid_request_error",
      "invalid_email",
    );
  }
  if (!/^\d{6}$/.test(code)) {
    throw new ApiError(
      400,
      "验证码不正确，请重新输入",
      "invalid_request_error",
      "invalid_code",
    );
  }
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "email_verify_ip_hour", ip,
      EMAIL_VERIFY_IP_LIMIT_PER_HOUR, HOUR_MS,
      { status: 429, message: "验证尝试过于频繁，请稍后再试", type: "rate_limit_error", code: "too_many_attempts" },
    );
  }

  const now = Date.now();
  // 先确认账号/注册限流，再消费验证码，避免限流把码烧掉。
  let account = null;
  await verifyAndConsumeEmailCode(env, email, code, async () => {
    account = await env.DB.prepare(
      "SELECT * FROM accounts WHERE email = ?",
    )
      .bind(email)
      .first();
    if (!account) {
      await enforceRegistrationLimit(env, ctx, request);
    }
  });

  if (account) {
    await env.DB.prepare("UPDATE accounts SET updated_at = ? WHERE id = ?")
      .bind(now, account.id)
      .run();
  } else {
    account = {
      id: crypto.randomUUID(),
      github_id: null,
      email,
      display_name: email.split("@")[0],
      avatar_url: null,
      provider: "email",
    };
    try {
      await env.DB.prepare(
        `INSERT INTO accounts (id, github_id, email, display_name, avatar_url, provider, created_at, updated_at)
         VALUES (?, NULL, ?, ?, NULL, 'email', ?, ?)`,
      )
        .bind(account.id, account.email, account.display_name, now, now)
        .run();
    } catch (error) {
      if (!isUniqueConstraintError(error)) throw error;
      const existing = await env.DB.prepare(
        "SELECT * FROM accounts WHERE email = ?",
      )
        .bind(email)
        .first();
      if (!existing) throw error;
      account = existing;
    }
  }

  return jsonResponse(await issueToken(env, account));
}

async function handleMe(request, env, ctx) {
  const { account } = await requireAccount(request, env, ctx);
  const { day, resetAtMs } = beijingDay();
  const limit = dailyLimit(env);
  const tokenLimit = dailyTokenLimit(env);
  const used = await getUsageToday(env, account.id, day);
  return jsonResponse({
    account: publicAccount(account),
    quota: {
      daily_limit: limit,
      used_today: used.count,
      remaining: Math.max(0, limit - used.count),
      daily_token_limit: tokenLimit,
      tokens_used_today: used.tokens,
      tokens_remaining: Math.max(0, tokenLimit - used.tokens),
      reset_at: new Date(resetAtMs).toISOString(),
    },
  });
}

async function handleLogout(request, env, ctx) {
  const { tokenId } = await requireAccount(request, env, ctx);
  await env.DB.prepare(
    "UPDATE tokens SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL",
  )
    .bind(Date.now(), tokenId)
    .run();
  return jsonResponse({ ok: true });
}

function upstreamUrl(env, path) {
  const base = String(env.UPSTREAM_BASE_URL).trim().replace(/\/+$/, "");
  const prefix = base.endsWith("/v1") ? base : `${base}/v1`;
  return `${prefix}${path}`;
}

function extractModelIds(payload) {
  const data = payload && Array.isArray(payload.data) ? payload.data : null;
  if (!data) return null;
  const ids = data
    .map((item) => (item && typeof item.id === "string" ? item.id : null))
    .filter(Boolean);
  return ids.length ? new Set(ids) : null;
}

// 模型白名单：优先 ALLOWED_MODELS 环境配置；未配置则从上游 /models 拉取并缓存。
// 拉不到且无缓存时 fail-closed（503），不放行任意模型烧上游额度。
async function resolveAllowedModels(env) {
  const fromEnv = allowedModelsFromEnv(env);
  if (fromEnv) return fromEnv;
  const now = Date.now();
  if (
    upstreamModelsCache &&
    now - upstreamModelsCache.fetchedAt < UPSTREAM_MODELS_CACHE_MS
  ) {
    return upstreamModelsCache.ids;
  }
  try {
    const response = await fetchWithTimeout(
      upstreamUrl(env, "/models"),
      {
        headers: {
          Authorization: `Bearer ${env.UPSTREAM_API_KEY}`,
          Accept: "application/json",
        },
      },
      15_000,
    );
    if (!response.ok) throw new Error("models fetch failed");
    const payload = await response.json().catch(() => null);
    const ids = extractModelIds(payload);
    if (!ids) throw new Error("models payload invalid");
    upstreamModelsCache = { ids, fetchedAt: now };
    return ids;
  } catch {
    if (upstreamModelsCache) return upstreamModelsCache.ids; // 用旧缓存兜底
    throw new ApiError(
      503,
      "模型列表暂时不可用，请稍后重试",
      "api_error",
      "model_list_unavailable",
    );
  }
}

// 原子预扣：请求次数 + 预估 token（输入估算 + 输出上限）一次条件 upsert 完成。
// INSERT 分支也用 SELECT ... WHERE 守卫，单请求预估超日限额时不会先插入再超限。
// usage_daily.tokens 列未迁移时退回旧的只计次数模式（部署应先跑 schema.sql）。
async function reserveQuota(env, accountId, day, reservedTokens, resetAtMs) {
  const requestLimit = dailyLimit(env);
  const tokenLimit = dailyTokenLimit(env);
  const now = Date.now();
  const retryAfter = Math.max(1, Math.ceil((resetAtMs - now) / 1000));
  if (reservedTokens > tokenLimit) {
    throw new ApiError(
      429,
      "单次请求预估 token 超过今日额度，请缩短上下文或调小输出上限",
      "rate_limit_error",
      "daily_token_quota_exceeded",
      { "Retry-After": String(retryAfter) },
    );
  }
  let legacy = false;
  let result;
  try {
    result = await env.DB.prepare(
      `INSERT INTO usage_daily (account_id, day, count, tokens, updated_at)
       SELECT ?, ?, 1, ?, ? WHERE ? <= ?
       ON CONFLICT(account_id, day) DO UPDATE
          SET count = count + 1,
              tokens = tokens + excluded.tokens,
              updated_at = excluded.updated_at
        WHERE usage_daily.count < ?
          AND usage_daily.tokens + excluded.tokens <= ?`,
    )
      .bind(
        accountId, day, reservedTokens, now,
        reservedTokens, tokenLimit, requestLimit, tokenLimit,
      )
      .run();
  } catch (error) {
    if (!isMissingColumnError(error, "tokens")) throw error;
    legacy = true;
    result = await env.DB.prepare(
      `INSERT INTO usage_daily (account_id, day, count, updated_at)
       VALUES (?, ?, 1, ?)
       ON CONFLICT(account_id, day) DO UPDATE
          SET count = count + 1, updated_at = excluded.updated_at
        WHERE usage_daily.count < ?`,
    )
      .bind(accountId, day, now, requestLimit)
      .run();
  }
  if (changesOf(result) !== 1) {
    const used = await getUsageToday(env, accountId, day).catch(() => ({
      count: requestLimit,
      tokens: tokenLimit,
    }));
    if (!legacy && used.count < requestLimit) {
      throw new ApiError(
        429,
        "今日公益 token 额度已用完，请明天再来",
        "rate_limit_error",
        "daily_token_quota_exceeded",
        { "Retry-After": String(retryAfter) },
      );
    }
    throw new ApiError(
      429,
      "今日公益额度已用完，请明天再来",
      "rate_limit_error",
      "daily_quota_exceeded",
      { "Retry-After": String(retryAfter) },
    );
  }
  return { accountId, day, reservedTokens, legacy, settled: false };
}

// 上游失败/超时退还预扣（次数 + token）；只退一次。
async function refundQuota(env, reservation) {
  if (!reservation || reservation.settled) return;
  reservation.settled = true;
  const sql = reservation.legacy
    ? `UPDATE usage_daily SET count = MAX(count - 1, 0), updated_at = ?
        WHERE account_id = ? AND day = ?`
    : `UPDATE usage_daily
          SET count = MAX(count - 1, 0),
              tokens = MAX(tokens - ?, 0),
              updated_at = ?
        WHERE account_id = ? AND day = ?`;
  const statement = env.DB.prepare(sql);
  const bound = reservation.legacy
    ? statement.bind(Date.now(), reservation.accountId, reservation.day)
    : statement.bind(
        reservation.reservedTokens,
        Date.now(),
        reservation.accountId,
        reservation.day,
      );
  await bound.run().catch(() => {});
}

// 成功后按实际 usage 结算：退回多预扣的差额（实际超预估时补扣，可超日限额，
// 下一请求会被拦）。拿不到 usage 时保留预扣估算，不免费放行。
async function settleQuota(env, reservation, actualTokens) {
  if (!reservation || reservation.settled) return;
  reservation.settled = true;
  if (reservation.legacy) return;
  if (!Number.isFinite(actualTokens) || actualTokens < 0) return;
  const delta = Math.round(actualTokens) - reservation.reservedTokens;
  if (delta === 0) return;
  await env.DB.prepare(
    `UPDATE usage_daily SET tokens = MAX(tokens + ?, 0), updated_at = ?
      WHERE account_id = ? AND day = ?`,
  )
    .bind(delta, Date.now(), reservation.accountId, reservation.day)
    .run()
    .catch(() => {});
}

function usageTotalTokens(usage) {
  if (!usage || typeof usage !== "object") return null;
  if (Number.isFinite(Number(usage.total_tokens))) {
    return Number(usage.total_tokens);
  }
  const prompt = Number(usage.prompt_tokens);
  const completion = Number(usage.completion_tokens);
  if (Number.isFinite(prompt) || Number.isFinite(completion)) {
    return (Number.isFinite(prompt) ? prompt : 0) +
      (Number.isFinite(completion) ? completion : 0);
  }
  return null;
}

// 上游错误归一化：不把上游 401/403 透传成“用户令牌无效”，上游 504/408 保持 504
// 以触发 App 的 504 瘦身重试；其余 5xx 收敛为 502，4xx 保留状态但换明确 code。
async function upstreamErrorResponse(response) {
  const { text } = await readResponseTextBounded(
    response,
    ERROR_BODY_LIMIT,
    30_000,
  );
  let upstreamMessage = "";
  try {
    const parsed = JSON.parse(text);
    const message =
      parsed && parsed.error && typeof parsed.error.message === "string"
        ? parsed.error.message
        : typeof (parsed && parsed.message) === "string"
          ? parsed.message
          : "";
    upstreamMessage = message.slice(0, 300);
  } catch {
    upstreamMessage = "";
  }
  const status = response.status;
  const retryAfter = response.headers.get("Retry-After");
  const headers = retryAfter ? { "Retry-After": retryAfter } : {};
  if (status === 504 || status === 408) {
    return errorResponse(
      504,
      "上游模型响应超时，请稍后重试或缩短上下文",
      "api_error",
      "upstream_timeout",
      headers,
    );
  }
  if (status === 429) {
    return errorResponse(
      429,
      "上游服务繁忙，请稍后再试",
      "rate_limit_error",
      "upstream_rate_limited",
      headers,
    );
  }
  if (status === 401 || status === 403) {
    return errorResponse(
      502,
      "上游服务鉴权异常，请联系管理员",
      "api_error",
      "upstream_auth_failed",
    );
  }
  if (status === 404) {
    return errorResponse(
      404,
      upstreamMessage || "模型不存在或已下线",
      "invalid_request_error",
      "model_not_found",
    );
  }
  if (status >= 400 && status < 500) {
    return errorResponse(
      status,
      upstreamMessage || "请求被上游拒绝，请检查参数",
      "invalid_request_error",
      "upstream_invalid_request",
      headers,
    );
  }
  return errorResponse(
    502,
    "上游服务异常，请稍后重试",
    "api_error",
    "upstream_error",
    headers,
  );
}

// 流式透传并旁路解析末尾 usage chunk 做结算；不改动、不缓冲正文给客户端。
// 客户端中途断开导致流异常时 flush 不触发，保留预扣估算（防断开白嫖）。
function tapStreamUsage(body, onUsage) {
  const decoder = new TextDecoder();
  let buffer = "";
  let usage = null;
  const scanLine = (line) => {
    const trimmed = line.trim();
    if (!trimmed.startsWith("data:")) return;
    const data = trimmed.slice(5).trim();
    if (!data || data === "[DONE]") return;
    try {
      const parsed = JSON.parse(data);
      const total = usageTotalTokens(parsed && parsed.usage);
      if (total !== null) usage = total;
    } catch {
      // 非 JSON 行忽略。
    }
  };
  const transform = new TransformStream({
    transform(chunk, controller) {
      controller.enqueue(chunk);
      buffer += decoder.decode(chunk, { stream: true });
      let newlineIndex = buffer.indexOf("\n");
      while (newlineIndex >= 0) {
        scanLine(buffer.slice(0, newlineIndex));
        buffer = buffer.slice(newlineIndex + 1);
        newlineIndex = buffer.indexOf("\n");
      }
      // 单行过大（如大段工具输出）时丢弃已缓冲部分，usage 是独立小行不受影响。
      if (buffer.length > 2 * 1024 * 1024) buffer = "";
    },
    flush() {
      buffer += decoder.decode();
      if (buffer) scanLine(buffer);
      onUsage(usage);
    },
  });
  return body.pipeThrough(transform);
}

async function handleModels(request, env, ctx) {
  const { account } = await requireAccount(request, env, ctx);
  if (!upstreamConfigured(env)) {
    throw new ApiError(
      503,
      "公益站上游服务尚未配置，请联系管理员",
      "api_error",
      "upstream_not_configured",
    );
  }
  await enforceRateLimit(
    env, ctx, "v1_minute", account.id, minuteLimit(env), 60_000,
    { status: 429, message: "请求过于频繁，请稍后再试", type: "rate_limit_error", code: "rate_limit_exceeded" },
  );
  let upstreamResponse;
  try {
    upstreamResponse = await fetchWithTimeout(
      upstreamUrl(env, "/models"),
      {
        headers: {
          Authorization: `Bearer ${env.UPSTREAM_API_KEY}`,
          Accept: request.headers.get("Accept") || "application/json",
        },
      },
      Math.min(upstreamTimeoutMs(env), 60_000),
      request.signal,
    );
  } catch (error) {
    if (error && error.kind === "timeout") {
      throw new ApiError(
        504,
        "上游模型响应超时，请稍后重试",
        "api_error",
        "upstream_timeout",
      );
    }
    throw new ApiError(
      502,
      "上游服务连接失败，请稍后重试",
      "api_error",
      "upstream_unavailable",
    );
  }
  if (!upstreamResponse.ok) return upstreamErrorResponse(upstreamResponse);
  const { text, truncated } = await readResponseTextBounded(
    upstreamResponse,
    5 * 1024 * 1024,
    30_000,
  );
  if (truncated) {
    throw new ApiError(
      502,
      "上游模型列表异常，请稍后重试",
      "api_error",
      "upstream_error",
    );
  }
  let payload = null;
  try {
    payload = JSON.parse(text);
  } catch {
    payload = null;
  }
  const ids = extractModelIds(payload);
  if (ids) {
    upstreamModelsCache = { ids, fetchedAt: Date.now() };
  }
  const fromEnv = allowedModelsFromEnv(env);
  if (fromEnv && payload && Array.isArray(payload.data)) {
    payload = {
      ...payload,
      data: payload.data.filter(
        (item) => item && typeof item.id === "string" && fromEnv.has(item.id),
      ),
    };
    return jsonResponse(payload);
  }
  return new Response(text, {
    status: 200,
    headers: {
      "Content-Type":
        upstreamResponse.headers.get("Content-Type") || "application/json",
      "Cache-Control": "no-store",
    },
  });
}


// 输入 token 粗估：文本按 UTF-8 字节/3（中文约 1 字 1 token，英文偏保守），
// 图片按每张 2000 token 估算，data URL 的 base64 本体不按字节计，
// 避免大图请求预扣直接超过日限额被误杀；实际以 usage 结算为准。
function estimateInputTokens(payload) {
  const encoder = new TextEncoder();
  let textBytes = 0;
  let images = 0;
  const walk = (value) => {
    if (typeof value === "string") {
      if (value.startsWith("data:")) {
        images += 1;
        return;
      }
      textBytes += encoder.encode(value).length;
    } else if (Array.isArray(value)) {
      for (const item of value) walk(item);
    } else if (value && typeof value === "object") {
      for (const [key, item] of Object.entries(value)) {
        if (key === "image_url") images += 1;
        walk(item);
      }
    }
  };
  walk(payload.messages);
  if (payload.tools) walk(payload.tools);
  return Math.ceil(textBytes / 3) + images * 2000 + 16;
}

async function handleChat(request, env, ctx) {
  const { account } = await requireAccount(request, env, ctx);
  if (!upstreamConfigured(env)) {
    throw new ApiError(
      503,
      "公益站上游服务尚未配置，请联系管理员",
      "api_error",
      "upstream_not_configured",
    );
  }
  await enforceRateLimit(
    env, ctx, "v1_minute", account.id, minuteLimit(env), 60_000,
    { status: 429, message: "请求过于频繁，请稍后再试", type: "rate_limit_error", code: "rate_limit_exceeded" },
  );

  // 按实际 body 限长并解析，转发的是校验/钳制后的 JSON，不再盲透传原始流。
  const bodyBytes = await readBodyBytes(request, CHAT_BODY_LIMIT);
  const payload = parseJsonObject(bodyBytes);
  const model = typeof payload.model === "string" ? payload.model.trim() : "";
  if (!model || model.length > 200) {
    throw new ApiError(
      400,
      "缺少模型名称",
      "invalid_request_error",
      "missing_model",
    );
  }
  if (!Array.isArray(payload.messages) || payload.messages.length === 0) {
    throw new ApiError(
      400,
      "缺少对话内容",
      "invalid_request_error",
      "missing_messages",
    );
  }
  const allowed = await resolveAllowedModels(env);
  if (!allowed.has(model)) {
    throw new ApiError(
      403,
      "该模型不在公益站可用列表内",
      "invalid_request_error",
      "model_not_allowed",
    );
  }

  // 输出上限钳制：max_tokens / max_completion_tokens 都不能超过上限，
  // 未传时显式写入上限，避免上游默认无限生成；n 固定为 1 防倍增计费。
  const cap = maxOutputTokens(env);
  let outputReserve = cap;
  for (const field of ["max_tokens", "max_completion_tokens"]) {
    if (payload[field] !== undefined && payload[field] !== null) {
      const value = Number(payload[field]);
      if (!Number.isFinite(value) || value <= 0) {
        throw new ApiError(
          400,
          `${field} 必须为正整数`,
          "invalid_request_error",
          "invalid_max_tokens",
        );
      }
      payload[field] = Math.min(Math.floor(value), cap);
      outputReserve = Math.min(outputReserve, payload[field]);
    }
  }
  if (payload.max_tokens === undefined && payload.max_completion_tokens === undefined) {
    payload.max_tokens = cap;
    outputReserve = cap;
  }
  if (payload.n !== undefined && Number(payload.n) !== 1) {
    payload.n = 1;
  }
  const isStream = payload.stream === true;
  if (isStream) {
    const streamOptions =
      payload.stream_options && typeof payload.stream_options === "object"
        ? payload.stream_options
        : {};
    payload.stream_options = { ...streamOptions, include_usage: true };
  }

  // 输入 token 粗估与输出上限一起预扣，成功后按实际 usage 结算差额。
  const estimatedInputTokens = estimateInputTokens(payload);
  const reservedTokens = estimatedInputTokens + outputReserve;
  const { day, resetAtMs } = beijingDay();
  const reservation = await reserveQuota(
    env,
    account.id,
    day,
    reservedTokens,
    resetAtMs,
  );

  let upstreamResponse;
  try {
    upstreamResponse = await fetchWithTimeout(
      upstreamUrl(env, "/chat/completions"),
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${env.UPSTREAM_API_KEY}`,
          Accept: request.headers.get("Accept") || "application/json",
          "Content-Type": "application/json",
        },
        body: JSON.stringify(payload),
      },
      upstreamTimeoutMs(env),
      request.signal,
    );
  } catch (error) {
    await refundQuota(env, reservation);
    if (error && error.kind === "timeout") {
      // 504 + 明确 code，触发 App 的 504 瘦身重试与退避。
      throw new ApiError(
        504,
        "上游模型响应超时，请稍后重试或缩短上下文",
        "api_error",
        "upstream_timeout",
      );
    }
    if (error && error.kind === "aborted") {
      throw new ApiError(
        499,
        "请求已取消",
        "api_error",
        "client_aborted",
      );
    }
    throw new ApiError(
      502,
      "上游服务连接失败，请稍后重试",
      "api_error",
      "upstream_unavailable",
    );
  }

  if (!upstreamResponse.ok) {
    // 上游失败不扣额度：先退还预扣，再归一化错误返回。
    await refundQuota(env, reservation);
    return upstreamErrorResponse(upstreamResponse);
  }

  const responseHeaders = new Headers();
  const contentType = upstreamResponse.headers.get("Content-Type");
  if (contentType) responseHeaders.set("Content-Type", contentType);
  const requestId = upstreamResponse.headers.get("x-request-id");
  if (requestId) responseHeaders.set("x-request-id", requestId);
  responseHeaders.set("Cache-Control", "no-store");

  const isSse =
    isStream && (contentType || "").toLowerCase().includes("text/event-stream");
  if (isSse && upstreamResponse.body) {
    const tapped = tapStreamUsage(upstreamResponse.body, (actualTokens) => {
      const settle = settleQuota(env, reservation, actualTokens);
      if (ctx && typeof ctx.waitUntil === "function") ctx.waitUntil(settle);
    });
    return new Response(tapped, {
      status: upstreamResponse.status,
      headers: responseHeaders,
    });
  }

  // 非流式：读完正文解析 usage 结算后原样返回。
  const { text, truncated } = await readResponseTextBounded(
    upstreamResponse,
    20 * 1024 * 1024,
    upstreamTimeoutMs(env),
  );
  if (truncated) {
    // 正文异常过大/超时：保留预扣（上游已生成），返回明确错误。
    reservation.settled = true;
    throw new ApiError(
      502,
      "上游响应异常，请稍后重试",
      "api_error",
      "upstream_error",
    );
  }
  let actualTokens = null;
  try {
    const parsed = JSON.parse(text);
    actualTokens = usageTotalTokens(parsed && parsed.usage);
  } catch {
    actualTokens = null;
  }
  await settleQuota(env, reservation, actualTokens);
  return new Response(text, {
    status: upstreamResponse.status,
    headers: responseHeaders,
  });
}

const ROUTES = new Map([
  ["/health", ["GET"]],
  ["/auth/github", ["POST"]],
  ["/auth/bind/github", ["POST"]],
  ["/auth/bind/email/request", ["POST"]],
  ["/auth/bind/email", ["POST"]],
  ["/auth/bind/confirm", ["POST"]],
  ["/auth/bind/cancel", ["POST"]],
  ["/auth/email/request", ["POST"]],
  ["/auth/email/verify", ["POST"]],
  ["/auth/me", ["GET"]],
  ["/auth/logout", ["POST"]],
  ["/v1/models", ["GET"]],
  ["/v1/chat/completions", ["POST"]],
]);

async function handleRequest(request, env, ctx) {
  const url = new URL(request.url);
  const path =
    url.pathname.length > 1 ? url.pathname.replace(/\/+$/, "") : url.pathname;

  if (!ROUTES.has(path)) {
    throw new ApiError(404, "接口不存在", "invalid_request_error", "not_found");
  }
  if (!ROUTES.get(path).includes(request.method)) {
    throw new ApiError(
      405,
      "请求方法不允许",
      "invalid_request_error",
      "method_not_allowed",
      { Allow: ROUTES.get(path).join(", ") },
    );
  }

  // 原生 App 请求不带 Origin；带 Origin 的浏览器跨站请求一律拒绝。
  if (
    (path.startsWith("/auth/") || path.startsWith("/v1/")) &&
    request.headers.get("Origin")
  ) {
    throw new ApiError(
      403,
      "不支持浏览器跨站访问，请在 App 内使用",
      "invalid_request_error",
      "origin_not_allowed",
    );
  }

  switch (path) {
    case "/health":
      return jsonResponse({
        ok: true,
        configured: {
          upstream: upstreamConfigured(env),
          mail: mailConfigured(env),
          turnstile: Boolean(env.TURNSTILE_SECRET_KEY),
          allowed_models: Boolean(allowedModelsFromEnv(env)),
        },
      });
    case "/auth/github":
      return handleGithubAuth(request, env, ctx);
    case "/auth/bind/github":
      return handleBindGithub(request, env, ctx);
    case "/auth/bind/email/request":
      return handleBindEmailRequest(request, env, ctx);
    case "/auth/bind/email":
      return handleBindEmail(request, env, ctx);
    case "/auth/bind/confirm":
      return handleBindConfirm(request, env, ctx);
    case "/auth/bind/cancel":
      return handleBindCancel(request, env, ctx);
    case "/auth/email/request":
      return handleEmailRequest(request, env, ctx);
    case "/auth/email/verify":
      return handleEmailVerify(request, env, ctx);
    case "/auth/me":
      return handleMe(request, env, ctx);
    case "/auth/logout":
      return handleLogout(request, env, ctx);
    case "/v1/models":
      return handleModels(request, env, ctx);
    case "/v1/chat/completions":
      return handleChat(request, env, ctx);
    default:
      throw new ApiError(404, "接口不存在", "invalid_request_error", "not_found");
  }
}

export default {
  async fetch(request, env, ctx) {
    try {
      return await handleRequest(request, env, ctx);
    } catch (error) {
      if (error instanceof ApiError) {
        return errorResponse(
          error.status,
          error.message,
          error.type,
          error.code,
          error.headers,
        );
      }
      // 不记录异常详情，避免把请求内容或令牌写入日志。
      return errorResponse(
        500,
        "服务器内部错误，请稍后重试",
        "api_error",
        "internal_error",
      );
    }
  },
};
