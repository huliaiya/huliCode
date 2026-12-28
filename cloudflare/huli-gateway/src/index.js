// huli 公益站账号网关：账号、令牌、额度与 OpenAI 兼容上游代理。
// 安全约定：
// - 上游密钥只从环境变量读取；账号令牌只存 SHA-256 哈希；
// - GitHub 登录只按 github_id 查号，绝不按已验证邮箱自动合并/接管已有邮箱账号
//   （冲突只返回 bind_hint 提示走绑定流程）；公开资料邮箱永不作任何依据；
// - 邮箱验证码存 v2 格式哈希：随机盐 + 必填 EMAIL_CODE_PEPPER（secret，未设业务 503），明文不落库；
// - 验证码尝试/消费、发送与各类限流、额度预扣都用 D1 条件更新并检查 changes，防并发绕过；
// - 对话按 token 预扣（输入估算 + 输出上限），成功后按上游 usage 结算差额
//   （结算超日限额部分逐日记入未来债务、单日封顶）；上游已接受后失败/超时至少扣次数与输入
//   估算，不全额退款；单账号/全站并发与全站日预算熔断；模型走白名单，
//   输出字段归一化为单一字段并钳制上限；
// - 邮箱身份按规范化地址去重：只对已知支持子地址的域名剥 +tag（见
//   PLUS_ADDRESSING_DOMAINS），Gmail 再去点号；域名尾点规范化，一次性
//   域名黑名单同样剥尾点防绕过；
// - 头像只接受 https + *.githubusercontent.com；迁移未完成时 fail-closed 503，
//   /health 暴露迁移状态（先跑 schema.sql + 存量审计再部署）；
// - 双向绑定两步确认：邮箱账号绑 GitHub（已登录 + GitHub 令牌）、GitHub 账号绑
//   邮箱（已登录 + 邮箱验证码）发起时只建待确认单并返回合并预览（两账号今日
//   用量、保留方向选项），/auth/bind/confirm 确认后才在 D1 batch 事务里合并并
//   写审计表；未确认/已取消/已过期不合并。邮箱冲突由用户选保留哪个账号
//   （keep_account_id），用量相加不封顶、撤销被合并账号令牌；不提供解绑；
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
// 流式响应总时长/总字节上限（env 可调）：防上游慢速无限流占并发槽、
// 烧带宽且永不结算；超限截断流并保留预扣（无 usage 时）。
const STREAM_MAX_DURATION_MS = 30 * 60 * 1000;
const STREAM_MAX_BYTES = 20 * 1024 * 1024;
// 结算债务最多向后摊多少天：单请求实际用量再大也只占用有限未来额度，
// 超出部分不再追扣（上游 usage 畸形放大时不无限锁死账号）。
const DEBT_MAX_DAYS = 30;

// 迁移状态缓存（10 秒，按 DB 绑定对象隔离）：未迁移时 /auth 与 /v1
// fail-closed，不退回内存限流或只计次数的旧额度模式。
// 部署顺序：存量审计 -> ALTER -> schema.sql -> /health。
let migrationCache = null; // { at: number, db: object, state: object }
// 上游模型白名单缓存（未配置 ALLOWED_MODELS 时从上游 /models 拉取；
// 按上游地址隔离，换上游不沿用旧缓存）。
let upstreamModelsCache = null; // { ids: Set<string>, fetchedAt: number, base: string }
// 清理节流（确定性：每 isolate 至多每分钟跑一次，不靠随机概率）。
let lastCleanupAt = 0;
// 管理后台设置缓存（2 秒）：admin_settings 表覆盖 env 默认值。
// 表缺失、存量值损坏、读取失败且无（未过期）最后已知值时一律
// hard degraded fail-closed：注册/模型/对话/自动同步关闭、停用
// 判定 503，绝不回退 env 重新开放。部署前必须先跑 schema.sql
// 建齐后台表，/health ok 也以 admin_settings_ready 为门槛。
let adminSettingsCache = null; // { at, db, state: { values, ready, degraded } }
let lastKnownAdminSettings = null; // { db, values, at }
const degradedSettings = new WeakSet();
// values 对象 -> { hard: boolean }：hard 表示表缺失/存量值损坏/
// 最后已知过期，开关一律关闭；软 degraded（读失败但最后已知在
// TTL 内）沿用最后已知开关值。最后已知 TTL 5 分钟，过期不再沿用。
const settingsMeta = new WeakMap();
const LAST_KNOWN_SETTINGS_TTL_MS = 5 * 60 * 1000;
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
      "X-Content-Type-Options": "nosniff",
      "Referrer-Policy": "no-referrer",
      "X-Frame-Options": "DENY",
      "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'",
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

const NUMERIC_ENV_VARS = [
  "DAILY_REQUEST_LIMIT", "DAILY_TOKEN_LIMIT", "RATE_LIMIT_PER_MINUTE",
  "TOKEN_TTL_DAYS", "TOKEN_MAX_ACTIVE", "MAX_OUTPUT_TOKENS",
  "UPSTREAM_TIMEOUT_MS", "REGISTRATION_IP_DAILY_LIMIT",
  "GLOBAL_DAILY_REQUEST_LIMIT", "GLOBAL_DAILY_TOKEN_LIMIT",
  "GLOBAL_REGISTRATION_DAILY_LIMIT", "EMAIL_CODE_GLOBAL_DAILY_LIMIT",
  "EMAIL_CODE_GLOBAL_HOURLY_LIMIT", "GLOBAL_REGISTRATION_HOURLY_LIMIT",
  "MAX_CONCURRENT_PER_ACCOUNT", "MAX_CONCURRENT_GLOBAL", "CHAT_SLOT_TTL_MS",
  "STREAM_MAX_DURATION_MS", "STREAM_MAX_BYTES",
];
// 配置写错不静默回退默认值：已填写但非正整数的数值变量使 /health 与
// 业务 fail-closed（config_invalid），避免误以为限额已按填写值生效。
// 布尔 env 严格解析：只认 "true"/"false"（大小写不敏感）；写错
// （如 "flase"/"0"/"yes"）返回 null，开关一律 fail-closed（关闭），
// 绝不把非 "false" 的任意字符串当开启。未填/空用默认值。
const BOOLEAN_ENV_VARS = [
  "REGISTRATION_ENABLED", "MODELS_ENABLED", "MODEL_AUTO_SYNC_ENABLED",
  "REQUIRE_BIND_CONFIRM_REPROOF", "ALLOW_AUTO_MIGRATION",
];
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
function invalidBooleanEnvVars(env) {
  return BOOLEAN_ENV_VARS.filter(
    (name) => parseEnvBool(env, name, false) === null,
  );
}
// 数值 env 同样封顶：误填天文数字不放大额度/并发/令牌数。
function cappedPositiveInt(value, fallback, cap) {
  return Math.min(parsePositiveInt(value, fallback), cap);
}

function invalidNumericEnvVars(env) {
  return NUMERIC_ENV_VARS.filter((name) => {
    const value = env[name];
    if (value === undefined || value === null || value === "") return false;
    return !/^[1-9][0-9]*$/.test(String(value).trim());
  });
}

function pepperValue(env) {
  return typeof env.EMAIL_CODE_PEPPER === "string"
    ? env.EMAIL_CODE_PEPPER.trim()
    : "";
}

// secret 熵粗检：只查长度会被 "aaaa…a" / "1234567890" 重复串绕过。
// 要求至少 32 位、不同字符数与字符类别足够、且无长重复片段；
// 用随机生成器产生的串（hex/base64/UUID 拼接）都能通过。
function secretEntropyOk(value) {
  const text = typeof value === "string" ? value.trim() : "";
  if (text.length < 32) return false;
  const distinct = new Set(text).size;
  const classes = [/[a-z]/, /[A-Z]/, /[0-9]/, /[^A-Za-z0-9]/]
    .filter((re) => re.test(text)).length;
  if (distinct < 12 || classes < 2) return false;
  // 同一字符连续出现 8 次以上、或整串由短周期重复构成，视为低熵。
  if (/(.)\1{7,}/.test(text)) return false;
  for (let period = 1; period <= 8; period += 1) {
    if (text.length % period === 0 &&
        text === text.slice(0, period).repeat(text.length / period)) {
      return false;
    }
  }
  return true;
}

// pepper 强度门槛（health/业务放量）：弱 pepper 时 6 位验证码哈希
// 可离线爆破。pepperValue 本身不改（旧码/墓碑校验仍用原值），
// 只在放量闸门要求强 pepper；轮换走 EMAIL_CODE_PEPPER_PREVIOUS 过渡。
function pepperStrong(env) {
  return secretEntropyOk(pepperValue(env));
}

function isHttpsUrl(value) {
  try {
    const url = new URL(String(value || ""));
    return url.protocol === "https:" && !url.username && !url.password;
  } catch {
    return false;
  }
}

function dailyLimit(env, settings) {
  if (settings && settings.daily_request_limit) return settings.daily_request_limit;
  return cappedPositiveInt(env.DAILY_REQUEST_LIMIT, 500, 100_000);
}

function dailyTokenLimit(env, settings) {
  if (settings && settings.daily_token_limit) return settings.daily_token_limit;
  return cappedPositiveInt(env.DAILY_TOKEN_LIMIT, 5_000_000, 100_000_000);
}

function minuteLimit(env, settings) {
  if (settings && settings.rate_limit_per_minute) return settings.rate_limit_per_minute;
  return cappedPositiveInt(env.RATE_LIMIT_PER_MINUTE, 20, 1_000);
}

function tokenTtlDays(env, settings) {
  if (settings && settings.token_ttl_days) return settings.token_ttl_days;
  return cappedPositiveInt(env.TOKEN_TTL_DAYS, 30, 365);
}

function maxActiveTokens(env, settings) {
  if (settings && settings.token_max_active) return settings.token_max_active;
  return cappedPositiveInt(env.TOKEN_MAX_ACTIVE, 1, 20);
}

function maxOutputTokens(env, settings) {
  if (settings && settings.max_output_tokens) return settings.max_output_tokens;
  return cappedPositiveInt(env.MAX_OUTPUT_TOKENS, 16384, 262_144);
}

function upstreamTimeoutMs(env, settings) {
  if (settings && settings.upstream_timeout_ms) {
    return settings.upstream_timeout_ms;
  }
  return cappedPositiveInt(env.UPSTREAM_TIMEOUT_MS, 240_000, 3_600_000);
}

function emailCodeGlobalDailyLimit(env, settings) {
  if (settings && settings.email_code_global_daily_limit) {
    return settings.email_code_global_daily_limit;
  }
  return parsePositiveInt(env.EMAIL_CODE_GLOBAL_DAILY_LIMIT, 1000);
}

function emailCodeGlobalHourlyLimit(env, settings) {
  if (settings && settings.email_code_global_hourly_limit) {
    return settings.email_code_global_hourly_limit;
  }
  return parsePositiveInt(env.EMAIL_CODE_GLOBAL_HOURLY_LIMIT, 300);
}

function globalRegistrationHourlyLimit(env, settings) {
  if (settings && settings.global_registration_hourly_limit) {
    return settings.global_registration_hourly_limit;
  }
  return parsePositiveInt(env.GLOBAL_REGISTRATION_HOURLY_LIMIT, 100);
}

function streamMaxDurationMs(env) {
  return parsePositiveInt(env.STREAM_MAX_DURATION_MS, STREAM_MAX_DURATION_MS);
}

function streamMaxBytes(env) {
  return parsePositiveInt(env.STREAM_MAX_BYTES, STREAM_MAX_BYTES);
}

function registrationIpDailyLimit(env, settings) {
  if (settings && settings.registration_ip_daily_limit) {
    return settings.registration_ip_daily_limit;
  }
  return parsePositiveInt(env.REGISTRATION_IP_DAILY_LIMIT, 10);
}

// 全站日预算熔断：多开账号再多也烧不过全站上限（env 可调）。
function globalDailyRequestLimit(env, settings) {
  if (settings && settings.global_daily_request_limit) return settings.global_daily_request_limit;
  return cappedPositiveInt(env.GLOBAL_DAILY_REQUEST_LIMIT, 10_000, 1_000_000);
}

function globalDailyTokenLimit(env, settings) {
  if (settings && settings.global_daily_token_limit) return settings.global_daily_token_limit;
  return cappedPositiveInt(env.GLOBAL_DAILY_TOKEN_LIMIT, 100_000_000, 1_000_000_000);
}

function globalRegistrationDailyLimit(env, settings) {
  if (settings && settings.global_registration_daily_limit) {
    return settings.global_registration_daily_limit;
  }
  return parsePositiveInt(env.GLOBAL_REGISTRATION_DAILY_LIMIT, 200);
}

function maxConcurrentPerAccount(env, settings) {
  if (settings && settings.max_concurrent_per_account) return settings.max_concurrent_per_account;
  return cappedPositiveInt(env.MAX_CONCURRENT_PER_ACCOUNT, 3, 100);
}

function maxConcurrentGlobal(env, settings) {
  if (settings && settings.max_concurrent_global) return settings.max_concurrent_global;
  return cappedPositiveInt(env.MAX_CONCURRENT_GLOBAL, 50, 1_000);
}

function mailConfigured(env) {
  // 邮件接口带 Bearer 密钥，只允许 https，防配置误填 http 明文泄露。
  return Boolean(isHttpsUrl(env.MAIL_API_URL) && env.MAIL_API_KEY && env.MAIL_FROM);
}

function upstreamConfigured(env) {
  // 上游带 API 密钥，只允许 https（本地联调请用 https 隧道/自签代理）。
  return Boolean(isHttpsUrl(env.UPSTREAM_BASE_URL) && env.UPSTREAM_API_KEY);
}

// ALLOWED_MODELS 解析：逗号分隔的显式模型 id；"*" 表示上游 /models
// 全部模型（通配语义，不是名为 * 的模型）；"前缀*"（如 gpt-*）表示
// 上游模型中该前缀的全部。通配必须以上游清单为准过滤，拉不到上游
// 清单时 fail-closed 503，绝不放行任意模型名。
function modelAllowlistFromEnv(env, settings) {
  const raw = settings && typeof settings.allowed_models === "string"
    ? settings.allowed_models
    : typeof env.ALLOWED_MODELS === "string" ? env.ALLOWED_MODELS : "";
  const explicit = new Set();
  const prefixes = [];
  let wildcard = false;
  for (const item of raw.split(",").map((v) => v.trim()).filter(Boolean)) {
    if (item === "*") wildcard = true;
    else if (item.endsWith("*") && item.length > 1) prefixes.push(item.slice(0, -1));
    else explicit.add(item);
  }
  const hasSettingsOverride = settings &&
    typeof settings.allowed_models === "string";
  const configured = wildcard || prefixes.length > 0 || explicit.size > 0;
  return {
    explicit, prefixes, wildcard, configured,
    // 后台显式空清单也是 explicit（零开放），不是未配置。
    mode: hasSettingsOverride && !configured ? "explicit"
      : !configured ? "upstream" : wildcard ? "wildcard"
      : prefixes.length ? "prefix" : "explicit",
  };
}

function allowedModelsFromEnv(env) {
  const allow = modelAllowlistFromEnv(env);
  return allow.configured ? allow.explicit : null;
}

// ===== 管理后台设置层 =====
// admin_settings 里的值覆盖 wrangler.toml/env 默认，保存后最多 10 秒
// （缓存）全站生效，不用改配置重新部署。数值与模型清单写入前严格校验，
// 读到非法存量值一律 hard degraded fail-closed，绝不回退 env 放大额度。
const ADMIN_NUMERIC_SETTINGS = {
  daily_request_limit: 100_000,
  daily_token_limit: 100_000_000,
  max_output_tokens: 262_144,
  rate_limit_per_minute: 1_000,
  global_daily_request_limit: 1_000_000,
  global_daily_token_limit: 1_000_000_000,
  max_concurrent_per_account: 100,
  max_concurrent_global: 1_000,
  token_ttl_days: 365,
  token_max_active: 20,
  registration_ip_daily_limit: 1_000,
  global_registration_daily_limit: 100_000,
  global_registration_hourly_limit: 100_000,
  email_code_global_daily_limit: 100_000,
  email_code_global_hourly_limit: 100_000,
  upstream_timeout_ms: 3_600_000,
};

function normalizeAllowedModelsInput(value) {
  const items = Array.isArray(value)
    ? value
    : typeof value === "string" ? value.split(",") : null;
  if (!items) return null;
  const models = [];
  for (const item of items) {
    const model = typeof item === "string" ? item.trim() : "";
    if (!model) continue;
    if (
      model.length > 200 || model.includes("*") ||
      /[\s,\u0000-\u001f\u007f]/.test(model)
    ) {
      return null;
    }
    if (!models.includes(model)) models.push(model);
    if (models.length > 200) return null;
  }
  return models.length ? models : null;
}

// 返回 { values, invalidKeys }：已知 key 的存量值损坏（手工改库/
// 旧版写入）绝不静默回退 env——回退会把管理员已关的开关/已收紧
// 的限额重新放大。损坏即 hard degraded（见 loadAdminSettings），
// allowed_models 损坏时写显式空清单零开放。未知 key 忽略（向前兼容）。
function parseAdminSettingsRows(rows) {
  const values = {};
  const invalidKeys = [];
  for (const row of rows || []) {
    const key = row && row.key;
    const raw = row && typeof row.value === "string" ? row.value : null;
    if (Object.hasOwn(ADMIN_NUMERIC_SETTINGS, key)) {
      const parsed = raw === null ? NaN : Number(raw);
      if (
        Number.isSafeInteger(parsed) && parsed > 0 &&
        parsed <= ADMIN_NUMERIC_SETTINGS[key] && String(parsed) === raw.trim()
      ) {
        values[key] = parsed;
      } else invalidKeys.push(key);
    } else if (key === "allowed_models") {
      // 空串是显式空清单（自动同步把已批准模型全移除时写入）：
      // 必须保留为覆盖值，绝不回退 env 把已移除模型重新开放。
      if (raw === "") values.allowed_models = "";
      else {
        const models = raw === null ? null : normalizeAllowedModelsInput(raw);
        if (models) values.allowed_models = models.join(",");
        else {
          values.allowed_models = "";
          invalidKeys.push(key);
        }
      }
    } else if (
      key === "chat_enabled" || key === "registration_enabled" ||
      key === "model_auto_sync_enabled" || key === "models_enabled"
    ) {
      if (raw === "0") values[key] = false;
      else if (raw === "1") values[key] = true;
      else invalidKeys.push(key);
    } else if (key === "model_auto_sync_last_at") {
      const parsed = raw === null ? NaN : Number(raw);
      if (Number.isSafeInteger(parsed) && parsed > 0) {
        values.model_auto_sync_last_at = parsed;
      } else invalidKeys.push(key);
    } else if (key === "model_auto_sync_status") {
      try {
        const parsed = JSON.parse(raw);
        if (parsed && typeof parsed === "object") {
          values.model_auto_sync_status = parsed;
        } else invalidKeys.push(key);
      } catch {
        invalidKeys.push(key);
      }
    }
  }
  return { values, invalidKeys };
}

async function loadAdminSettings(env, force = false) {
  const now = Date.now();
  if (
    !force && adminSettingsCache && adminSettingsCache.db === env.DB &&
    now - adminSettingsCache.at < 2_000
  ) {
    return adminSettingsCache.state;
  }
  let state;
  try {
    const result = await env.DB.prepare(
      "SELECT key, value FROM admin_settings",
    ).all();
    const { values, invalidKeys } = parseAdminSettingsRows(result.results);
    if (invalidKeys.length) {
      // 存量值损坏：hard degraded，开关全关、health 不放量，
      // 管理员修好/删掉坏行后自动恢复；不更新最后已知好值。
      state = {
        values, ready: true, degraded: true, invalid_keys: invalidKeys,
      };
      degradedSettings.add(values);
      settingsMeta.set(values, { hard: true });
    } else {
      state = { values, ready: true, degraded: false, invalid_keys: [] };
      lastKnownAdminSettings = { db: env.DB, values, at: now };
    }
  } catch (error) {
    const lastKnown = lastKnownAdminSettings &&
        lastKnownAdminSettings.db === env.DB &&
        now - lastKnownAdminSettings.at < LAST_KNOWN_SETTINGS_TTL_MS
      ? lastKnownAdminSettings
      : null;
    if (lastKnown && !isMissingTableError(error, "admin_settings")) {
      // 读失败但最后已知在 TTL 内：沿用它（开关不回退开放）。
      state = {
        values: lastKnown.values, ready: true, degraded: true,
        invalid_keys: [],
      };
      degradedSettings.add(state.values);
      settingsMeta.set(state.values, { hard: false });
    } else {
      // 表缺失 / 无最后已知 / 最后已知已过期：hard fail-closed。
      // 表缺失说明 schema.sql 没跑完，绝不按 env 默认开放。
      state = {
        values: {}, ready: false, degraded: true, invalid_keys: [],
      };
      degradedSettings.add(state.values);
      settingsMeta.set(state.values, { hard: true });
    }
  }
  // degraded 状态只缓存 0.5 秒，尽快重试恢复。
  adminSettingsCache = {
    at: state.degraded ? now - 1_500 : now, db: env.DB, state,
  };
  return state;
}

function settingsDegraded(settings) {
  return Boolean(settings) && degradedSettings.has(settings);
}

// hard degraded（表缺失/值损坏/最后已知过期）：开关一律关闭，
// 即使 values 里残留某个布尔值也不采信。
function settingsHardDegraded(settings) {
  if (!settings) return false;
  const meta = settingsMeta.get(settings);
  return Boolean(meta && meta.hard);
}

// 软 degraded：读失败但最后已知完整快照在 TTL 内。快照里没有
// 某开关行即当时走 env 默认，沿用 env 判定；hard 才全关。
function settingsSoftDegraded(settings) {
  if (!settings || !settingsDegraded(settings)) return false;
  const meta = settingsMeta.get(settings);
  return Boolean(meta && !meta.hard);
}

// 开放注册开关：后台设置覆盖 env REGISTRATION_ENABLED（默认开放）。
// 关闭后新账号（邮箱/GitHub 首登建号）一律拒绝，已有账号登录不受影响。
function registrationEnabled(env, settings) {
  if (settingsHardDegraded(settings)) return false;
  if (settingsDegraded(settings) && !settingsSoftDegraded(settings) &&
      !(settings && typeof settings.registration_enabled === "boolean")) {
    return false;
  }
  if (settings && typeof settings.registration_enabled === "boolean") {
    return settings.registration_enabled;
  }
  return parseEnvBool(env, "REGISTRATION_ENABLED", true) === true;
}

function chatEnabled(env, settings) {
  if (settingsHardDegraded(settings)) return false;
  if (settings && typeof settings.chat_enabled === "boolean") {
    return settings.chat_enabled;
  }
  return !settingsDegraded(settings) || settingsSoftDegraded(settings);
}

function registrationClosedError() {
  return new ApiError(
    403,
    "注册已关闭，暂时不开放新账号注册，已有账号可正常登录",
    "invalid_request_error", "registration_closed",
  );
}

// 模型自动同步开关：后台设置覆盖 env MODEL_AUTO_SYNC_ENABLED（默认关）。
// 开启后定时拉上游 /models，只做已批准∩上游：上游新增进待审不自动
// 开放、上游已删自动从白名单移除；上游拉取失败/清单为空时不清空。
function modelAutoSyncEnabled(env, settings) {
  if (settingsDegraded(settings)) return false;
  if (settings && typeof settings.model_auto_sync_enabled === "boolean") {
    return settings.model_auto_sync_enabled;
  }
  return parseEnvBool(env, "MODEL_AUTO_SYNC_ENABLED", false) === true;
}

// 模型开放总开关：后台设置覆盖 env MODELS_ENABLED（默认开放）。
// 关闭后 /v1/models 返回空清单、对话返回 models_closed；白名单本身
// 保留，重新开放即恢复原勾选，不用重新勾模型。与 chat_enabled
// （暂停对话维护）区别：这里只关模型使用，账号/额度等照常。
function modelsEnabled(env, settings) {
  if (settingsHardDegraded(settings)) return false;
  if (settingsDegraded(settings) && !settingsSoftDegraded(settings) &&
      !(settings && typeof settings.models_enabled === "boolean")) {
    return false;
  }
  if (settings && typeof settings.models_enabled === "boolean") {
    return settings.models_enabled;
  }
  return parseEnvBool(env, "MODELS_ENABLED", true) === true;
}

function modelsClosedError() {
  return new ApiError(
    403,
    "公益站模型暂未开放使用，请稍后再试或联系管理员",
    "invalid_request_error", "models_closed",
  );
}

function normalizeAccountAdmin(row) {
  if (!row) return null;
  const positiveOrNull = (value, cap) => {
    const parsed = Number(value);
    return Number.isSafeInteger(parsed) && parsed > 0 && parsed <= cap
      ? parsed
      : null;
  };
  return {
    account_id: row.account_id,
    disabled: Number(row.disabled) === 1,
    request_limit: positiveOrNull(row.request_limit, 100_000),
    token_limit: positiveOrNull(row.token_limit, 100_000_000),
    note: typeof row.note === "string" ? row.note : "",
    updated_at: row.updated_at || null,
  };
}

// 设置 hard degraded（表缺失/值损坏/最后已知过期）或停用表
// 查询失败时 fail-closed 503，绝不把「查不到停用状态」当未停用
// 放行；软 degraded（最后已知在 TTL 内）仍查 account_admin。
async function getAccountAdmin(env, accountId, settingsState) {
  const state = settingsState || await loadAdminSettings(env);
  if (state.degraded && (!state.ready || settingsHardDegraded(state.values))) {
    throw new ApiError(
      503, "服务暂时不可用，请稍后重试", "api_error",
      "admin_settings_unavailable",
    );
  }
  let row;
  try {
    row = await env.DB.prepare(
      "SELECT account_id, disabled, request_limit, token_limit, note, updated_at FROM account_admin WHERE account_id = ?",
    ).bind(accountId).first();
  } catch (error) {
    // account_admin 表缺失同样 fail-closed：查不到停用状态绝不
    // 当未停用放行（schema.sql 未跑完时业务本就应关闭）。
    throw new ApiError(
      503, "服务暂时不可用，请稍后重试", "api_error",
      "admin_settings_unavailable",
    );
  }
  return normalizeAccountAdmin(row);
}

async function assertAccountNotDisabled(env, accountId) {
  const admin = await getAccountAdmin(env, accountId);
  if (admin && admin.disabled) {
    throw new ApiError(
      403, "该账号已被管理员停用，如有疑问请联系管理员",
      "authentication_error", "account_disabled",
    );
  }
  return admin;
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
// 验证码用途绑定：登录码（login）与绑邮箱码（bind）哈希输入不同，
// 一处发出的码不能拿到另一处用（防登录码被用来把邮箱绑到他人账号）。
async function hashEmailCodeV2(env, email, code, salt, purpose = "login", pepperOverride) {
  const pepper = pepperOverride !== undefined ? pepperOverride : pepperValue(env);
  return sha256Hex(`v2:${pepper}:${salt}:${purpose}:${email}:${code}`);
}

async function buildStoredEmailCodeHash(env, email, code, purpose = "login") {
  const salt = randomSaltHex();
  const hash = await hashEmailCodeV2(env, email, code, salt, purpose);
  return `v2:${salt}:${hash}`;
}

async function verifyStoredEmailCodeHash(env, email, code, stored, purpose = "login") {
  if (typeof stored !== "string") return false;
  if (stored.startsWith("v2:")) {
    const parts = stored.split(":");
    if (parts.length !== 3) return false;
    const candidate = await hashEmailCodeV2(env, email, code, parts[1], purpose);
    if (constantTimeEqual(candidate, parts[2])) return true;
    // pepper 轮换：EMAIL_CODE_PEPPER_PREVIOUS 保留旧 pepper 一个验证码
    // TTL（10 分钟）即可，轮换不再让已发出的码全部失效。
    const previous =
      typeof env.EMAIL_CODE_PEPPER_PREVIOUS === "string"
        ? env.EMAIL_CODE_PEPPER_PREVIOUS.trim()
        : "";
    if (!previous || previous === pepperValue(env)) return false;
    const oldCandidate = await hashEmailCodeV2(
      env, email, code, parts[1], purpose, previous,
    );
    return constantTimeEqual(oldCandidate, parts[2]);
  }
  return false;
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
  if (typeof value !== "string") return "";
  let email = value.trim().toLowerCase();
  // 域名尾点（FQDN 写法 user@example.com.）与无尾点是同一邮箱：
  // 规范化剥掉单个尾点，防尾点变体绕过一次性黑名单/身份去重。
  if (email.endsWith(".") && email.includes("@")) email = email.slice(0, -1);
  return email;
}

function isValidEmail(email) {
  if (!email || email.length > 254) return false;
  const at = email.lastIndexOf("@");
  if (at <= 0 || at !== email.indexOf("@")) return false;
  const local = email.slice(0, at);
  const domain = email.slice(at + 1);
  if (
    local.length > 64 ||
    local.startsWith(".") ||
    local.endsWith(".") ||
    local.includes("..") ||
    /[\s<>()[\]\\,;:"']/.test(local)
  ) {
    return false;
  }
  const labels = domain.split(".");
  if (labels.length < 2) return false;
  return labels.every(
    (label) =>
      label.length >= 1 &&
      label.length <= 63 &&
      /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/.test(label),
  ) && /^[a-z]{2,}$/.test(labels[labels.length - 1]);
}

// 已知支持 +tag 子地址（plus addressing）的域名：只有这些域名剥 +tag。
// 其他域名 user+tag@ 与 user@ 可能是两个不同邮箱，全剥会把不同邮箱
// 误并成同一身份（串号/接管风险），故不剥、按完整地址区分。
// 新增域名前须确认该服务商确实把 +tag 投递到基础邮箱，并同步
// audit-legacy-accounts.sql 与 schema.sql 回填表达式的同一清单。
const PLUS_ADDRESSING_DOMAINS = new Set([
  "gmail.com", "googlemail.com",
  "outlook.com", "outlook.co.uk", "hotmail.com", "hotmail.co.uk",
  "live.com", "live.co.uk", "msn.com",
  "icloud.com", "me.com", "mac.com",
  "proton.me", "protonmail.com", "pm.me",
  "fastmail.com",
]);

// 邮箱身份规范化（防已知子地址域名 +tag / Gmail 点号多开刷额度）：
// - 域名尾点剥离（normalizeEmail）；
// - 仅 PLUS_ADDRESSING_DOMAINS 剥离 +tag 子地址；
// - gmail.com / googlemail.com 再去掉本地部分点号并统一为 gmail.com。
// 验证码仍发到用户填写的地址（投递地址），账号身份/限流/绑定一律用
// 规范化地址；存量账号靠 audit-legacy-accounts.sql 审计 + 回填 email_canonical。
function canonicalEmail(value) {
  const email = normalizeEmail(value);
  const at = email.lastIndexOf("@");
  if (at <= 0) return email;
  let local = email.slice(0, at);
  let domain = email.slice(at + 1);
  if (PLUS_ADDRESSING_DOMAINS.has(domain)) {
    const plus = local.indexOf("+");
    if (plus >= 0) local = local.slice(0, plus);
  }
  if (domain === "googlemail.com") domain = "gmail.com";
  if (domain === "gmail.com") local = local.replaceAll(".", "");
  if (!local) return email;
  return `${local}@${domain}`;
}

// 一次性邮箱域名黑名单（常见临时邮箱；env DISPOSABLE_EMAIL_DOMAINS 可追加，
// 逗号分隔，支持子域名匹配）。命中直接拒绝发码/绑邮箱，不给多开留口。
const DISPOSABLE_EMAIL_DOMAINS = new Set([
  "10minutemail.com", "10minutemail.net", "burnermail.io", "disposablemail.com",
  "dropmail.me", "emailondeck.com", "fakeinbox.com", "getairmail.com",
  "getnada.com", "guerrillamail.biz", "guerrillamail.com", "guerrillamail.de",
  "guerrillamail.info", "guerrillamail.net", "guerrillamail.org",
  "guerrillamailblock.com", "inboxkitten.com", "mailcatch.com", "maildrop.cc",
  "mailinator.com", "mailinator.net", "mailinator.org", "mintmail.com",
  "moakt.com", "mohmal.com", "mytemp.email", "pokemail.net", "sharklasers.com",
  "spam4.me", "temp-mail.org", "tempinbox.com", "tempmail.com", "tempmail.net",
  "tempmailo.com", "throwawaymail.com", "trashmail.com", "trashmail.de",
  "trashmail.net", "yopmail.com", "yopmail.fr", "yopmail.net",
]);

function isDisposableEmail(env, email) {
  // normalizeEmail 已剥域名尾点，mailinator.com. 绕不过黑名单；
  // env 追加域名同样剥尾点/前导点后比较。
  const domain = normalizeEmail(email).split("@").pop() || "";
  if (!domain) return false;
  const extra = typeof env.DISPOSABLE_EMAIL_DOMAINS === "string"
    ? env.DISPOSABLE_EMAIL_DOMAINS.split(",")
        .map((item) => item.trim().toLowerCase().replace(/^\.+|\.+$/g, ""))
        .filter(Boolean)
    : [];
  for (const blocked of [...DISPOSABLE_EMAIL_DOMAINS, ...extra]) {
    if (domain === blocked || domain.endsWith(`.${blocked}`)) return true;
  }
  return false;
}

function assertEmailAllowed(env, email) {
  if (isDisposableEmail(env, email)) {
    throw new ApiError(
      400,
      "不支持一次性邮箱，请使用常用邮箱或 GitHub 登录",
      "invalid_request_error",
      "disposable_email_not_allowed",
    );
  }
}

// 头像白名单：只接受 https + githubusercontent.com 及其子域名（GitHub 头像
// 实际域名 avatars.githubusercontent.com），防污染 avatar_url 让 App 向
// 内网/localhost 发请求（SSRF）。存量污染行在 publicAccount 出口也被过滤。
function sanitizeAvatarUrl(value) {
  if (typeof value !== "string" || value.length > 2048) return null;
  let url;
  try {
    url = new URL(value.trim());
  } catch {
    return null;
  }
  const host = url.hostname.toLowerCase().replace(/\.$/, "");
  if (
    url.protocol !== "https:" ||
    url.username ||
    url.password ||
    (url.port && url.port !== "443") ||
    !(host === "githubusercontent.com" || host.endsWith(".githubusercontent.com"))
  ) {
    return null;
  }
  return url.toString();
}

// 显示名清洗（GitHub 资料/存量行出口统一）：去控制与双向文本字符、
// 折叠空白、截断 40 字符，防不可见字符冒充他人。
function sanitizeDisplayName(value) {
  if (typeof value !== "string") return null;
  const cleaned = value
    .replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/g, "")
    .replace(/\s+/g, " ")
    .trim();
  if (!cleaned) return null;
  return [...cleaned].slice(0, 40).join("");
}

function publicAccount(account) {
  return {
    id: account.id,
    display_name: sanitizeDisplayName(account.display_name),
    email: account.email || null,
    avatar_url: sanitizeAvatarUrl(account.avatar_url),
    provider: account.provider,
    github_bound: Boolean(account.github_id),
    email_bound: Boolean(account.email),
  };
}

function rawClientIp(request) {
  const ip = request.headers.get("CF-Connecting-IP");
  if (!ip || !ip.trim()) return null;
  const value = ip.trim().toLowerCase().split("%")[0];
  // 只接受合法 IPv4/IPv6 字面量（Turnstile remoteip 传原始地址，
  // 不能传 /64 归一串）；非法值按无 IP 处理。
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(value)) {
    return value.split(".").every((part) => Number(part) <= 255) ? value : null;
  }
  if (value.includes(":") && /^[0-9a-f:.]+$/.test(value)) return value;
  return null;
}

// IPv6 展开为 8 组（处理 :: 压缩与 ::ffff:1.2.3.4 嵌入式 IPv4），
// 非法返回 null。限流按 /64 前缀归一，防轮换低 64 位绕过。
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

