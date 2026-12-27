// huli 公益站账号网关：账号、令牌、额度与 OpenAI 兼容上游代理。
// 安全约定：上游密钥只从环境变量读取；账号令牌与邮箱验证码只存 SHA-256 哈希；
// 不记录对话内容、令牌或验证码日志。

const AUTH_BODY_LIMIT = 64 * 1024;
const CHAT_BODY_LIMIT = 10 * 1024 * 1024;
const EMAIL_CODE_TTL_MS = 10 * 60 * 1000;
const EMAIL_CODE_MAX_ATTEMPTS = 5;
const EMAIL_REQUEST_LIMIT_PER_HOUR = 5;
const EMAIL_IP_LIMIT_PER_HOUR = 20;

// 每分钟速率限制为单实例内存计数，实例回收后自然重置。
const minuteRateBuckets = new Map();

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
  return parsePositiveInt(env.DAILY_REQUEST_LIMIT, 200);
}

function minuteLimit(env) {
  return parsePositiveInt(env.RATE_LIMIT_PER_MINUTE, 20);
}

function tokenTtlDays(env) {
  return parsePositiveInt(env.TOKEN_TTL_DAYS, 90);
}

function mailConfigured(env) {
  return Boolean(env.MAIL_API_URL && env.MAIL_API_KEY && env.MAIL_FROM);
}

function upstreamConfigured(env) {
  return Boolean(env.UPSTREAM_BASE_URL && env.UPSTREAM_API_KEY);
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
  const values = new Uint32Array(1);
  crypto.getRandomValues(values);
  return String(values[0] % 1000000).padStart(6, "0");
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
                <td style="width:44px;height:44px;background-color:#ffffff;border-radius:12px;text-align:center;vertical-align:middle;font-size:24px;font-weight:800;color:#ea580c;line-height:44px;">h</td>
                <td style="padding-left:14px;vertical-align:middle;">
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
  if (a.length !== b.length) return false;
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
  };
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