function clientIp(request) {
  // Cloudflare 边缘写入并覆盖此头；本地开发无此头时返回 null（跳过 IP 限流）。
  const value = rawClientIp(request);
  if (!value) return null;
  if (!value.includes(":")) return value;
  const parts = expandIpv6(value);
  if (!parts) return null;
  // IPv4-mapped（::ffff:a.b.c.d）按 IPv4 本身归一，与直连 IPv4 同桶。
  if (parts.slice(0, 5).every((part) => part === "0") && parts[5] === "ffff") {
    const hi = Number.parseInt(parts[6], 16);
    const lo = Number.parseInt(parts[7], 16);
    return `${hi >> 8}.${hi & 255}.${lo >> 8}.${lo & 255}`;
  }
  return `${parts.slice(0, 4).join(":")}::/64`;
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

// ===== 迁移核验（fail-closed） =====
// 必需表/列/索引缺任一，/auth 与 /v1 一律 503 migration_required，绝不退回
// 内存限流或只计次数模式静默放行；/health 暴露同一状态供部署核验。
const REQUIRED_TABLES = [
  "accounts", "tokens", "email_codes", "usage_daily", "rate_limits",
  "bind_requests", "account_bind_audit", "global_usage_daily", "chat_in_flight",
];
const REQUIRED_COLUMNS = {
  accounts: ["email_canonical"],
  usage_daily: ["tokens"],
  bind_requests: ["confirm_nonce"],
  // 验证码按 purpose（login/bind）隔离：列缺失时新旧码互相失效，fail-closed。
  email_codes: ["purpose", "consumed_request_hash"],
};
const REQUIRED_INDEXES = [
  "idx_email_codes_one_active",
  "idx_accounts_email_canonical",
];

// 在线自动迁移 DDL（与 schema.sql 同定义）：Workers Builds 推代码即部署，
// 人工先跑 D1 迁移这一步漏掉时，旧库缺新表/列会让全部登录 503
// migration_required，App 只会报「网络不稳定」。这里在核验前幂等补齐
// 缺失表/列/索引自愈；逐条执行、失败不中断其余条目，最终仍以下方核验
// 为准 fail-closed。email_canonical 回填不在此列：存量重复行须先审计
// 处理，自动回填会掩盖身份分裂（见 schema.sql 迁移顺序）。
const AUTO_MIGRATION_TABLES = [
  `CREATE TABLE IF NOT EXISTS accounts (
     id TEXT PRIMARY KEY, github_id INTEGER UNIQUE, email TEXT UNIQUE,
     email_canonical TEXT, display_name TEXT, avatar_url TEXT,
     provider TEXT NOT NULL, created_at INTEGER NOT NULL,
     updated_at INTEGER NOT NULL)`,
  `CREATE TABLE IF NOT EXISTS tokens (
     id TEXT PRIMARY KEY, account_id TEXT NOT NULL REFERENCES accounts(id),
     token_hash TEXT NOT NULL UNIQUE, created_at INTEGER NOT NULL,
     expires_at INTEGER NOT NULL, revoked_at INTEGER, last_used_at INTEGER)`,
  `CREATE TABLE IF NOT EXISTS email_codes (
     id TEXT PRIMARY KEY, email TEXT NOT NULL,
     purpose TEXT NOT NULL DEFAULT 'login', code_hash TEXT NOT NULL,
     request_ip TEXT, attempts INTEGER NOT NULL DEFAULT 0,
     created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
     consumed_at INTEGER, consumed_request_hash TEXT)`,
  `CREATE TABLE IF NOT EXISTS usage_daily (
     account_id TEXT NOT NULL REFERENCES accounts(id), day TEXT NOT NULL,
     count INTEGER NOT NULL DEFAULT 0, tokens INTEGER NOT NULL DEFAULT 0,
     updated_at INTEGER NOT NULL, PRIMARY KEY (account_id, day))`,
  `CREATE TABLE IF NOT EXISTS rate_limits (
     key TEXT NOT NULL, window_start INTEGER NOT NULL,
     count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
     PRIMARY KEY (key, window_start))`,
  `CREATE TABLE IF NOT EXISTS bind_requests (
     id TEXT PRIMARY KEY, initiator_account_id TEXT NOT NULL,
     kind TEXT NOT NULL, target_github_id INTEGER, target_email TEXT,
     other_account_id TEXT, target_display_name TEXT, target_avatar_url TEXT,
     status TEXT NOT NULL, created_at INTEGER NOT NULL,
     expires_at INTEGER NOT NULL, confirmed_at INTEGER,
     keep_account_id TEXT, confirm_nonce TEXT)`,
  `CREATE TABLE IF NOT EXISTS account_bind_audit (
     id TEXT PRIMARY KEY, bind_id TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
     initiator_account_id TEXT NOT NULL, survivor_account_id TEXT NOT NULL,
     merged_account_id TEXT, target_github_id INTEGER,
     target_email_hash TEXT, initiator_count INTEGER NOT NULL DEFAULT 0,
     initiator_tokens INTEGER NOT NULL DEFAULT 0,
     other_count INTEGER NOT NULL DEFAULT 0,
     other_tokens INTEGER NOT NULL DEFAULT 0,
     merged_count INTEGER NOT NULL DEFAULT 0,
     merged_tokens INTEGER NOT NULL DEFAULT 0,
     created_at INTEGER NOT NULL)`,
  `CREATE TABLE IF NOT EXISTS global_usage_daily (
     day TEXT PRIMARY KEY, count INTEGER NOT NULL DEFAULT 0,
     tokens INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)`,
  `CREATE TABLE IF NOT EXISTS chat_in_flight (
     id TEXT PRIMARY KEY, account_id TEXT NOT NULL,
     created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL)`,
  // 管理后台表：在线自愈（ALLOW_AUTO_MIGRATION=true 时）建齐；
  // 不进 REQUIRED_TABLES，但表缺失时设置 hard degraded、开关
  // 关闭且 /health 不放量，部署前仍必须先跑 schema.sql。
  `CREATE TABLE IF NOT EXISTS admin_settings (
     key TEXT PRIMARY KEY, value TEXT NOT NULL,
     updated_at INTEGER NOT NULL)`,
  `CREATE TABLE IF NOT EXISTS account_admin (
     account_id TEXT PRIMARY KEY, disabled INTEGER NOT NULL DEFAULT 0,
     request_limit INTEGER, token_limit INTEGER, note TEXT,
     updated_at INTEGER NOT NULL)`,
  `CREATE TABLE IF NOT EXISTS model_usage_daily (
     model TEXT NOT NULL, day TEXT NOT NULL,
     count INTEGER NOT NULL DEFAULT 0, tokens INTEGER NOT NULL DEFAULT 0,
     updated_at INTEGER NOT NULL, PRIMARY KEY (model, day))`,
  `CREATE TABLE IF NOT EXISTS admin_audit (
     id TEXT PRIMARY KEY, actor TEXT NOT NULL, action TEXT NOT NULL,
     target TEXT, detail TEXT, created_at INTEGER NOT NULL)`,
];
const AUTO_MIGRATION_COLUMNS = {
  accounts: {
    email_canonical: "TEXT", github_id: "INTEGER", email: "TEXT",
    display_name: "TEXT", avatar_url: "TEXT",
    provider: "TEXT NOT NULL DEFAULT 'email'",
    created_at: "INTEGER NOT NULL DEFAULT 0",
    updated_at: "INTEGER NOT NULL DEFAULT 0",
  },
  tokens: {
    revoked_at: "INTEGER", last_used_at: "INTEGER",
    expires_at: "INTEGER NOT NULL DEFAULT 0",
    created_at: "INTEGER NOT NULL DEFAULT 0",
  },
  usage_daily: {
    count: "INTEGER NOT NULL DEFAULT 0",
    tokens: "INTEGER NOT NULL DEFAULT 0",
    updated_at: "INTEGER NOT NULL DEFAULT 0",
  },
  bind_requests: { confirm_nonce: "TEXT" },
  email_codes: {
    purpose: "TEXT NOT NULL DEFAULT 'login'",
    // 验码幂等重放凭据哈希：响应丢失后同 request_id 重试可重新签发，
    // 不把已消费验证码误报无效（见 verifyAndConsumeEmailCode）。
    consumed_request_hash: "TEXT",
  },
  // 后台表存量旧版缺列时同样补齐（CREATE TABLE IF NOT EXISTS 修不了
  // 已有表缺列，后台用户页曾因此整页 500）。
  admin_settings: {
    value: "TEXT NOT NULL DEFAULT ''",
    updated_at: "INTEGER NOT NULL DEFAULT 0",
  },
  account_admin: {
    disabled: "INTEGER NOT NULL DEFAULT 0", request_limit: "INTEGER",
    token_limit: "INTEGER", note: "TEXT",
    updated_at: "INTEGER NOT NULL DEFAULT 0",
  },
  model_usage_daily: {
    count: "INTEGER NOT NULL DEFAULT 0",
    tokens: "INTEGER NOT NULL DEFAULT 0",
    updated_at: "INTEGER NOT NULL DEFAULT 0",
  },
  admin_audit: {
    actor: "TEXT NOT NULL DEFAULT ''", action: "TEXT NOT NULL DEFAULT ''",
    target: "TEXT", detail: "TEXT",
    created_at: "INTEGER NOT NULL DEFAULT 0",
  },
};
const AUTO_MIGRATION_INDEXES = [
  "CREATE INDEX IF NOT EXISTS idx_tokens_account_id ON tokens(account_id)",
  "CREATE INDEX IF NOT EXISTS idx_tokens_account_active ON tokens(account_id, revoked_at, created_at)",
  "CREATE INDEX IF NOT EXISTS idx_email_codes_email_created ON email_codes(email, created_at)",
  "CREATE INDEX IF NOT EXISTS idx_email_codes_ip_created ON email_codes(request_ip, created_at)",
  "CREATE INDEX IF NOT EXISTS idx_rate_limits_window_start ON rate_limits(window_start)",
  "CREATE INDEX IF NOT EXISTS idx_bind_requests_initiator_status ON bind_requests(initiator_account_id, status)",
  "CREATE INDEX IF NOT EXISTS idx_bind_requests_expires_at ON bind_requests(expires_at)",
  "CREATE INDEX IF NOT EXISTS idx_account_bind_audit_created_at ON account_bind_audit(created_at)",
  "CREATE INDEX IF NOT EXISTS idx_account_bind_audit_survivor ON account_bind_audit(survivor_account_id, created_at)",
  "CREATE INDEX IF NOT EXISTS idx_chat_in_flight_account_expires ON chat_in_flight(account_id, expires_at)",
  "CREATE INDEX IF NOT EXISTS idx_chat_in_flight_expires ON chat_in_flight(expires_at)",
  "CREATE INDEX IF NOT EXISTS idx_model_usage_daily_day ON model_usage_daily(day)",
  "CREATE INDEX IF NOT EXISTS idx_admin_audit_created_at ON admin_audit(created_at)",
];
// 必需唯一索引：同名但定义不对（旧版仅 email 的验证码索引等）须删后重建，
// CREATE IF NOT EXISTS 修不了错定义。建不上（存量重复行）保持 fail-closed。
const AUTO_MIGRATION_UNIQUE_INDEXES = {
  idx_email_codes_one_active: {
    expect: /email_codes\s*\(\s*email\s*,\s*purpose\s*\)/i,
    create:
      "CREATE UNIQUE INDEX idx_email_codes_one_active ON email_codes (email, purpose) WHERE consumed_at IS NULL",
  },
  idx_accounts_email_canonical: {
    expect: /accounts\s*\(\s*email_canonical\s*\)/i,
    create:
      "CREATE UNIQUE INDEX idx_accounts_email_canonical ON accounts (email_canonical) WHERE email_canonical IS NOT NULL",
  },
};

async function applyAutoMigrations(env, objects) {
  const run = async (sql) => {
    try {
      await env.DB.prepare(sql).run();
    } catch {
      // 并发 isolate 同时迁移/存量重复行建不上唯一索引等：逐条吞掉，
      // 由迁移后核验判定是否放行。
    }
  };
  const tables = new Set(
    (objects || []).filter((r) => r.type === "table").map((r) => r.name),
  );
  let changed = false;
  for (const sql of AUTO_MIGRATION_TABLES) {
    const name = /CREATE TABLE IF NOT EXISTS (\w+)/.exec(sql)?.[1];
    if (name && !tables.has(name)) {
      await run(sql);
      changed = true;
    }
  }
  for (const [table, columns] of Object.entries(AUTO_MIGRATION_COLUMNS)) {
    let present;
    try {
      const { results } = await env.DB.prepare(
        `PRAGMA table_info(${table})`,
      ).all();
      present = new Set((results || []).map((row) => row.name));
    } catch {
      continue;
    }
    if (present.size === 0) continue;
    for (const [column, definition] of Object.entries(columns)) {
      if (!present.has(column)) {
        await run(`ALTER TABLE ${table} ADD COLUMN ${column} ${definition}`);
        changed = true;
      }
    }
  }
  // 普通索引只在刚补过表/列时顺带建齐，稳态请求不逐条发 DDL。
  if (changed) {
    for (const sql of AUTO_MIGRATION_INDEXES) await run(sql);
  }
  const indexSql = new Map(
    (objects || [])
      .filter((r) => r.type === "index")
      .map((r) => [r.name, String(r.sql || "")]),
  );
  for (const [name, { expect, create }] of Object.entries(
    AUTO_MIGRATION_UNIQUE_INDEXES,
  )) {
    const sql = indexSql.get(name) || "";
    const ok = /create\s+unique\s+index/i.test(sql) && expect.test(sql);
    if (!ok) {
      // 先建临时唯一索引（建不上说明存量重复行，保留旧索引并由
      // 核验 fail-closed），成功后再删旧索引并改名，全程无
      // 「唯一约束消失」窗口。
      const tempName = `${name}__rebuild`;
      await run(`DROP INDEX IF EXISTS ${tempName}`);
      let built = false;
      try {
        await env.DB.prepare(
          create.replace(`INDEX ${name}`, `INDEX ${tempName}`),
        ).run();
        built = true;
      } catch {}
      if (built) {
        // SQLite 无 ALTER INDEX RENAME：临时唯一索引保护下删旧索引、
        // 建正式名、再删临时索引，全程至少一个正确唯一约束在位。
        if (sql) await run(`DROP INDEX IF EXISTS ${name}`);
        await run(create);
        await run(`DROP INDEX IF EXISTS ${tempName}`);
      }
      changed = true;
    }
  }
  return changed;
}

async function checkMigrations(env) {
  const now = Date.now();
  if (
    migrationCache &&
    migrationCache.db === env.DB &&
    now - migrationCache.at < 10_000
  ) {
    return migrationCache.state;
  }
  const state = {
    ok: false,
    tables: {},
    columns: {},
    indexes: {},
    email_canonical_missing: null,
    email_canonical_duplicates: null,
  };
  try {
    if (!env.DB || typeof env.DB.prepare !== "function") {
      migrationCache = { at: now, db: env.DB, state };
      return state;
    }
    let { results: objects } = await env.DB.prepare(
      "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'",
    ).all();
    // 在线自动迁移 DDL 只在 ALLOW_AUTO_MIGRATION=true 时执行：
    // 未鉴权请求默认不能触发 DDL。部署流程先跑 schema.sql；需要
    // 自愈时临时开启该变量、迁移完成后关回。无论是否自愈，最终
    // 都按实际 schema 核验并 fail-closed。
    try {
      if (parseEnvBool(env, "ALLOW_AUTO_MIGRATION", false) === true &&
          await applyAutoMigrations(env, objects)) {
        ({ results: objects } = await env.DB.prepare(
          "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'",
        ).all());
      }
    } catch {}
    const tables = new Set();
    const indexSql = new Map();
    for (const row of objects || []) {
      if (row.type === "table") tables.add(row.name);
      if (row.type === "index") indexSql.set(row.name, String(row.sql || ""));
    }
    for (const table of REQUIRED_TABLES) state.tables[table] = tables.has(table);
    // 不只查索引名字：必须是 UNIQUE 且建在目标列上（同名普通索引或
    // 建错列都不能保证一个规范化邮箱至多一个账号/一个有效验证码）。
    const indexExpect = {
      idx_email_codes_one_active: /email_codes\s*\(\s*email\s*,\s*purpose\s*\)/i,
      idx_accounts_email_canonical: /accounts\s*\(\s*email_canonical\s*\)/i,
    };
    for (const index of REQUIRED_INDEXES) {
      // 正式名或重建临时名任一为正确唯一索引即算约束在位。
      state.indexes[index] = [index, `${index}__rebuild`].some((name) => {
        const sql = indexSql.get(name) || "";
        return /create\s+unique\s+index/i.test(sql) &&
          indexExpect[index].test(sql);
      });
    }
    for (const [table, columns] of Object.entries(REQUIRED_COLUMNS)) {
      state.columns[table] = {};
      if (!tables.has(table)) {
        for (const column of columns) state.columns[table][column] = false;
        continue;
      }
      const { results } = await env.DB.prepare(
        `PRAGMA table_info(${table})`,
      ).all();
      const present = new Set((results || []).map((row) => row.name));
      for (const column of columns) {
        state.columns[table][column] = present.has(column);
      }
    }
    if (state.columns.accounts.email_canonical) {
      const row = await env.DB.prepare(
        `SELECT COUNT(*) AS n FROM accounts
          WHERE email IS NOT NULL AND email_canonical IS NULL`,
      ).first();
      state.email_canonical_missing = row ? Number(row.n) || 0 : null;
      const dup = await env.DB.prepare(
        `SELECT COUNT(*) AS n FROM (
           SELECT email_canonical FROM accounts
            WHERE email_canonical IS NOT NULL
            GROUP BY email_canonical HAVING COUNT(*) > 1
         )`,
      ).first();
      state.email_canonical_duplicates = dup ? Number(dup.n) || 0 : null;
    }
    state.ok =
      Object.values(state.tables).every(Boolean) &&
      Object.values(state.indexes).every(Boolean) &&
      Object.values(state.columns).every((cols) =>
        Object.values(cols).every(Boolean),
      );
  } catch {
    state.ok = false;
  }
  // 未就绪状态只缓存约 1 秒：手动补列/跑 schema 后尽快恢复，
  // 不用等满 10 秒缓存；就绪状态缓存 10 秒。
  migrationCache = {
    at: state.ok ? now : now - 9_000, db: env.DB, state,
  };
  return state;
}

// 业务放量闸门（不只 /health）：迁移完整 + 规范化邮箱回填清零且无重复
// + EMAIL_CODE_PEPPER 已设且足够强（≥32 位高熵）+ 数值配置合法，
// 缺一业务接口 503 fail-closed。
// 未回填行继续运行会让同一邮箱登录新建账号身份分裂；pepper 缺失时
// 6 位验证码哈希可离线爆破，均不能只靠 /health 标示。
async function ensureMigrated(env) {
  const state = await checkMigrations(env);
  if (!state.ok) {
    throw new ApiError(
      503,
      "服务维护中，请稍后重试",
      "api_error",
      "migration_required",
    );
  }
  if (
    state.email_canonical_missing !== 0 ||
    state.email_canonical_duplicates !== 0 ||
    !pepperStrong(env) ||
    invalidNumericEnvVars(env).length > 0
  ) {
    throw new ApiError(
      503,
      "服务维护中，请稍后重试",
      "api_error",
      "gateway_not_ready",
    );
  }
  return state;
}

// bind_requests 确定性清理：过期 pending 转 expired 并清目标邮箱/头像
// 明文；终态行清明文；终态满 30 天删除。绑定发起/确认/取消路径同步
// 执行（best-effort，失败不阻断主流程），不靠随机概率触发。
async function cleanupBindRequests(env) {
  const now = Date.now();
  const statements = [
    env.DB.prepare(
      `UPDATE bind_requests
          SET status = 'expired', target_email = NULL, target_avatar_url = NULL
        WHERE status = 'pending' AND expires_at <= ?`,
    ).bind(now),
    env.DB.prepare(
      `UPDATE bind_requests SET target_email = NULL, target_avatar_url = NULL
        WHERE status <> 'pending'
          AND (target_email IS NOT NULL OR target_avatar_url IS NOT NULL)`,
    ),
    env.DB.prepare(
      "DELETE FROM bind_requests WHERE status <> 'pending' AND created_at < ?",
    ).bind(now - 30 * DAY_MS),
  ];
  for (const statement of statements) {
    await statement.run().catch(() => {});
  }
}

// 后台清理（waitUntil）：过期限流计数、旧验证码（含 request_ip 明文）、
// bind_requests（同上）、过期并发槽。确定性节流：每 isolate 至多每分钟
// 一次，业务请求都会尝试调度，不再用随机概率（低流量时也保证会清）。
function scheduleCleanup(env, ctx) {
  if (!ctx || typeof ctx.waitUntil !== "function") return;
  const now = Date.now();
  if (now - lastCleanupAt < 60_000) return;
  lastCleanupAt = now;
  const statements = [
    // 限流窗口最长 1 天、验证码 TTL 10 分钟：过期行尽快清，防轮换
    // 邮箱/IP 刷 D1 行只增不删（释放邮箱墓碑 window_start 为当日/次日
    // 北京时间零点，不会被误删）。
    env.DB.prepare("DELETE FROM rate_limits WHERE window_start < ?")
      .bind(now - DAY_MS),
    env.DB.prepare("DELETE FROM email_codes WHERE created_at < ?")
      .bind(now - DAY_MS),
    env.DB.prepare("DELETE FROM chat_in_flight WHERE expires_at <= ?").bind(now),
    // 保留期清理：撤销/过期满 30 天的令牌行、90 天前的日用量行删除，
    // 防表只增不删；审计表保留 1 年后删除。
    env.DB.prepare(
      `DELETE FROM tokens
        WHERE (revoked_at IS NOT NULL AND revoked_at < ?)
           OR expires_at < ?`,
    ).bind(now - 30 * DAY_MS, now - 30 * DAY_MS),
    env.DB.prepare("DELETE FROM usage_daily WHERE day < ?")
      .bind(new Date(now - 90 * DAY_MS + 8 * 60 * 60 * 1000).toISOString().slice(0, 10)),
    env.DB.prepare("DELETE FROM global_usage_daily WHERE day < ?")
      .bind(new Date(now - 90 * DAY_MS + 8 * 60 * 60 * 1000).toISOString().slice(0, 10)),
    env.DB.prepare("DELETE FROM account_bind_audit WHERE created_at < ?")
      .bind(now - 365 * DAY_MS),
    // 后台审计保留 1 年、模型日用量保留 1 年，防只增不删。
    env.DB.prepare("DELETE FROM admin_audit WHERE created_at < ?")
      .bind(now - 365 * DAY_MS),
    env.DB.prepare("DELETE FROM model_usage_daily WHERE day < ?")
      .bind(new Date(now - 365 * DAY_MS + 8 * 60 * 60 * 1000).toISOString().slice(0, 10)),
    env.DB.prepare(
      "DELETE FROM rate_limits WHERE count = 0 AND window_start < ?",
    ).bind(now - HOUR_MS),
  ];
  const run = (async () => {
    for (const statement of statements) {
      await statement.run().catch(() => {});
    }
    await cleanupBindRequests(env);
  })();
  ctx.waitUntil(run);
}

// 原子限流：D1 条件 upsert（count<limit 才 +1），并发下只有一个能抢到最后一个名额。
// 固定窗口（窗口边界最多 2 倍突发，可接受）；标识符只存哈希，不落邮箱/IP 明文。
// rate_limits 表未迁移时 fail-closed 503（ensureMigrated 已先行拦截）。
function rateWindowStart(windowMs, now = Date.now()) {
  // 日窗口按北京时间自然日对齐（与额度重置一致），不用 UTC 日界；
  // 分钟/小时窗口 epoch 对齐即可。
  if (windowMs === DAY_MS) return beijingDay(now).resetAtMs - DAY_MS;
  return Math.floor(now / windowMs) * windowMs;
}

async function rateLimitKey(env, scope, identifier) {
  // 标识符哈希混入 pepper：库泄露时不能用无盐 SHA-256 字典反查
  // 邮箱/IP/令牌。pepper 轮换会重置限流窗口（最长 1 天，可接受）。
  const pepper =
    (typeof env.AUDIT_HASH_PEPPER === "string" && env.AUDIT_HASH_PEPPER.trim()) ||
    pepperValue(env);
  return `${scope}:${await sha256Hex(`${scope}:${pepper}:${identifier}`)}`;
}

async function claimRateLimit(env, ctx, scope, identifier, limit, windowMs) {
  const now = Date.now();
  const windowStart = rateWindowStart(windowMs, now);
  const retryAfterSec = Math.max(
    1,
    Math.ceil((windowStart + windowMs - now) / 1000),
  );
  const key = await rateLimitKey(env, scope, identifier);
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
      return {
        ok: Boolean(row) && Number(row.count) <= limit,
        retryAfterSec, key, windowStart,
      };
    }
    scheduleCleanup(env, ctx);
    return { ok: changes > 0, retryAfterSec, key, windowStart };
  } catch (error) {
    if (error instanceof ApiError) throw error;
    // 限流表未迁移或存储故障一律 fail-closed，不退回内存计数放大限额。
    throw new ApiError(
      503,
      "服务暂时不可用，请稍后重试",
      "api_error",
      isMissingTableError(error, "rate_limits")
        ? "migration_required"
        : "rate_limit_unavailable",
    );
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

// 只读预检某限流桶是否已满：全站额度已满时直接 429，不先扣 per-*
// 再退还（否则分布式垃圾请求每发都产生多次 D1 写锤击）。
async function peekRateLimitFull(env, scope, identifier, limit, windowMs) {
  const windowStart = rateWindowStart(windowMs);
  const key = await rateLimitKey(env, scope, identifier);
  const row = await env.DB.prepare(
    "SELECT count FROM rate_limits WHERE key = ? AND window_start = ?",
  )
    .bind(key, windowStart)
    .first()
    .catch(() => null);
  return Boolean(row) && Number(row.count) >= limit;
}

// 滑动冷却（发码 60 秒专用）：rate_limits 行的 window_start 记上次成功
// 抢占的时刻，距上次不足 cooldownMs 一律拒绝——固定窗口在边界两侧可
// 快速连发两封，滑动窗口堵住。抢占是单条 INSERT ... WHERE NOT EXISTS
// 原子语句，并发下只有一个能落行。退还走 releaseRateLimit（删该行）。
async function peekCooldown(env, scope, identifier, cooldownMs) {
  const key = await rateLimitKey(env, scope, identifier);
  const now = Date.now();
  const row = await env.DB.prepare(
    "SELECT MAX(window_start) AS last FROM rate_limits WHERE key = ?",
  )
    .bind(key)
    .first()
    .catch(() => null);
  const last = row && row.last !== null ? Number(row.last) : null;
  if (last === null || now - last >= cooldownMs) {
    return { cooling: false, retryAfterSec: 0 };
  }
  return {
    cooling: true,
    retryAfterSec: Math.max(1, Math.ceil((last + cooldownMs - now) / 1000)),
  };
}

async function claimCooldown(env, ctx, scope, identifier, cooldownMs) {
  const key = await rateLimitKey(env, scope, identifier);
  const now = Date.now();
  let result;
  try {
    result = await env.DB.prepare(
      `INSERT INTO rate_limits (key, window_start, count, updated_at)
       SELECT ?, ?, 1, ?
        WHERE NOT EXISTS (
          SELECT 1 FROM rate_limits
           WHERE key = ? AND window_start > ?
        )`,
    )
      .bind(key, now, now, key, now - cooldownMs)
      .run();
  } catch (error) {
    if (error instanceof ApiError) throw error;
    throw new ApiError(
      503,
      "服务暂时不可用，请稍后重试",
      "api_error",
      isMissingTableError(error, "rate_limits")
        ? "migration_required"
        : "rate_limit_unavailable",
    );
  }
  scheduleCleanup(env, ctx);
  if (changesOf(result) === 1) {
    return { ok: true, retryAfterSec: 0, key, windowStart: now };
  }
  const peek = await peekCooldown(env, scope, identifier, cooldownMs);
  return {
    ok: false,
    retryAfterSec: peek.retryAfterSec || Math.ceil(cooldownMs / 1000),
    key,
    windowStart: now,
  };
}

async function enforceCooldown(env, ctx, scope, identifier, cooldownMs, error) {
  const claim = await claimCooldown(env, ctx, scope, identifier, cooldownMs);
  if (!claim.ok) {
    throw new ApiError(error.status, error.message, error.type, error.code, {
      "Retry-After": String(claim.retryAfterSec),
    });
  }
  return claim;
}

// 退还一次已扣限流额度（后续校验/发送/建号失败时用）：只减自己扣的
// 那一格窗口计数；减到 0 直接删行，防轮换标识符填桶刷行。best-effort。
async function releaseRateLimit(env, claim) {
  if (!claim || !claim.ok || !claim.key) return;
  claim.ok = false; // 防重复退还
  const deleted = await env.DB.prepare(
    `DELETE FROM rate_limits
      WHERE key = ? AND window_start = ? AND count <= 1`,
  )
    .bind(claim.key, claim.windowStart)
    .run()
    .catch(() => null);
  if (deleted && changesOf(deleted) === 1) return;
  await env.DB.prepare(
    `UPDATE rate_limits SET count = MAX(count - 1, 0), updated_at = ?
      WHERE key = ? AND window_start = ?`,
  )
    .bind(Date.now(), claim.key, claim.windowStart)
    .run()
    .catch(() => {});
}

// 新账号注册门槛：先扣同 IP 每日新建上限、最后才扣全站每日新建熔断
// （已有账号登录不受影响）。全站额度绝不能被 per-IP 校验失败的请求
// 烧掉（否则单 IP 垃圾请求可耗尽全站注册额度 DoS 新用户）；全站扣取
// 失败时退还已扣的 per-IP 额度。返回可退还句柄：建号最终失败/并发下
// 实际是已有账号时调用 release() 把两格额度都退回。
async function enforceRegistrationLimit(env, ctx, request) {
  const { values: adminSettings } = await loadAdminSettings(env);
  if (!registrationEnabled(env, adminSettings)) {
    throw registrationClosedError();
  }
  const claims = [];
  // 全站日/小时熔断只读预检：已满直接 429，不扣 per-IP 再退还刷 D1 写。
  const globalFullError = {
    status: 429,
    message: "今日注册账号过多，请明天再试",
    type: "rate_limit_error",
    code: "registration_rate_limited",
  };
  if (
    (await peekRateLimitFull(
      env, "register_global_day", "global",
      globalRegistrationDailyLimit(env, adminSettings), DAY_MS,
    )) ||
    (await peekRateLimitFull(
      env, "register_global_hour", "global",
      globalRegistrationHourlyLimit(env, adminSettings), HOUR_MS,
    ))
  ) {
    throw new ApiError(
      globalFullError.status, globalFullError.message,
      globalFullError.type, globalFullError.code,
      { "Retry-After": "3600" },
    );
  }
  const ip = clientIp(request);
  if (ip) {
    claims.push(
      await enforceRateLimit(
        env,
        ctx,
        "register_ip_day",
        ip,
        registrationIpDailyLimit(env, adminSettings),
        DAY_MS,
        {
          status: 429,
          message: "该网络今日注册账号过多，请明天再试或换个网络",
          type: "rate_limit_error",
          code: "registration_rate_limited",
        },
      ),
    );
  }
  try {
    claims.push(
      await enforceRateLimit(
        env, ctx, "register_global_hour", "global",
        globalRegistrationHourlyLimit(env, adminSettings), HOUR_MS,
        globalFullError,
      ),
    );
    claims.push(
      await enforceRateLimit(
        env, ctx, "register_global_day", "global",
        globalRegistrationDailyLimit(env, adminSettings), DAY_MS,
        globalFullError,
      ),
    );
  } catch (error) {
    for (const claim of claims) await releaseRateLimit(env, claim);
    throw error;
  }
  let released = false;
  return {
    async release() {
      if (released) return;
      released = true;
      for (const claim of claims) await releaseRateLimit(env, claim);
    },
  };
}

// Turnstile 可选：配置 TURNSTILE_SECRET_KEY 后，邮箱发码与 GitHub 登录必须带
// turnstile_token 并通过校验；未配置则不阻断现有登录（只靠限流）。
// 注意：App 发版支持传 token 之前不要配置 secret，否则现有 App 登录会被拦。
// 启用时应同时配置 TURNSTILE_EXPECTED_HOSTNAMES / TURNSTILE_EXPECTED_ACTIONS
// （逗号分隔）：siteverify 返回的 hostname/action 必须命中清单，防把其他
// 站点/其他动作签发的 token 拿来重放。未配置清单时不校验这两项（保持
// 可选，见 README「Turnstile」），/health configured 会标示校验是否开启。
async function verifyTurnstileIfConfigured(env, body, request) {
  if (!env.TURNSTILE_SECRET_KEY) return;
  // 配了 secret 就必须同时配 hostname/action 清单，否则其他站点/动作
  // 签发的 token 可重放；清单为空 fail-closed，不静默跳过校验。
  if (
    parseCsvEnv(env.TURNSTILE_EXPECTED_HOSTNAMES).length === 0 ||
    parseCsvEnv(env.TURNSTILE_EXPECTED_ACTIONS).length === 0
  ) {
    throw new ApiError(
      503,
      "人机验证配置不完整，请联系管理员",
      "api_error",
      "turnstile_misconfigured",
    );
  }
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
    const ip = rawClientIp(request);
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
  const { text: turnstileText, truncated: turnstileTruncated } =
    await readResponseTextBounded(response, 64 * 1024, 10_000);
  let data = null;
  try {
    data = turnstileTruncated ? null : JSON.parse(turnstileText);
  } catch {
    data = null;
  }
  if (!response.ok || !data || data.success !== true) {
    throw new ApiError(
      403,
      "人机验证未通过，请重试",
      "invalid_request_error",
      "turnstile_failed",
    );
  }
  const expectedHostnames = parseCsvEnv(env.TURNSTILE_EXPECTED_HOSTNAMES);
  if (
    expectedHostnames.length &&
    !expectedHostnames.includes(String(data.hostname || "").toLowerCase())
  ) {
    throw new ApiError(
      403,
      "人机验证未通过，请重试",
      "invalid_request_error",
      "turnstile_failed",
    );
  }
  const expectedActions = parseCsvEnv(env.TURNSTILE_EXPECTED_ACTIONS);
  if (
    expectedActions.length &&
    !expectedActions.includes(String(data.action || "").toLowerCase())
  ) {
    throw new ApiError(
      403,
      "人机验证未通过，请重试",
      "invalid_request_error",
      "turnstile_failed",
    );
  }
}

function parseCsvEnv(value) {
  return typeof value === "string"
    ? value.split(",").map((item) => item.trim().toLowerCase()).filter(Boolean)
    : [];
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

function assertJsonDepth(value, maxDepth = 64) {
  // 迭代式深度检查：深嵌套 JSON 会让后续递归估算/扫描栈溢出。
  const stack = [[value, 0]];
  while (stack.length) {
    const [item, depth] = stack.pop();
    if (!item || typeof item !== "object") continue;
    if (depth > maxDepth) {
      throw new ApiError(
        400, "请求体嵌套过深", "invalid_request_error", "invalid_json",
      );
    }
    for (const child of Object.values(item)) stack.push([child, depth + 1]);
  }
}

function parseJsonObject(bytes) {
  const text = new TextDecoder().decode(bytes);
  if (!text.trim()) return {};
  try {
    const parsed = JSON.parse(text);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new Error("not an object");
    }
    assertJsonDepth(parsed);
    return parsed;
  } catch (error) {
    if (error instanceof ApiError) throw error;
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
// 登录响应里的绑定建议：首登建号后哪边没绑就提示绑哪边
// （GitHub 首登绑邮箱、邮箱首登绑 GitHub），App 据此展示入口；
// 两边都绑了返回 null。普通登录不自动合并，绑定仍走两步确认。
function bindSuggestion(account) {
  if (!account.github_id) {
    return {
      kind: "github",
      message: "可绑定 GitHub，之后两种登录方式共用同一账号与额度",
    };
  }
  if (!account.email) {
    return {
      kind: "email",
      message: "可绑定邮箱，之后可用邮箱验证码登录本账号",
    };
  }
  return null;
}

async function issueToken(env, account, options = {}) {
  await assertAccountNotDisabled(env, account.id);
  const { values: adminSettings } = await loadAdminSettings(env);
  const token = randomToken();
  const tokenHash = await sha256Hex(token);
  const now = Date.now();
  const expiresAt = now + tokenTtlDays(env, adminSettings) * DAY_MS;
  const keepOthers = Math.max(0, maxActiveTokens(env, adminSettings) - 1);
  // keepOthers 是已校验的整数（后台设置/ env 均经 parsePositiveInt 与
  // 上限校验），直接内联：真实 D1 对 LIMIT 绑参会整句报错 500（后台
  // 用户页 LIMIT/OFFSET 绑参同因），本地 SQLite 却正常，单测测不出；
  // 两种登录最后都走这里签发令牌，绑参会让邮箱/GitHub 登录全挂。
  const revokeOld = env.DB.prepare(
    `UPDATE tokens SET revoked_at = ?
      WHERE account_id = ? AND revoked_at IS NULL
        AND id NOT IN (
          SELECT id FROM tokens
           WHERE account_id = ? AND revoked_at IS NULL AND expires_at > ?
           ORDER BY created_at DESC
           LIMIT ${keepOthers}
        )`,
  ).bind(now, account.id, account.id, now);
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
    // 本次登录是否新建账号（GitHub/邮箱首登建号为 true，老账号
    // 登录为 false），App 据此提示「账号已创建」并引导绑另一边。
    is_new_account: options.isNewAccount === true,
    bind_suggestion: bindSuggestion(account),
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
  const accountAdmin = await assertAccountNotDisabled(env, row.account_id);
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
    accountAdmin,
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
    // tokens 列未迁移时 fail-closed，不退回只计次数误导额度展示。
    if (isMissingColumnError(error, "tokens")) {
      throw new ApiError(
        503, "服务维护中，请稍后重试", "api_error", "migration_required",
      );
    }
    throw error;
  }
}

// ===== 释放邮箱墓碑 =====
// 合并后被合并账号的邮箱被释放：若不留痕，用该邮箱重新注册即可拿到
// 全新额度（额度回收）。合并事务内把被合并账号今日/次日用量写进
// rate_limits 墓碑行（key 只存加 pepper 哈希，window_start 为对应
// 北京时间零点，count 分别编码 tokens 与请求数两行）；该邮箱下次
// 登录/绑定到任一账号时原子消费墓碑并种回 usage_daily。
function auditPepper(env, previous = false) {
  const audit = previous ? env.AUDIT_HASH_PEPPER_PREVIOUS : env.AUDIT_HASH_PEPPER;
  const code = previous
    ? env.EMAIL_CODE_PEPPER_PREVIOUS
    : env.EMAIL_CODE_PEPPER;
  return (
    (typeof audit === "string" && audit.trim()) ||
    (typeof code === "string" && code.trim()) ||
    ""
  );
}

async function releasedEmailKeys(env, canonical, previous = false) {
  const hash = await sha256Hex(
    `released-email:${auditPepper(env, previous)}:${canonical}`,
  );
  return { tokens: `released_email_tokens:${hash}`, count: `released_email_count:${hash}` };
}

async function consumeReleasedEmailUsage(env, accountId, email) {
  if (!accountId || !email) return;
  const canonical = canonicalEmail(email);
  if (!canonical) return;
  // pepper 轮换后旧墓碑键失联会让释放邮箱回收额度：消费时同时查
  // 当前与上一代 pepper 的键（*_PREVIOUS 至少保留 2 天再移除）。
  const keySets = [await releasedEmailKeys(env, canonical)];
  if (auditPepper(env, true) && auditPepper(env, true) !== auditPepper(env)) {
    keySets.push(await releasedEmailKeys(env, canonical, true));
  }
  const { resetAtMs } = beijingDay();
  const todayStart = resetAtMs - DAY_MS;
  for (const keys of keySets) {
   for (const [kind, key] of Object.entries(keys)) {
    // 墓碑可含今日及未来多日（结算债务逐日摊入未来用量，合并时一并
    // 留痕）：查该键全部未过期窗口逐个原子消费，过期窗口直接忽略。
    const { results } = await env.DB.prepare(
      `SELECT window_start FROM rate_limits
        WHERE key = ? AND window_start >= ? ORDER BY window_start`,
    ).bind(key, todayStart).all().catch(() => ({ results: [] }));
    for (const row of results || []) {
      const windowStart = Number(row.window_start);
      if (!Number.isFinite(windowStart)) continue;
      const windowDay = beijingDay(windowStart + 1).day;
      const column = kind === "tokens" ? "tokens" : "count";
      // 原子消费：INSERT ... SELECT 从墓碑行取量种回 usage_daily 与
      // DELETE 墓碑行放同一 D1 batch 事务，任一失败整批回滚、墓碑
      // 保留待下次登录重试——旧实现先 DELETE RETURNING 再 INSERT，
      // INSERT 失败（且被 catch 吞掉）时用量永久丢失、额度被回收。
      const statements = [
        env.DB.prepare(
          `INSERT INTO usage_daily (account_id, day, count, tokens, updated_at)
           SELECT ?, ?, ${kind === "count" ? "count" : "0"},
                  ${kind === "tokens" ? "count" : "0"}, ?
             FROM rate_limits WHERE key = ? AND window_start = ?
           ON CONFLICT(account_id, day) DO UPDATE
              SET ${column} = ${column} + excluded.${column},
                  updated_at = excluded.updated_at`,
        ).bind(accountId, windowDay, Date.now(), key, windowStart),
        env.DB.prepare(
          "DELETE FROM rate_limits WHERE key = ? AND window_start = ?",
        ).bind(key, windowStart),
      ];
      try {
        if (typeof env.DB.batch === "function") {
          await env.DB.batch(statements);
        } else {
          // 无 batch 时先种回再删墓碑：删失败至多下次重复种回（保守
          // 多扣），绝不先删后种丢量。
          for (const statement of statements) await statement.run();
        }
      } catch {
        // 墓碑保留，下次登录/绑定再消费；不阻断本次登录。
      }
    }
   }
  }
}

// 管理员删除停用账号的身份墓碑：删号后同一邮箱/GitHub 立即重注册
// 会洗掉停用处置。删除时把身份哈希（加 pepper）写入 rate_limits
// 未来窗口保留 1 年，新建账号前检查并拒绝。只对停用账号留墓碑，
// 正常账号删除后可重新注册。
async function adminDeletedKeys(env, { email, githubId }, previous = false) {
  const keys = [];
  if (email) {
    keys.push(`admin_deleted:${await sha256Hex(
      `admin-deleted-email:${auditPepper(env, previous)}:${canonicalEmail(email)}`,
    )}`);
  }
  if (githubId) {
    keys.push(`admin_deleted:${await sha256Hex(
      `admin-deleted-github:${auditPepper(env, previous)}:${githubId}`,
    )}`);
  }
  return keys;
}

async function assertNotAdminDeleted(env, identity) {
  const keySets = [await adminDeletedKeys(env, identity)];
  if (auditPepper(env, true) && auditPepper(env, true) !== auditPepper(env)) {
    keySets.push(await adminDeletedKeys(env, identity, true));
  }
  for (const keys of keySets) {
    for (const key of keys) {
      const row = await env.DB.prepare(
        "SELECT key FROM rate_limits WHERE key = ? AND window_start > ? LIMIT 1",
      ).bind(key, Date.now()).first().catch(() => null);
      if (row) {
        throw new ApiError(
          403, "该账号已被管理员停用，如有疑问请联系管理员",
          "authentication_error", "account_disabled",
        );
      }
    }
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
    isMissingTableError(error, "account_bind_audit") ||
    isMissingColumnError(error, "confirm_nonce")
  );
}

async function getAccountById(env, accountId) {
  if (!accountId) return null;
  return env.DB.prepare("SELECT * FROM accounts WHERE id = ?")
    .bind(accountId)
    .first();
}

// 按规范化邮箱查号；存量未回填行（email_canonical IS NULL）按原始邮箱兜底，
// 回填完成后唯一索引保证一个规范化邮箱至多一个账号。
async function getAccountByCanonicalEmail(env, canonical) {
  if (!canonical) return null;
  return env.DB.prepare(
    `SELECT * FROM accounts
      WHERE email_canonical = ?
         OR (email_canonical IS NULL AND email = ?)
      LIMIT 1`,
  )
    .bind(canonical, canonical)
    .first();
}

function usageTodayView(usage) {
  return { count: usage.count, tokens: usage.tokens };
}

// 合并后今日用量预览：两账号相加不封顶（封顶会把超额/次日债务洗掉，
// 合并后超限只是当日不能再发，预扣守卫自然拦截）。
function mergedUsagePreview(env, initiatorUsage, otherUsage, settings) {
  const limit = dailyLimit(env, settings);
  const tokenLimit = dailyTokenLimit(env, settings);
  const rawCount = initiatorUsage.count + (otherUsage ? otherUsage.count : 0);
  const rawTokens =
    initiatorUsage.tokens + (otherUsage ? otherUsage.tokens : 0);
  return {
    count: rawCount,
    tokens: rawTokens,
    daily_limit: limit,
    daily_token_limit: tokenLimit,
    capped: false,
    over_limit: rawCount > limit || rawTokens > tokenLimit,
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

// 合并预览：两账号资料与今日用量、合并后用量（相加不封顶）、保留方向选项。
// keep_options 每项给出选它时合并后邮箱与是否新发令牌（保留对方账号时
// 当前令牌随被合并账号撤销，确认响应会带新令牌，App 必须替换保存）。
function buildBindPreview(env, { kind, initiator, other, initiatorUsage, otherUsage, target, settings }) {
  const targetEmail = kind === "email" ? target.email : null;
  const targetGithubId = kind === "github" ? target.github_id : null;
  const keepCandidates = other ? [initiator, other] : [initiator];
  const initiatorCanonical = initiator.email
    ? canonicalEmail(initiator.email)
    : null;
  const emailConflict = Boolean(
    other &&
      initiatorCanonical &&
      other.email &&
      initiatorCanonical !== canonicalEmail(other.email),
  ) || Boolean(
    kind === "github" &&
      initiatorCanonical &&
      target.verified_email &&
      target.verified_email !== initiatorCanonical &&
      !(target.verified_emails || []).includes(initiatorCanonical),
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
    merged_usage_today: mergedUsagePreview(env, initiatorUsage, otherUsage, settings),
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

// 落待确认单：作废旧单与插入新单同一 batch 原子执行；作废范围覆盖发起/对方
// 两账号任一角色（initiator 或 other）的 pending 单，防过期预览在合并后仍被确认。
async function createBindRequest(env, { initiator, kind, targetGithubId, targetEmail, other, targetDisplayName, targetAvatarUrl }) {
  await cleanupBindRequests(env);
  const now = Date.now();
  const bindId = crypto.randomUUID();
  const expiresAt = now + BIND_REQUEST_TTL_MS;
  const involved = other ? [initiator.id, other.id] : [initiator.id];
  const placeholders = involved.map(() => "?").join(", ");
  try {
    const cancelOld = env.DB.prepare(
      `UPDATE bind_requests
          SET status = 'cancelled', target_email = NULL, target_avatar_url = NULL
        WHERE status = 'pending'
          AND (initiator_account_id IN (${placeholders})
               OR other_account_id IN (${placeholders}))`,
    ).bind(...involved, ...involved);
    const insertNew = env.DB.prepare(
      `INSERT INTO bind_requests
         (id, initiator_account_id, kind, target_github_id, target_email,
          other_account_id, target_display_name, target_avatar_url,
          status, created_at, expires_at, confirmed_at, keep_account_id,
          confirm_nonce)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?, NULL, NULL, NULL)`,
    ).bind(
      bindId,
      initiator.id,
      kind,
      targetGithubId || null,
      targetEmail ? canonicalEmail(targetEmail) : null,
      other ? other.id : null,
      targetDisplayName || null,
      sanitizeAvatarUrl(targetAvatarUrl),
      now,
      expiresAt,
    );
    if (typeof env.DB.batch === "function") {
      await env.DB.batch([cancelOld, insertNew]);
    } else {
      await cancelOld.run();
      await insertNew.run();
    }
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
async function fetchGithubVerifiedEmailInfo(env, githubToken) {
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
    const { text, truncated } = await readResponseTextBounded(
      response, 256 * 1024, 15_000,
    );
    let emails = null;
    try {
      emails = truncated ? null : JSON.parse(text);
    } catch {
      emails = null;
    }
    if (!Array.isArray(emails)) return empty;
    const verified = emails.filter(
      (item) =>
        item && item.verified === true && isValidEmail(normalizeEmail(item.email)),
    );
    // 一次性域名已验证邮箱不作账号邮箱（发码会被拒，绑了也登不进）。
    const normalized = [
      ...new Set(
        verified
          .map((item) => canonicalEmail(item.email))
          .filter((email) => !isDisposableEmail(env, email)),
      ),
    ];
    const primary = verified.find((item) => item.primary);
    const primaryCanonical = primary ? canonicalEmail(primary.email) : null;
    return {
      emails: normalized,
      // 主邮箱若是一次性域名（已被 normalized 过滤）绝不能当账号邮箱：
      // 发码会被拒、绑了也登不进；退到其他已验证非一次性邮箱。
      primaryEmail:
        primaryCanonical && normalized.includes(primaryCanonical)
          ? primaryCanonical
          : normalized[0] || null,
    };
  } catch {
    return empty;
  }
}

// GitHub 令牌 scope / audience 复核（能查则查，配置后 fail-closed）：
// - scope：/user 响应头 X-OAuth-Scopes 对 classic PAT / OAuth token 可见；
//   配置 GITHUB_TOKEN_ALLOWED_SCOPES（逗号分隔）后，令牌 scope 必须是
//   清单子集（如只允许 read:user,user:email）。GitHub App user token /
//   fine-grained PAT 该头为空/缺失，无法据此判断，不拦截（见 README）。
// - audience（默认强制）：必须配置 GITHUB_OAUTH_CLIENT_ID +
//   GITHUB_OAUTH_CLIENT_SECRET（secret），调 GitHub check-a-token 接口
//   确认令牌确由本应用签发，防其他应用签发的同用户令牌登录网关。
//   任一缺失直接 503 fail-closed，绝不静默放行；REQUIRE_GITHUB_AUDIENCE
//   旧开关不再能关闭校验（保留仅为兼容存量配置，值不影响判定）。
//   部署前运营必须先 wrangler secret put GITHUB_OAUTH_CLIENT_SECRET，
//   否则 GitHub 登录明确报未配置（邮箱登录不受影响）。
async function verifyGithubTokenPolicy(env, githubToken, headers) {
  // 只接受 OAuth/App user token（gho_/ghu_ 或无前缀旧 OAuth token）：
  // classic PAT（ghp_）、fine-grained PAT（github_pat_）、server-to-server
  // （ghs_）与 refresh token（ghr_）一律拒绝，防任意高权限令牌被拿来登录。
  if (/^(ghp_|github_pat_|ghs_|ghr_)/.test(githubToken)) {
    throw new ApiError(
      401,
      "请通过 App 内 GitHub 授权登录，不要使用个人访问令牌",
      "authentication_error",
      "github_token_type_not_allowed",
    );
  }
  // 未配置清单时默认只允许只读身份 scope，与 wrangler.toml 的
  // GITHUB_TOKEN_ALLOWED_SCOPES 一致（X-OAuth-Scopes 可见时校验；
  // GitHub App token 该头为空不拦截，audience 仍靠配置 client 校验）。
  // App 设备码流不申请 scope；"user"（含写资料/邮箱）与
  // "offline_access" 不是只读身份权限，一律不在默认清单内。
  const configuredScopes = parseCsvEnv(env.GITHUB_TOKEN_ALLOWED_SCOPES);
  const allowedScopes = configuredScopes.length
    ? configuredScopes
    : ["read:user", "user:email"];
  if (headers) {
    const rawScopes = headers.get("x-oauth-scopes");
    if (rawScopes) {
      const scopes = rawScopes
        .split(",")
        .map((item) => item.trim().toLowerCase())
        .filter(Boolean);
      if (scopes.some((scope) => !allowedScopes.includes(scope))) {
        throw new ApiError(
          401,
          "GitHub 令牌权限范围不符合要求，请重新授权登录",
          "authentication_error",
          "github_token_scope_not_allowed",
        );
      }
    }
  }
  const clientId =
    typeof env.GITHUB_OAUTH_CLIENT_ID === "string"
      ? env.GITHUB_OAUTH_CLIENT_ID.trim()
      : "";
  const clientSecret =
    typeof env.GITHUB_OAUTH_CLIENT_SECRET === "string"
      ? env.GITHUB_OAUTH_CLIENT_SECRET
      : "";
  if (!clientId || !clientSecret) {
    // 默认强制：配置不齐全明确拒绝 GitHub 登录（fail-closed），不静默
    // 放行其他应用签发的令牌。/health 同步标示未就绪，部署前先配
    // secret 并自己登录一次确认 check-a-token 不误杀。
    throw new ApiError(
      503,
      "GitHub 登录校验未配置，请联系管理员或改用邮箱登录",
      "api_error",
      "github_audience_not_configured",
    );
  }
  let response;
  try {
    response = await fetchWithTimeout(
      `https://api.github.com/applications/${encodeURIComponent(clientId)}/token`,
      {
        method: "POST",
        headers: {
          Authorization: `Basic ${btoa(`${clientId}:${clientSecret}`)}`,
          Accept: "application/vnd.github+json",
          "Content-Type": "application/json",
          "User-Agent": "huli-gateway",
        },
        body: JSON.stringify({ access_token: githubToken }),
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
  if (response.status === 404 || response.status === 422) {
    throw new ApiError(
      401,
      "GitHub 令牌不是为本应用签发的，请重新登录",
      "authentication_error",
      "github_token_audience_mismatch",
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
  const { text: infoText, truncated: infoTruncated } =
    await readResponseTextBounded(response, 256 * 1024, 15_000);
  let info = null;
  try {
    info = infoTruncated ? null : JSON.parse(infoText);
  } catch {
    info = null;
  }
  const appClientId =
    info && info.app && typeof info.app.client_id === "string"
      ? info.app.client_id
      : null;
  // 响应缺 app.client_id 也按不匹配处理：无法证明令牌由本应用签发时
  // fail-closed，不因字段缺失放行。
  if (appClientId !== clientId) {
    throw new ApiError(
      401,
      "GitHub 令牌不是为本应用签发的，请重新登录",
      "authentication_error",
      "github_token_audience_mismatch",
    );
  }
}

// 用 GitHub 令牌换 GitHub 用户信息（登录与绑定共用）；失败抛明确错误码。
async function fetchGithubUser(env, githubToken) {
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
  // 403 多为 GitHub 限流/滥用拦截而非令牌无效：按可重试的 502 处理，
  // 客户端会退避重试，不要误导用户重新授权。仅 401 判令牌无效。
  if (
    !response.ok && response.status !== 401 &&
    (response.status === 403 || response.status === 429 ||
      response.headers.get("x-ratelimit-remaining") === "0" ||
      response.headers.get("retry-after"))
  ) {
    {
      throw new ApiError(
        502,
        "GitHub 验证服务繁忙，请稍后重试",
        "api_error",
        "github_unavailable",
      );
    }
  }
  if (response.status === 401) {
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
  const { text: userText, truncated: userTruncated } =
    await readResponseTextBounded(response, 256 * 1024, 15_000);
  let user = null;
  try {
    user = userTruncated ? null : JSON.parse(userText);
  } catch {
    user = null;
  }
  if (!user || !Number.isFinite(Number(user.id))) {
    throw new ApiError(
      502,
      "GitHub 返回的用户信息异常，请稍后重试",
      "api_error",
      "github_unavailable",
    );
  }
  await verifyGithubTokenPolicy(env, githubToken, response.headers);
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

  // 用户信息与已验证邮箱并行回源 GitHub：串行时两次慢请求叠加，
  // 容易超过客户端读超时，表现为填完授权码等一会报网络不稳定。
  const [user, verifiedInfo] = await Promise.all([
    fetchGithubUser(env, githubToken),
    fetchGithubVerifiedEmailInfo(env, githubToken),
  ]);
  const githubId = Number(user.id);
  // 邮箱只取 verified 的；user.email（公开资料）一律不用。
  const displayName = sanitizeDisplayName(user.name) || sanitizeDisplayName(user.login) || "huli 用户";
  const avatarUrl = sanitizeAvatarUrl(user.avatar_url);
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
      `SELECT id, email, email_canonical FROM accounts
        WHERE email_canonical IN (${placeholders})
           OR (email_canonical IS NULL AND email IN (${placeholders}))`,
    )
      .bind(...verifiedInfo.emails, ...verifiedInfo.emails)
      .all();
    const owners = new Map(
      (results || []).map((row) => [
        row.email_canonical || canonicalEmail(row.email),
        row.id,
      ]),
    );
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

  let isNewAccount = false;
  if (account) {
    // 只补缺失资料：已有昵称/头像/邮箱保留（合并后保留账号的资料优先，
    // 普通登录不覆盖）；邮箱仅在本账号为空且已验证邮箱未被占用时填入，
    // 已有邮箱与 GitHub 已验证邮箱不同也不改绑。
    const nextDisplayName = account.display_name || displayName;
    // 存量污染头像不保留：白名单外一律用本次 GitHub 头像（或清空）。
    const nextAvatarUrl = sanitizeAvatarUrl(account.avatar_url) || avatarUrl;
    const nextEmail = account.email || freeVerifiedEmail || null;
    let appliedEmail = nextEmail;
    try {
      await env.DB.prepare(
        `UPDATE accounts
            SET email = ?, email_canonical = ?, display_name = ?,
                avatar_url = ?, updated_at = ?
          WHERE id = ?`,
      )
        .bind(
          nextEmail,
          nextEmail ? canonicalEmail(nextEmail) : null,
          nextDisplayName, nextAvatarUrl, now, account.id,
        )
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
    await assertNotAdminDeleted(env, {
      email: freeVerifiedEmail, githubId,
    });
    const registration = await enforceRegistrationLimit(env, ctx, request);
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
        `INSERT INTO accounts (id, github_id, email, email_canonical, display_name, avatar_url, provider, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, 'github', ?, ?)`,
      )
        .bind(
          account.id,
          account.github_id,
          account.email,
          account.email ? canonicalEmail(account.email) : null,
          account.display_name,
          account.avatar_url,
          now,
          now,
        )
        .run();
      isNewAccount = true;
    } catch (error) {
      if (!isUniqueConstraintError(error)) {
        // 建号失败：退还注册额度（per-IP + 全站），不白烧。
        await registration.release();
        throw error;
      }
      // 并发首登撞唯一约束：先回查 github_id 已建账号；
      // 若只是邮箱刚被占用，改以空邮箱建号（冲突走 bind_hint 提示绑定）。
      const existing = await env.DB.prepare(
        "SELECT * FROM accounts WHERE github_id = ?",
      )
        .bind(githubId)
        .first();
      if (existing) {
        // 实际是已有账号（并发首登另一请求已建号）：退还注册额度。
        await registration.release();
        account = existing;
      } else if (account.email) {
        if (!conflictEmail) conflictEmail = account.email;
        account = { ...account, id: crypto.randomUUID(), email: null };
        try {
          await env.DB.prepare(
            `INSERT INTO accounts (id, github_id, email, email_canonical, display_name, avatar_url, provider, created_at, updated_at)
             VALUES (?, ?, NULL, NULL, ?, ?, 'github', ?, ?)`,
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
          isNewAccount = true;
        } catch (retryError) {
          await registration.release();
          throw retryError;
        }
      } else {
        await registration.release();
        throw new ApiError(
          409,
          "账号创建冲突，请重试登录",
          "invalid_request_error",
          "account_conflict",
        );
      }
    }
  }

  if (account.email) {
    await consumeReleasedEmailUsage(env, account.id, account.email);
  }
  const session = await issueToken(env, account, { isNewAccount });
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

  const [user, verifiedInfo] = await Promise.all([
    fetchGithubUser(env, githubToken),
    fetchGithubVerifiedEmailInfo(env, githubToken),
  ]);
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

  const other = await env.DB.prepare(
    "SELECT * FROM accounts WHERE github_id = ?",
  )
    .bind(githubId)
    .first();
  const { day } = beijingDay();
  const initiatorUsage = await getUsageToday(env, primary.id, day);
  const otherUsage = other ? await getUsageToday(env, other.id, day) : null;
  const targetDisplayName = sanitizeDisplayName(user.name) || sanitizeDisplayName(user.login);
  const targetAvatarUrl = sanitizeAvatarUrl(user.avatar_url);
  const preview = buildBindPreview(env, {
    kind: "github",
    initiator: primary,
    other: other || null,
    initiatorUsage,
    otherUsage,
    settings: (await loadAdminSettings(env)).values,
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

// 绑定邮箱冲突检查（只在验码通过后执行，防验码前 409/200 枚举邮箱是否
// 已注册/绑 GitHub；发码阶段一律按正常流程发码，不泄露目标账号状态）：
// - 目标邮箱已有账号且两账号绑了不同 GitHub：合并会丢一个 GitHub，拒绝；
// - 目标邮箱无账号但当前账号已有不同邮箱：属换绑邮箱，拒绝（不提供换绑）；
// - 目标邮箱已有账号（邮箱冲突）：允许发起，预览里由用户选保留方向。
async function checkBindEmailConflicts(env, primary, email) {
  const canonical = canonicalEmail(email);
  const other = await getAccountByCanonicalEmail(env, canonical);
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
  if (!other && primary.email && canonicalEmail(primary.email) !== canonical) {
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
// 与登录发码共用验证码池与小时/IP/全站限流，60 秒冷却按 purpose
// 分开（登录码不冒充绑邮箱码已发送）；已登录态本身是第一重身份证明，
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
  assertEmailAllowed(env, email);
  const canonical = canonicalEmail(email);
  if (primary.email && canonicalEmail(primary.email) === canonical) {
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
  // 不做冲突预检：响应与目标邮箱是否已注册无关，防枚举预言机。
  await enforceRateLimit(
    env, ctx, "bind_email_account_hour", primary.id, 10, HOUR_MS,
    {
      status: 429,
      message: "绑定尝试过于频繁，请稍后再试",
      type: "rate_limit_error",
      code: "auth_rate_limited",
    },
  );
  return jsonResponse(
    await sendEmailCode(env, ctx, request, email, canonical, "bind"),
  );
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
  assertEmailAllowed(env, email);
  const canonical = canonicalEmail(email);
  if (primary.email && canonicalEmail(primary.email) === canonical) {
    return alreadyBoundResponse(primary);
  }
  // 冲突检查移到验码后：验码前不泄露目标邮箱注册/绑定状态（防枚举）。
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

  await verifyAndConsumeEmailCode(
    env, canonical, code, null, "bind", body.request_id,
  );

  // 验码后才查对方账号与冲突（并发下可能刚被创建/合并），以最新状态生成预览。
  const other = await checkBindEmailConflicts(env, primary, canonical);
  const { day } = beijingDay();
  const initiatorUsage = await getUsageToday(env, primary.id, day);
  const otherUsage = other ? await getUsageToday(env, other.id, day) : null;
  const preview = buildBindPreview(env, {
    kind: "email",
    initiator: primary,
    other,
    initiatorUsage,
    otherUsage,
    settings: (await loadAdminSettings(env)).values,
    target: { email: canonical },
  });
  const { bindId, expiresAt } = await createBindRequest(env, {
    initiator: primary,
    kind: "email",
    targetEmail: canonical,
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
// batch 事务内完成：抢占待确认单、用量相加不封顶、撤销并删除被合并账号
// 令牌与账号、保留账号写入最终 github_id/邮箱、写审计表。batch 内每条
// 合并语句都以「待确认单已被本次确认抢占」为守卫，抢占失败（已确认/
// 已取消/过期/账号状态变化）时整批无副作用。保留对方账号时当前令牌随
// 被合并账号撤销，响应带新令牌；保留发起账号时当前令牌继续有效。
async function handleBindConfirm(request, env, ctx) {
  const { account: initiator, tokenId } = await requireAccount(request, env, ctx);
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
  await cleanupBindRequests(env);
  // 二次证明（REQUIRE_BIND_CONFIRM_REPROOF=true 时强制）：确认合并/删号
  // 前必须重新证明目标身份（kind=github 带 github_token 且须与待确认单
  // 一致；kind=email 带目标邮箱新验证码）。当前 App 确认请求只带
  // bind_id/keep_account_id，App 支持传 reproof 前不要打开此开关，
  // 否则确认会被拦。默认关时若请求带了 reproof 也照样校验。
  const reproofRequired =
    parseEnvBool(env, "REQUIRE_BIND_CONFIRM_REPROOF", false) === true;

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
      `UPDATE bind_requests
          SET status = 'expired', target_email = NULL, target_avatar_url = NULL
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

  {
    const reproofToken =
      typeof body.github_token === "string" ? body.github_token.trim() : "";
    const reproofCode =
      typeof body.code === "string" ? body.code.trim() : "";
    if (bindRow.kind === "github" && (reproofRequired || reproofToken)) {
      if (!reproofToken) {
        throw new ApiError(
          403, "请重新验证 GitHub 身份后再确认绑定",
          "authentication_error", "bind_reproof_required",
        );
      }
      const reproofUser = await fetchGithubUser(env, reproofToken);
      if (Number(reproofUser.id) !== Number(bindRow.target_github_id)) {
        throw new ApiError(
          403, "GitHub 身份与待确认绑定不一致，请重新发起绑定",
          "authentication_error", "bind_reproof_mismatch",
        );
      }
    }
    if (bindRow.kind === "email" && (reproofRequired || reproofCode)) {
      if (!/^\d{6}$/.test(reproofCode) || !bindRow.target_email) {
        throw new ApiError(
          403, "请重新验证邮箱后再确认绑定",
          "authentication_error", "bind_reproof_required",
        );
      }
      await verifyAndConsumeEmailCode(
        env, canonicalEmail(bindRow.target_email), reproofCode, null, "bind",
      );
    }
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
    if (other && canonicalEmail(other.email || "") !== canonicalEmail(bindRow.target_email || "")) {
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
      const appeared = await getAccountByCanonicalEmail(
        env, canonicalEmail(bindRow.target_email || ""),
      );
      if (appeared) {
        throw new ApiError(
          409,
          "该邮箱已有账号，请重新发起绑定确认合并",
          "invalid_request_error",
          "bind_conflict",
        );
      }
      if (initiator.email && canonicalEmail(initiator.email) !== canonicalEmail(bindRow.target_email || "")) {
        throw new ApiError(
          409,
          "当前账号已绑定其他邮箱，不能换绑",
          "invalid_request_error",
          "email_already_bound",
        );
      }
    }
  }

  // 确认时复核当前令牌仍有效（requireAccount 之后可能被退出登录/新登录
  // 撤销或过期）：batch 抢占语句内还有同一守卫，防复核后竞态撤销。
  const tokenRow = await env.DB.prepare(
    `SELECT id FROM tokens
      WHERE id = ? AND account_id = ? AND revoked_at IS NULL AND expires_at > ?`,
  )
    .bind(tokenId, initiator.id, now)
    .first()
    .catch(() => null);
  if (!tokenRow) {
    throw new ApiError(
      401,
      "未登录或登录已失效，请重新登录",
      "authentication_error",
      "invalid_token",
    );
  }
  // 任一账号有在途对话时拒绝合并：被合并账号的预扣结算落在已删除账号
  // 上会丢失（多预扣不退/超额不扣），且其令牌撤销会打断流式响应。
  // 等对话结束（槽位释放/过期）后在有效期内重新确认即可；batch 抢占
  // 语句内有同一 NOT EXISTS 守卫防复核后新对话抢占。
  const involvedForFlight = other ? [initiator.id, other.id] : [initiator.id];
  const inFlight = await env.DB.prepare(
    `SELECT id FROM chat_in_flight
      WHERE account_id IN (${involvedForFlight.map(() => "?").join(", ")})
        AND expires_at > ?
      LIMIT 1`,
  )
    .bind(...involvedForFlight, now)
    .first()
    .catch(() => null);
  if (inFlight) {
    throw new ApiError(
      409,
      "有对话正在进行，请等对话完成后再确认绑定",
      "invalid_request_error",
      "bind_in_flight_chat",
    );
  }

  // 合并不得洗掉停用：任一账号被停用直接拒绝（发起账号停用已在鉴权
  // 拦截，这里主要拦对方账号），避免保留未停用账号绕过停用、或保留
  // 停用账号时合并已提交却在签发令牌时报错。单独额度/备注在 batch
  // 内迁移到保留账号（保留账号已有值优先），被合并行删除不留孤儿。
  const adminState = await loadAdminSettings(env);
  const survivorAdmin = await getAccountAdmin(env, survivor.id, adminState);
  const mergedAdmin = merged
    ? await getAccountAdmin(env, merged.id, adminState)
    : null;
  if ((survivorAdmin && survivorAdmin.disabled) ||
      (mergedAdmin && mergedAdmin.disabled)) {
    throw new ApiError(
      403, "涉及的账号已被管理员停用，不能合并，如有疑问请联系管理员",
      "authentication_error", "account_disabled",
    );
  }

  const finalGithubId = resultingGithubId(
    initiator,
    other,
    bindRow.kind === "github" ? Number(bindRow.target_github_id) : null,
  );
  const finalEmailRaw = resultingEmail(
    survivor,
    merged,
    bindRow.kind === "email" ? bindRow.target_email : null,
  );
  const finalEmail = finalEmailRaw ? canonicalEmail(finalEmailRaw) : null;
  // 资料保留 survivor 优先（本地头像优先由 App 侧保证，服务端不拿对方/
  // GitHub 头像覆盖保留账号已有头像），缺失时才用对方或 GitHub 资料补。
  const finalDisplayName =
    survivor.display_name ||
    (merged ? merged.display_name : null) ||
    bindRow.target_display_name ||
    null;
  const finalAvatarUrl =
    sanitizeAvatarUrl(survivor.avatar_url) ||
    sanitizeAvatarUrl(merged ? merged.avatar_url : null) ||
    sanitizeAvatarUrl(bindRow.target_avatar_url);

  const { day, resetAtMs } = beijingDay();
  const initiatorUsage = await getUsageToday(env, initiator.id, day);
  const otherUsage = other ? await getUsageToday(env, other.id, day) : null;
  const releasedEmail =
    merged && merged.email && canonicalEmail(merged.email) !== finalEmail
      ? canonicalEmail(merged.email)
      : null;
  const releasedKeys = releasedEmail
    ? await releasedEmailKeys(env, releasedEmail)
    : null;
  // 审计目标邮箱哈希混入 pepper（EMAIL_CODE_PEPPER / AUDIT_HASH_PEPPER），
  // 库泄露时不能用无盐 SHA-256 字典反查邮箱；pepper 未配置时 health 会标示。
  const targetEmailHash = bindRow.target_email
    ? await sha256Hex(
        `bind-target-email:${auditPepper(env)}:${canonicalEmail(bindRow.target_email)}`,
      )
    : null;
  // 本次确认的随机 nonce 守卫：同毫秒并发双确认只有一个 nonce 能抢占成功，
  // 落败批次的守卫（confirm_nonce = 本次 nonce）恒假，整批无副作用。
  const confirmNonce = crypto.randomUUID();
  const limit = dailyLimit(env, adminState.values);
  const tokenLimit = dailyTokenLimit(env, adminState.values);

  const buildBatch = () => {
    // 抢占守卫：待确认单仍 pending 未过期，且两账号 github_id/邮箱与
    // 确认时复核的一致（无对方账号时目标身份仍无人占用）。
    const otherGuard = other
      ? "AND EXISTS (SELECT 1 FROM accounts WHERE id = ? AND github_id IS ? AND email IS ?)"
      : bindRow.kind === "github"
        ? "AND NOT EXISTS (SELECT 1 FROM accounts WHERE github_id = ?)"
        : `AND NOT EXISTS (SELECT 1 FROM accounts
                            WHERE email_canonical = ?
                               OR (email_canonical IS NULL AND email = ?))`;
    const flightIds = other ? [initiator.id, other.id] : [initiator.id];
    const flightGuard =
      `AND NOT EXISTS (SELECT 1 FROM chat_in_flight
                        WHERE account_id IN (${flightIds.map(() => "?").join(", ")})
                          AND expires_at > ?)`;
    const claimBinds = [
      ...(other
        ? [now, keepId, confirmNonce, bindId, initiator.id, now,
           initiator.id, initiator.github_id || null, initiator.email || null,
           other.id, other.github_id || null, other.email || null]
        : bindRow.kind === "github"
          ? [now, keepId, confirmNonce, bindId, initiator.id, now,
             initiator.id, initiator.github_id || null, initiator.email || null,
             Number(bindRow.target_github_id)]
          : [now, keepId, confirmNonce, bindId, initiator.id, now,
             initiator.id, initiator.github_id || null, initiator.email || null,
             canonicalEmail(bindRow.target_email || ""),
             canonicalEmail(bindRow.target_email || "")]),
      // 令牌复核守卫 + 在途对话守卫的绑定参数（与下方 SQL 顺序一致）。
      tokenId, initiator.id, now,
      ...flightIds, now,
      // 停用守卫参数：batch 内复核，管理员刚停用也洗不掉。
      ...(adminState.ready ? flightIds : []),
    ];
    const disabledGuard = adminState.ready
      ? `AND NOT EXISTS (SELECT 1 FROM account_admin
                          WHERE account_id IN (${flightIds.map(() => "?").join(", ")})
                            AND disabled = 1)`
      : "";
    const claim = env.DB.prepare(
      `UPDATE bind_requests
          SET status = 'confirmed', confirmed_at = ?, keep_account_id = ?,
              confirm_nonce = ?
        WHERE id = ? AND initiator_account_id = ?
          AND status = 'pending' AND expires_at > ?
          AND EXISTS (SELECT 1 FROM accounts
                       WHERE id = ? AND github_id IS ? AND email IS ?)
          ${otherGuard}
          AND EXISTS (SELECT 1 FROM tokens
                       WHERE id = ? AND account_id = ?
                         AND revoked_at IS NULL AND expires_at > ?)
          ${flightGuard}
          ${disabledGuard}`,
    ).bind(...claimBinds);
    // 后续语句守卫：只在本次确认（随机 nonce）抢占成功时执行。
    const guard =
      "EXISTS (SELECT 1 FROM bind_requests WHERE id = ? AND status = 'confirmed' AND confirm_nonce = ?)";
    const statements = [claim];
    if (merged) {
      // 用量按天相加不封顶：今日超额与次日结算债务都完整并入保留账号，
      // 不能靠合并把债务洗掉（超限时预扣守卫自然拦截当日请求）。
      statements.push(
        env.DB.prepare(
          `INSERT INTO usage_daily (account_id, day, count, tokens, updated_at)
           SELECT ?, day, count, tokens, ? FROM usage_daily
            WHERE account_id = ? AND ${guard}
           ON CONFLICT(account_id, day) DO UPDATE
              SET count = count + excluded.count,
                  tokens = tokens + excluded.tokens,
                  updated_at = excluded.updated_at`,
        ).bind(survivor.id, now, merged.id, bindId, confirmNonce),
        // 释放邮箱墓碑：被合并账号今日及未来各日用量（tokens+请求数，
        // 含逐日摊入的结算债务）留痕，该邮箱再注册时种回新账号，防
        // 合并释放邮箱回收额度。window_start 为对应日北京时间零点。
        // 必须在下方 DELETE usage_daily 之前执行（batch 内顺序执行）。
        ...(releasedKeys
          ? [
              [releasedKeys.tokens, "tokens"],
              [releasedKeys.count, "count"],
            ].map(([key, column]) =>
              env.DB.prepare(
                `INSERT INTO rate_limits (key, window_start, count, updated_at)
                 SELECT ?, CAST(strftime('%s', day) AS INTEGER) * 1000 - 28800000,
                        ${column}, ? FROM usage_daily
                  WHERE account_id = ? AND day >= ? AND ${guard}
                 ON CONFLICT(key, window_start) DO UPDATE
                    SET count = count + excluded.count,
                        updated_at = excluded.updated_at`,
              ).bind(key, now, merged.id, day, bindId, confirmNonce),
            )
          : []),
        env.DB.prepare(
          `DELETE FROM usage_daily WHERE account_id = ? AND ${guard}`,
        ).bind(merged.id, bindId, confirmNonce),
        // 撤销被合并账号全部令牌后删除其令牌与账号行，释放唯一约束。
        env.DB.prepare(
          `UPDATE tokens SET revoked_at = ?
            WHERE account_id = ? AND revoked_at IS NULL AND ${guard}`,
        ).bind(now, merged.id, bindId, confirmNonce),
        env.DB.prepare(
          `DELETE FROM tokens WHERE account_id = ? AND ${guard}`,
        ).bind(merged.id, bindId, confirmNonce),
        env.DB.prepare(
          `DELETE FROM accounts WHERE id = ? AND ${guard}`,
        ).bind(merged.id, bindId, confirmNonce),
        // 被合并账号在途对话槽位一并清掉，防结算落到已删账号后槽位残留。
        env.DB.prepare(
          `DELETE FROM chat_in_flight WHERE account_id = ? AND ${guard}`,
        ).bind(merged.id, bindId, confirmNonce),
        // 后台单独额度/备注迁移到保留账号（保留账号已有值优先），
        // 被合并行删除，不留孤儿；后台表未迁移时跳过。
        ...(adminState.ready && mergedAdmin
          ? [
              env.DB.prepare(
                `INSERT INTO account_admin
                   (account_id, disabled, request_limit, token_limit, note, updated_at)
                 SELECT ?, 0, ?, ?, ?, ? WHERE ${guard}
                 ON CONFLICT(account_id) DO UPDATE SET
                   request_limit = COALESCE(account_admin.request_limit, excluded.request_limit),
                   token_limit = COALESCE(account_admin.token_limit, excluded.token_limit),
                   note = CASE WHEN account_admin.note <> '' THEN account_admin.note ELSE excluded.note END,
                   updated_at = excluded.updated_at`,
              ).bind(
                survivor.id,
                mergedAdmin.request_limit,
                mergedAdmin.token_limit,
                mergedAdmin.note || "",
                now, bindId, confirmNonce,
              ),
              env.DB.prepare(
                `DELETE FROM account_admin WHERE account_id = ? AND ${guard}`,
              ).bind(merged.id, bindId, confirmNonce),
            ]
          : adminState.ready
            ? [
                env.DB.prepare(
                  `DELETE FROM account_admin WHERE account_id = ? AND ${guard}`,
                ).bind(merged.id, bindId, confirmNonce),
              ]
            : []),
      );
    }
    const involvedIds = [
      ...new Set(
        [initiator.id, other ? other.id : null, survivor.id,
         merged ? merged.id : null].filter(Boolean),
      ),
    ];
    const involvedPlaceholders = involvedIds.map(() => "?").join(", ");
    statements.push(
      // 作废涉及两账号任一角色的其他待确认单，防旧预览再被确认；
      // 同时清空其目标邮箱明文。
      env.DB.prepare(
        `UPDATE bind_requests
            SET status = 'cancelled', target_email = NULL,
                target_avatar_url = NULL
          WHERE id <> ? AND status = 'pending'
            AND (initiator_account_id IN (${involvedPlaceholders})
                 OR other_account_id IN (${involvedPlaceholders}))
            AND ${guard}`,
      ).bind(bindId, ...involvedIds, ...involvedIds, bindId, confirmNonce),
      env.DB.prepare(
        `UPDATE accounts
            SET github_id = ?, email = ?, email_canonical = ?,
                display_name = ?, avatar_url = ?, updated_at = ?
          WHERE id = ? AND ${guard}`,
      ).bind(
        finalGithubId, finalEmail, finalEmail, finalDisplayName,
        finalAvatarUrl, now, survivor.id, bindId, confirmNonce,
      ),
      // 审计：谁发起、保留谁、合并谁、目标身份、两账号与合并后今日用量、
      // 时间；不记令牌/验证码，目标邮箱只记加 pepper 哈希。合并后用量取
      // batch 内合并完成后的 usage_daily 实值，不用确认前快照。bind_id 唯一防重记。
      env.DB.prepare(
        `INSERT INTO account_bind_audit
           (id, bind_id, kind, initiator_account_id, survivor_account_id,
            merged_account_id, target_github_id, target_email_hash,
            initiator_count, initiator_tokens, other_count, other_tokens,
            merged_count, merged_tokens, created_at)
         SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                COALESCE((SELECT count FROM usage_daily
                           WHERE account_id = ? AND day = ?), 0),
                COALESCE((SELECT tokens FROM usage_daily
                           WHERE account_id = ? AND day = ?), 0),
                ?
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
        survivor.id, day, survivor.id, day, now,
        bindId, confirmNonce,
        survivor.id, finalGithubId, finalEmail,
      ),
      // 确认完成后清空本单目标邮箱/头像明文，审计只留哈希。
      env.DB.prepare(
        `UPDATE bind_requests
            SET target_email = NULL, target_avatar_url = NULL
          WHERE id = ? AND confirm_nonce = ?`,
      ).bind(bindId, confirmNonce),
    );
    return statements;
  };
  let results;
  try {
    results = await env.DB.batch(buildBatch());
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
    throw error;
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
  if (finalEmail) await consumeReleasedEmailUsage(env, survivor.id, finalEmail);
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
  await enforceRateLimit(
    env, ctx, "bind_cancel_account_hour", initiator.id, 20, HOUR_MS,
    { status: 429, message: "绑定尝试过于频繁，请稍后再试", type: "rate_limit_error", code: "auth_rate_limited" },
  );
  await cleanupBindRequests(env);
  let result;
  try {
    result = await env.DB.prepare(
      `UPDATE bind_requests
          SET status = 'cancelled', target_email = NULL,
              target_avatar_url = NULL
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
// deliveryEmail 为投递地址（用户填写的原始邮箱），canonical 为身份地址：
// 限流、验证码行与哈希都按 canonical，+tag/点号变体共用同一冷却与验证码池。
async function sendEmailCode(env, ctx, request, deliveryEmail, canonical, purpose = "login") {
  const { values: adminSettings } = await loadAdminSettings(env);
  const email = canonical || canonicalEmail(deliveryEmail);
  // 只有 per-email 60 秒冷却用 email_code_cooldown：它表示该邮箱刚有
  // 同 purpose 验证码发出（或正在发出），App 据此按「已发送」处理
  // （发码响应丢失后自动重试撞冷却的场景）。冷却按 purpose 分开：
  // 登录码不能冒充绑邮箱码已发送（验证码本身也按 purpose 校验）；
  // 同邮箱小时上限、同 IP 上限与全站熔断仍共用且用
  // email_rate_limited，App 不得误报已发送——那些情况本次并未发码。
  const cooldownId = `${purpose}:${email}`;
  const cooldownError = {
    status: 429,
    message: "验证码已发送，请稍后再试",
    type: "rate_limit_error",
    code: "email_code_cooldown",
  };
  const rateError = {
    status: 429,
    message: "验证码发送过于频繁，请稍后再试",
    type: "rate_limit_error",
    code: "email_rate_limited",
  };
  // 扣取顺序：per-email 冷却/小时限额、per-IP 小时限额都通过后，最后
  // 才扣全站日额度。任一 per-* 校验失败都不烧全站额度（防单 IP/单邮箱
  // 垃圾请求耗尽全站发码额度 DoS 所有人）；后续校验失败时退还先前已扣
  // 的 per-* 额度，全站额度扣取失败也不让用户白等冷却。
  const ip = clientIp(request);
  const perClaims = [];
  let cooldownClaim = null;
  let globalClaim = null;
  let globalHourClaim = null;
  // 冷却只读预检必须排在全站预检之前：刚发出的码可能正好把全站额度
  // 打满，响应丢失后的重试若先撞全站 email_rate_limited，App 会误报
  // 发送失败；先认冷却才能按已发送处理。原子抢占仍在下面兜底并发。
  const cooldownPeek = await peekCooldown(
    env, "email_code_cooldown", cooldownId, EMAIL_RESEND_COOLDOWN_MS,
  );
  if (cooldownPeek.cooling) {
    throw new ApiError(
      cooldownError.status,
      cooldownError.message,
      cooldownError.type,
      cooldownError.code,
      { "Retry-After": String(cooldownPeek.retryAfterSec) },
    );
  }
  // 全站日/小时发码熔断只读预检：已满直接 429，不扣 per-* 再退还。
  if (
    (await peekRateLimitFull(
      env, "email_code_global_day", "global",
      emailCodeGlobalDailyLimit(env, adminSettings), DAY_MS,
    )) ||
    (await peekRateLimitFull(
      env, "email_code_global_hour", "global",
      emailCodeGlobalHourlyLimit(env, adminSettings), HOUR_MS,
    ))
  ) {
    throw new ApiError(
      429,
      "今日验证码发送过多，请明天再试或改用 GitHub 登录",
      "rate_limit_error",
      "email_rate_limited",
      { "Retry-After": "3600" },
    );
  }
  try {
    cooldownClaim = await enforceCooldown(
      env, ctx, "email_code_cooldown", cooldownId,
      EMAIL_RESEND_COOLDOWN_MS, cooldownError,
    );
    perClaims.push(cooldownClaim);
    perClaims.push(
      await enforceRateLimit(
        env, ctx, "email_code_hour", email,
        EMAIL_REQUEST_LIMIT_PER_HOUR, HOUR_MS, rateError,
      ),
    );
    if (ip) {
      perClaims.push(
        await enforceRateLimit(
          env, ctx, "email_code_ip_hour", ip,
          EMAIL_IP_LIMIT_PER_HOUR, HOUR_MS, rateError,
        ),
      );
    }
    globalHourClaim = await enforceRateLimit(
      env, ctx, "email_code_global_hour", "global",
      emailCodeGlobalHourlyLimit(env, adminSettings), HOUR_MS,
      {
        status: 429,
        message: "验证码发送过于频繁，请稍后再试或改用 GitHub 登录",
        type: "rate_limit_error",
        code: "email_rate_limited",
      },
    );
    globalClaim = await enforceRateLimit(
      env, ctx, "email_code_global_day", "global",
      emailCodeGlobalDailyLimit(env, adminSettings), DAY_MS,
      {
        status: 429,
        message: "今日验证码发送过多，请明天再试或改用 GitHub 登录",
        type: "rate_limit_error",
        code: "email_rate_limited",
      },
    );
  } catch (error) {
    for (const claim of perClaims) await releaseRateLimit(env, claim);
    await releaseRateLimit(env, globalHourClaim);
    throw error;
  }

  const now = Date.now();
  const code = randomEmailCode();
  const codeHash = await buildStoredEmailCodeHash(env, email, code, purpose);
  const codeId = crypto.randomUUID();
  // 新验证码发出后，同 purpose 旧验证码立即失效；另一 purpose 的未用
  // 码不受影响（登录码与绑邮箱码互不失效）。唯一部分索引
  // (email, purpose) 兜底保证每 purpose 同时只有一个有效码。
  await env.DB.prepare(
    `UPDATE email_codes SET consumed_at = ?
      WHERE email = ? AND purpose = ? AND consumed_at IS NULL`,
  )
    .bind(now, email, purpose)
    .run();
  try {
    await env.DB.prepare(
      `INSERT INTO email_codes (id, email, purpose, code_hash, request_ip, attempts, created_at, expires_at, consumed_at)
       VALUES (?, ?, ?, ?, ?, 0, ?, ?, NULL)`,
    )
      .bind(codeId, email, purpose, codeHash, ip ? `sha256:${await sha256Hex(`email-code-ip:${ip}`)}` : null, now, now + EMAIL_CODE_TTL_MS)
      .run();
  } catch (error) {
    // 码未落库/未发出：退还全站额度与冷却（冷却保留会让紧接着的重试
    // 撞 email_code_cooldown 被 App 误报已发送）；同邮箱小时/IP 上限
    // 保留，单邮箱每小时尝试次数仍封顶，防锤击。唯一索引冲突除外：
    // 并发下已有有效码落库，冷却语义成立，不退还。
    await releaseRateLimit(env, globalClaim);
    await releaseRateLimit(env, globalHourClaim);
    if (!isUniqueConstraintError(error)) {
      await releaseRateLimit(env, cooldownClaim);
    }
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
          to: deliveryEmail,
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
  if (mailResponse && mailResponse.body) {
    await mailResponse.body.cancel().catch(() => {});
  }
  if (!mailResponse || !mailResponse.ok) {
    await env.DB.prepare(
      "UPDATE email_codes SET consumed_at = ? WHERE id = ?",
    )
      .bind(Date.now(), codeId)
      .run()
      .catch(() => {});
    // 邮件未发出：退还全站发码额度与冷却（否则用户立刻重试会撞
    // email_code_cooldown 被 App 误报已发送，却根本没收到码）；同邮箱
    // 小时/IP 上限保留，邮件服务调用次数仍被小时上限封顶防锤击。
    await releaseRateLimit(env, globalClaim);
    await releaseRateLimit(env, globalHourClaim);
    await releaseRateLimit(env, cooldownClaim);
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
  assertEmailAllowed(env, email);
  if (!mailConfigured(env)) {
    throw new ApiError(
      501,
      "邮箱登录尚未配置邮件发送服务，请联系管理员或改用 GitHub 登录",
      "api_error",
      "mail_not_configured",
    );
  }
  await verifyTurnstileIfConfigured(env, body, request);
  const canonical = canonicalEmail(email);
  const { values: adminSettings } = await loadAdminSettings(env);
  if (
    !registrationEnabled(env, adminSettings) &&
    !(await getAccountByCanonicalEmail(env, canonical))
  ) {
    throw registrationClosedError();
  }
  return jsonResponse(
    await sendEmailCode(env, ctx, request, email, canonical),
  );
}

// 校验并原子消费邮箱验证码（邮箱登录与绑邮箱共用）：尝试次数原子抢占，
// 并发爆破每码最多 5 次；beforeConsume 在校验通过、消费前执行（如注册
// 限流），其抛错时不消费验证码；消费用条件更新，并发重放只有一个成功。
//
// 幂等重放（request_id）：移动网络常在请求已处理、响应回程时重置连接，
// 旧口径客户端不敢重试（码已消费，重试只会报验证码无效），一次重置就
// 登录失败。客户端每次验码生成随机 request_id 并在多入口/线路重试时
// 复用；消费时落其哈希，10 分钟内同 email+purpose+code+request_id 的
// 重试视为同一请求重放、重新走签发（新令牌撤销响应丢失的那张），
// 不计尝试次数。无 request_id 的旧客户端保持一次性语义；只有验证码、
// 没有 request_id 仍不能重放。
const EMAIL_VERIFY_REPLAY_WINDOW_MS = 10 * 60 * 1000;
async function verifyAndConsumeEmailCode(
  env, email, code, beforeConsume, purpose = "login", requestId = null,
) {
  const normalizedRequestId =
    typeof requestId === "string" &&
    /^[A-Za-z0-9_-]{16,128}$/.test(requestId.trim())
      ? requestId.trim()
      : null;
  const requestHash = normalizedRequestId
    ? await sha256Hex(
        `email-verify-request:${purpose}:${email}:${normalizedRequestId}`,
      )
    : null;
  const invalidCode = () =>
    new ApiError(
      400,
      "验证码不存在或已失效，请重新获取",
      "invalid_request_error",
      "invalid_code",
    );
  // 同一请求已消费过该码：核对码哈希后按重放放行（beforeConsume 照常
  // 执行，账号已建好时只查号、不重复扣注册额度）。
  const replayIfConsumed = async () => {
    if (!requestHash) return false;
    const consumed = await env.DB.prepare(
      `SELECT * FROM email_codes
        WHERE email = ? AND purpose = ? AND consumed_request_hash = ?
          AND consumed_at IS NOT NULL AND consumed_at > ?
        ORDER BY consumed_at DESC
        LIMIT 1`,
    )
      .bind(email, purpose, requestHash, Date.now() - EMAIL_VERIFY_REPLAY_WINDOW_MS)
      .first()
      .catch(() => null);
    if (!consumed) return false;
    const matched = await verifyStoredEmailCodeHash(
      env, email, code, consumed.code_hash, purpose,
    );
    if (!matched) return false;
    if (beforeConsume) await beforeConsume();
    return true;
  };

  const row = await env.DB.prepare(
    `SELECT * FROM email_codes
      WHERE email = ? AND purpose = ? AND consumed_at IS NULL
      ORDER BY created_at DESC
      LIMIT 1`,
  )
    .bind(email, purpose)
    .first();
  const now = Date.now();
  if (!row) {
    if (await replayIfConsumed()) return;
    throw invalidCode();
  }
  if (row.expires_at <= now) {
    await env.DB.prepare(
      "UPDATE email_codes SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL",
    )
      .bind(now, row.id)
      .run()
      .catch(() => {});
    if (await replayIfConsumed()) return;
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
    // 并发同 request_id 另一请求刚消费：按重放放行，不误报无效。
    if (await replayIfConsumed()) return;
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
    throw invalidCode();
  }

  const matched = await verifyStoredEmailCodeHash(env, email, code, row.code_hash, purpose);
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
    `UPDATE email_codes SET consumed_at = ?, consumed_request_hash = ?
      WHERE id = ? AND consumed_at IS NULL AND expires_at > ?`,
  )
    .bind(Date.now(), requestHash, row.id, Date.now())
    .run();
  if (changesOf(consume) !== 1) {
    if (await replayIfConsumed()) return;
    throw invalidCode();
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

  assertEmailAllowed(env, email);
  const canonical = canonicalEmail(email);
  const now = Date.now();
  // 先确认账号/注册限流，再消费验证码，避免限流把码烧掉。
  let account = null;
  let registration = null;
  let isNewAccount = false;
  try {
    await verifyAndConsumeEmailCode(env, canonical, code, async () => {
      account = await getAccountByCanonicalEmail(env, canonical);
      if (!account) {
        await assertNotAdminDeleted(env, { email: canonical });
        registration = await enforceRegistrationLimit(env, ctx, request);
      }
    }, "login", body.request_id);
  } catch (error) {
    // 验码后消费失败等：新账号未建成，退还注册额度。
    if (registration) await registration.release();
    throw error;
  }

  if (account) {
    // 存量行顺手回填 email_canonical（唯一冲突时忽略，留待审计处理）。
    await env.DB.prepare(
      `UPDATE accounts SET updated_at = ?, email_canonical = ?
        WHERE id = ?`,
    )
      .bind(now, canonical, account.id)
      .run()
      .catch(() => {});
  } else {
    account = {
      id: crypto.randomUUID(),
      github_id: null,
      email: canonical,
      display_name: sanitizeDisplayName(canonical.split("@")[0]),
      avatar_url: null,
      provider: "email",
    };
    try {
      await env.DB.prepare(
        `INSERT INTO accounts (id, github_id, email, email_canonical, display_name, avatar_url, provider, created_at, updated_at)
         VALUES (?, NULL, ?, ?, ?, NULL, 'email', ?, ?)`,
      )
        .bind(
          account.id, account.email, canonical, account.display_name, now, now,
        )
        .run();
      isNewAccount = true;
    } catch (error) {
      if (!isUniqueConstraintError(error)) {
        if (registration) await registration.release();
        throw error;
      }
      const existing = await getAccountByCanonicalEmail(env, canonical);
      if (!existing) {
        if (registration) await registration.release();
        throw error;
      }
      // 并发下账号已被另一请求建好：本次不算新注册，退还额度。
      if (registration) await registration.release();
      account = existing;
    }
  }

  await consumeReleasedEmailUsage(env, account.id, canonical);
  return jsonResponse(
    await issueToken(env, account, { isNewAccount }),
  );
}

// 公开状态（未鉴权）：App 打开登录页时先拉，注册关闭/模型关闭/
// 维护时提前显示横幅，不用新用户走完 GitHub 授权或发码才报错。
// 只暴露开关本身，不含账号存在性、模型清单等敏感信息。
async function handleAuthConfig(request, env, ctx) {
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "auth_config_ip_minute", ip, 120, 60_000,
      { status: 429, message: "请求过于频繁", type: "rate_limit_error", code: "rate_limit_exceeded" },
    ).catch((error) => {
      // 迁移未完成时限流表可能不存在，公开状态仍须可达（同 /health）。
      if (error instanceof ApiError && error.status === 429) throw error;
    });
  }
  const { values: settings } = await loadAdminSettings(env);
  const allow = modelAllowlistFromEnv(env, settings);
  return jsonResponse({
    registration_enabled: registrationEnabled(env, settings),
    chat_enabled: chatEnabled(env, settings),
    models_enabled: modelsEnabled(env, settings),
    // 开放模型数量（不给清单，未登录不泄露具体模型名）。
    allowed_model_count: modelsEnabled(env, settings)
      ? allow.explicit.size
      : 0,
    email_login_enabled: mailConfigured(env),
    github_login_enabled: true,
  });
}

async function handleMe(request, env, ctx) {
  const { account, accountAdmin } = await requireAccount(request, env, ctx);
  const { day, resetAtMs } = beijingDay();
  const { values: settings } = await loadAdminSettings(env);
  const limit = (accountAdmin && accountAdmin.request_limit) ||
    dailyLimit(env, settings);
  const tokenLimit = (accountAdmin && accountAdmin.token_limit) ||
    dailyTokenLimit(env, settings);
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

/** 修改显示名字：只改当前令牌所属账号，名字 1-40 字符。 */
async function handleUpdateProfile(request, env, ctx) {
  const { account } = await requireAccount(request, env, ctx);
  await enforceRateLimit(
    env, ctx, "profile_account_hour", account.id, 20, HOUR_MS,
    { status: 429, message: "操作过于频繁，请稍后再试", type: "rate_limit_error", code: "auth_rate_limited" },
  );
  const body = await readJsonBody(request);
  const displayName = (
    typeof body.display_name === "string" ? body.display_name : ""
  )
    // 去控制/双向文本字符并折叠空白，防改名注入不可见字符冒充他人。
    .replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/g, "")
    .replace(/\s+/g, " ")
    .trim();
  if (!displayName || [...displayName].length > 40) {
    throw new ApiError(
      400,
      "名字不能为空，且不超过 40 个字符",
      "invalid_request_error",
      "invalid_display_name",
    );
  }
  await env.DB.prepare(
    "UPDATE accounts SET display_name = ?, updated_at = ? WHERE id = ?",
  )
    .bind(displayName, Date.now(), account.id)
    .run();
  return jsonResponse({
    account: publicAccount({ ...account, display_name: displayName }),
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
  if (!data || data.length > 1000) return null;
  const ids = data
    .map((item) => (item && typeof item.id === "string" ? item.id : null))
    .filter(Boolean);
  return ids.length ? new Set(ids) : null;
}

function filterAllowedModels(allow, upstreamIds) {
  if (!allow.configured || allow.wildcard) {
    return new Set([...upstreamIds, ...allow.explicit]);
  }
  const result = new Set(allow.explicit);
  for (const id of upstreamIds) {
    if (allow.prefixes.some((prefix) => id.startsWith(prefix))) result.add(id);
  }
  return result;
}

// 模型白名单：优先 ALLOWED_MODELS 环境配置（显式/前缀通配/* 全通配）；
// 通配与未配置都从上游 /models 拉取并缓存后过滤。
// 拉不到且无缓存时 fail-closed（503），不放行任意模型烧上游额度。
async function resolveAllowedModels(env, settings) {
  const allow = modelAllowlistFromEnv(env, settings);
  if (allow.configured && !allow.wildcard && allow.prefixes.length === 0) {
    return allow.explicit;
  }
  const now = Date.now();
  const base = String(env.UPSTREAM_BASE_URL || "");
  if (
    upstreamModelsCache &&
    upstreamModelsCache.base === base &&
    now - upstreamModelsCache.fetchedAt < UPSTREAM_MODELS_CACHE_MS
  ) {
    return filterAllowedModels(allow, upstreamModelsCache.ids);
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
    upstreamModelsCache = { ids, fetchedAt: now, base };
    return filterAllowedModels(allow, ids);
  } catch {
    if (upstreamModelsCache && upstreamModelsCache.base === base) {
      return filterAllowedModels(allow, upstreamModelsCache.ids); // 用旧缓存兜底
    }
    throw new ApiError(
      503,
      "模型列表暂时不可用，请稍后重试",
      "api_error",
      "model_list_unavailable",
    );
  }
}

function nextDayString(day) {
  const date = new Date(`${day}T00:00:00Z`);
  date.setUTCDate(date.getUTCDate() + 1);
  return date.toISOString().slice(0, 10);
}

// 单账号 + 全站并发槽位：chat_in_flight 条件插入原子抢占，超限 429。
// 槽位带过期时间，Worker 异常/客户端断开未释放时自动失效，不永久占位。
async function claimChatSlot(env, accountId, settings) {
  const now = Date.now();
  const slotId = crypto.randomUUID();
  const ttlMs = parsePositiveInt(env.CHAT_SLOT_TTL_MS, 30 * 60 * 1000);
  let result;
  try {
    result = await env.DB.prepare(
      `INSERT INTO chat_in_flight (id, account_id, created_at, expires_at)
       SELECT ?, ?, ?, ?
        WHERE (SELECT COUNT(*) FROM chat_in_flight
                WHERE account_id = ? AND expires_at > ?) < ?
          AND (SELECT COUNT(*) FROM chat_in_flight
                WHERE expires_at > ?) < ?`,
    )
      .bind(
        slotId, accountId, now, now + ttlMs,
        accountId, now, maxConcurrentPerAccount(env, settings),
        now, maxConcurrentGlobal(env, settings),
      )
      .run();
  } catch (error) {
    if (isMissingTableError(error, "chat_in_flight")) {
      throw new ApiError(
        503, "服务维护中，请稍后重试", "api_error", "migration_required",
      );
    }
    throw error;
  }
  if (changesOf(result) !== 1) {
    throw new ApiError(
      429,
      "同时进行的对话过多，请等当前对话完成后再试",
      "rate_limit_error",
      "concurrent_limit_exceeded",
      { "Retry-After": "5" },
    );
  }
  let released = false;
  return {
    id: slotId,
    // 长流式心跳续期：槽位不再 30 分钟固定过期，合并守卫/并发上限
    // 在超长流式期间持续有效，结算不落到已合并删除的账号上。
    async extend() {
      if (released) return;
      await env.DB.prepare(
        "UPDATE chat_in_flight SET expires_at = ? WHERE id = ?",
      )
        .bind(Date.now() + ttlMs, slotId)
        .run()
        .catch(() => {});
    },
    async release() {
      if (released) return;
      released = true;
      await env.DB.prepare("DELETE FROM chat_in_flight WHERE id = ?")
        .bind(slotId)
        .run()
        .catch(() => {});
    },
  };
}

// 原子预扣：先扣全站日预算（global_usage_daily 熔断），再扣账号额度；
// 任一失败回滚已扣部分。INSERT 分支也用 SELECT ... WHERE 守卫，单请求
// 预估超日限额时不会先插入再超限。迁移缺失 fail-closed，不退回旧模式。
async function reserveQuota(
  env, accountId, day, reservedTokens, resetAtMs, estimatedInputTokens,
  options = {},
) {
  const settings = options.settings;
  const accountAdmin = options.accountAdmin;
  const requestLimit = (accountAdmin && accountAdmin.request_limit) ||
    dailyLimit(env, settings);
  const tokenLimit = (accountAdmin && accountAdmin.token_limit) ||
    dailyTokenLimit(env, settings);
  const globalRequestLimit = globalDailyRequestLimit(env, settings);
  const globalTokenLimit = globalDailyTokenLimit(env, settings);
  const now = Date.now();
  const retryAfter = Math.max(1, Math.ceil((resetAtMs - now) / 1000));
  if (reservedTokens > tokenLimit) {
    throw new ApiError(
      429,
      "单次请求预估 token 超过今日额度，请缩短上下文或调小输出上限",
      "rate_limit_error",
      "daily_token_quota_exceeded",
      {
          "Retry-After": String(retryAfter),
          // App 排程读 reset_at（北京时间午夜）安排重试，不要
          // 靠猜；403（模型/注册关闭）不是额度问题，不要排程重试。
          "X-Quota-Reset-At": new Date(resetAtMs).toISOString(),
        },
    );
  }
  let globalResult;
  try {
    globalResult = await env.DB.prepare(
      `INSERT INTO global_usage_daily (day, count, tokens, updated_at)
       SELECT ?, 1, ?, ? WHERE ? <= ? AND 1 <= ?
       ON CONFLICT(day) DO UPDATE
          SET count = count + 1,
              tokens = tokens + excluded.tokens,
              updated_at = excluded.updated_at
        WHERE global_usage_daily.count < ?
          AND global_usage_daily.tokens + excluded.tokens <= ?`,
    )
      .bind(
        day, reservedTokens, now,
        reservedTokens, globalTokenLimit, globalRequestLimit,
        globalRequestLimit, globalTokenLimit,
      )
      .run();
  } catch (error) {
    if (isMissingTableError(error, "global_usage_daily")) {
      throw new ApiError(
        503, "服务维护中，请稍后重试", "api_error", "migration_required",
      );
    }
    throw error;
  }
  if (changesOf(globalResult) !== 1) {
    throw new ApiError(
      429,
      "今日公益站总用量已达上限，请明天再来",
      "rate_limit_error",
      "global_quota_exceeded",
      {
          "Retry-After": String(retryAfter),
          // App 排程读 reset_at（北京时间午夜）安排重试，不要
          // 靠猜；403（模型/注册关闭）不是额度问题，不要排程重试。
          "X-Quota-Reset-At": new Date(resetAtMs).toISOString(),
        },
    );
  }
  const reservation = {
    accountId,
    day,
    reservedTokens,
    estimatedInputTokens: estimatedInputTokens || 0,
    settled: false,
    requestLimit,
    tokenLimit,
    globalTokenLimit,
    model: typeof options.model === "string" ? options.model : null,
    trackModel: Boolean(options.trackModel && options.model),
  };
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
    await refundGlobalQuota(env, reservation);
    if (isMissingColumnError(error, "tokens")) {
      throw new ApiError(
        503, "服务维护中，请稍后重试", "api_error", "migration_required",
      );
    }
    throw error;
  }
  if (changesOf(result) !== 1) {
    await refundGlobalQuota(env, reservation);
    const used = await getUsageToday(env, accountId, day).catch(() => ({
      count: requestLimit,
      tokens: tokenLimit,
    }));
    if (used.count < requestLimit) {
      throw new ApiError(
        429,
        "今日公益 token 额度已用完，请明天再来",
        "rate_limit_error",
        "daily_token_quota_exceeded",
        {
          "Retry-After": String(retryAfter),
          // App 排程读 reset_at（北京时间午夜）安排重试，不要
          // 靠猜；403（模型/注册关闭）不是额度问题，不要排程重试。
          "X-Quota-Reset-At": new Date(resetAtMs).toISOString(),
        },
      );
    }
    throw new ApiError(
      429,
      "今日公益额度已用完，请明天再来",
      "rate_limit_error",
      "daily_quota_exceeded",
      {
          "Retry-After": String(retryAfter),
          // App 排程读 reset_at（北京时间午夜）安排重试，不要
          // 靠猜；403（模型/注册关闭）不是额度问题，不要排程重试。
          "X-Quota-Reset-At": new Date(resetAtMs).toISOString(),
        },
    );
  }
  if (reservation.trackModel) {
    await env.DB.prepare(
      `INSERT INTO model_usage_daily (model, day, count, tokens, updated_at)
       VALUES (?, ?, 1, ?, ?)
       ON CONFLICT(model, day) DO UPDATE
          SET count = count + 1,
              tokens = tokens + excluded.tokens,
              updated_at = excluded.updated_at`,
    ).bind(reservation.model, day, reservedTokens, now).run().catch(() => {});
  }
  return reservation;
}

async function refundGlobalQuota(env, reservation) {
  await env.DB.prepare(
    `UPDATE global_usage_daily
        SET count = MAX(count - 1, 0),
            tokens = MAX(tokens - ?, 0),
            updated_at = ?
      WHERE day = ?`,
  )
    .bind(reservation.reservedTokens, Date.now(), reservation.day)
    .run()
    .catch(() => {});
}

async function adjustModelUsage(env, reservation, countDelta, tokenDelta) {
  if (!reservation || !reservation.trackModel) return;
  await env.DB.prepare(
    `UPDATE model_usage_daily
        SET count = MAX(count + ?, 0),
            tokens = MAX(tokens + ?, 0),
            updated_at = ?
      WHERE model = ? AND day = ?`,
  ).bind(countDelta, tokenDelta, Date.now(), reservation.model, reservation.day)
    .run().catch(() => {});
}

// 账号 + 全站同步调整（次数增量、token 增量），结算/退款/失败扣费共用。
async function adjustQuota(env, reservation, countDelta, tokenDelta) {
  const now = Date.now();
  const statements = [
    env.DB.prepare(
      `UPDATE usage_daily
          SET count = MAX(count + ?, 0),
              tokens = MAX(tokens + ?, 0),
              updated_at = ?
        WHERE account_id = ? AND day = ?`,
    ).bind(countDelta, tokenDelta, now, reservation.accountId, reservation.day),
    env.DB.prepare(
      `UPDATE global_usage_daily
          SET count = MAX(count + ?, 0),
              tokens = MAX(tokens + ?, 0),
              updated_at = ?
        WHERE day = ?`,
    ).bind(countDelta, tokenDelta, now, reservation.day),
  ];
  try {
    if (typeof env.DB.batch === "function") await env.DB.batch(statements);
    else for (const statement of statements) await statement.run();
  } catch {
    // 结算失败不影响已生成的响应；预扣本身已封顶，偏差至多一次请求量级。
  }
  await adjustModelUsage(env, reservation, countDelta, tokenDelta);
}

// 上游未接受请求（明确 4xx 参数错误）时全额退还预扣（次数 + token）；只退一次。
async function refundQuota(env, reservation) {
  if (!reservation || reservation.settled) return;
  reservation.settled = true;
  await adjustQuota(env, reservation, -1, -reservation.reservedTokens);
}

// 上游已接受/可能已推理后失败（超时、连接错误、5xx、客户端断开）：
// 保留次数扣费，token 按 chargeTokens 结算（通常为输入估算），不全额退款，
// 防构造易超时长上下文无限重试免费消耗上游。只结算一次。
async function failQuota(env, reservation, chargeTokens) {
  if (!reservation || reservation.settled) return;
  reservation.settled = true;
  const charge = Math.max(
    0,
    Math.min(Math.round(chargeTokens) || 0, reservation.reservedTokens),
  );
  await adjustQuota(env, reservation, 0, charge - reservation.reservedTokens);
}

// 结算补扣封顶：今日 tokens 不超过日限额，超出部分记次日债务（次日
// usage 行预置 tokens，次日额度相应减少）。条件更新防并发结算互相超限。
async function applyCappedDelta(env, readCurrent, tryAdd, delta, limit) {
  let remaining = delta;
  for (let attempt = 0; attempt < 3 && remaining > 0; attempt += 1) {
    const current = await readCurrent();
    const allowed = Math.min(remaining, Math.max(0, limit - current));
    if (allowed <= 0) break;
    if (await tryAdd(allowed)) remaining -= allowed;
  }
  return remaining;
}

// 债务逐日摊入未来：从次日起每天至多填到该日限额，填满顺延下一天，
// 最多摊 DEBT_MAX_DAYS 天，超出不再追扣。旧实现整笔塞进次日一行：
// 次日行可远超日限额、再下一天却干净，单请求透支只罚一天。条件更新
// 防并发结算把同一天填过限额。
async function applyDebt(env, insertDay, readDayTokens, tryAddDay, startDay, debt, limit) {
  let remaining = debt;
  let day = startDay;
  for (let offset = 0; offset < DEBT_MAX_DAYS && remaining > 0; offset += 1) {
    day = nextDayString(day);
    for (let attempt = 0; attempt < 3 && remaining > 0; attempt += 1) {
      const current = await readDayTokens(day);
      const room = Math.max(0, limit - current);
      if (room <= 0) break;
      const amount = Math.min(remaining, room);
      if (await tryAddDay(day, amount)) {
        remaining -= amount;
        break;
      }
      // 行不存在时条件 UPDATE 无行可改：先建行再重试（建行本身带量
      // 且不超过限额，冲突说明并发已建行，回到条件更新）。
      if (current === 0 && await insertDay(day, amount)) {
        remaining -= amount;
        break;
      }
    }
  }
  return remaining;
}

// 成功后按实际 usage 结算：多预扣退回；实际超预估时补扣但今日封顶、
// 超额逐日记未来债务。拿不到 usage 时保留预扣估算，不免费放行。
async function settleQuota(env, reservation, actualTokens) {
  if (!reservation || reservation.settled) return;
  reservation.settled = true;
  // 畸形/零 usage 不清零：拿不到可信实际用量时保留预扣，绝不全额退还。
  if (!Number.isFinite(actualTokens) || actualTokens <= 0) return;
  const delta = Math.round(actualTokens) - reservation.reservedTokens;
  if (delta === 0) return;
  if (delta < 0) {
    await adjustQuota(env, reservation, 0, delta);
    return;
  }
  const now = Date.now();
  const tokenLimit = reservation.tokenLimit || dailyTokenLimit(env);
  const globalTokenLimit = reservation.globalTokenLimit ||
    globalDailyTokenLimit(env);
  // 模型用量统计按实际量记（不受日限额封顶影响，纯统计）。
  await adjustModelUsage(env, reservation, 0, delta);
  const accountDebt = await applyCappedDelta(
    env,
    async () => {
      const row = await env.DB.prepare(
        "SELECT tokens FROM usage_daily WHERE account_id = ? AND day = ?",
      ).bind(reservation.accountId, reservation.day).first().catch(() => null);
      return row ? Number(row.tokens) || 0 : tokenLimit;
    },
    async (amount) => {
      const result = await env.DB.prepare(
        `UPDATE usage_daily SET tokens = tokens + ?, updated_at = ?
          WHERE account_id = ? AND day = ? AND tokens + ? <= ?`,
      )
        .bind(amount, now, reservation.accountId, reservation.day, amount, tokenLimit)
        .run()
        .catch(() => null);
      return result !== null && changesOf(result) === 1;
    },
    delta,
    tokenLimit,
  );
  const globalDebt = await applyCappedDelta(
    env,
    async () => {
      const row = await env.DB.prepare(
        "SELECT tokens FROM global_usage_daily WHERE day = ?",
      ).bind(reservation.day).first().catch(() => null);
      return row ? Number(row.tokens) || 0 : globalTokenLimit;
    },
    async (amount) => {
      const result = await env.DB.prepare(
        `UPDATE global_usage_daily SET tokens = tokens + ?, updated_at = ?
          WHERE day = ? AND tokens + ? <= ?`,
      )
        .bind(amount, now, reservation.day, amount, globalTokenLimit)
        .run()
        .catch(() => null);
      return result !== null && changesOf(result) === 1;
    },
    delta,
    globalTokenLimit,
  );
  if (accountDebt > 0) {
    await applyDebt(
      env,
      async (day, amount) => {
        const result = await env.DB.prepare(
          `INSERT INTO usage_daily (account_id, day, count, tokens, updated_at)
           VALUES (?, ?, 0, ?, ?)
           ON CONFLICT(account_id, day) DO NOTHING`,
        ).bind(reservation.accountId, day, amount, now).run().catch(() => null);
        return result !== null && changesOf(result) === 1;
      },
      async (day) => {
        const row = await env.DB.prepare(
          "SELECT tokens FROM usage_daily WHERE account_id = ? AND day = ?",
        ).bind(reservation.accountId, day).first().catch(() => null);
        return row ? Number(row.tokens) || 0 : 0;
      },
      async (day, amount) => {
        const result = await env.DB.prepare(
          `UPDATE usage_daily SET tokens = tokens + ?, updated_at = ?
            WHERE account_id = ? AND day = ? AND tokens + ? <= ?`,
        ).bind(amount, now, reservation.accountId, day, amount, tokenLimit)
          .run().catch(() => null);
        return result !== null && changesOf(result) === 1;
      },
      reservation.day,
      accountDebt,
      tokenLimit,
    );
  }
  if (globalDebt > 0) {
    await applyDebt(
      env,
      async (day, amount) => {
        const result = await env.DB.prepare(
          `INSERT INTO global_usage_daily (day, count, tokens, updated_at)
           VALUES (?, 0, ?, ?)
           ON CONFLICT(day) DO NOTHING`,
        ).bind(day, amount, now).run().catch(() => null);
        return result !== null && changesOf(result) === 1;
      },
      async (day) => {
        const row = await env.DB.prepare(
          "SELECT tokens FROM global_usage_daily WHERE day = ?",
        ).bind(day).first().catch(() => null);
        return row ? Number(row.tokens) || 0 : 0;
      },
      async (day, amount) => {
        const result = await env.DB.prepare(
          `UPDATE global_usage_daily SET tokens = tokens + ?, updated_at = ?
            WHERE day = ? AND tokens + ? <= ?`,
        ).bind(amount, now, day, amount, globalTokenLimit)
          .run().catch(() => null);
        return result !== null && changesOf(result) === 1;
      },
      reservation.day,
      globalDebt,
      globalTokenLimit,
    );
  }
}

// 上游 usage 严格解析：只认非负有限数字（拒绝 null/空串/布尔/字符串
// 被 Number() 强转成 0/1 的畸形值）。任一已出现字段畸形、或总量为 0
// 且分项也无正数时返回 null（保留预扣不清零）；total 与分项和取大者，
// 防 total 畸形偏小低估结算。
function validUsageNumber(value) {
  return typeof value === "number" && Number.isFinite(value) && value >= 0
    ? Math.floor(value)
    : null;
}

function usageTotalTokens(usage) {
  if (!usage || typeof usage !== "object" || Array.isArray(usage)) return null;
  const has = (key) => usage[key] !== undefined;
  const total = has("total_tokens") ? validUsageNumber(usage.total_tokens) : null;
  const prompt = has("prompt_tokens")
    ? validUsageNumber(usage.prompt_tokens)
    : null;
  const completion = has("completion_tokens")
    ? validUsageNumber(usage.completion_tokens)
    : null;
  // 出现但畸形的字段说明 usage 不可信，整体放弃结算（保留预扣）。
  if (
    (has("total_tokens") && total === null) ||
    (has("prompt_tokens") && prompt === null) ||
    (has("completion_tokens") && completion === null)
  ) {
    return null;
  }
  const parts =
    prompt !== null || completion !== null
      ? (prompt || 0) + (completion || 0)
      : null;
  const best = Math.max(total || 0, parts || 0);
  return best > 0 ? best : null;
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
// 总时长/总字节上限：上游慢速无限流或超大流超限即截断（error 终止
// 客户端流并取消上游读取），按 limitExceeded 回调结算（无 usage 时
// 保留预扣），并发槽随之释放，不被无限占用。
function tapStreamUsage(body, onUsage, onChunk, limits = {}) {
  const maxBytes = limits.maxBytes || STREAM_MAX_BYTES;
  const maxDurationMs = limits.maxDurationMs || STREAM_MAX_DURATION_MS;
  let finished = false;
  let timer = null;
  const finish = (usage, cancelled = false, limitExceeded = false) => {
    if (finished) return;
    finished = true;
    if (timer !== null) clearTimeout(timer);
    onUsage(usage, cancelled, limitExceeded);
  };
  const decoder = new TextDecoder();
  let buffer = "";
  let usage = null;
  let totalBytes = 0;
  const startedAt = Date.now();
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
    start(controller) {
      // 无 chunk 到达的停滞流也要到期截断，不能只靠 chunk 检查。
      timer = setTimeout(() => {
        finish(usage, true, true);
        try {
          controller.error(new Error("stream_duration_limit_exceeded"));
        } catch {
          // 流已关闭时忽略。
        }
      }, maxDurationMs);
    },
    transform(chunk, controller) {
      totalBytes += chunk.byteLength || chunk.length || 0;
      if (
        totalBytes > maxBytes ||
        Date.now() - startedAt > maxDurationMs
      ) {
        finish(usage, true, true);
        controller.error(new Error("stream_limit_exceeded"));
        return;
      }
      controller.enqueue(chunk);
      if (onChunk) onChunk();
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
      finish(usage);
    },
    // 客户端中途断开：按已见 usage 结算；无 usage 时由调用方按失败
    // 口径扣次数+输入估算（与非流式断开一致，不全额保留预扣）。
    cancel() {
      finish(usage, true);
    },
  });
  return body.pipeThrough(transform);
}

// /v1 放量闸门：ALLOWED_MODELS 必须是显式清单。通配（* / 前缀）会开放
// 上游全部/整族模型，token 上限不是金额上限，高价模型可烧成本；
// 未收紧为显式便宜清单前 /v1 fail-closed 503（登录等 /auth 不受影响）。
function ensureExplicitModels(env, settings) {
  if (modelAllowlistFromEnv(env, settings).mode !== "explicit") {
    throw new ApiError(
      503,
      "公益站模型清单尚未配置，请联系管理员",
      "api_error",
      "allowed_models_not_explicit",
    );
  }
}

async function handleModels(request, env, ctx) {
  const { values: settings } = await loadAdminSettings(env);
  const { account } = await requireAccount(request, env, ctx);
  // 模型总开关关闭：直接返回空清单（App 显示暂无可用模型），
  // 不拉上游、不暴露白名单；重新开放即恢复。
  if (!modelsEnabled(env, settings)) {
    return jsonResponse({
      object: "list", data: [], models_enabled: false,
    });
  }
  ensureExplicitModels(env, settings);
  if (!upstreamConfigured(env)) {
    throw new ApiError(
      503,
      "公益站上游服务尚未配置，请联系管理员",
      "api_error",
      "upstream_not_configured",
    );
  }
  await enforceRateLimit(
    env, ctx, "v1_minute", account.id, minuteLimit(env, settings), 60_000,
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
      Math.min(upstreamTimeoutMs(env, settings), 60_000),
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
    upstreamModelsCache = {
      ids,
      fetchedAt: Date.now(),
      base: String(env.UPSTREAM_BASE_URL || ""),
    };
  }
  if (!payload || !Array.isArray(payload.data)) {
    // 非标准响应不原样透传（会绕过白名单过滤泄露上游全部模型）。
    throw new ApiError(
      502,
      "上游模型列表异常，请稍后重试",
      "api_error",
      "upstream_error",
    );
  }
  const allowed = await resolveAllowedModels(env, settings);
  return jsonResponse({
    ...payload,
    models_enabled: true,
    data: payload.data.filter(
      (item) => item && typeof item.id === "string" && allowed.has(item.id),
    ),
  });
}


// data URL 解码后体积估算：base64 按 3/4 折算，非 base64 按百分号
// 解码后长度近似（每 %XX 记 1 字节）。
function dataUrlDecodedBytes(value) {
  const comma = value.indexOf(",");
  if (comma < 0) return value.length;
  const header = value.slice(5, comma).toLowerCase();
  const data = value.slice(comma + 1);
  if (header.includes(";base64")) {
    return Math.floor((data.replace(/\s/g, "").length * 3) / 4);
  }
  return data.replace(/%[0-9a-fA-F]{2}/g, "x").length;
}

// 输入 token 保守估算：文本按 UTF-8 字节/2（宁可多预扣、结算退回，不可
// 低估突破日限额）；data: 媒体按解码后实际体积/2 预扣（图片下限
// 4000、其他下限 20000），大图/大文件不再只按份数低估，预扣超当日
// 剩余额度时 reserveQuota 直接拒绝；远程图片 URL 体积未知、无法预扣，
// 在 rejectRemoteImageUrls 明确拒绝（App 只发 data: 内嵌图）。
// messages/tools 之外的未知字段字符串也计入，防把高成本内容塞进扩展
// 字段绕过预扣。实际以 usage 结算为准、多预扣退回。
function estimateInputTokens(payload) {
  const encoder = new TextEncoder();
  let textBytes = 0;
  let mediaTokens = 0;
  const walk = (value, key, depth = 0) => {
    if (depth > 64) return;
    if (typeof value === "string") {
      if (value.startsWith("data:")) {
        const mime = value.slice(5, value.indexOf(";") > 0 ? value.indexOf(";") : 32);
        const floor = mime.startsWith("image/") ? 4000 : 20000;
        mediaTokens += Math.max(
          floor,
          Math.ceil(dataUrlDecodedBytes(value) / 2),
        );
        return;
      }
      if (key === "image_url" || key === "url") {
        // 图片 URL 本体不按字节计，份数在键名处已计；远程图已在
        // rejectRemoteImageUrls 拒绝，这里只剩 data:（上面已计）。
        if (key === "image_url") return;
      }
      textBytes += encoder.encode(value).length;
    } else if (Array.isArray(value)) {
      for (const item of value) walk(item, key, depth + 1);
    } else if (value && typeof value === "object") {
      for (const [childKey, item] of Object.entries(value)) {
        if (
          /^image[_-]?url$/i.test(childKey) || childKey === "input_image" ||
          childKey === "image" ||
          (childKey === "type" &&
            typeof item === "string" &&
            /^(image|input_image|image_url)$/i.test(item))
        ) mediaTokens += 4000;
        else if (
          childKey === "input_audio" || childKey === "audio_url" ||
          childKey === "input_file" || childKey === "file" ||
          childKey === "file_id" || childKey === "video_url"
        ) {
          mediaTokens += 20000;
        }
        walk(item, childKey, depth + 1);
      }
    }
  };
  walk(payload.messages, "messages");
  if (payload.tools) walk(payload.tools, "tools");
  // 未知/扩展字段：除已计与纯控制字段外，字符串一律计入估算。
  const counted = new Set([
    "messages", "tools", "model", "max_tokens", "max_completion_tokens",
    "stream", "stream_options", "temperature", "top_p", "n", "best_of",
    "frequency_penalty", "presence_penalty", "seed",
  ]);
  for (const [key, value] of Object.entries(payload)) {
    if (!counted.has(key)) walk(value, key);
  }
  return Math.ceil(textBytes / 2) + mediaTokens + 16;
}

// 未知高成本能力直接拒绝，不给未计价字段留口（音频输出/联网搜索/托管
// 工具等上游单独计费，公益站不开放）。工具只允许 function 类型（本地
// 执行、字符串已计入输入估算）；web_search/file_search/code_interpreter/
// computer/mcp 等托管工具一律拒绝。extra_body 等嵌套透传字段可藏
// 输出上限/能力开关，同样拒绝。
const UNPRICED_FIELDS = [
  "audio", "web_search_options", "search_parameters", "file_search",
  "code_interpreter", "computer", "computer_use", "mcp_servers", "mcp",
  "plugins", "retrieval", "grounding", "google_search", "search",
  "browsing", "image_generation", "extra_body",
];

function unsupportedCapabilityError() {
  return new ApiError(
    400,
    "公益站暂不支持音频输出/联网搜索/托管工具等能力",
    "invalid_request_error",
    "unsupported_capability",
  );
}

// 顶层字段白名单：未知字段一律剥离不透传（防扩展字段藏未计价能力/
// 输出上限绕过预扣）；service_tier 优先档单独计费，剥离走默认档。
const ALLOWED_CHAT_FIELDS = new Set([
  "model", "messages", "temperature", "top_p", "reasoning_effort",
  "thinking", "enable_thinking", "reasoning", "tools", "tool_choice",
  "functions", "function_call", "parallel_tool_calls", "stream",
  "stream_options", "prompt_cache_key", "frequency_penalty",
  "presence_penalty", "seed", "stop", "user", "n", "best_of",
  "logit_bias", "logprobs", "top_logprobs", "response_format",
  "modalities", "response_modalities", "metadata",
  "max_tokens", "max_completion_tokens", "max_output_tokens",
  "max_new_tokens", "max_length", "num_predict", "max_gen_tokens",
  "output_tokens",
  "output_config", "generation_config",
]);

function stripUnknownChatFields(payload) {
  for (const key of Object.keys(payload)) {
    if (!ALLOWED_CHAT_FIELDS.has(key)) delete payload[key];
  }
  delete payload.service_tier;
  // store=true 会让上游留存对话并可能单独计费/被后续引用，公益站不开放。
  delete payload.store;
}

// 深层键名扫描：音频/文件/视频/联网等未计价能力无论藏在 messages
// 内容部件、tools 还是嵌套对象里（键名大小写/下划线变体）一律拒绝；
// 图片数量封顶防单请求海量图片烧视觉额度。
const UNPRICED_NESTED_KEYS = new Set([
  "inputaudio", "audiourl", "inputfile", "fileid", "videourl",
  "inputvideo", "websearch", "filesearch", "codeinterpreter",
  "computercall", "mcpcall", "imagegeneration", "grounding",
  "servicetier", "extrabody", "background", "websearchoptions",
  "searchparameters", "retrieval", "browsing", "plugins",
]);
// 已知嵌套思考预算路径（parent.child 归一化）；其他位置出现的
// 输出上限类键名一律拒绝，防藏在未知嵌套配置里绕过预扣。
const KNOWN_NESTED_BUDGET_PATHS = new Set([
  "thinking.budgettokens", "reasoning.maxtokens",
  "reasoning.budgettokens", "outputconfig.maxtokens",
  "generationconfig.maxoutputtokens",
]);
function rejectUnpricedNested(payload) {
  let images = 0;
  const walk = (value, depth, parentKey = "") => {
    if (!value || typeof value !== "object") return;
    if (depth > 64) throw unsupportedCapabilityError();
    if (Array.isArray(value)) {
      for (const item of value) walk(item, depth + 1, parentKey);
      return;
    }
    for (const [key, item] of Object.entries(value)) {
      const normalized = key.toLowerCase().replace(/[_-]/g, "");
      if (UNPRICED_NESTED_KEYS.has(normalized)) {
        throw unsupportedCapabilityError();
      }
      if (
        depth > 0 &&
        // 工具参数 JSON Schema 的 properties 子树里出现 max_tokens 等
        // 属性名是合法定义，不是输出上限配置，不拦截。
        !parentKey.split(".").includes("properties") &&
        /(?:max|limit|budget)[a-z]*tokens?|tokens?[a-z]*(?:max|limit|budget)|max[a-z]*(?:output|generation|length)/.test(normalized) &&
        !KNOWN_NESTED_BUDGET_PATHS.has(`${parentKey.split(".").pop()}.${normalized}`)
      ) {
        throw unsupportedCapabilityError();
      }
      if (
        normalized === "imageurl" || normalized === "inputimage" ||
        normalized === "image" ||
        (normalized === "type" && typeof item === "string" &&
          /^(image|input_image|image_url)$/i.test(item))
      ) {
        images += 1;
        if (images > 20) throw unsupportedCapabilityError();
      }
      if (
        normalized === "type" && typeof item === "string" &&
        /^(input_audio|audio_url|input_file|video_url|input_video|web_search|file_search|code_interpreter|computer|mcp|image_generation)/i.test(item)
      ) {
        throw unsupportedCapabilityError();
      }
      walk(item, depth + 1, parentKey ? `${parentKey}.${normalized}` : normalized);
    }
  };
  walk(payload, 0);
}

// 远程图片 URL 拒绝：上游会自行抓取，体积/尺寸未知无法按实际预扣
// （一张远程大图可突破当日预算），且构成上游侧 SSRF 面。App 图片
// 一律 data: 内嵌发送，远程图明确 400 不静默低估放行。
function rejectRemoteImageUrls(payload) {
  const walk = (value, depth = 0, parentKey = "") => {
    if (!value || typeof value !== "object" || depth > 64) return;
    if (Array.isArray(value)) {
      for (const item of value) walk(item, depth + 1, parentKey);
      return;
    }
    for (const [key, item] of Object.entries(value)) {
      const normalized = key.toLowerCase().replace(/[_-]/g, "");
      const isImageKey =
        normalized === "imageurl" || normalized === "inputimage" ||
        normalized === "image";
      if (isImageKey && typeof item === "string" && item &&
          !item.startsWith("data:")) {
        throw unsupportedCapabilityError();
      }
      if (normalized === "url" && typeof item === "string" && item &&
          !item.startsWith("data:") &&
          (parentKey === "imageurl" || parentKey === "inputimage" ||
            parentKey === "image")) {
        throw unsupportedCapabilityError();
      }
      walk(item, depth + 1, normalized);
    }
  };
  walk(payload.messages);
}

function rejectUnpricedFields(payload) {
  for (const field of UNPRICED_FIELDS) {
    if (payload[field] !== undefined) throw unsupportedCapabilityError();
  }
  // 形似输出上限但不在已知别名清单内的未知字段（如
  // max_completion_length）直接拒绝，不给未预扣的输出字段留口。
  for (const key of Object.keys(payload)) {
    if (OUTPUT_LIMIT_FIELDS.includes(key)) continue;
    if (
      /(?:max|limit|budget)[a-z_]*tokens?|tokens?[a-z_]*(?:max|limit|budget)|max[a-z_]*(?:output|generation|length)/i.test(
        key,
      )
    ) {
      throw unsupportedCapabilityError();
    }
  }
  for (const key of ["modalities", "response_modalities"]) {
    const modalities = payload[key];
    if (modalities === undefined) continue;
    if (
      !Array.isArray(modalities) ||
      modalities.some((item) => String(item).toLowerCase() !== "text")
    ) {
      throw unsupportedCapabilityError();
    }
  }
  if (payload.background === true) throw unsupportedCapabilityError();
  if (payload.tools !== undefined) {
    if (!Array.isArray(payload.tools)) throw unsupportedCapabilityError();
    for (const tool of payload.tools) {
      if (!tool || typeof tool !== "object" || Array.isArray(tool)) {
        throw unsupportedCapabilityError();
      }
      const type =
        tool.type === undefined ? "function" : String(tool.type).toLowerCase();
      if (type !== "function") throw unsupportedCapabilityError();
    }
  }
  const toolChoice = payload.tool_choice;
  if (toolChoice && typeof toolChoice === "object") {
    const type =
      toolChoice.type === undefined
        ? "function"
        : String(toolChoice.type).toLowerCase();
    if (type !== "function") throw unsupportedCapabilityError();
  }
  if (payload.functions !== undefined && !Array.isArray(payload.functions)) {
    throw unsupportedCapabilityError();
  }
}

// 已知输出上限别名字段（不同上游/协议的写法）：全部纳入预扣归一化，
// 只保留一个规范字段转发，别名字段删除，防传 max_tokens=1 +
// max_output_tokens=16384 只预扣 1、上游按大者生成突破额度。
const OUTPUT_LIMIT_FIELDS = [
  "max_tokens", "max_completion_tokens", "max_output_tokens",
  "max_new_tokens", "max_length", "num_predict", "max_gen_tokens",
  "output_tokens",
];
// 嵌套思考预算字段：同样纳入输出预扣并钳制到上限。
const NESTED_BUDGET_FIELDS = [
  ["thinking", "budget_tokens"],
  ["reasoning", "max_tokens"],
  ["reasoning", "budget_tokens"],
  ["output_config", "max_tokens"],
  ["generation_config", "maxOutputTokens"],
  ["generation_config", "max_output_tokens"],
];

function parseOutputLimitValue(field, value) {
  const parsed =
    typeof value === "number"
      ? value
      : typeof value === "string" && value.trim()
        ? Number(value)
        : NaN;
  if (!Number.isFinite(parsed) || parsed <= 0) {
    throw new ApiError(
      400,
      `${field} 必须为正整数`,
      "invalid_request_error",
      "invalid_max_tokens",
    );
  }
  return Math.floor(parsed);
}

// 输出字段归一化：转发参数与预扣严格对齐——输出上限只保留一个规范
// 字段并钳制到 MAX_OUTPUT_TOKENS；思考预算只保留第一个出现的嵌套
// 字段（其余删除，防多字段各 cap 被上游叠加生成、预扣却封顶 2*cap
// 低估），钳制到 cap 后与输出上限相加预扣，总量封顶 2*cap。未传
// 输出字段时显式写入 cap。思考已启用但无预算字段时按 cap 预扣思考
// 部分（不注入未知字段，只多预扣、结算退回），防思考独立计费突破。
function normalizeOutputReserve(payload, env, settings) {
  const cap = maxOutputTokens(env, settings);
  const presentFields = OUTPUT_LIMIT_FIELDS.filter(
    (field) => payload[field] !== undefined && payload[field] !== null,
  );
  let effective = 0;
  for (const field of presentFields) {
    effective = Math.max(
      effective,
      parseOutputLimitValue(field, payload[field]),
    );
  }
  const outputLimit = effective > 0 ? Math.min(effective, cap) : cap;
  let thinkingReserve = 0;
  let keptBudget = false;
  for (const [parent, child] of NESTED_BUDGET_FIELDS) {
    const container = payload[parent];
    if (!container || typeof container !== "object" || Array.isArray(container)) {
      continue;
    }
    if (container[child] === undefined || container[child] === null) continue;
    const budget = parseOutputLimitValue(
      `${parent}.${child}`,
      container[child],
    );
    if (!keptBudget) {
      keptBudget = true;
      thinkingReserve = Math.min(budget, cap);
      container[child] = thinkingReserve;
    } else {
      // 多重思考预算只留一份转发，其余删除不叠加。
      delete container[child];
    }
  }
  if (!keptBudget && thinkingEnabledWithoutBudget(payload)) {
    thinkingReserve = cap;
  }
  const keepField = presentFields.includes("max_completion_tokens")
    ? "max_completion_tokens"
    : "max_tokens";
  for (const field of OUTPUT_LIMIT_FIELDS) delete payload[field];
  payload[keepField] = outputLimit;
  return outputLimit + thinkingReserve;
}

// 思考是否已启用（无预算字段时）：thinking.type 非 disabled、
// enable_thinking=true、reasoning_effort 非 none、reasoning 对象存在。
function thinkingEnabledWithoutBudget(payload) {
  const thinking = payload.thinking;
  if (thinking && typeof thinking === "object" && !Array.isArray(thinking)) {
    const type = typeof thinking.type === "string"
      ? thinking.type.toLowerCase()
      : "";
    if (type && type !== "disabled") return true;
  }
  if (payload.enable_thinking === true) return true;
  const effort = typeof payload.reasoning_effort === "string"
    ? payload.reasoning_effort.toLowerCase()
    : "";
  if (effort && effort !== "none") return true;
  const reasoning = payload.reasoning;
  if (reasoning && typeof reasoning === "object" && !Array.isArray(reasoning) &&
      Object.keys(reasoning).length > 0) {
    const reasoningEffort = typeof reasoning.effort === "string"
      ? reasoning.effort.toLowerCase()
      : "";
    if (reasoningEffort !== "none") return true;
  }
  return false;
}

async function handleChat(request, env, ctx) {
  const settingsState = await loadAdminSettings(env);
  const settings = settingsState.values;
  if (!modelsEnabled(env, settings)) throw modelsClosedError();
  ensureExplicitModels(env, settings);
  if (!chatEnabled(env, settings)) {
    throw new ApiError(
      503, "公益站暂时维护中，请稍后再试", "api_error", "service_paused",
    );
  }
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
    env, ctx, "v1_minute", account.id, minuteLimit(env, settings), 60_000,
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
  const allowed = await resolveAllowedModels(env, settings);
  if (!allowed.has(model)) {
    throw new ApiError(
      403,
      "该模型不在公益站可用列表内",
      "invalid_request_error",
      "model_not_allowed",
    );
  }

  rejectUnpricedFields(payload);
  // 先剥未知顶层字段再深扫：未知扩展字段不转发，其嵌套内容不构成
  // 绕过；保留字段（thinking/tools/messages 等）内的嵌套配置仍深扫。
  stripUnknownChatFields(payload);
  rejectUnpricedNested(payload);
  rejectRemoteImageUrls(payload);
  const outputReserve = normalizeOutputReserve(payload, env, settings);
  if (payload.n !== undefined && Number(payload.n) !== 1) {
    payload.n = 1;
  }
  if (payload.best_of !== undefined && Number(payload.best_of) !== 1) {
    payload.best_of = 1;
  }
  const isStream = payload.stream === true;
  if (isStream) {
    const streamOptions =
      payload.stream_options && typeof payload.stream_options === "object"
        ? payload.stream_options
        : {};
    payload.stream_options = { ...streamOptions, include_usage: true };
  }

  // 鉴权后复核：读 body/拉模型清单期间令牌可能被撤销或过期，
  // 预扣前再验一次且必须是同一账号。
  const rechecked = await requireAccount(request, env, ctx);
  if (rechecked.account.id !== account.id) {
    throw new ApiError(
      401, "未登录或登录已失效，请重新登录",
      "authentication_error", "invalid_token",
    );
  }

  // 并发槽先抢占（单账号/全站），再预扣；任一失败释放已抢占资源。
  const slot = await claimChatSlot(env, account.id, settings);
  let reservation;
  try {
    const estimatedInputTokens = estimateInputTokens(payload);
    const reservedTokens = estimatedInputTokens + outputReserve;
    const { day, resetAtMs } = beijingDay();
    reservation = await reserveQuota(
      env, account.id, day, reservedTokens, resetAtMs, estimatedInputTokens,
      {
        settings,
        accountAdmin: rechecked.accountAdmin,
        model,
        trackModel: settingsState.ready,
      },
    );
  } catch (error) {
    await slot.release();
    throw error;
  }

  let streamTransferred = false;
  try {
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
        upstreamTimeoutMs(env, settings),
        request.signal,
      );
    } catch (error) {
      // 超时/断开：上游可能已推理，扣次数 + 输入估算；连接错误扣次数。
      if (error && (error.kind === "timeout" || error.kind === "aborted")) {
        await failQuota(env, reservation, reservation.estimatedInputTokens);
      } else {
        await failQuota(env, reservation, 0);
      }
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
      // 失败扣费口径：明确 4xx 参数错误全额退；429 扣次数；408/504/5xx
      // 上游可能已推理，扣次数 + 输入估算。不再全额退款可无限重试。
      const status = upstreamResponse.status;
      if (status === 429) {
        await failQuota(env, reservation, 0);
      } else if (status === 408 || status === 504 || status >= 500) {
        await failQuota(env, reservation, reservation.estimatedInputTokens);
      } else {
        await refundQuota(env, reservation);
      }
      return upstreamErrorResponse(upstreamResponse);
    }

    const responseHeaders = new Headers();
    const contentType = upstreamResponse.headers.get("Content-Type");
    if (contentType) responseHeaders.set("Content-Type", contentType);
    const requestId = upstreamResponse.headers.get("x-request-id");
    if (requestId) responseHeaders.set("x-request-id", requestId);
    responseHeaders.set("Cache-Control", "no-store");
    responseHeaders.set("X-Content-Type-Options", "nosniff");
    responseHeaders.set("Referrer-Policy", "no-referrer");

    const isSse =
      isStream && (contentType || "").toLowerCase().includes("text/event-stream");
    if (isSse && upstreamResponse.body) {
      streamTransferred = true;
      let lastExtendAt = Date.now();
      const tapped = tapStreamUsage(
        upstreamResponse.body,
        (actualTokens, cancelled, limitExceeded) => {
          const done = (async () => {
            if (limitExceeded && actualTokens === null) {
              // 超限截断且无 usage：上游已实际生成，保留全部预扣。
              reservation.settled = true;
            } else if (cancelled && actualTokens === null) {
              await failQuota(env, reservation, reservation.estimatedInputTokens);
            } else {
              await settleQuota(env, reservation, actualTokens);
            }
            await slot.release();
          })();
          if (ctx && typeof ctx.waitUntil === "function") ctx.waitUntil(done);
        },
        () => {
          const nowMs = Date.now();
          if (nowMs - lastExtendAt < 5 * 60 * 1000) return;
          lastExtendAt = nowMs;
          const extending = slot.extend();
          if (ctx && typeof ctx.waitUntil === "function") {
            ctx.waitUntil(extending);
          }
        },
        {
          maxBytes: streamMaxBytes(env),
          maxDurationMs: streamMaxDurationMs(env),
        },
      );
      return new Response(tapped, {
        status: upstreamResponse.status,
        headers: responseHeaders,
      });
    }

    // 非流式：读完正文解析 usage 结算后原样返回。
    const { text, truncated } = await readResponseTextBounded(
      upstreamResponse,
      20 * 1024 * 1024,
      upstreamTimeoutMs(env, settings),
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
    let upstreamError = false;
    try {
      const parsed = JSON.parse(text);
      actualTokens = usageTotalTokens(parsed && parsed.usage);
      upstreamError = Boolean(parsed && parsed.error);
    } catch {
      actualTokens = null;
    }
    if (upstreamError && actualTokens === null) {
      // 上游 200 包 error 对象：按失败扣次数+输入估算，不当成功结算，
      // 也不把上游错误原文透传给客户端。
      await failQuota(env, reservation, reservation.estimatedInputTokens);
      throw new ApiError(
        502, "上游服务异常，请稍后重试", "api_error", "upstream_error",
      );
    }
    await settleQuota(env, reservation, actualTokens);
    return new Response(text, {
      status: upstreamResponse.status,
      headers: responseHeaders,
    });
  } finally {
    if (!streamTransferred) await slot.release();
  }
}

// ===== 管理后台 /admin =====
// 鉴权：账号密码（ADMIN_USERNAME + secret 里的 PBKDF2 哈希，登录后
// 用独立 secret ADMIN_SESSION_SECRET 签发 12 小时 HMAC 会话令牌）、
// secret ADMIN_TOKEN，或 ADMIN_EMAILS / ADMIN_GITHUB_IDS 白名单账号
// 的 huli 令牌。密码哈希与会话密钥都只走 secret、绝不进仓库：仅凭
// 仓库内容无法伪造会话。未配置任何一种时后台接口 503
// admin_not_configured，业务接口完全不受影响。
// 后台表（admin_settings/account_admin/model_usage_daily/admin_audit）
// 未迁移时设置 fail-closed（开关关闭、health 不放量），写操作 503 提示先跑 schema.sql。
const ADMIN_TABLES = [
  "admin_settings", "account_admin", "model_usage_daily", "admin_audit",
];

function adminTokenConfigured(env) {
  // 至少 32 位且通过熵粗检（防 "aaaa…" 之类凑长度的弱令牌）。
  return secretEntropyOk(env.ADMIN_TOKEN);
}

// 会话签名独立高熵 secret（至少 32 位随机串）：未配置时账号密码
// 登录 fail-closed，绝不退回用密码哈希签名（哈希一旦泄露/进仓库
// 即可离线伪造会话）。
function adminSessionSecret(env) {
  const value = typeof env.ADMIN_SESSION_SECRET === "string"
    ? env.ADMIN_SESSION_SECRET.trim() : "";
  return secretEntropyOk(value) ? value : "";
}

// 密码只存 PBKDF2-SHA256 哈希（格式 pbkdf2-sha256$迭代$盐b64$哈希b64），
// 只用 wrangler secret put ADMIN_PASSWORD_HASH 设置，哈希与明文都
// 不进仓库。旧名 ADMIN_PASSWORD_HASH_OVERRIDE 曾进过公开 git
// 历史：只要该 secret 还残留（无论新名是否已配），账号密码登录
// 一律 fail-closed 且 /health 不放量，强制运营删旧名、换新密码
// +新哈希（见 README「旧密码哈希轮换」）。绝不再读旧名的值，
// 避免轮换只设新名时被旧名静默覆盖。
function adminPasswordHashLegacyPresent(env) {
  return typeof env.ADMIN_PASSWORD_HASH_OVERRIDE === "string" &&
    env.ADMIN_PASSWORD_HASH_OVERRIDE.trim() !== "";
}

function adminPasswordHash(env) {
  if (adminPasswordHashLegacyPresent(env)) return "";
  return typeof env.ADMIN_PASSWORD_HASH === "string"
    ? env.ADMIN_PASSWORD_HASH.trim() : "";
}

// 严格校验哈希格式：迭代 1000..100000（Workers PBKDF2 上限）、
// 盐解码后至少 16 字节、哈希解码后恰 32 字节、base64 合法。
// 格式坏时按未配置处理（登录 503），绝不在登录路径抛错变 500。
function parseAdminPasswordHash(env) {
  const value = adminPasswordHash(env);
  const match = /^pbkdf2-sha256\$(\d+)\$([A-Za-z0-9+/]+={0,2})\$([A-Za-z0-9+/]+={0,2})$/
    .exec(value);
  if (!match) return null;
  const iterations = Number(match[1]);
  if (!Number.isSafeInteger(iterations) ||
      iterations < 1000 || iterations > 100000) return null;
  try {
    const salt = base64ToBytes(match[2]);
    const hash = base64ToBytes(match[3]);
    if (salt.length < 16 || hash.length !== 32) return null;
    return { iterations, salt, hash };
  } catch {
    return null;
  }
}

function adminPasswordHashConfigured(env) {
  return parseAdminPasswordHash(env) !== null;
}

// 账号密码登录可用 = 新名哈希格式合法 + 无旧名残留 + 会话
// secret 已配且够强，缺一 fail-closed。
function adminPasswordConfigured(env) {
  return adminPasswordHashConfigured(env) && Boolean(adminSessionSecret(env));
}

function adminUsername(env) {
  const value = typeof env.ADMIN_USERNAME === "string"
    ? env.ADMIN_USERNAME.trim() : "";
  return value || "huli";
}

function base64ToBytes(text) {
  const binary = atob(text);
  return Uint8Array.from(binary, (ch) => ch.charCodeAt(0));
}

function bytesToHex(bytes) {
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function verifyAdminPassword(env, username, password) {
  const parsed = parseAdminPasswordHash(env);
  if (!parsed) return false;
  let bits;
  try {
    const key = await crypto.subtle.importKey(
      "raw", new TextEncoder().encode(password), "PBKDF2", false,
      ["deriveBits"],
    );
    bits = await crypto.subtle.deriveBits(
      {
        name: "PBKDF2", hash: "SHA-256",
        salt: parsed.salt,
        iterations: parsed.iterations,
      },
      key, 256,
    );
  } catch {
    return false;
  }
  const [userOk, passOk] = await Promise.all([
    sha256Hex(username).then((h) =>
      sha256Hex(adminUsername(env)).then((expected) =>
        constantTimeEqual(h, expected))),
    Promise.resolve(constantTimeEqual(
      bytesToHex(new Uint8Array(bits)),
      bytesToHex(parsed.hash),
    )),
  ]);
  return userOk && passOk;
}

// 会话令牌 adm2.<过期毫秒>.<HMAC hex>，签名密钥取独立 secret
// ADMIN_SESSION_SECRET，并绑定管理员用户名与当前密码哈希指纹：
// 只轮换密码哈希（不换会话 secret）也立即作废全部已签发会话，
// 不用等 12 小时过期。旧 adm1 会话（曾用密码哈希签名）一律拒绝。
// 旧哈希泄露轮换时仍须同轮换会话 secret（见 README），双保险。
async function adminSessionSignature(env, expiresAt) {
  const key = await crypto.subtle.importKey(
    "raw", new TextEncoder().encode(adminSessionSecret(env)),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign"],
  );
  const hashFingerprint = (await sha256Hex(adminPasswordHash(env)))
    .slice(0, 32);
  const signature = await crypto.subtle.sign(
    "HMAC", key,
    new TextEncoder().encode(
      `huli-admin-session:v2:${adminUsername(env)}:${hashFingerprint}:${expiresAt}`,
    ),
  );
  return bytesToHex(new Uint8Array(signature));
}

async function issueAdminSession(env) {
  const expiresAt = Date.now() + 12 * HOUR_MS;
  return `adm2.${expiresAt}.${await adminSessionSignature(env, expiresAt)}`;
}

async function verifyAdminSession(env, presented) {
  const match = /^adm2\.(\d+)\.([0-9a-f]{64})$/.exec(presented);
  if (!match || !adminPasswordConfigured(env)) return false;
  const expiresAt = Number(match[1]);
  if (!Number.isFinite(expiresAt) || expiresAt <= Date.now() ||
      expiresAt > Date.now() + 12 * HOUR_MS + 60_000) return false;
  return constantTimeEqual(
    match[2], await adminSessionSignature(env, expiresAt),
  );
}

function adminWhitelistConfigured(env) {
  return parseCsvEnv(env.ADMIN_EMAILS).length > 0 ||
    parseCsvEnv(env.ADMIN_GITHUB_IDS).length > 0;
}

async function adminTablesReady(env) {
  try {
    const result = await env.DB.prepare(
      `SELECT name FROM sqlite_master WHERE type = 'table' AND name IN (${ADMIN_TABLES.map(() => "?").join(", ")})`,
    ).bind(...ADMIN_TABLES).all();
    return (result.results || []).length === ADMIN_TABLES.length;
  } catch {
    return false;
  }
}

async function requireAdmin(request, env, ctx) {
  if (
    !adminPasswordConfigured(env) && !adminTokenConfigured(env) &&
    !adminWhitelistConfigured(env)
  ) {
    throw new ApiError(
      503,
      "管理后台尚未启用：请先用 secret 配置账号密码（ADMIN_PASSWORD_HASH + ADMIN_SESSION_SECRET），或设置 secret ADMIN_TOKEN（至少 32 位随机串），或填写 ADMIN_EMAILS / ADMIN_GITHUB_IDS 白名单",
      "api_error", "admin_not_configured",
    );
  }
  const authorization = request.headers.get("Authorization") || "";
  const match = /^Bearer\s+(.+)$/i.exec(authorization.trim());
  const presented = match ? match[1].trim() : "";
  if (presented && await verifyAdminSession(env, presented)) {
    return { actor: `admin:${adminUsername(env)}` };
  }
  if (presented && adminTokenConfigured(env)) {
    const [a, b] = await Promise.all([
      sha256Hex(presented),
      sha256Hex(env.ADMIN_TOKEN.trim()),
    ]);
    if (constantTimeEqual(a, b)) return { actor: "admin_token" };
  }
  if (presented && adminWhitelistConfigured(env)) {
    try {
      const { account } = await requireAccount(request, env, ctx);
      const emails = parseCsvEnv(env.ADMIN_EMAILS)
        .map((value) => canonicalEmail(value));
      const githubIds = parseCsvEnv(env.ADMIN_GITHUB_IDS)
        .map((value) => Number(value));
      if (
        (account.email && emails.includes(canonicalEmail(account.email))) ||
        (account.github_id && githubIds.includes(Number(account.github_id)))
      ) {
        return { actor: `account:${account.id}`, account };
      }
    } catch (error) {
      if (error instanceof ApiError && error.code === "account_disabled") {
        throw error;
      }
      // 不是有效 huli 令牌：落到下面统一 401，不泄露细节。
    }
  }
  throw new ApiError(
    401, "登录已失效或凭据不正确", "authentication_error", "admin_unauthorized",
  );
}

function adminAuditStatement(env, actor, action, target, detail) {
  return env.DB.prepare(
    `INSERT INTO admin_audit (id, actor, action, target, detail, created_at)
     VALUES (?, ?, ?, ?, ?, ?)`,
  ).bind(
    crypto.randomUUID(), actor, action, target || null,
    detail ? JSON.stringify(detail).slice(0, 1000) : null, Date.now(),
  );
}

// 审计绝不吞错：写失败抛 503 audit_unavailable。写操作尽量把
// 审计语句放进同一 D1 batch 事务（设置/同步/用户操作），审计
// 失败则整批回滚，不会出现「操作生效但无审计」。登录成功审计
// 在签发会话前写，失败不发会话。
async function adminAudit(env, actor, action, target, detail) {
  try {
    await adminAuditStatement(env, actor, action, target, detail).run();
  } catch {
    throw new ApiError(
      503, "审计记录写入失败，操作未完成，请稍后重试",
      "api_error", "audit_unavailable",
    );
  }
}

// 探测/限流类审计（未鉴权 401、429）：按 IP+动作每小时至多写
// 20 条，防攻击者用审计表本身刷写放大；超限跳过审计但原始
// 401/429 照常返回。IP 只存加 pepper 哈希。
async function adminAuditThrottled(env, ctx, request, actor, action, detail) {
  try {
    const ip = clientIp(request) || "unknown";
    const claim = await claimRateLimit(
      env, ctx, `admin_audit_${action}`, ip, 20, HOUR_MS,
    );
    if (!claim.ok) return;
    const ipHash = (await rateLimitKey(env, "admin_audit_ip", ip)).slice(-16);
    await adminAudit(env, actor, action, null, { ...detail, ip_hash: ipHash });
  } catch {
    // 探测审计失败不掩盖原始 401/429。
  }
}

async function runAdminBatch(env, statements) {
  try {
    if (typeof env.DB.batch === "function") return await env.DB.batch(statements);
    const results = [];
    for (const statement of statements) results.push(await statement.run());
    return results;
  } catch (error) {
    if (error instanceof ApiError) throw error;
    // batch 内含审计语句：失败可能是审计表缺失/写入失败，统一
    // 503 且整批未生效（D1 batch 事务），不静默半成功。
    throw new ApiError(
      503, "操作未完成（可能审计或数据表未就绪），请稍后重试",
      "api_error", "audit_unavailable",
    );
  }
}

function adminMigrationRequired() {
  return new ApiError(
    503,
    "后台数据表尚未迁移：请先执行 npx wrangler d1 execute huli-gateway --remote --file=./schema.sql 再使用此功能（未迁移时开关 fail-closed 关闭）",
    "api_error", "admin_migration_required",
  );
}

function effectiveSettingsView(env, settingsState) {
  const settings = settingsState.values;
  const allow = modelAllowlistFromEnv(env, settings);
  return {
    ready: settingsState.ready,
    degraded: Boolean(settingsState.degraded),
    invalid_keys: settingsState.invalid_keys || [],
    overrides: settings,
    effective: {
      allowed_models: [...allow.explicit],
      allowed_models_mode: allow.mode,
      daily_request_limit: dailyLimit(env, settings),
      daily_token_limit: dailyTokenLimit(env, settings),
      max_output_tokens: maxOutputTokens(env, settings),
      rate_limit_per_minute: minuteLimit(env, settings),
      global_daily_request_limit: globalDailyRequestLimit(env, settings),
      global_daily_token_limit: globalDailyTokenLimit(env, settings),
      max_concurrent_per_account: maxConcurrentPerAccount(env, settings),
      max_concurrent_global: maxConcurrentGlobal(env, settings),
      chat_enabled: chatEnabled(env, settings),
      registration_enabled: registrationEnabled(env, settings),
      models_enabled: modelsEnabled(env, settings),
      model_auto_sync_enabled: modelAutoSyncEnabled(env, settings),
      token_ttl_days: tokenTtlDays(env, settings),
      token_max_active: maxActiveTokens(env, settings),
      registration_ip_daily_limit: registrationIpDailyLimit(env, settings),
      global_registration_daily_limit:
        globalRegistrationDailyLimit(env, settings),
      global_registration_hourly_limit:
        globalRegistrationHourlyLimit(env, settings),
      email_code_global_daily_limit:
        emailCodeGlobalDailyLimit(env, settings),
      email_code_global_hourly_limit:
        emailCodeGlobalHourlyLimit(env, settings),
      upstream_timeout_ms: upstreamTimeoutMs(env, settings),
      model_auto_sync_last_at: settings.model_auto_sync_last_at || null,
      model_auto_sync_status: settings.model_auto_sync_status || null,
    },
    env_defaults: {
      allowed_models: [...modelAllowlistFromEnv(env).explicit],
      daily_request_limit: dailyLimit(env),
      daily_token_limit: dailyTokenLimit(env),
      max_output_tokens: maxOutputTokens(env),
      rate_limit_per_minute: minuteLimit(env),
      global_daily_request_limit: globalDailyRequestLimit(env),
      global_daily_token_limit: globalDailyTokenLimit(env),
      max_concurrent_per_account: maxConcurrentPerAccount(env),
      max_concurrent_global: maxConcurrentGlobal(env),
      registration_enabled: registrationEnabled(env),
      models_enabled: modelsEnabled(env),
      model_auto_sync_enabled: modelAutoSyncEnabled(env),
      token_ttl_days: tokenTtlDays(env),
      token_max_active: maxActiveTokens(env),
      registration_ip_daily_limit: registrationIpDailyLimit(env),
      global_registration_daily_limit: globalRegistrationDailyLimit(env),
      global_registration_hourly_limit: globalRegistrationHourlyLimit(env),
      email_code_global_daily_limit: emailCodeGlobalDailyLimit(env),
      email_code_global_hourly_limit: emailCodeGlobalHourlyLimit(env),
      upstream_timeout_ms: upstreamTimeoutMs(env, settings),
    },
  };
}

function dayOffsetString(day, offset) {
  const date = new Date(`${day}T00:00:00Z`);
  date.setUTCDate(date.getUTCDate() + offset);
  return date.toISOString().slice(0, 10);
}

async function adminOverview(env) {
  const { day, resetAtMs } = beijingDay();
  const todayStartMs = resetAtMs - DAY_MS;
  const settingsState = await loadAdminSettings(env);
  const tablesReady = await adminTablesReady(env);
  const one = async (sql, ...binds) => {
    const row = await env.DB.prepare(sql).bind(...binds).first()
      .catch(() => null);
    return row || {};
  };
  const users = await one(
    `SELECT COUNT(*) AS total,
            SUM(CASE WHEN created_at >= ? THEN 1 ELSE 0 END) AS new_today
       FROM accounts`,
    todayStartMs,
  );
  const today = await one(
    `SELECT count, tokens FROM global_usage_daily WHERE day = ?`, day,
  );
  const last7 = await one(
    `SELECT COALESCE(SUM(count), 0) AS count,
            COALESCE(SUM(tokens), 0) AS tokens
       FROM global_usage_daily WHERE day >= ? AND day <= ?`,
    dayOffsetString(day, -6), day,
  );
  const activeToday = await one(
    `SELECT COUNT(*) AS n FROM usage_daily WHERE day = ? AND count > 0`, day,
  );
  const inFlight = await one(
    `SELECT COUNT(*) AS n FROM chat_in_flight WHERE expires_at > ?`,
    Date.now(),
  );
  const topUsersResult = await env.DB.prepare(
    `SELECT a.id, a.display_name, a.email, a.github_id, a.provider,
            u.count AS today_count, u.tokens AS today_tokens
       FROM usage_daily u JOIN accounts a ON a.id = u.account_id
      WHERE u.day = ? ORDER BY u.tokens DESC LIMIT 10`,
  ).bind(day).all().catch(() => ({ results: [] }));
  let topModels = [];
  if (tablesReady) {
    const result = await env.DB.prepare(
      `SELECT model, count, tokens FROM model_usage_daily
        WHERE day = ? ORDER BY tokens DESC LIMIT 10`,
    ).bind(day).all().catch(() => ({ results: [] }));
    topModels = result.results || [];
  }
  return {
    day,
    reset_at: new Date(resetAtMs).toISOString(),
    admin_tables_ready: tablesReady,
    users: {
      total: Number(users.total) || 0,
      new_today: Number(users.new_today) || 0,
      active_today: Number(activeToday.n) || 0,
    },
    today: {
      count: Number(today.count) || 0,
      tokens: Number(today.tokens) || 0,
    },
    last_7_days: {
      count: Number(last7.count) || 0,
      tokens: Number(last7.tokens) || 0,
    },
    in_flight: Number(inFlight.n) || 0,
    top_users_today: topUsersResult.results || [],
    top_models_today: topModels,
    settings: effectiveSettingsView(env, settingsState),
    configured: {
      upstream: upstreamConfigured(env),
      mail: mailConfigured(env),
      admin_token: adminTokenConfigured(env),
      admin_whitelist: adminWhitelistConfigured(env),
      admin_session_secret: Boolean(adminSessionSecret(env)),
      admin_password_hash_legacy_override:
        adminPasswordHashLegacyPresent(env),
      admin_settings_degraded: Boolean(settingsState.degraded),
      admin_settings_invalid_keys: settingsState.invalid_keys || [],
      admin_password: adminPasswordConfigured(env),
    },
  };
}

const ADMIN_USER_SORTS = {
  today_tokens: "today_tokens DESC",
  today_count: "today_count DESC",
  total_tokens: "total_tokens DESC",
  total_count: "total_count DESC",
  created: "a.created_at DESC",
  // last_used_at 在拆分查询后合并，主查询先按注册时间取页、再页内重排。
  last_used: "a.created_at DESC",
};

async function adminListUsers(env, url) {
  const { day } = beijingDay();
  const tablesReady = await adminTablesReady(env);
  const q = (url.searchParams.get("q") || "").trim().slice(0, 100);
  const sort = ADMIN_USER_SORTS[url.searchParams.get("sort")]
    ? url.searchParams.get("sort")
    : "today_tokens";
  const page = Math.min(
    1000, Math.max(1, parsePositiveInt(url.searchParams.get("page"), 1)),
  );
  const pageSize = Math.min(
    100, parsePositiveInt(url.searchParams.get("page_size"), 20),
  );
  // LIKE 通配符转义：搜索词里的 %/_ 按字面匹配，不当通配符扫全表。
  const likeQ = q.replace(/[\\%_]/g, (ch) => `\\${ch}`);
  const where = q
    ? `WHERE (a.email LIKE ? ESCAPE '\\' OR a.display_name LIKE ? ESCAPE '\\'
              OR a.id = ? OR CAST(a.github_id AS TEXT) = ?)`
    : "";
  const whereBinds = q ? [`%${likeQ}%`, `%${likeQ}%`, q, q] : [];
  const countRow = await env.DB.prepare(
    `SELECT COUNT(*) AS n FROM accounts a ${where}`,
  ).bind(...whereBinds).first();
  // 主查询只 join 今日用量与累计用量两个聚合；令牌状态与后台备注拆成
  // 按本页 id 的单独查询再合并。旧版一条大 join（令牌子查询 +
  // account_admin join + LIMIT/OFFSET 绑参）在真实 D1 上整页 500，
  // 本地 SQLite 却正常，故拆开并把已校验的分页整数直接内联。
  const result = await env.DB.prepare(
    `SELECT a.id, a.github_id, a.email, a.display_name, a.avatar_url,
            a.provider, a.created_at, a.updated_at,
            COALESCE(u.count, 0) AS today_count,
            COALESCE(u.tokens, 0) AS today_tokens,
            COALESCE(t.total_count, 0) AS total_count,
            COALESCE(t.total_tokens, 0) AS total_tokens
       FROM accounts a
       LEFT JOIN usage_daily u ON u.account_id = a.id AND u.day = ?
       LEFT JOIN (
         SELECT account_id, SUM(count) AS total_count,
                SUM(tokens) AS total_tokens
           FROM usage_daily GROUP BY account_id
       ) t ON t.account_id = a.id
       ${where}
      ORDER BY ${ADMIN_USER_SORTS[sort]}
      LIMIT ${pageSize} OFFSET ${(page - 1) * pageSize}`,
  ).bind(day, ...whereBinds).all();
  const users = result.results || [];
  if (users.length) {
    const ids = users.map((user) => user.id);
    const marks = ids.map(() => "?").join(", ");
    const tokenRows = await env.DB.prepare(
      `SELECT account_id, MAX(last_used_at) AS last_used_at,
              SUM(CASE WHEN revoked_at IS NULL AND expires_at > ?
                       THEN 1 ELSE 0 END) AS active_tokens
         FROM tokens WHERE account_id IN (${marks})
        GROUP BY account_id`,
    ).bind(Date.now(), ...ids).all().catch(() => ({ results: [] }));
    const tokenById = new Map(
      (tokenRows.results || []).map((row) => [row.account_id, row]),
    );
    let adminById = new Map();
    if (tablesReady) {
      const adminRows = await env.DB.prepare(
        `SELECT account_id, disabled, request_limit, token_limit, note
           FROM account_admin WHERE account_id IN (${marks})`,
      ).bind(...ids).all().catch(() => ({ results: [] }));
      adminById = new Map(
        (adminRows.results || []).map((row) => [row.account_id, row]),
      );
    }
    for (const user of users) {
      const token = tokenById.get(user.id) || {};
      const admin = adminById.get(user.id) || {};
      user.last_used_at = token.last_used_at ?? null;
      user.active_tokens = Number(token.active_tokens) || 0;
      user.disabled = Number(admin.disabled) === 1 ? 1 : 0;
      user.request_limit = admin.request_limit ?? null;
      user.token_limit = admin.token_limit ?? null;
      user.note = admin.note ?? null;
    }
  }
  if (sort === "last_used") {
    users.sort((a, b) => (b.last_used_at || 0) - (a.last_used_at || 0));
  }
  return {
    day,
    page,
    page_size: pageSize,
    total: Number(countRow && countRow.n) || 0,
    users,
  };
}
async function adminUserDetail(env, accountId) {
  const { day } = beijingDay();
  const account = await env.DB.prepare(
    `SELECT id, github_id, email, display_name, avatar_url, provider,
            created_at, updated_at FROM accounts WHERE id = ?`,
  ).bind(accountId).first();
  if (!account) {
    throw new ApiError(404, "用户不存在", "invalid_request_error", "user_not_found");
  }
  const usage = await env.DB.prepare(
    `SELECT day, count, tokens FROM usage_daily
      WHERE account_id = ? AND day <= ?
      ORDER BY day DESC LIMIT 30`,
  ).bind(accountId, day).all();
  const totals = await env.DB.prepare(
    `SELECT COALESCE(SUM(count), 0) AS count,
            COALESCE(SUM(tokens), 0) AS tokens
       FROM usage_daily WHERE account_id = ?`,
  ).bind(accountId).first();
  const tokenInfo = await env.DB.prepare(
    `SELECT COUNT(*) AS total,
            SUM(CASE WHEN revoked_at IS NULL AND expires_at > ?
                     THEN 1 ELSE 0 END) AS active,
            MAX(last_used_at) AS last_used_at,
            MAX(expires_at) AS latest_expires_at
       FROM tokens WHERE account_id = ?`,
  ).bind(Date.now(), accountId).first();
  const inFlight = await env.DB.prepare(
    `SELECT COUNT(*) AS n FROM chat_in_flight
      WHERE account_id = ? AND expires_at > ?`,
  ).bind(accountId, Date.now()).first().catch(() => null);
  return {
    account,
    admin: await getAccountAdmin(env, accountId),
    usage_last_30_days: usage.results || [],
    totals: {
      count: Number(totals && totals.count) || 0,
      tokens: Number(totals && totals.tokens) || 0,
    },
    tokens: {
      total: Number(tokenInfo && tokenInfo.total) || 0,
      active: Number(tokenInfo && tokenInfo.active) || 0,
      last_used_at: tokenInfo ? tokenInfo.last_used_at : null,
      latest_expires_at: tokenInfo ? tokenInfo.latest_expires_at : null,
    },
    in_flight: Number(inFlight && inFlight.n) || 0,
  };
}

function accountAdminUpsertStatement(env, accountId, fields) {
  const now = Date.now();
  // 单条原子 upsert，只更新本次传入字段：并发的停用/改额度/改备注
  // 互不覆盖（旧读-合并-写会把刚停用的账号洗回启用）。
  const allowed = ["disabled", "request_limit", "token_limit", "note"];
  const provided = allowed.filter((key) => Object.hasOwn(fields, key));
  const insertValues = {
    disabled: fields.disabled ?? 0,
    request_limit: fields.request_limit ?? null,
    token_limit: fields.token_limit ?? null,
    note: fields.note || null,
  };
  const updateSet = provided
    .map((key) => `${key} = excluded.${key}`)
    .concat("updated_at = excluded.updated_at")
    .join(", ");
  return env.DB.prepare(
    `INSERT INTO account_admin
       (account_id, disabled, request_limit, token_limit, note, updated_at)
     VALUES (?, ?, ?, ?, ?, ?)
     ON CONFLICT(account_id) DO UPDATE SET ${updateSet}`,
  ).bind(
    accountId, insertValues.disabled, insertValues.request_limit,
    insertValues.token_limit, insertValues.note, now,
  );
}

function parseAdminLimitInput(value, cap, label) {
  if (value === null || value === undefined || value === "") return null;
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed <= 0 || parsed > cap) {
    throw new ApiError(
      400, `${label}必须是 1 到 ${cap} 之间的整数，或留空恢复默认`,
      "invalid_request_error", "invalid_limit",
    );
  }
  return parsed;
}

async function adminUserAction(request, env, actor, accountId) {
  if (!(await adminTablesReady(env))) throw adminMigrationRequired();
  const account = await env.DB.prepare(
    "SELECT id, email, github_id, display_name FROM accounts WHERE id = ?",
  ).bind(accountId).first();
  if (!account) {
    throw new ApiError(404, "用户不存在", "invalid_request_error", "user_not_found");
  }
  const body = await readJsonBody(request);
  const action = typeof body.action === "string" ? body.action : "";
  const now = Date.now();
  let result = { ok: true, action };
  // 审计语句与操作同批事务：审计写不进则操作整批回滚。
  const auditStmt = (detail) => adminAuditStatement(
    env, actor, `user.${action}`, accountId,
    { email: account.email || null, ...detail },
  );
  if (action === "disable" || action === "enable") {
    const disabled = action === "disable" ? 1 : 0;
    const statements = [
      accountAdminUpsertStatement(env, accountId, { disabled }),
    ];
    if (disabled) {
      statements.push(env.DB.prepare(
        "UPDATE tokens SET revoked_at = ? WHERE account_id = ? AND revoked_at IS NULL",
      ).bind(now, accountId));
    }
    statements.push(auditStmt({}));
    await runAdminBatch(env, statements);
    result.admin = await getAccountAdmin(env, accountId);
  } else if (action === "set_limits") {
    const limits = {
      request_limit: parseAdminLimitInput(body.request_limit, 100_000, "每日次数上限"),
      token_limit: parseAdminLimitInput(body.token_limit, 100_000_000, "每日 token 上限"),
    };
    await runAdminBatch(env, [
      accountAdminUpsertStatement(env, accountId, limits),
      auditStmt(limits),
    ]);
    result.admin = await getAccountAdmin(env, accountId);
  } else if (action === "set_note") {
    const note = typeof body.note === "string" ? body.note.trim() : "";
    if (note.length > 200) {
      throw new ApiError(400, "备注不超过 200 字", "invalid_request_error", "invalid_note");
    }
    await runAdminBatch(env, [
      accountAdminUpsertStatement(env, accountId, { note }),
      auditStmt({}),
    ]);
    result.admin = await getAccountAdmin(env, accountId);
  } else if (action === "revoke_tokens") {
    const results = await runAdminBatch(env, [
      env.DB.prepare(
        "UPDATE tokens SET revoked_at = ? WHERE account_id = ? AND revoked_at IS NULL",
      ).bind(now, accountId),
      auditStmt({}),
    ]);
    result.revoked = changesOf(results[0]);
  } else if (action === "reset_usage") {
    const { day: today } = beijingDay();
    const day = typeof body.day === "string" && /^\d{4}-\d{2}-\d{2}$/.test(body.day)
      ? body.day
      : today;
    const used = await env.DB.prepare(
      "SELECT count, tokens FROM usage_daily WHERE account_id = ? AND day = ?",
    ).bind(accountId, day).first();
    const freed = {
      count: Number(used && used.count) || 0,
      tokens: Number(used && used.tokens) || 0,
    };
    const statements = [
      env.DB.prepare(
        `UPDATE global_usage_daily
            SET count = MAX(count - ?, 0), tokens = MAX(tokens - ?, 0),
                updated_at = ?
          WHERE day = ?`,
      ).bind(freed.count, freed.tokens, now, day),
      env.DB.prepare(
        "DELETE FROM usage_daily WHERE account_id = ? AND day = ?",
      ).bind(accountId, day),
      auditStmt({ day, freed }),
    ];
    await runAdminBatch(env, statements);
    result.day = day;
    result.freed = freed;
  } else if (action === "delete") {
    const inFlight = await env.DB.prepare(
      `SELECT COUNT(*) AS n FROM chat_in_flight
        WHERE account_id = ? AND expires_at > ?`,
    ).bind(accountId, now).first().catch(() => null);
    if (inFlight && Number(inFlight.n) > 0) {
      throw new ApiError(
        409, "该用户有正在进行的对话，结束后再删除",
        "invalid_request_error", "user_in_flight_chat",
      );
    }
    const currentAdmin = await getAccountAdmin(env, accountId);
    const tombstoneKeys = currentAdmin && currentAdmin.disabled
      ? await adminDeletedKeys(env, {
          email: account.email, githubId: account.github_id,
        })
      : [];
    const statements = [
      // 停用账号删号留身份墓碑（1 年），防立即重注册洗处置。
      ...tombstoneKeys.map((key) =>
        env.DB.prepare(
          `INSERT INTO rate_limits (key, window_start, count, updated_at)
           VALUES (?, ?, 1, ?)
           ON CONFLICT(key, window_start) DO UPDATE
              SET count = 1, updated_at = excluded.updated_at`,
        ).bind(key, now + 365 * DAY_MS, now)),
      env.DB.prepare("DELETE FROM tokens WHERE account_id = ?").bind(accountId),
      env.DB.prepare("DELETE FROM usage_daily WHERE account_id = ?").bind(accountId),
      env.DB.prepare("DELETE FROM account_admin WHERE account_id = ?").bind(accountId),
      env.DB.prepare(
        "DELETE FROM bind_requests WHERE initiator_account_id = ? OR other_account_id = ?",
      ).bind(accountId, accountId),
      env.DB.prepare("DELETE FROM chat_in_flight WHERE account_id = ?").bind(accountId),
      env.DB.prepare("DELETE FROM accounts WHERE id = ?").bind(accountId),
      auditStmt({}),
    ];
    await runAdminBatch(env, statements);
    result.deleted = true;
  } else {
    throw new ApiError(400, "未知操作", "invalid_request_error", "invalid_action");
  }
  return result;
}

async function adminUpdateSettings(request, env, actor) {
  if (!(await adminTablesReady(env))) throw adminMigrationRequired();
  const body = await readJsonBody(request);
  const values = body && typeof body.values === "object" && body.values
    ? body.values
    : null;
  if (!values) {
    throw new ApiError(400, "缺少 values", "invalid_request_error", "invalid_settings");
  }
  const updates = new Map(); // key -> string value, null = 删除覆盖
  let modelsRestore = null;
  for (const [key, value] of Object.entries(values)) {
    if (Object.hasOwn(ADMIN_NUMERIC_SETTINGS, key)) {
      updates.set(
        key,
        value === null || value === ""
          ? null
          : String(parseAdminLimitInput(value, ADMIN_NUMERIC_SETTINGS[key], key)),
      );
    } else if (key === "allowed_models") {
      if (value === null || value === "") {
        // 恢复 env 默认：env 清单可能含上游已不存在的模型（如上游
        // 下线后 wrangler.toml 没跟改），直接删覆盖会把不存在的模型
        // 重新开放给用户。恢复时先拉上游清单过滤，只保留上游真实
        // 存在的，并把过滤结果写成覆盖；拉不到上游或过滤后为空时
        // 报错且不改动现有白名单。
        if (!upstreamConfigured(env)) {
          throw new ApiError(
            503,
            "上游尚未配置，无法核对 env 默认模型，已保留现有白名单",
            "api_error", "upstream_not_configured",
          );
        }
        let upstreamIds;
        try {
          upstreamIds = await fetchUpstreamModelIds(env);
        } catch {
          throw new ApiError(
            502,
            "上游模型列表拉取失败，无法核对 env 默认模型，已保留现有白名单",
            "api_error", "upstream_models_unavailable",
          );
        }
        const envAllow = modelAllowlistFromEnv(env);
        if (envAllow.mode !== "explicit") {
          // env 通配/未配置时恢复默认等于全量开放上游，拒绝执行。
          throw new ApiError(
            400,
            "env ALLOWED_MODELS 不是显式清单，恢复默认会全量开放上游，已保留现有白名单；请先把 ALLOWED_MODELS 改成显式模型清单",
            "invalid_request_error", "env_models_not_explicit",
          );
        }
        const upstream = [...upstreamIds].filter(isValidModelId);
        const upstreamSet = new Set(upstream);
        const kept = upstream.filter((id) => envAllow.explicit.has(id));
        const dropped = [...envAllow.explicit]
          .filter((id) => !upstreamSet.has(id));
        if (!kept.length) {
          throw new ApiError(
            400,
            "env 默认模型在上游都不存在，已保留现有白名单；请在模型页手动勾选，或先改 wrangler.toml 的 ALLOWED_MODELS",
            "invalid_request_error", "env_models_not_in_upstream",
          );
        }
        updates.set(key, kept.join(","));
        modelsRestore = { kept, dropped };
      } else {
        const models = normalizeAllowedModelsInput(value);
        if (!models) {
          throw new ApiError(
            400,
            "模型清单必须是非空的显式模型 id 列表，不允许 * 通配",
            "invalid_request_error", "invalid_allowed_models",
          );
        }
        updates.set(key, models.join(","));
      }
    } else if (
      key === "chat_enabled" || key === "registration_enabled" ||
      key === "model_auto_sync_enabled" || key === "models_enabled"
    ) {
      // 布尔严格解析：只认 true/false/"1"/"0"/null，"false" 字符串
      // 等一律 400，绝不误判为开启。
      if (value !== null && value !== true && value !== false &&
          value !== "1" && value !== "0") {
        throw new ApiError(
          400, `设置项 ${key} 必须是布尔值`, "invalid_request_error",
          "invalid_settings",
        );
      }
      updates.set(
        key,
        value === null ? null : value === false || value === "0" ? "0" : "1",
      );
    } else {
      throw new ApiError(
        400, `未知设置项：${key}`, "invalid_request_error", "invalid_settings",
      );
    }
  }
  const now = Date.now();
  const statements = [...updates.entries()].map(([key, value]) =>
    value === null
      ? env.DB.prepare("DELETE FROM admin_settings WHERE key = ?").bind(key)
      : env.DB.prepare(
          `INSERT INTO admin_settings (key, value, updated_at)
           VALUES (?, ?, ?)
           ON CONFLICT(key) DO UPDATE SET
             value = excluded.value, updated_at = excluded.updated_at`,
        ).bind(key, value, now),
  );
  // 设置变更与审计同批事务：审计失败整批回滚，不静默无审计生效。
  statements.push(adminAuditStatement(env, actor, "settings.update", null, {
    values: Object.fromEntries(updates),
  }));
  await runAdminBatch(env, statements);
  adminSettingsCache = null;
  const result = { ok: true };
  if (modelsRestore) result.models_restore = modelsRestore;
  // 刚打开自动同步：立即同步一次（已批准∩上游，新增待审），
  // 不用等定时检查；同步失败不回滚开关，错误回给页面提示。
  if (updates.get("model_auto_sync_enabled") === "1") {
    try {
      result.sync = await syncModelsFromUpstream(env, actor, "settings_enable");
    } catch (error) {
      result.sync_error = error instanceof ApiError
        ? error.message
        : "上游模型同步失败";
    }
  }
  const settingsState = await loadAdminSettings(env, true);
  result.settings = effectiveSettingsView(env, settingsState);
  return result;
}

// ===== 模型自动同步上游 =====
// 开关开启后：Cron 每 10 分钟、业务请求发现距上次同步超 10 分钟、
// 打开后台模型页、刚打开开关时，都会拉上游 /models 并把白名单
// 收敛为已批准∩上游（新增待审不开放、已删移除）。上游拉取失败
// 或清单为空/全非法时保留现有白名单，绝不清空、绝不全量开放。
const MODEL_AUTO_SYNC_INTERVAL_MS = 10 * 60 * 1000;
let lastModelAutoSyncAttemptAt = 0;

function isValidModelId(model) {
  return typeof model === "string" && model.trim() === model &&
    model.length > 0 && model.length <= 200 && !model.includes("*") &&
    !/[\s,\u0000-\u001f\u007f]/.test(model);
}

async function fetchUpstreamModelIds(env) {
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
  if (!response.ok) throw new Error(`upstream ${response.status}`);
  const { text, truncated } = await readResponseTextBounded(
    response, 1024 * 1024, 15_000,
  );
  if (truncated) throw new Error("upstream payload too large");
  let payload = null;
  try { payload = JSON.parse(text); } catch { payload = null; }
  const ids = extractModelIds(payload);
  if (!ids) throw new Error("upstream payload invalid");
  upstreamModelsCache = {
    ids,
    fetchedAt: Date.now(),
    base: String(env.UPSTREAM_BASE_URL || ""),
  };
  return ids;
}

async function applyModelSync(env, upstreamIds, actor, trigger = "manual") {
  if (!(await adminTablesReady(env))) throw adminMigrationRequired();
  const upstream = [...upstreamIds].filter(isValidModelId).sort();
  if (!upstream.length) {
    throw new ApiError(
      502,
      "上游模型清单为空或全部非法，已保留现有白名单",
      "api_error", "upstream_models_empty",
    );
  }
  const settingsState = await loadAdminSettings(env, true);
  // 设置 degraded（读失败/值损坏/表缺失）时绝不同步：最后已知
  // 白名单可能已过期，同步会把管理员已移除的模型复活。等设置
  // 恢复正常后下一轮 Cron/手动同步再收敛。
  if (settingsState.degraded) {
    throw new ApiError(
      503, "后台设置暂时不可用，已保留现有白名单，未执行同步",
      "api_error", "admin_settings_unavailable",
    );
  }
  // 已批准 = 现有显式白名单（后台覆盖或 env 显式清单）。同步只做
  // 已批准 ∩ 上游：上游新增模型进待审（pending），绝不自动开放；
  // 管理员在模型页勾选保存后才算批准。env 通配/未配置时已批准
  // 为空集，同步结果零开放而不是全量开放。
  const approved = modelAllowlistFromEnv(env, settingsState.values).explicit;
  const upstreamSet = new Set(upstream);
  const kept = upstream.filter((id) => approved.has(id));
  const pending = upstream.filter((id) => !approved.has(id));
  const removed = [...approved].filter((id) => !upstreamSet.has(id)).sort();
  const now = Date.now();
  const freshStatus = {
    at: now, added: [], pending: pending.slice(0, 200),
    pending_total: pending.length, removed, total: kept.length,
  };
  // 无变化的定时同步不覆盖上次有变化的记录（页面要能看到最近一次
  // 移除了什么、哪些待审），只更新 last_at。
  const prevStatus = settingsState.values.model_auto_sync_status;
  const status = (actor === "auto-sync" || trigger === "admin_models_page") &&
      !removed.length && prevStatus &&
      JSON.stringify(prevStatus.pending || []) ===
        JSON.stringify(freshStatus.pending)
    ? prevStatus
    : freshStatus;
  // 并发守卫（CAS）：allowed_models 只能在仍等于本次读到的
  // 原始行（value+updated_at）时写入。管理员在同步期间刚保存
  // 的白名单绝不被同步后写覆盖；冲突时整次同步放弃（409），
  // 下一轮以管理员新清单为已批准集重新收敛。kept 为空写空串
  // 显式空清单，不回退 env 重新开放已移除模型。
  const rawRow = await env.DB.prepare(
    "SELECT value, updated_at FROM admin_settings WHERE key = 'allowed_models'",
  ).first().catch(() => null);
  // 原始行与本次读到的已批准集不一致，说明管理员在同步读后
  // 已改过白名单：直接冲突放弃，绝不拿旧已批准集覆盖新清单。
  if (rawRow) {
    const rawModels = rawRow.value === ""
      ? []
      : normalizeAllowedModelsInput(rawRow.value) || null;
    if (!rawModels || rawModels.length !== approved.size ||
        rawModels.some((id) => !approved.has(id))) {
      throw new ApiError(
        409, "白名单刚被管理员修改，本次同步已放弃，请稍后重试",
        "invalid_request_error", "model_sync_conflict",
      );
    }
  }
  const keptValue = kept.join(",");
  let casResult;
  try {
    casResult = rawRow
      ? await env.DB.prepare(
          `UPDATE admin_settings SET value = ?, updated_at = ?
            WHERE key = 'allowed_models' AND value = ? AND updated_at IS ?`,
        ).bind(keptValue, now, rawRow.value, rawRow.updated_at).run()
      : await env.DB.prepare(
          `INSERT INTO admin_settings (key, value, updated_at)
           SELECT 'allowed_models', ?, ?
            WHERE NOT EXISTS (
              SELECT 1 FROM admin_settings WHERE key = 'allowed_models'
            )`,
        ).bind(keptValue, now).run();
  } catch {
    throw new ApiError(
      503, "模型同步写入失败，已保留现有白名单",
      "api_error", "admin_settings_unavailable",
    );
  }
  if (changesOf(casResult) !== 1) {
    throw new ApiError(
      409, "白名单刚被管理员修改，本次同步已放弃，请稍后重试",
      "invalid_request_error", "model_sync_conflict",
    );
  }
  const statements = [
    ["model_auto_sync_last_at", String(now)],
    ["model_auto_sync_status", JSON.stringify(status)],
  ].map(([key, value]) =>
    env.DB.prepare(
      `INSERT INTO admin_settings (key, value, updated_at)
       VALUES (?, ?, ?)
       ON CONFLICT(key) DO UPDATE SET
         value = excluded.value, updated_at = excluded.updated_at`,
    ).bind(key, value, now),
  );
  if (removed.length || pending.length || actor !== "auto-sync") {
    // 同步状态与审计同批；审计归因到真实触发者（Cron 为
    // auto-sync，后台页面/手动同步为管理员 actor）。
    statements.push(adminAuditStatement(
      env, actor, "models.auto_sync", null, { ...status, trigger },
    ));
  }
  await runAdminBatch(env, statements);
  adminSettingsCache = null;
  return {
    at: now, added: [], pending, removed,
    total: kept.length, models: kept,
  };
}

async function syncModelsFromUpstream(env, actor, trigger = "manual") {
  if (!upstreamConfigured(env)) {
    throw new ApiError(
      503,
      "公益站上游服务尚未配置，请联系管理员",
      "api_error", "upstream_not_configured",
    );
  }
  let upstreamIds;
  try {
    upstreamIds = await fetchUpstreamModelIds(env);
  } catch {
    throw new ApiError(
      502,
      "上游模型列表拉取失败，已保留现有白名单",
      "api_error", "upstream_models_unavailable",
    );
  }
  return applyModelSync(env, upstreamIds, actor, trigger);
}

// 业务请求顺带检查（不阻塞响应）：开关开启且距上次同步超间隔时
// 后台同步一次；同 isolate 一分钟内只尝试一次，防并发请求重复拉。
function maybeAutoSyncModels(env, ctx) {
  const now = Date.now();
  if (now - lastModelAutoSyncAttemptAt < 60_000) return;
  if (!ctx || typeof ctx.waitUntil !== "function") return;
  lastModelAutoSyncAttemptAt = now;
  ctx.waitUntil((async () => {
    const { values: settings } = await loadAdminSettings(env);
    if (!modelAutoSyncEnabled(env, settings)) return;
    if (now - (settings.model_auto_sync_last_at || 0) <
        MODEL_AUTO_SYNC_INTERVAL_MS) return;
    await syncModelsFromUpstream(env, "auto-sync", "background");
  })().catch(() => {}));
}

async function adminModels(env, actor) {
  const { day } = beijingDay();
  let settingsState = await loadAdminSettings(env);
  let upstreamIds = null;
  let upstreamError = null;
  let sync = null;
  if (upstreamConfigured(env)) {
    try {
      upstreamIds = await fetchUpstreamModelIds(env);
    } catch {
      upstreamError = "上游模型列表拉取失败，仅显示当前白名单";
    }
  } else {
    upstreamError = "上游尚未配置";
  }
  // 自动同步开启时，打开模型页即同步一次（已批准∩上游）。
  // GET 触发的同步审计归因到当前管理员（trigger 标明页面触发），
  // 不再冒充 auto-sync；设置 degraded 时不同步、不复活已移除模型。
  if (upstreamIds && !settingsState.degraded &&
      modelAutoSyncEnabled(env, settingsState.values)) {
    try {
      sync = await applyModelSync(env, upstreamIds, actor, "admin_models_page");
      settingsState = await loadAdminSettings(env, true);
    } catch (error) {
      upstreamError = error instanceof ApiError
        ? error.message
        : "上游模型同步失败，已保留现有白名单";
    }
  }
  const allow = modelAllowlistFromEnv(env, settingsState.values);
  const usageByModel = new Map();
  if (await adminTablesReady(env)) {
    const result = await env.DB.prepare(
      `SELECT model,
              SUM(CASE WHEN day = ? THEN count ELSE 0 END) AS today_count,
              SUM(CASE WHEN day = ? THEN tokens ELSE 0 END) AS today_tokens,
              SUM(count) AS count_7d, SUM(tokens) AS tokens_7d
         FROM model_usage_daily
        WHERE day >= ? AND day <= ?
        GROUP BY model`,
    ).bind(day, day, dayOffsetString(day, -6), day).all()
      .catch(() => ({ results: [] }));
    for (const row of result.results || []) usageByModel.set(row.model, row);
  }
  const ids = new Set([
    ...(upstreamIds ? [...upstreamIds] : []),
    ...allow.explicit,
    ...usageByModel.keys(),
  ]);
  const models = [...ids].sort().map((id) => {
    const usage = usageByModel.get(id) || {};
    return {
      id,
      allowed: allow.explicit.has(id),
      pending: Boolean(upstreamIds && upstreamIds.has(id) &&
        !allow.explicit.has(id)),
      in_upstream: upstreamIds ? upstreamIds.has(id) : null,
      today_count: Number(usage.today_count) || 0,
      today_tokens: Number(usage.today_tokens) || 0,
      count_7d: Number(usage.count_7d) || 0,
      tokens_7d: Number(usage.tokens_7d) || 0,
    };
  });
  return {
    day,
    models_enabled: modelsEnabled(env, settingsState.values),
    allowed_models: [...allow.explicit],
    allowed_models_mode: allow.mode,
    upstream_error: upstreamError,
    auto_sync: {
      enabled: modelAutoSyncEnabled(env, settingsState.values),
      last_at: settingsState.values.model_auto_sync_last_at || null,
      status: settingsState.values.model_auto_sync_status || null,
      sync,
    },
    models,
  };
}
async function adminUsage(env, url) {
  const { day } = beijingDay();
  const days = Math.min(
    90, parsePositiveInt(url.searchParams.get("days"), 30),
  );
  const fromDay = dayOffsetString(day, -(days - 1));
  const globalResult = await env.DB.prepare(
    `SELECT day, count, tokens FROM global_usage_daily
      WHERE day >= ? AND day <= ? ORDER BY day`,
  ).bind(fromDay, day).all();
  const byDay = new Map(
    (globalResult.results || []).map((row) => [row.day, row]),
  );
  const daily = [];
  for (let offset = -(days - 1); offset <= 0; offset += 1) {
    const currentDay = dayOffsetString(day, offset);
    const row = byDay.get(currentDay) || {};
    daily.push({
      day: currentDay,
      count: Number(row.count) || 0,
      tokens: Number(row.tokens) || 0,
    });
  }
  let models = [];
  if (await adminTablesReady(env)) {
    const result = await env.DB.prepare(
      `SELECT model, SUM(count) AS count, SUM(tokens) AS tokens
         FROM model_usage_daily
        WHERE day >= ? AND day <= ?
        GROUP BY model ORDER BY tokens DESC LIMIT 50`,
    ).bind(fromDay, day).all().catch(() => ({ results: [] }));
    models = result.results || [];
  }
  const topUsers = await env.DB.prepare(
    `SELECT a.id, a.display_name, a.email, a.github_id, a.provider,
            SUM(u.count) AS count, SUM(u.tokens) AS tokens
       FROM usage_daily u JOIN accounts a ON a.id = u.account_id
      WHERE u.day >= ? AND u.day <= ?
      GROUP BY a.id ORDER BY tokens DESC LIMIT 20`,
  ).bind(fromDay, day).all().catch(() => ({ results: [] }));
  return { from_day: fromDay, to_day: day, daily, models, top_users: topUsers.results || [] };
}

async function handleAdminApi(request, env, ctx, path, url) {
  // 先触发在线自动迁移自愈（含后台表），后台是部署后第一个请求也能建齐。
  await checkMigrations(env).catch(() => {});
  const ip = clientIp(request);
  if (ip) {
    await enforceRateLimit(
      env, ctx, "admin_ip_minute", ip, 300, 60_000,
      { status: 429, message: "请求过于频繁", type: "rate_limit_error", code: "rate_limit_exceeded" },
    ).catch(async (error) => {
      if (error instanceof ApiError && error.status === 429) {
        await adminAuditThrottled(env, ctx, request, "probe",
          "admin.rate_limited", { path });
        throw error;
      }
    });
  }
  if (path === "/admin/api/login" && request.method === "POST") {
    // 审计表未建齐时登录 fail-closed（成功/失败都必须能写审计）。
    if (!(await adminTablesReady(env))) throw adminMigrationRequired();
    // 登录爆破防护：同 IP 每小时 10 次 + 全站每小时 100 次（分布式
    // 撞库也封顶）；限流存储故障 fail-closed，不无限制放行尝试。
    // 成功与失败都写审计（IP 只存加 pepper 哈希）。
    const loginError = {
      status: 429, message: "登录尝试过多，请稍后再试",
      type: "rate_limit_error", code: "rate_limit_exceeded",
    };
    try {
      if (ip) {
        await enforceRateLimit(
          env, ctx, "admin_login_ip_hour", ip, 10, HOUR_MS, loginError,
        );
      }
      await enforceRateLimit(
        env, ctx, "admin_login_global_hour", "global", 100, HOUR_MS,
        loginError,
      );
    } catch (error) {
      if (error instanceof ApiError && error.status === 429) {
        await adminAuditThrottled(env, ctx, request, "login",
          "admin.login_rate_limited", {});
      }
      throw error;
    }
    const ipHash = (await rateLimitKey(
      env, "admin_login_ip", ip || "unknown",
    )).slice(-16);
    const body = await readJsonBody(request);
    if (
      typeof body.username === "string" || typeof body.password === "string"
    ) {
      const username = typeof body.username === "string"
        ? body.username.trim() : "";
      const password = typeof body.password === "string" ? body.password : "";
      if (!adminPasswordHashConfigured(env)) {
        const legacy = adminPasswordHashLegacyPresent(env);
        await adminAudit(env, "login", "admin.login_failed", null, {
          method: "password",
          reason: legacy ? "legacy_hash_override_present" : "not_configured",
          ip_hash: ipHash,
        });
        throw new ApiError(
          503,
          legacy
            ? "旧名 ADMIN_PASSWORD_HASH_OVERRIDE 仍残留：请换新密码+新哈希写入 ADMIN_PASSWORD_HASH、删除旧名 secret 并同轮换 ADMIN_SESSION_SECRET"
            : "账号密码登录尚未配置",
          "api_error",
          legacy ? "admin_legacy_hash_present" : "admin_not_configured",
        );
      }
      if (!adminSessionSecret(env)) {
        await adminAudit(env, "login", "admin.login_failed", null,
          { method: "password", reason: "session_secret_missing", ip_hash: ipHash });
        throw new ApiError(
          503,
          "管理后台会话密钥尚未配置（secret ADMIN_SESSION_SECRET，至少 32 位随机串）",
          "api_error", "admin_session_not_configured",
        );
      }
      if (!await verifyAdminPassword(env, username, password)) {
        await adminAudit(env, "login", "admin.login_failed", null,
          { method: "password", reason: "bad_credentials", ip_hash: ipHash });
        throw new ApiError(
          401, "账号或密码不正确", "authentication_error",
          "admin_unauthorized",
        );
      }
      await adminAudit(env, `admin:${adminUsername(env)}`,
        "admin.login", null, { method: "password", ip_hash: ipHash });
      return jsonResponse({
        ok: true,
        actor: `admin:${adminUsername(env)}`,
        session_token: await issueAdminSession(env),
      });
    }
    const token = typeof body.token === "string" ? body.token.trim() : "";
    const probe = new Request(request.url, {
      method: "GET",
      headers: { Authorization: `Bearer ${token}` },
    });
    let actor;
    try {
      ({ actor } = await requireAdmin(probe, env, ctx));
    } catch (error) {
      await adminAudit(env, "login", "admin.login_failed", null,
        { method: "token", reason: "bad_credentials", ip_hash: ipHash });
      throw error;
    }
    await adminAudit(env, actor, "admin.login", null,
      { method: "token", ip_hash: ipHash });
    return jsonResponse({ ok: true, actor });
  }
  let actor;
  try {
    ({ actor } = await requireAdmin(request, env, ctx));
  } catch (error) {
    // 伪造/过期凭据探测也留审计（节流写，防刷审计表）。
    if (error instanceof ApiError && error.status === 401) {
      await adminAuditThrottled(env, ctx, request, "probe",
        "admin.auth_failed", { path });
    }
    throw error;
  }
  // PII 读审计：概览/用户列表/用户详情/用量 Top/审计本身含
  // 邮箱等个人信息，返回前先写审计，写失败 fail-closed 不返回。
  const auditPiiRead = (target, detail = {}) =>
    adminAudit(env, actor, "admin.pii_read", target, { path, ...detail });
  if (path === "/admin/api/overview" && request.method === "GET") {
    const overview = await adminOverview(env);
    await auditPiiRead(null);
    return jsonResponse(overview);
  }
  if (path === "/admin/api/users" && request.method === "GET") {
    const users = await adminListUsers(env, url);
    await auditPiiRead(null, {
      has_query: Boolean(url.searchParams.get("q")),
      page: users.page, total: users.total,
    });
    return jsonResponse(users);
  }
  const userMatch = /^\/admin\/api\/users\/([^/]+)$/.exec(path);
  if (userMatch && request.method === "GET") {
    const detail = await adminUserDetail(
      env, decodeURIComponent(userMatch[1]),
    );
    await auditPiiRead(decodeURIComponent(userMatch[1]));
    return jsonResponse(detail);
  }
  const actionMatch = /^\/admin\/api\/users\/([^/]+)\/action$/.exec(path);
  if (actionMatch && request.method === "POST") {
    return jsonResponse(
      await adminUserAction(
        request, env, actor, decodeURIComponent(actionMatch[1]),
      ),
    );
  }
  if (path === "/admin/api/settings" && request.method === "GET") {
    return jsonResponse({
      settings: effectiveSettingsView(env, await loadAdminSettings(env)),
    });
  }
  if (path === "/admin/api/settings" && request.method === "PUT") {
    return jsonResponse(await adminUpdateSettings(request, env, actor));
  }
  if (path === "/admin/api/models" && request.method === "GET") {
    return jsonResponse(await adminModels(env, actor));
  }
  if (path === "/admin/api/models/sync" && request.method === "POST") {
    const sync = await syncModelsFromUpstream(env, actor);
    return jsonResponse({ ok: true, sync });
  }
  if (path === "/admin/api/usage" && request.method === "GET") {
    const usage = await adminUsage(env, url);
    await auditPiiRead(null, { days: url.searchParams.get("days") });
    return jsonResponse(usage);
  }
  if (path === "/admin/api/audit" && request.method === "GET") {
    if (!(await adminTablesReady(env))) throw adminMigrationRequired();
    await auditPiiRead(null);
    const auditLimit = Math.min(
      100, parsePositiveInt(url.searchParams.get("limit"), 100),
    );
    const result = await env.DB.prepare(
      `SELECT id, actor, action, target, detail, created_at
         FROM admin_audit ORDER BY created_at DESC LIMIT ${auditLimit}`,
    ).all();
    return jsonResponse({ audit: result.results || [] });
  }
  throw new ApiError(404, "接口不存在", "invalid_request_error", "not_found");
}


const ADMIN_PAGE_HTML = "<!doctype html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<meta name=\"color-scheme\" content=\"light dark\">\n<script>try{var t=localStorage.getItem(\"huli_admin_theme\");if(t===\"light\"||t===\"dark\")document.documentElement.dataset.theme=t;}catch(e){}</script>\n<title>huli 公益站管理后台</title>\n<style>\n:root{color-scheme:light;--bg:#f4f6fa;--card:#ffffff;--line:#dde3ec;--text:#17202e;--muted:#64748b;--accent:#2f6bff;--danger:#d92d20;--ok:#12805c;--hover:#eef2f8;--input:#ffffff}\n@media (prefers-color-scheme:dark){:root:not([data-theme=\"light\"]){color-scheme:dark;--bg:#0f1115;--card:#1a1e27;--line:#2a3040;--text:#e8ecf3;--muted:#9aa5b5;--accent:#5b8cff;--danger:#ff6b6b;--ok:#3ecf8e;--hover:#212735;--input:#12151d}}\n:root[data-theme=\"dark\"]{color-scheme:dark;--bg:#0f1115;--card:#1a1e27;--line:#2a3040;--text:#e8ecf3;--muted:#9aa5b5;--accent:#5b8cff;--danger:#ff6b6b;--ok:#3ecf8e;--hover:#212735;--input:#12151d}\n*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}body{margin:0;background:var(--bg);color:var(--text);font-family:system-ui,-apple-system,\"PingFang SC\",\"Microsoft YaHei\",sans-serif;font-size:14px}\nbutton,input,select,textarea{font:inherit}\nbutton:focus{outline:none}\nbutton:focus-visible,input:focus-visible,select:focus-visible{outline:2px solid var(--accent);outline-offset:2px}\ninput[type=\"checkbox\"]{accent-color:var(--accent)}\n.topbar{position:fixed;top:0;left:0;right:0;height:56px;z-index:40;display:flex;align-items:center;gap:12px;padding:0 14px;background:var(--card);border-bottom:1px solid var(--line)}\n.menu-btn{width:40px;height:40px;flex:0 0 40px;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:5px;background:transparent;border:1px solid transparent;border-radius:10px;cursor:pointer;padding:0}\n.menu-btn:hover,.menu-btn:active{background:var(--hover)}\n.menu-btn span{display:block;width:20px;height:2px;border-radius:2px;background:var(--text)}\n.topbar-title{font-size:16px;margin:0;white-space:nowrap}\n.topbar-tab{color:var(--muted);font-size:13px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}\n.drawer-backdrop{position:fixed;inset:0;z-index:50;background:rgba(0,0,0,.45);opacity:0;pointer-events:none;transition:opacity .25s ease}\n.drawer-backdrop.show{opacity:1;pointer-events:auto}\n.sidebar{position:fixed;top:0;left:0;bottom:0;z-index:60;width:248px;max-width:84vw;border-right:1px solid var(--line);background:var(--card);padding:18px 14px;display:flex;flex-direction:column;gap:16px;transform:translateX(-105%);transition:transform .25s ease;box-shadow:0 0 32px rgba(0,0,0,.18);overflow-y:auto}\n.sidebar.open{transform:translateX(0)}\n.sidebar-head{display:flex;align-items:center;gap:8px}\n.sidebar h1{font-size:17px;margin:0 4px;flex:1}\n.drawer-close{width:36px;height:36px;flex:0 0 36px;background:transparent;border:1px solid transparent;border-radius:10px;color:var(--muted);font-size:20px;line-height:1;cursor:pointer}\n.drawer-close:hover,.drawer-close:active{background:var(--hover)}\nbody.drawer-open{overflow:hidden}\nnav{display:flex;flex-direction:column;gap:6px}\nnav button{text-align:left;background:transparent;color:var(--muted);border:1px solid transparent;border-radius:10px;padding:9px 12px;cursor:pointer}\nnav button:hover{background:var(--hover)}\nnav button:active{background:var(--hover)}\nnav button.active{background:var(--accent);border-color:var(--accent);color:#fff}\n.sidebar-foot{margin-top:auto;display:flex;flex-direction:column;gap:8px}\nmain{width:100%;padding:74px 18px 18px;max-width:1180px;margin:0 auto}\n@media (max-width:760px){\n/* 手机上同样点左上角三条杠弹出抽屉，不常驻侧栏 */\nmain{padding:68px 12px 12px}\n.topbar{padding:0 10px}\n}\n.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:16px;margin-bottom:14px}\n.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px}\n.stat .num{font-size:26px;font-weight:700;margin-top:4px}\n.stat .label{color:var(--muted);font-size:12px}\ntable{width:100%;border-collapse:collapse;overflow-x:auto;display:block}\nth,td{padding:8px 10px;border-bottom:1px solid var(--line);text-align:left;white-space:nowrap}\nth{color:var(--muted);font-weight:600;font-size:12px}\ntr.clickable{cursor:pointer}tr.clickable:hover,tr.clickable:active{background:var(--hover)}\ninput,select,textarea{background:var(--input);color:var(--text);border:1px solid var(--line);border-radius:9px;padding:8px 10px}\nbutton.btn{background:var(--accent);color:#fff;border:0;border-radius:9px;padding:8px 16px;cursor:pointer}\nbutton.ghost{background:transparent;color:var(--text);border:1px solid var(--line);border-radius:9px;padding:7px 13px;cursor:pointer}\nbutton.danger{background:transparent;color:var(--danger);border:1px solid var(--danger);border-radius:9px;padding:7px 13px;cursor:pointer}\n.row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}\n.muted{color:var(--muted)} .err{color:var(--danger)} .ok{color:var(--ok)}\n.tag{display:inline-block;padding:1px 8px;border-radius:999px;border:1px solid var(--line);font-size:12px;color:var(--muted)}\n.tag.off{color:var(--danger);border-color:var(--danger)} .tag.on{color:var(--ok);border-color:var(--ok)}\n#login{max-width:420px;margin:12vh auto;padding:0 16px}\n.field{margin-bottom:12px}.field label{display:block;color:var(--muted);margin-bottom:5px;font-size:12px}\n.field input{width:100%}\n.bar-row{display:flex;align-items:center;gap:8px;margin:3px 0;font-size:12px}\n.bar-row .d{width:86px;color:var(--muted)} .bar{height:14px;background:var(--accent);border-radius:4px;min-width:2px}\ndialog{background:var(--card);color:var(--text);border:1px solid var(--line);border-radius:16px;max-width:720px;width:calc(100% - 32px);max-height:88vh;overflow:auto}\ndialog::backdrop{background:rgba(0,0,0,.6)}\nh2{font-size:15px;margin:0 0 12px} h3{font-size:13px;color:var(--muted);margin:16px 0 8px}\n.hidden{display:none}\ndetails{margin-top:14px}summary{color:var(--muted);cursor:pointer;font-size:13px}\n</style>\n</head>\n<body>\n<div id=\"login\" class=\"hidden\">\n  <div class=\"card\">\n    <div class=\"row\"><h2 style=\"flex:1\">huli 公益站管理后台</h2>\n    <button class=\"ghost theme-toggle\" type=\"button\">跟随系统</button></div>\n    <div class=\"field\"><label>账号</label>\n    <input id=\"login-username\" type=\"text\" autocomplete=\"username\" placeholder=\"账号\"></div>\n    <div class=\"field\"><label>密码</label>\n    <input id=\"login-password\" type=\"password\" autocomplete=\"current-password\" placeholder=\"密码\"></div>\n    <button class=\"btn\" id=\"login-btn\" style=\"width:100%\">登录</button>\n    <details>\n      <summary>使用令牌登录（ADMIN_TOKEN / 白名单账号令牌）</summary>\n      <div class=\"field\" style=\"margin-top:10px\">\n      <input id=\"login-token\" type=\"password\" autocomplete=\"off\" placeholder=\"粘贴令牌\"></div>\n      <button class=\"ghost\" id=\"login-token-btn\" style=\"width:100%\">令牌登录</button>\n    </details>\n    <p class=\"err\" id=\"login-err\"></p>\n    <p class=\"muted\">登录状态只存在本机浏览器 sessionStorage，关闭标签页即失效；外观默认跟随系统深色/浅色，可点右上角切换。</p>\n  </div>\n</div>\n\n<div id=\"app\" class=\"hidden\">\n<header class=\"topbar\">\n  <button class=\"menu-btn\" id=\"menu-btn\" type=\"button\" aria-label=\"打开菜单\" aria-controls=\"sidebar\" aria-expanded=\"false\"><span></span><span></span><span></span></button>\n  <h1 class=\"topbar-title\">huli 公益站后台</h1>\n  <span class=\"topbar-tab\" id=\"current-tab-label\">概览</span>\n</header>\n<div class=\"drawer-backdrop\" id=\"drawer-backdrop\"></div>\n<aside class=\"sidebar\" id=\"sidebar\" aria-hidden=\"true\">\n  <div class=\"sidebar-head\"><h1>huli 公益站后台</h1>\n  <button class=\"drawer-close\" id=\"drawer-close\" type=\"button\" aria-label=\"关闭菜单\">&times;</button></div>\n  <nav id=\"tabs\">\n    <button data-tab=\"overview\" class=\"active\">概览</button>\n    <button data-tab=\"users\">用户</button>\n    <button data-tab=\"models\">模型</button>\n    <button data-tab=\"settings\">设置</button>\n    <button data-tab=\"usage\">用量</button>\n    <button data-tab=\"audit\">审计</button>\n  </nav>\n  <div class=\"sidebar-foot\">\n    <button class=\"ghost theme-toggle\" type=\"button\">跟随系统</button>\n    <button class=\"ghost\" id=\"refresh\">刷新</button>\n    <button class=\"ghost\" id=\"logout\">退出</button>\n  </div>\n</aside>\n<main>\n  <div id=\"banner\"></div>\n  <section id=\"tab-overview\"></section>\n  <section id=\"tab-users\" class=\"hidden\"></section>\n  <section id=\"tab-models\" class=\"hidden\"></section>\n  <section id=\"tab-settings\" class=\"hidden\"></section>\n  <section id=\"tab-usage\" class=\"hidden\"></section>\n  <section id=\"tab-audit\" class=\"hidden\"></section>\n</main>\n</div>\n\n<dialog id=\"user-dialog\"><div id=\"user-detail\"></div></dialog>\n\n<script>\n\"use strict\";\nconst $=(s)=>document.querySelector(s);\nconst esc=(v)=>String(v??\"\").replace(/[&<>\"']/g,(c)=>({\"&\":\"&amp;\",\"<\":\"&lt;\",\">\":\"&gt;\",'\"':\"&quot;\",\"'\":\"&#39;\"}[c]));\nconst fmt=(n)=>Number(n||0).toLocaleString(\"zh-CN\");\nconst fmtTime=(ms)=>ms?new Date(ms).toLocaleString(\"zh-CN\",{hour12:false}):\"—\";\nlet token=sessionStorage.getItem(\"huli_admin_token\")||\"\";\nconst THEME_LABELS={auto:\"跟随系统\",light:\"浅色\",dark:\"深色\"};\nlet themeMode=\"auto\";\ntry{const saved=localStorage.getItem(\"huli_admin_theme\");if(saved===\"light\"||saved===\"dark\")themeMode=saved;}catch(e){}\nfunction applyTheme(){\n  if(themeMode===\"auto\")delete document.documentElement.dataset.theme;\n  else document.documentElement.dataset.theme=themeMode;\n  document.querySelectorAll(\".theme-toggle\").forEach((b)=>{b.textContent=THEME_LABELS[themeMode];});\n}\ndocument.querySelectorAll(\".theme-toggle\").forEach((b)=>{\n  b.onclick=()=>{\n    themeMode=themeMode===\"auto\"?\"light\":themeMode===\"light\"?\"dark\":\"auto\";\n    try{\n      if(themeMode===\"auto\")localStorage.removeItem(\"huli_admin_theme\");\n      else localStorage.setItem(\"huli_admin_theme\",themeMode);\n    }catch(e){}\n    applyTheme();\n  };\n});\napplyTheme();\nlet currentTab=\"overview\";\nlet usersState={q:\"\",sort:\"today_tokens\",page:1,total:0,page_size:20};\n\nasync function api(path,options={}){\n  const res=await fetch(path,{...options,headers:{\"Content-Type\":\"application/json\",Authorization:\"Bearer \"+token,...(options.headers||{})}});\n  const data=await res.json().catch(()=>({}));\n  if(!res.ok){\n    const msg=(data.error&&data.error.message)||(\"请求失败 \"+res.status);\n    if(res.status===401){logout();}\n    throw new Error(msg);\n  }\n  return data;\n}\nfunction showError(el,e){el.innerHTML='<div class=\"card err\">'+esc(e.message||e)+'</div>';}\nfunction banner(html){$(\"#banner\").innerHTML=html||\"\";}\n\nasync function postLogin(body){\n  $(\"#login-err\").textContent=\"\";\n  const res=await fetch(\"/admin/api/login\",{method:\"POST\",headers:{\"Content-Type\":\"application/json\"},body:JSON.stringify(body)});\n  const data=await res.json().catch(()=>({}));\n  if(!res.ok)throw new Error((data.error&&data.error.message)||\"登录失败\");\n  return data;\n}\nasync function login(){\n  const username=$(\"#login-username\").value.trim();\n  const password=$(\"#login-password\").value;\n  if(!username||!password){$(\"#login-err\").textContent=\"请输入账号和密码\";return;}\n  try{\n    const data=await postLogin({username,password});\n    token=data.session_token;sessionStorage.setItem(\"huli_admin_token\",token);\n    $(\"#login-password\").value=\"\";\n    enter();\n  }catch(e){$(\"#login-err\").textContent=e.message;}\n}\nasync function loginWithToken(){\n  const value=$(\"#login-token\").value.trim();\n  if(!value)return;\n  try{\n    await postLogin({token:value});\n    token=value;sessionStorage.setItem(\"huli_admin_token\",token);\n    enter();\n  }catch(e){$(\"#login-err\").textContent=e.message;}\n}\nfunction setDrawer(open){\n  $(\"#sidebar\").classList.toggle(\"open\",open);\n  $(\"#sidebar\").setAttribute(\"aria-hidden\",open?\"false\":\"true\");\n  $(\"#drawer-backdrop\").classList.toggle(\"show\",open);\n  $(\"#menu-btn\").setAttribute(\"aria-expanded\",open?\"true\":\"false\");\n  $(\"#menu-btn\").setAttribute(\"aria-label\",open?\"关闭菜单\":\"打开菜单\");\n  document.body.classList.toggle(\"drawer-open\",open);\n}\nfunction closeDrawer(){setDrawer(false);}\n$(\"#menu-btn\").onclick=()=>setDrawer(!$(\"#sidebar\").classList.contains(\"open\"));\n$(\"#drawer-close\").onclick=closeDrawer;\n$(\"#drawer-backdrop\").onclick=closeDrawer;\ndocument.addEventListener(\"keydown\",(e)=>{if(e.key===\"Escape\")closeDrawer();});\nfunction logout(){\n  closeDrawer();\n  token=\"\";sessionStorage.removeItem(\"huli_admin_token\");\n  $(\"#app\").classList.add(\"hidden\");$(\"#login\").classList.remove(\"hidden\");\n}\nfunction enter(){\n  $(\"#login\").classList.add(\"hidden\");$(\"#app\").classList.remove(\"hidden\");\n  loadTab(currentTab);\n}\n$(\"#login-btn\").onclick=login;\n$(\"#login-token-btn\").onclick=loginWithToken;\n$(\"#login-password\").addEventListener(\"keydown\",(e)=>{if(e.key===\"Enter\")login();});\n$(\"#login-username\").addEventListener(\"keydown\",(e)=>{if(e.key===\"Enter\")$(\"#login-password\").focus();});\n$(\"#login-token\").addEventListener(\"keydown\",(e)=>{if(e.key===\"Enter\")loginWithToken();});\n$(\"#logout\").onclick=logout;\n$(\"#refresh\").onclick=()=>loadTab(currentTab);\n$(\"#tabs\").addEventListener(\"click\",(e)=>{\n  const btn=e.target.closest(\"button[data-tab]\");if(!btn)return;\n  currentTab=btn.dataset.tab;\n  $(\"#current-tab-label\").textContent=btn.textContent.trim();\n  closeDrawer();\n  document.querySelectorAll(\"#tabs button\").forEach((b)=>b.classList.toggle(\"active\",b===btn));\n  [\"overview\",\"users\",\"models\",\"settings\",\"usage\",\"audit\"].forEach((t)=>{\n    $(\"#tab-\"+t).classList.toggle(\"hidden\",t!==currentTab);\n  });\n  loadTab(currentTab);\n});\nfunction loadTab(tab){\n  banner(\"\");\n  ({overview:loadOverview,users:loadUsers,models:loadModels,settings:loadSettings,usage:loadUsage,audit:loadAudit}[tab])()\n    .catch((e)=>showError($(\"#tab-\"+tab),e));\n}\n\nasync function loadOverview(){\n  const d=await api(\"/admin/api/overview\");\n  if(!d.admin_tables_ready){\n    banner('<div class=\"card err\">后台数据表尚未就绪（自动迁移未成功）：设置/停用/单独额度等写操作暂不可用。可手动执行 <code>npx wrangler d1 execute huli-gateway --remote --file=./schema.sql</code>（在 cloudflare/huli-gateway 目录）。开关已 fail-closed 关闭，请先跑 schema.sql。</div>');\n  }\n  const s=d.settings.effective;\n  $(\"#tab-overview\").innerHTML=`\n  <div class=\"grid\">\n    <div class=\"card stat\"><div class=\"label\">总用户</div><div class=\"num\">${fmt(d.users.total)}</div><div class=\"muted\">今日新增 ${fmt(d.users.new_today)} · 今日活跃 ${fmt(d.users.active_today)}</div></div>\n    <div class=\"card stat\"><div class=\"label\">今日请求（${esc(d.day)}）</div><div class=\"num\">${fmt(d.today.count)}</div><div class=\"muted\">全站上限 ${fmt(s.global_daily_request_limit)}</div></div>\n    <div class=\"card stat\"><div class=\"label\">今日 token</div><div class=\"num\">${fmt(d.today.tokens)}</div><div class=\"muted\">全站上限 ${fmt(s.global_daily_token_limit)}</div></div>\n    <div class=\"card stat\"><div class=\"label\">近 7 天</div><div class=\"num\">${fmt(d.last_7_days.count)} 次</div><div class=\"muted\">${fmt(d.last_7_days.tokens)} token</div></div>\n    <div class=\"card stat\"><div class=\"label\">进行中对话</div><div class=\"num\">${fmt(d.in_flight)}</div><div class=\"muted\">服务状态：${s.chat_enabled?'<span class=\"ok\">正常</span>':'<span class=\"err\">已暂停</span>'} · 注册：${s.registration_enabled?'<span class=\"ok\">开放</span>':'<span class=\"err\">已关闭</span>'}</div></div>\n    <div class=\"card stat\"><div class=\"label\">可用模型</div><div class=\"num\">${fmt(s.allowed_models.length)}</div><div class=\"muted\">${esc(s.allowed_models.join(\", \")||\"未配置\")}<br>模型使用：${s.models_enabled===false?'<span class=\"err\">已关闭</span>':'<span class=\"ok\">开放</span>'} · 自动同步上游：${s.model_auto_sync_enabled?'<span class=\"ok\">已开启</span>':'已关闭'}</div></div>\n  </div>\n  <div class=\"card\"><h2>今日用量 Top 用户</h2>${userTable(d.top_users_today,true)}</div>\n  <div class=\"card\"><h2>今日用量 Top 模型</h2>${modelTable(d.top_models_today)}</div>\n  <p class=\"muted\">额度北京时间午夜重置（${esc(fmtTime(Date.parse(d.reset_at)))}）。上游${d.configured.upstream?\"已配置\":\"未配置\"}，邮件${d.configured.mail?\"已配置\":\"未配置\"}。</p>`;\n  bindUserRows($(\"#tab-overview\"));\n}\nfunction userLabel(u){return esc(u.display_name||u.email||u.id);}\nfunction userTable(users,today){\n  if(!users.length)return '<p class=\"muted\">暂无数据</p>';\n  return `<table><tr><th>用户</th><th>邮箱</th><th>来源</th><th>${today?\"今日次数\":\"次数\"}</th><th>${today?\"今日 token\":\"token\"}</th></tr>`+\n    users.map((u)=>`<tr class=\"clickable\" data-user=\"${esc(u.id)}\"><td>${userLabel(u)}</td><td>${esc(u.email||\"—\")}</td><td>${esc(u.provider||\"\")}${u.github_id?\" · GitHub \"+esc(u.github_id):\"\"}</td><td>${fmt(today?u.today_count:u.count)}</td><td>${fmt(today?u.today_tokens:u.tokens)}</td></tr>`).join(\"\")+\"</table>\";\n}\nfunction modelTable(models){\n  if(!models.length)return '<p class=\"muted\">暂无数据（模型维度统计从后台上线后开始记）</p>';\n  return `<table><tr><th>模型</th><th>次数</th><th>token</th></tr>`+\n    models.map((m)=>`<tr><td>${esc(m.model)}</td><td>${fmt(m.count)}</td><td>${fmt(m.tokens)}</td></tr>`).join(\"\")+\"</table>\";\n}\nfunction bindUserRows(root){\n  root.querySelectorAll(\"[data-user]\").forEach((row)=>{\n    row.onclick=()=>openUser(row.dataset.user);\n  });\n}\n\nasync function loadUsers(){\n  const el=$(\"#tab-users\");\n  el.innerHTML=`<div class=\"card\"><div class=\"row\">\n    <input id=\"user-q\" placeholder=\"搜索邮箱 / 名字 / 用户ID / GitHub ID\" value=\"${esc(usersState.q)}\" style=\"flex:1;min-width:200px\">\n    <select id=\"user-sort\">\n      ${[[\"today_tokens\",\"今日 token\"],[\"today_count\",\"今日次数\"],[\"total_tokens\",\"累计 token\"],[\"total_count\",\"累计次数\"],[\"created\",\"注册时间\"],[\"last_used\",\"最近使用\"]].map(([v,l])=>`<option value=\"${v}\"${usersState.sort===v?\" selected\":\"\"}>${l}</option>`).join(\"\")}\n    </select>\n    <button class=\"btn\" id=\"user-search\">搜索</button></div>\n    <div id=\"user-list\" style=\"margin-top:12px\">加载中…</div>\n    <div class=\"row\" style=\"margin-top:12px\">\n      <button class=\"ghost\" id=\"user-prev\">上一页</button>\n      <span class=\"muted\" id=\"user-page-info\"></span>\n      <button class=\"ghost\" id=\"user-next\">下一页</button>\n    </div></div>`;\n  const reload=async()=>{\n    const params=new URLSearchParams({q:usersState.q,sort:usersState.sort,page:usersState.page,page_size:usersState.page_size});\n    const d=await api(\"/admin/api/users?\"+params);\n    usersState.total=d.total;\n    $(\"#user-page-info\").textContent=`第 ${d.page} 页 · 共 ${fmt(d.total)} 个用户`;\n    $(\"#user-list\").innerHTML=d.users.length?`<table>\n      <tr><th>用户</th><th>邮箱</th><th>来源</th><th>今日次数</th><th>今日 token</th><th>累计 token</th><th>单独额度</th><th>状态</th><th>最近使用</th><th>注册</th></tr>`+\n      d.users.map((u)=>`<tr class=\"clickable\" data-user=\"${esc(u.id)}\">\n        <td>${userLabel(u)}${u.note?' <span class=\"tag\">'+esc(u.note)+\"</span>\":\"\"}</td>\n        <td>${esc(u.email||\"—\")}</td><td>${esc(u.provider||\"\")}</td>\n        <td>${fmt(u.today_count)}</td><td>${fmt(u.today_tokens)}</td><td>${fmt(u.total_tokens)}</td>\n        <td>${u.request_limit||u.token_limit?esc((u.request_limit?fmt(u.request_limit)+\" 次\":\"\")+(u.request_limit&&u.token_limit?\" / \":\"\")+(u.token_limit?fmt(u.token_limit)+\" token\":\"\")):\"默认\"}</td>\n        <td>${u.disabled?'<span class=\"tag off\">已停用</span>':'<span class=\"tag on\">正常</span>'}</td>\n        <td>${esc(fmtTime(u.last_used_at))}</td><td>${esc(fmtTime(u.created_at))}</td></tr>`).join(\"\")+\"</table>\"\n      :'<p class=\"muted\">没有匹配的用户</p>';\n    bindUserRows(el);\n  };\n  $(\"#user-search\").onclick=()=>{usersState.q=$(\"#user-q\").value.trim();usersState.sort=$(\"#user-sort\").value;usersState.page=1;reload().catch((e)=>showError($(\"#user-list\"),e));};\n  $(\"#user-q\").addEventListener(\"keydown\",(e)=>{if(e.key===\"Enter\")$(\"#user-search\").click();});\n  $(\"#user-prev\").onclick=()=>{if(usersState.page>1){usersState.page--;reload().catch((e)=>showError($(\"#user-list\"),e));}};\n  $(\"#user-next\").onclick=()=>{if(usersState.page*usersState.page_size<usersState.total){usersState.page++;reload().catch((e)=>showError($(\"#user-list\"),e));}};\n  await reload();\n}\n\nasync function openUser(id){\n  const dialog=$(\"#user-dialog\");\n  const el=$(\"#user-detail\");\n  el.innerHTML=\"加载中…\";dialog.showModal();\n  try{\n    const d=await api(\"/admin/api/users/\"+encodeURIComponent(id));\n    const a=d.account,admin=d.admin||{};\n    el.innerHTML=`\n    <div class=\"row\"><h2 style=\"flex:1\">${esc(a.display_name||a.email||a.id)}</h2>\n      <button class=\"ghost\" onclick=\"document.querySelector('#user-dialog').close()\">关闭</button></div>\n    <p class=\"muted\">ID ${esc(a.id)}<br>邮箱 ${esc(a.email||\"—\")} · GitHub ${esc(a.github_id||\"—\")} · 来源 ${esc(a.provider)}<br>\n    注册 ${esc(fmtTime(a.created_at))} · 累计 ${fmt(d.totals.count)} 次 / ${fmt(d.totals.tokens)} token ·\n    有效令牌 ${fmt(d.tokens.active)} · 最近使用 ${esc(fmtTime(d.tokens.last_used_at))} · 进行中对话 ${fmt(d.in_flight)}</p>\n    <p>状态：${admin.disabled?'<span class=\"tag off\">已停用</span>':'<span class=\"tag on\">正常</span>'}\n    ${admin.note?' 备注：'+esc(admin.note):\"\"}</p>\n    <h3>单独日额度（留空 = 全站默认）</h3>\n    <div class=\"row\">\n      <input id=\"limit-count\" type=\"number\" min=\"1\" placeholder=\"每日次数\" value=\"${admin.request_limit||\"\"}\">\n      <input id=\"limit-tokens\" type=\"number\" min=\"1\" placeholder=\"每日 token\" value=\"${admin.token_limit||\"\"}\">\n      <button class=\"btn\" id=\"act-limits\">保存额度</button>\n    </div>\n    <h3>备注</h3>\n    <div class=\"row\"><input id=\"user-note\" placeholder=\"备注（200 字内）\" value=\"${esc(admin.note||\"\")}\" style=\"flex:1\">\n      <button class=\"ghost\" id=\"act-note\">保存备注</button></div>\n    <h3>操作</h3>\n    <div class=\"row\">\n      ${admin.disabled?'<button class=\"btn\" id=\"act-enable\">解除停用</button>':'<button class=\"danger\" id=\"act-disable\">停用账号</button>'}\n      <button class=\"ghost\" id=\"act-reset\">重置今日用量</button>\n      <button class=\"ghost\" id=\"act-revoke\">踢下线（撤销令牌）</button>\n      <button class=\"danger\" id=\"act-delete\">删除账号</button>\n    </div>\n    <p class=\"err\" id=\"act-err\"></p>\n    <h3>最近 30 天用量</h3>\n    ${d.usage_last_30_days.length?`<table><tr><th>日期</th><th>次数</th><th>token</th></tr>`+\n      d.usage_last_30_days.map((u)=>`<tr><td>${esc(u.day)}</td><td>${fmt(u.count)}</td><td>${fmt(u.tokens)}</td></tr>`).join(\"\")+\"</table>\"\n      :'<p class=\"muted\">暂无用量记录</p>'}`;\n    const act=async(action,extra={},confirmText)=>{\n      if(confirmText&&!confirm(confirmText))return;\n      try{\n        await api(\"/admin/api/users/\"+encodeURIComponent(id)+\"/action\",{method:\"POST\",body:JSON.stringify({action,...extra})});\n        if(action===\"delete\"){dialog.close();loadTab(currentTab);return;}\n        await openUser(id);\n        if(currentTab===\"users\")loadUsers().catch(()=>{});\n      }catch(e){$(\"#act-err\").textContent=e.message;}\n    };\n    const on=(sel,fn)=>{const n=$(sel);if(n)n.onclick=fn;};\n    on(\"#act-limits\",()=>act(\"set_limits\",{\n      request_limit:$(\"#limit-count\").value?Number($(\"#limit-count\").value):null,\n      token_limit:$(\"#limit-tokens\").value?Number($(\"#limit-tokens\").value):null,\n    }));\n    on(\"#act-note\",()=>act(\"set_note\",{note:$(\"#user-note\").value}));\n    on(\"#act-disable\",()=>act(\"disable\",{},\"停用后该用户令牌立即失效且不能再登录，确定？\"));\n    on(\"#act-enable\",()=>act(\"enable\"));\n    on(\"#act-reset\",()=>act(\"reset_usage\",{},\"清零该用户今日用量（同时退还全站今日用量），确定？\"));\n    on(\"#act-revoke\",()=>act(\"revoke_tokens\",{},\"撤销该用户全部登录令牌，确定？\"));\n    on(\"#act-delete\",()=>act(\"delete\",{},\"永久删除该账号及其用量记录，不可恢复，确定？\"));\n  }catch(e){el.innerHTML='<p class=\"err\">'+esc(e.message)+\"</p>\";}\n}\n\nasync function loadModels(){\n  const d=await api(\"/admin/api/models\");\n  const auto=d.auto_sync||{enabled:false};\n  const lastStatus=auto.status||{};\n  const syncNote=auto.last_at?`上次同步 ${esc(fmtTime(auto.last_at))}，共 ${fmt(lastStatus.total||d.allowed_models.length)} 个模型`+\n    ((lastStatus.pending&&lastStatus.pending.length)?`，待审新增：${esc(lastStatus.pending.join(\", \"))}`:\"\")+\n    ((lastStatus.removed&&lastStatus.removed.length)?`，已移除：${esc(lastStatus.removed.join(\", \"))}`:\"\"):\"尚未同步过\";\n  $(\"#tab-models\").innerHTML=`<div class=\"card\">\n    <h2>可用模型（白名单）</h2>\n    ${d.upstream_error?'<p class=\"err\">'+esc(d.upstream_error)+\"</p>\":\"\"}\n    <div class=\"field\"><label>模型开放使用（关闭后所有模型都不能用，软件里模型列表为空；白名单勾选保留，重新开放即恢复）</label>\n      <div class=\"row\">\n        <select id=\"models-enabled\">\n          <option value=\"1\"${d.models_enabled!==false?\" selected\":\"\"}>开放使用</option>\n          <option value=\"0\"${d.models_enabled===false?\" selected\":\"\"}>关闭使用</option>\n        </select>\n      </div>\n      <p class=\"muted\">${d.models_enabled===false?'<span class=\"err\">模型已关闭使用</span>':'<span class=\"ok\">模型开放中</span>'}，下方勾选决定具体开放哪些模型。</p>\n    </div>\n    <div class=\"field\"><label>自动同步上游模型（开启后每 10 分钟自动检查上游：只保留已批准且上游仍存在的模型，上游新增模型进入待审、不会自动开放，需在下方勾选保存才批准；上游删除的模型自动移除。上游拉取失败或清单为空时保留现有白名单）</label>\n      <div class=\"row\">\n        <select id=\"model-auto-sync\">\n          <option value=\"1\"${auto.enabled?\" selected\":\"\"}>开启自动同步</option>\n          <option value=\"0\"${!auto.enabled?\" selected\":\"\"}>关闭（手动勾选）</option>\n        </select>\n        <button class=\"ghost\" id=\"model-sync-now\">立即同步上游</button>\n      </div>\n      <p class=\"muted\">${syncNote}</p>\n    </div>\n    <p class=\"muted\">${auto.enabled?\"自动同步已开启：已批准模型跟随上游存续，新增模型待审，勾选保存即批准。\":\"勾选即开放给用户，保存后最多 10 秒生效。不允许 * 通配，只开放便宜模型。\"}</p>\n    <table><tr><th>开放状态</th><th>模型</th><th>上游存在</th><th>今日次数</th><th>今日 token</th><th>近7天 token</th></tr>\n    ${d.models.map((m)=>`<tr><td><input type=\"checkbox\" class=\"model-check\" value=\"${esc(m.id)}\"${m.allowed?\" checked\":\"\"}> ${m.allowed&&d.models_enabled!==false?'<span class=\"ok\">开放</span>':m.pending?'<span class=\"tag\">待审</span>':'<span class=\"err\">已关闭</span>'}</td>\n      <td>${esc(m.id)}</td><td>${m.in_upstream===null?\"—\":m.in_upstream?\"是\":'<span class=\"err\">否</span>'}</td>\n      <td>${fmt(m.today_count)}</td><td>${fmt(m.today_tokens)}</td><td>${fmt(m.tokens_7d)}</td></tr>`).join(\"\")}\n    </table>\n    <div class=\"row\" style=\"margin-top:12px\">\n      <input id=\"model-custom\" placeholder=\"手动添加模型 id\" style=\"flex:1;min-width:180px\">\n      <button class=\"ghost\" id=\"model-add\">添加并勾选</button>\n      <button class=\"btn\" id=\"model-save\">保存白名单</button>\n      <button class=\"ghost\" id=\"model-clear\">恢复 env 默认</button>\n    </div>\n    <p class=\"err\" id=\"model-err\"></p><p class=\"ok\" id=\"model-ok\"></p>\n  </div>`;\n  $(\"#model-add\").onclick=()=>{\n    const value=$(\"#model-custom\").value.trim();if(!value)return;\n    const table=$(\"#tab-models table\");\n    const row=document.createElement(\"tr\");\n    row.innerHTML=`<td><input type=\"checkbox\" class=\"model-check\" checked></td><td></td><td>手动</td><td>0</td><td>0</td><td>0</td>`;\n    row.querySelector(\".model-check\").value=value;\n    row.children[1].textContent=value;\n    table.appendChild(row);$(\"#model-custom\").value=\"\";\n  };\n  const save=async(values)=>{\n    $(\"#model-err\").textContent=\"\";$(\"#model-ok\").textContent=\"\";\n    try{\n      const r=await api(\"/admin/api/settings\",{method:\"PUT\",body:JSON.stringify({values})});\n      $(\"#model-ok\").textContent=\"已保存，最多 10 秒生效。\"+((r.models_restore&&r.models_restore.dropped.length)?` env 默认里上游不存在的模型已跳过：${r.models_restore.dropped.join(\", \")}。`:\"\");\n      setTimeout(()=>loadModels().catch(()=>{}),(r.models_restore&&r.models_restore.dropped.length)?4000:600);\n    }catch(e){$(\"#model-err\").textContent=e.message;}\n  };\n  $(\"#model-save\").onclick=()=>{\n    const models=[...document.querySelectorAll(\".model-check:checked\")].map((c)=>c.value);\n    if(!models.length){$(\"#model-err\").textContent=\"至少勾选一个模型（全部关闭请用上方「模型开放使用」开关）。\";return;}\n    save({allowed_models:models});\n  };\n  $(\"#model-clear\").onclick=()=>save({allowed_models:null});\n  $(\"#models-enabled\").onchange=()=>save({models_enabled:$(\"#models-enabled\").value===\"1\"});\n  $(\"#model-auto-sync\").onchange=async()=>{\n    const enabled=$(\"#model-auto-sync\").value===\"1\";\n    if(enabled&&!confirm(\"开启后白名单将收敛为已批准∩上游：上游新增模型只进待审不会自动开放，上游没有的模型会被移除。确定开启？\")){\n      $(\"#model-auto-sync\").value=\"0\";return;\n    }\n    $(\"#model-err\").textContent=\"\";$(\"#model-ok\").textContent=enabled?\"正在开启并立即同步上游…\":\"正在关闭…\";\n    try{\n      const r=await api(\"/admin/api/settings\",{method:\"PUT\",body:JSON.stringify({values:{model_auto_sync_enabled:enabled}})});\n      if(r.sync_error)$(\"#model-err\").textContent=\"自动同步已开启，但本次同步失败：\"+r.sync_error;\n      else if(r.sync)$(\"#model-ok\").textContent=`已同步上游：共 ${r.sync.total} 个模型`+\n        (r.sync.added.length?`，待审新增 ${r.sync.added.join(\", \")}`:\"\")+\n        (r.sync.removed.length?`，已移除 ${r.sync.removed.join(\", \")}`:\"\")+\"。\";\n      else $(\"#model-ok\").textContent=enabled?\"自动同步已开启。\":\"自动同步已关闭，可手动勾选模型。\";\n      setTimeout(()=>loadModels().catch(()=>{}),800);\n    }catch(e){$(\"#model-err\").textContent=e.message;$(\"#model-ok\").textContent=\"\";}\n  };\n  $(\"#model-sync-now\").onclick=async()=>{\n    if(!confirm(\"立即同步？白名单收敛为已批准∩上游，上游新增只进待审不会自动开放，上游没有的模型会被移除。\"))return;\n    $(\"#model-err\").textContent=\"\";$(\"#model-ok\").textContent=\"正在同步上游…\";\n    try{\n      const r=await api(\"/admin/api/models/sync\",{method:\"POST\",body:\"{}\"});\n      $(\"#model-ok\").textContent=`已同步上游：共 ${r.sync.total} 个模型`+\n        (r.sync.added.length?`，待审新增 ${r.sync.added.join(\", \")}`:\"\")+\n        (r.sync.removed.length?`，已移除 ${r.sync.removed.join(\", \")}`:\"\")+\"。\";\n      setTimeout(()=>loadModels().catch(()=>{}),800);\n    }catch(e){$(\"#model-err\").textContent=e.message;$(\"#model-ok\").textContent=\"\";}\n  };\n}\n\nconst SETTING_FIELDS=[\n  [\"daily_request_limit\",\"每用户每日次数上限\"],\n  [\"daily_token_limit\",\"每用户每日 token 上限\"],\n  [\"max_output_tokens\",\"单次输出 token 上限\"],\n  [\"rate_limit_per_minute\",\"每用户每分钟请求上限\"],\n  [\"global_daily_request_limit\",\"全站每日次数上限（熔断）\"],\n  [\"global_daily_token_limit\",\"全站每日 token 上限（熔断）\"],\n  [\"max_concurrent_per_account\",\"单用户并发对话上限\"],\n  [\"max_concurrent_global\",\"全站并发对话上限\"],\n  [\"token_ttl_days\",\"账号令牌有效期（天）\"],\n  [\"token_max_active\",\"每账号同时有效令牌数\"],\n  [\"registration_ip_daily_limit\",\"同 IP 每日新建账号上限\"],\n  [\"global_registration_daily_limit\",\"全站每日新建账号上限\"],\n  [\"global_registration_hourly_limit\",\"全站每小时新建账号上限\"],\n  [\"email_code_global_daily_limit\",\"全站每日验证码发送上限\"],\n  [\"email_code_global_hourly_limit\",\"全站每小时验证码发送上限\"],\n  [\"upstream_timeout_ms\",\"上游响应超时（毫秒）\"],\n];\nasync function loadSettings(){\n  const d=await api(\"/admin/api/settings\");\n  const s=d.settings;\n  $(\"#tab-settings\").innerHTML=`<div class=\"card\">\n    <h2>全站设置</h2>\n    <p class=\"muted\">这里保存的值覆盖 wrangler.toml 默认，最多 10 秒生效；清空某项即恢复默认。模型白名单在「模型」页管理。</p>\n    ${SETTING_FIELDS.map(([key,label])=>`\n      <div class=\"field\"><label>${label}（当前生效 ${fmt(s.effective[key])}，默认 ${fmt(s.env_defaults[key])}${key in s.overrides?\"，已覆盖\":\"\"}）</label>\n      <input id=\"set-${key}\" type=\"number\" min=\"1\" value=\"${key in s.overrides?s.overrides[key]:\"\"}\" placeholder=\"留空用默认 ${fmt(s.env_defaults[key])}\"></div>`).join(\"\")}\n    <div class=\"field\"><label>服务状态</label>\n      <select id=\"set-chat-enabled\">\n        <option value=\"1\"${s.effective.chat_enabled?\" selected\":\"\"}>正常开放</option>\n        <option value=\"0\"${!s.effective.chat_enabled?\" selected\":\"\"}>暂停对话（维护）</option>\n      </select></div>\n    <div class=\"field\"><label>开放注册（关闭后新用户无法在软件里注册，已有账号登录不受影响）</label>\n      <select id=\"set-registration-enabled\">\n        <option value=\"1\"${s.effective.registration_enabled?\" selected\":\"\"}>开放注册</option>\n        <option value=\"0\"${!s.effective.registration_enabled?\" selected\":\"\"}>关闭注册</option>\n      </select></div>\n    <div class=\"field\"><label>模型开放使用（关闭后所有模型都不能用，白名单保留；具体开放哪些模型在「模型」页勾选）</label>\n      <select id=\"set-models-enabled\">\n        <option value=\"1\"${s.effective.models_enabled!==false?\" selected\":\"\"}>开放使用</option>\n        <option value=\"0\"${s.effective.models_enabled===false?\" selected\":\"\"}>关闭使用</option>\n      </select></div>\n    <div class=\"row\"><button class=\"btn\" id=\"settings-save\">保存设置</button>\n    <button class=\"ghost\" id=\"settings-clear\">全部恢复默认</button></div>\n    <p class=\"err\" id=\"settings-err\"></p><p class=\"ok\" id=\"settings-ok\"></p>\n  </div>`;\n  const save=async(values)=>{\n    $(\"#settings-err\").textContent=\"\";$(\"#settings-ok\").textContent=\"\";\n    try{\n      await api(\"/admin/api/settings\",{method:\"PUT\",body:JSON.stringify({values})});\n      $(\"#settings-ok\").textContent=\"已保存，最多 10 秒生效。\";\n      setTimeout(()=>loadSettings().catch(()=>{}),600);\n    }catch(e){$(\"#settings-err\").textContent=e.message;}\n  };\n  $(\"#settings-save\").onclick=()=>{\n    const values={chat_enabled:$(\"#set-chat-enabled\").value===\"1\",registration_enabled:$(\"#set-registration-enabled\").value===\"1\",models_enabled:$(\"#set-models-enabled\").value===\"1\"};\n    for(const [key] of SETTING_FIELDS){\n      const v=$(\"#set-\"+key).value.trim();\n      values[key]=v?Number(v):null;\n    }\n    save(values);\n  };\n  $(\"#settings-clear\").onclick=()=>{\n    if(!confirm(\"清除全部后台覆盖（含模型白名单与暂停状态），恢复 wrangler.toml 默认？\"))return;\n    const values={allowed_models:null,chat_enabled:null,registration_enabled:null,model_auto_sync_enabled:null,models_enabled:null};\n    for(const [key] of SETTING_FIELDS)values[key]=null;\n    save(values);\n  };\n}\n\nasync function loadUsage(){\n  const el=$(\"#tab-usage\");\n  el.innerHTML=`<div class=\"card\"><div class=\"row\">\n    <select id=\"usage-days\"><option value=\"7\">近 7 天</option><option value=\"30\" selected>近 30 天</option><option value=\"90\">近 90 天</option></select>\n    </div><div id=\"usage-body\" style=\"margin-top:12px\">加载中…</div></div>`;\n  const reload=async()=>{\n    const d=await api(\"/admin/api/usage?days=\"+$(\"#usage-days\").value);\n    const max=Math.max(1,...d.daily.map((x)=>x.tokens));\n    $(\"#usage-body\").innerHTML=`\n      <h3>全站每日 token（${esc(d.from_day)} ~ ${esc(d.to_day)}）</h3>\n      ${d.daily.map((x)=>`<div class=\"bar-row\"><span class=\"d\">${esc(x.day)}</span><span class=\"bar\" style=\"width:${Math.max(0.5,x.tokens/max*55)}%\"></span><span>${fmt(x.tokens)} token · ${fmt(x.count)} 次</span></div>`).join(\"\")}\n      <h3>模型用量（期间合计）</h3>${modelTable(d.models)}\n      <h3>用户用量 Top 20（期间合计）</h3>${userTable(d.top_users,false)}`;\n    bindUserRows(el);\n  };\n  $(\"#usage-days\").onchange=()=>reload().catch((e)=>showError($(\"#usage-body\"),e));\n  await reload();\n}\n\nasync function loadAudit(){\n  const d=await api(\"/admin/api/audit\");\n  $(\"#tab-audit\").innerHTML=`<div class=\"card\"><h2>后台操作审计（最近 100 条）</h2>\n  ${d.audit.length?`<table><tr><th>时间</th><th>操作者</th><th>操作</th><th>目标</th><th>详情</th></tr>`+\n    d.audit.map((a)=>`<tr><td>${esc(fmtTime(a.created_at))}</td><td>${esc(a.actor)}</td><td>${esc(a.action)}</td><td>${esc(a.target||\"—\")}</td><td>${esc(a.detail||\"\")}</td></tr>`).join(\"\")+\"</table>\"\n    :'<p class=\"muted\">暂无记录</p>'}</div>`;\n}\n\nif(token){enter();}else{$(\"#login\").classList.remove(\"hidden\");}\n</script>\n</body>\n</html>\n";

const ROUTES = new Map([
  ["/health", ["GET"]],
  ["/auth/config", ["GET"]],
  ["/auth/github", ["POST"]],
  ["/auth/bind/github", ["POST"]],
  ["/auth/bind/email/request", ["POST"]],
  ["/auth/bind/email", ["POST"]],
  ["/auth/bind/confirm", ["POST"]],
  ["/auth/bind/cancel", ["POST"]],
  ["/auth/email/request", ["POST"]],
  ["/auth/email/verify", ["POST"]],
  ["/auth/me", ["GET"]],
  ["/auth/profile", ["POST"]],
  ["/auth/logout", ["POST"]],
  ["/v1/models", ["GET"]],
  ["/v1/chat/completions", ["POST"]],
]);

async function handleRequest(request, env, ctx) {
  const url = new URL(request.url);
  // http 入口收紧：除本地调试外只接受 https，令牌/密码/验证码
  // 绝不走明文。Cloudflare 侧同时应开 Always Use HTTPS；这里
  // 再兜底拒绝直达 Worker 的 http 请求（不做 POST 重定向）。
  if (url.protocol !== "https:" &&
      url.hostname !== "localhost" && url.hostname !== "127.0.0.1") {
    throw new ApiError(
      400, "请使用 https 访问", "invalid_request_error", "https_required",
    );
  }
  const path =
    url.pathname.length > 1 ? url.pathname.replace(/\/+$/, "") : url.pathname;

  // 管理后台：页面同源访问，API 用 Bearer 令牌鉴权（非 Cookie，无 CSRF 面），
  // 不受下方 Origin 跨站拦截影响；后台未启用/未迁移不影响业务接口。
  if (path === "/admin" && request.method === "GET") {
    return new Response(ADMIN_PAGE_HTML, {
      headers: {
        "Content-Type": "text/html; charset=utf-8",
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
        "Referrer-Policy": "no-referrer",
        "X-Frame-Options": "DENY",
        "Content-Security-Policy":
          "default-src 'none'; script-src 'unsafe-inline'; " +
          "style-src 'unsafe-inline'; connect-src 'self'; " +
          "img-src data: https:; frame-ancestors 'none'; base-uri 'none'",
      },
    });
  }
  if (path.startsWith("/admin/api/")) {
    return handleAdminApi(request, env, ctx, path, url);
  }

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

  // 迁移未完成时业务接口 fail-closed；/health 与公开状态 /auth/config
  // 本身可达（config 只读开关、表缺失时开关关闭，不泄露账号信息）。
  if (path !== "/health" && path !== "/auth/config") {
    await ensureMigrated(env);
  }
  // 模型自动同步顺带检查（后台执行，不阻塞本次请求）。
  if (path.startsWith("/v1/")) maybeAutoSyncModels(env, ctx);

  switch (path) {
    case "/health": {
      const healthIp = clientIp(request);
      if (healthIp) {
        await enforceRateLimit(
          env, ctx, "health_ip_minute", healthIp, 120, 60_000,
          { status: 429, message: "请求过于频繁", type: "rate_limit_error", code: "rate_limit_exceeded" },
        ).catch((error) => {
          // 迁移未完成时限流表可能不存在，health 本身仍须可达。
          if (error instanceof ApiError && error.status === 429) throw error;
        });
      }
      const migrations = await checkMigrations(env);
      const adminSettingsState = await loadAdminSettings(env);
      const adminSettings = adminSettingsState.values;
      const configured = {
        upstream: upstreamConfigured(env),
        mail: mailConfigured(env),
        turnstile: Boolean(env.TURNSTILE_SECRET_KEY),
        turnstile_hostname_check: parseCsvEnv(
          env.TURNSTILE_EXPECTED_HOSTNAMES,
        ).length > 0,
        turnstile_action_check: parseCsvEnv(env.TURNSTILE_EXPECTED_ACTIONS)
          .length > 0,
        allowed_models: modelAllowlistFromEnv(env, adminSettings).configured,
        allowed_models_mode: modelAllowlistFromEnv(env, adminSettings).mode,
        email_code_pepper: pepperStrong(env),
        github_token_scope_check: parseCsvEnv(
          env.GITHUB_TOKEN_ALLOWED_SCOPES,
        ).length > 0,
        github_token_audience_check: Boolean(
          env.GITHUB_OAUTH_CLIENT_ID && env.GITHUB_OAUTH_CLIENT_SECRET,
        ),
        // audience 默认强制，旧 REQUIRE_GITHUB_AUDIENCE 开关不再关闭校验。
        github_audience_required: true,
        config_valid: invalidNumericEnvVars(env).length === 0 &&
          invalidBooleanEnvVars(env).length === 0,
        admin_session_secret: Boolean(adminSessionSecret(env)),
        admin_password_hash: adminPasswordHashConfigured(env),
        // 旧名残留必须删：true 时 health 不放量、密码登录 fail-closed。
        admin_password_hash_legacy_override:
          adminPasswordHashLegacyPresent(env),
        admin_settings_invalid_keys: adminSettingsState.invalid_keys || [],
        model_auto_sync_enabled: modelAutoSyncEnabled(env, adminSettings),
        admin_settings_ready: adminSettingsState.ready,
        admin_settings_degraded: Boolean(adminSettingsState.degraded),
        allowed_model_count:
          modelAllowlistFromEnv(env, adminSettings).explicit.size,
        admin: adminPasswordConfigured(env) || adminTokenConfigured(env) ||
          adminWhitelistConfigured(env),
      };
      // ok 是部署放量门槛：迁移完整 + 规范化邮箱回填清零 + pepper 已设
      // + ALLOWED_MODELS 显式填写 + 上游已配置 + GitHub audience 配置
      // 齐全（client id + secret，缺 secret 时 GitHub 登录 fail-closed，
      // 部署前必须先配），缺一即 503 不放量。
      const ok =
        migrations.ok &&
        migrations.email_canonical_missing === 0 &&
        migrations.email_canonical_duplicates === 0 &&
        configured.email_code_pepper &&
        configured.allowed_models_mode === "explicit" &&
        configured.allowed_model_count > 0 &&
        configured.config_valid &&
        configured.github_token_audience_check &&
        !configured.admin_settings_degraded &&
        configured.admin_settings_ready &&
        !configured.admin_password_hash_legacy_override &&
        // 配了密码哈希却没配会话 secret：后台不可用，不放量。
        !(configured.admin_password_hash &&
          !configured.admin_session_secret) &&
        configured.upstream;
      // health 未鉴权：只暴露放量判定所需状态，不暴露表/列/索引明细。
      return jsonResponse(
        {
          ok,
          configured,
          migrations: {
            ok: migrations.ok,
            email_canonical_missing: migrations.email_canonical_missing,
            email_canonical_duplicates: migrations.email_canonical_duplicates,
          },
        },
        ok ? 200 : 503,
      );
    }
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
    case "/auth/config":
      return handleAuthConfig(request, env, ctx);
    case "/auth/me":
      return handleMe(request, env, ctx);
    case "/auth/profile":
      return handleUpdateProfile(request, env, ctx);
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
  // Cron（wrangler.toml 每 10 分钟）：模型自动同步开启时拉上游
  // /models 收敛白名单（已批准∩上游，新增待审，失败保留清单）。
  async scheduled(event, env, ctx) {
    const run = (async () => {
      await checkMigrations(env).catch(() => {});
      const { values: settings } = await loadAdminSettings(env, true);
      if (!modelAutoSyncEnabled(env, settings)) return;
      await syncModelsFromUpstream(env, "auto-sync", "cron");
    })().catch(() => {});
    if (ctx && typeof ctx.waitUntil === "function") ctx.waitUntil(run);
    await run;
  },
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