async function readJsonBody(request, limit = AUTH_BODY_LIMIT) {
  checkContentLength(request, limit);
  let text;
  try {
    text = await request.text();
  } catch {
    throw new ApiError(400, "请求体读取失败", "invalid_request_error", "invalid_body");
  }
  if (new TextEncoder().encode(text).length > limit) {
    throw new ApiError(
      413,
      "请求体过大，请缩小后重试",
      "invalid_request_error",
      "request_too_large",
    );
  }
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

async function issueToken(env, account) {
  const token = randomToken();
  const tokenHash = await sha256Hex(token);
  const now = Date.now();
  const expiresAt = now + tokenTtlDays(env) * 24 * 60 * 60 * 1000;
  await env.DB.prepare(
    `INSERT INTO tokens (id, account_id, token_hash, created_at, expires_at, revoked_at, last_used_at)
     VALUES (?, ?, ?, ?, ?, NULL, NULL)`,
  )
    .bind(crypto.randomUUID(), account.id, tokenHash, now, expiresAt)
    .run();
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
    `SELECT a.id AS account_id, a.display_name, a.email, a.avatar_url, a.provider,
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
      display_name: row.display_name,
      email: row.email,
      avatar_url: row.avatar_url,
      provider: row.provider,
    },
    tokenId: row.token_id,
  };
}

async function getUsedToday(env, accountId, day) {
  const row = await env.DB.prepare(
    "SELECT count FROM usage_daily WHERE account_id = ? AND day = ?",
  )
    .bind(accountId, day)
    .first();
  return row ? Number(row.count) || 0 : 0;
}

function checkMinuteRate(accountId, limit) {
  const now = Date.now();
  const windowStart = Math.floor(now / 60000) * 60000;
  if (minuteRateBuckets.size > 10000) {
    for (const [key, bucket] of minuteRateBuckets) {
      if (bucket.windowStart < windowStart) minuteRateBuckets.delete(key);
    }
  }
  let bucket = minuteRateBuckets.get(accountId);
  if (!bucket || bucket.windowStart !== windowStart) {
    bucket = { windowStart, count: 0 };
    minuteRateBuckets.set(accountId, bucket);
  }
  if (bucket.count >= limit) {
    const retryAfter = Math.max(1, Math.ceil((windowStart + 60000 - now) / 1000));
    throw new ApiError(
      429,
      "请求过于频繁，请稍后再试",
      "rate_limit_error",
      "rate_limit_exceeded",
      { "Retry-After": String(retryAfter) },
    );
  }
  bucket.count += 1;
}

async function fetchGithubEmail(githubToken) {
  try {
    const response = await fetch("https://api.github.com/user/emails", {
      headers: {
        Authorization: `Bearer ${githubToken}`,
        Accept: "application/vnd.github+json",
        "User-Agent": "huli-gateway",
      },
    });
    if (!response.ok) return null;
    const emails = await response.json();
    if (!Array.isArray(emails)) return null;
    const chosen =
      emails.find((item) => item && item.primary && item.verified) ||
      emails.find((item) => item && item.verified) ||
      emails[0];
    const email = normalizeEmail(chosen && chosen.email);
    return isValidEmail(email) ? email : null;
  } catch {
    return null;
  }
}

async function handleGithubAuth(request, env) {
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

  let response;
  try {
    response = await fetch("https://api.github.com/user", {
      headers: {
        Authorization: `Bearer ${githubToken}`,
        Accept: "application/vnd.github+json",
        "User-Agent": "huli-gateway",
      },
    });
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
  const githubId = Number(user.id);
  let email = normalizeEmail(user.email);
  if (!isValidEmail(email)) {
    email = (await fetchGithubEmail(githubToken)) || null;
  }
  const displayName = user.name || user.login || (email ? email.split("@")[0] : "huli 用户");
  const avatarUrl = typeof user.avatar_url === "string" ? user.avatar_url : null;
  const now = Date.now();

  let account = await env.DB.prepare(
    "SELECT * FROM accounts WHERE github_id = ?",
  )
    .bind(githubId)
    .first();
  if (!account && email) {
    account = await env.DB.prepare("SELECT * FROM accounts WHERE email = ?")
      .bind(email)
      .first();
  }

  if (account) {
    // 邮箱已被其他账号占用时保留原邮箱，避免唯一约束冲突。
    let nextEmail = email || account.email || null;
    if (nextEmail && nextEmail !== account.email) {
      const owner = await env.DB.prepare(
        "SELECT id FROM accounts WHERE email = ? AND id <> ?",
      )
        .bind(nextEmail, account.id)
        .first();
      if (owner) nextEmail = account.email || null;
    }
    await env.DB.prepare(
      `UPDATE accounts
          SET github_id = ?, email = ?, display_name = ?, avatar_url = ?,
              provider = 'github', updated_at = ?
        WHERE id = ?`,
    )
      .bind(
        githubId,
        nextEmail,
        displayName,
        avatarUrl || account.avatar_url || null,
        now,
        account.id,
      )
      .run();
    account = {
      ...account,
      github_id: githubId,
      email: nextEmail,
      display_name: displayName,
      avatar_url: avatarUrl || account.avatar_url || null,
      provider: "github",
    };
  } else {
    account = {
      id: crypto.randomUUID(),
      github_id: githubId,
      email,
      display_name: displayName,
      avatar_url: avatarUrl,
      provider: "github",
    };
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
  }

  return jsonResponse(await issueToken(env, account));
}

async function handleEmailRequest(request, env) {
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

  const now = Date.now();
  const hourAgo = now - 60 * 60 * 1000;
  const emailCount = await env.DB.prepare(
    "SELECT COUNT(*) AS c FROM email_codes WHERE email = ? AND created_at > ?",
  )
    .bind(email, hourAgo)
    .first();
  const ip = request.headers.get("CF-Connecting-IP") || null;
  let ipCount = 0;
  if (ip) {
    const row = await env.DB.prepare(
      "SELECT COUNT(*) AS c FROM email_codes WHERE request_ip = ? AND created_at > ?",
    )
      .bind(ip, hourAgo)
      .first();
    ipCount = row ? Number(row.c) || 0 : 0;
  }
  if (
    (emailCount && Number(emailCount.c) >= EMAIL_REQUEST_LIMIT_PER_HOUR) ||
    ipCount >= EMAIL_IP_LIMIT_PER_HOUR
  ) {
    throw new ApiError(
      429,
      "验证码发送过于频繁，请稍后再试",
      "rate_limit_error",
      "email_rate_limited",
      { "Retry-After": "3600" },
    );
  }

  const code = randomEmailCode();
  const codeHash = await sha256Hex(`${email}:${code}`);
  const codeId = crypto.randomUUID();
  // 新验证码发出后，旧验证码立即失效。
  await env.DB.prepare(
    "UPDATE email_codes SET consumed_at = ? WHERE email = ? AND consumed_at IS NULL",
  )
    .bind(now, email)
    .run();
  await env.DB.prepare(
    `INSERT INTO email_codes (id, email, code_hash, request_ip, attempts, created_at, expires_at, consumed_at)
     VALUES (?, ?, ?, ?, 0, ?, ?, NULL)`,
  )
    .bind(codeId, email, codeHash, ip, now, now + EMAIL_CODE_TTL_MS)
    .run();

  const mail = buildVerificationEmail(code);
  let mailResponse;
  try {
    mailResponse = await fetch(env.MAIL_API_URL, {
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
    });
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

  return jsonResponse({
    ok: true,
    expires_in: Math.floor(EMAIL_CODE_TTL_MS / 1000),
    message: "验证码已发送，请查收邮箱",
  });
}

async function handleEmailVerify(request, env) {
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
      "UPDATE email_codes SET consumed_at = ? WHERE id = ?",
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
  if (Number(row.attempts) >= EMAIL_CODE_MAX_ATTEMPTS) {
    throw new ApiError(
      429,
      "验证码尝试次数过多，请重新获取",
      "rate_limit_error",
      "too_many_attempts",
    );
  }

  const codeHash = await sha256Hex(`${email}:${code}`);
  if (!constantTimeEqual(codeHash, row.code_hash)) {
    await env.DB.prepare(
      "UPDATE email_codes SET attempts = attempts + 1 WHERE id = ?",
    )
      .bind(row.id)
      .run();
    throw new ApiError(
      400,
      "验证码不正确，请重新输入",
      "invalid_request_error",
      "invalid_code",
    );
  }
  await env.DB.prepare(
    "UPDATE email_codes SET consumed_at = ? WHERE id = ?",
  )
    .bind(now, row.id)
    .run();

  let account = await env.DB.prepare(
    "SELECT * FROM accounts WHERE email = ?",
  )
    .bind(email)
    .first();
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
    await env.DB.prepare(
      `INSERT INTO accounts (id, github_id, email, display_name, avatar_url, provider, created_at, updated_at)
       VALUES (?, NULL, ?, ?, NULL, 'email', ?, ?)`,
    )
      .bind(account.id, account.email, account.display_name, now, now)
      .run();
  }

  return jsonResponse(await issueToken(env, account));
}

async function handleMe(request, env, ctx) {
  const { account } = await requireAccount(request, env, ctx);
  const { day, resetAtMs } = beijingDay();
  const limit = dailyLimit(env);
  const used = await getUsedToday(env, account.id, day);
  return jsonResponse({
    account: publicAccount(account),
    quota: {
      daily_limit: limit,
      used_today: used,
      remaining: Math.max(0, limit - used),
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

async function handleProxy(request, env, ctx, kind) {
  const { account } = await requireAccount(request, env, ctx);
  checkMinuteRate(account.id, minuteLimit(env));

  if (!upstreamConfigured(env)) {
    throw new ApiError(
      503,
      "公益站上游服务尚未配置，请联系管理员",
      "api_error",
      "upstream_not_configured",
    );
  }

  const isChat = kind === "chat";
  let day = null;
  if (isChat) {
    checkContentLength(request, CHAT_BODY_LIMIT);
    const quotaDay = beijingDay();
    day = quotaDay.day;
    const limit = dailyLimit(env);
    const now = Date.now();
    // 原子地检查并计数，避免并发请求绕过每日额度。
    const result = await env.DB.prepare(
      `INSERT INTO usage_daily (account_id, day, count, updated_at)
       VALUES (?, ?, 1, ?)
       ON CONFLICT(account_id, day) DO UPDATE
          SET count = count + 1, updated_at = excluded.updated_at
        WHERE usage_daily.count < ?`,
    )
      .bind(account.id, day, now, limit)
      .run();
    const changes =
      result && result.meta && typeof result.meta.changes === "number"
        ? result.meta.changes
        : result && typeof result.changes === "number"
          ? result.changes
          : null;
    if (changes === 0) {
      const retryAfter = Math.max(
        1,
        Math.ceil((quotaDay.resetAtMs - now) / 1000),
      );
      throw new ApiError(
        429,
        "今日公益额度已用完，请明天再来",
        "rate_limit_error",
        "daily_quota_exceeded",
        { "Retry-After": String(retryAfter) },
      );
    }
  }

  const headers = {
    Authorization: `Bearer ${env.UPSTREAM_API_KEY}`,
    Accept: request.headers.get("Accept") || "application/json",
  };
  if (isChat) {
    headers["Content-Type"] =
      request.headers.get("Content-Type") || "application/json";
  }

  let upstreamResponse;
  try {
    upstreamResponse = await fetch(
      upstreamUrl(env, isChat ? "/chat/completions" : "/models"),
      {
        method: isChat ? "POST" : "GET",
        headers,
        body: isChat ? request.body : undefined,
        signal: request.signal,
      },
    );
  } catch {
    if (isChat && day) {
      // 上游连接失败不占用额度。
      await env.DB.prepare(
        `UPDATE usage_daily
            SET count = MAX(count - 1, 0), updated_at = ?
          WHERE account_id = ? AND day = ?`,
      )
        .bind(Date.now(), account.id, day)
        .run()
        .catch(() => {});
    }
    throw new ApiError(
      502,
      "上游服务连接失败，请稍后重试",
      "api_error",
      "upstream_unavailable",
    );
  }

  const responseHeaders = new Headers();
  const contentType = upstreamResponse.headers.get("Content-Type");
  if (contentType) responseHeaders.set("Content-Type", contentType);
  const requestId = upstreamResponse.headers.get("x-request-id");
  if (requestId) responseHeaders.set("x-request-id", requestId);
  responseHeaders.set("Cache-Control", "no-store");
  // 直接透传响应体，兼容流式（SSE）输出。
  return new Response(upstreamResponse.body, {
    status: upstreamResponse.status,
    headers: responseHeaders,
  });
}

const ROUTES = new Map([
  ["/health", ["GET"]],
  ["/auth/github", ["POST"]],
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

  if (path === "/v1/chat/completions") {
    checkContentLength(request, CHAT_BODY_LIMIT);
  } else if (path.startsWith("/auth/") && request.method === "POST") {
    checkContentLength(request, AUTH_BODY_LIMIT);
  }

  switch (path) {
    case "/health":
      return jsonResponse({
        ok: true,
        configured: {
          upstream: upstreamConfigured(env),
          mail: mailConfigured(env),
        },
      });
    case "/auth/github":
      return handleGithubAuth(request, env);
    case "/auth/email/request":
      return handleEmailRequest(request, env);
    case "/auth/email/verify":
      return handleEmailVerify(request, env);
    case "/auth/me":
      return handleMe(request, env, ctx);
    case "/auth/logout":
      return handleLogout(request, env, ctx);
    case "/v1/models":
      return handleProxy(request, env, ctx, "models");
    case "/v1/chat/completions":
      return handleProxy(request, env, ctx, "chat");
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
