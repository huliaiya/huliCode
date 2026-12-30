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
//   可用的全部模型；凭据真伪与额度由 New API 判定。透传另有
//   按 IP+凭据摘要的每分钟限流与请求体上限（见下），防伪造
//   凭据借本域名刷上游/撞 Key；计数存储故障时付费同样 fail-closed 503，不降级单 isolate
//   内存计数放行撞 Key（本地开发显式 ALLOW_MEMORY 除外）。
// - 不带凭据：免费通道，注入环境密钥，只放行免费模型 huli-free
//   与只读模型列表，其余一律拒绝；并按 IP 限流防刷（见下）。
//
// 免费防刷（免鉴权入口任何人都能打，必须有服务端闸）：
// - 按 cf-connecting-ip 每分钟限流（默认 20/min，含模型列表），
//   每 IP 每日生成额度（默认 1000 次，上海时区日期，与软件侧
//   口径一致；只计 chat/responses 生成请求，模型列表不占日额度），
//   全局每日生成上限（默认 20000，env 可配，0=关闭）。超限 429
//   并带 Retry-After。IP 只以现有 secret（FREE_GATEWAY_TOKEN）
//   做 HMAC 的加盐摘要进计数键，不存原文、无盐摘要可反查 IPv4
//   的问题也不存在；凭据同理只以 HMAC 摘要进付费计数键。
// - 计数存储优先级：D1 绑定 FREE_RATE_LIMIT_DB（UPSERT 原子
//   自增，多 isolate 精确）> KV 绑定 FREE_RATE_LIMIT_KV
//   （读-改-写非原子、且同键写入有节流，只作尽力而为）。
//   免费通道 fail-closed：D1/KV 都未绑定、或绑定故障时免费
//   请求直接 503（明确文案+Retry-After），绝不降级单 isolate
//   内存计数稀释限流；/health 与付费透传不受此影响。唯一例外
//   是显式设 FREE_RATE_LIMIT_ALLOW_MEMORY=1（仅本地开发/测试
//   的有界降级，生产禁止开启，见 README）。某项限额设 0 是
//   运维显式关闭该项，不计数也不触发 fail-closed。
// - 请求体上限 8MB（按 UTF-8 字节计），max_tokens /
//   max_completion_tokens / max_output_tokens 上限 640000
//   （免费模型输出上限的产品口径，超限钳到上限），n 钳到 1；
//   这些字段非 number（字符串等）直接 400 不转发，null 视为
//   未设置并剥离，tools/functions 超过 128 个直接 400
//   （截断会悄悄弄丢工具）。
// - 付费透传限流：按 IP+凭据摘要默认 120 次/分钟，另按 IP
//   （需 FREE_GATEWAY_TOKEN 已配置才有加盐摘要键）默认
//   300 次/分钟挡轮换凭据撞 Key，env 可配、0=关闭；请求体
//   上限默认 32MB（声明长度先查，流式转发时实际字节再计数，
//   超限中止回源并 413）。
//
// 查询串一律不转发回源（免费与付费都不带）：上游不需要它，
// 带上只会给参数走私留口子；凭据也只认请求头，不认 ?key=。
// /health 回就绪状态（令牌是否已配置、计数后端类型、D1 是否可达的
// 布尔/枚举，不回任何密钥值）：未就绪回 503，避免验收误判全绿。
//
// 残余风险（免鉴权入口的固有面）：per-IP 限流可被多 IP/代理池绕过，
// 全局日上限可被刷满造成免费通道 DoS。本 Worker 以子网桶（IPv4 /24、
// IPv6 /64 的分钟+日限额）与全局分钟上限抬高刷满成本，但根治需要
// 客户端鉴权/设备证明（会改变开箱免 Key 产品形态），不在本层假装解决。
// 每日/全局计数在上游 5xx 或网络失败时退款，不让上游故障烧用户额度；
// 上游请求带超时（免费默认 120s、付费默认 300s，env 可配），超时 504。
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
const DEFAULT_PAID_PER_MINUTE_LIMIT = 120;
const DEFAULT_PAID_IP_PER_MINUTE_LIMIT = 300;
const DEFAULT_PAID_MAX_BODY_BYTES = 32 * 1024 * 1024;
const DEFAULT_SUBNET_PER_MINUTE_LIMIT = 60;
const DEFAULT_SUBNET_DAILY_LIMIT = 3000;
const DEFAULT_GLOBAL_PER_MINUTE_LIMIT = 300;
const DEFAULT_UPSTREAM_TIMEOUT_MS = 120000;
const DEFAULT_PAID_UPSTREAM_TIMEOUT_MS = 300000;

// 内存兜底计数：key -> { count, expiresAtSec }。只在单个 isolate
// 内有效，isolate 回收/扩容后计数不共享，所以只是尽力而为。
const memoryCounters = new Map();
let d1ReadyPromise = null;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (path === "/health" || path === "/v1/health") {
      return health(env);
    }

    // 付费通道：客户端带了自备 Key 就透传，绝不用免费令牌覆盖。
    // 空 Bearer / 空 x-api-key 等视为没带凭据，仍走下面的免费通道。
    // 透传只限生成与模型端点白名单，其余端点带 Key 也不放行，
    // 避免借本域名把管理类接口暴露在 Worker 路由之后。
    const clientCredential = getClientCredential(request.headers);
    if (clientCredential !== null) {
      if (!isPaidEndpointAllowed(request.method, path)) {
        return json(
          { error: { message: "endpoint not allowed", type: "free_proxy_error" } },
          403,
        );
      }
      const paidLimited = await checkPaidLimits(request, env, clientCredential);
      if (paidLimited) return paidLimited;
      return passthrough(request, env, url.origin, path);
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
    const ipHash = await hashIp(clientIp(request.headers), env);
    const minuteLimit = envLimit(env, "FREE_PER_MINUTE_LIMIT", DEFAULT_PER_MINUTE_LIMIT);
    let minuteCheck;
    try {
      minuteCheck = await checkLimit(env, `m:${ipHash}:${minuteBucket()}`, minuteLimit, minuteBucketExpirySec(), { strict: true });
    } catch (error) {
      if (error instanceof RateLimitStoreUnavailable) return rateLimitStoreUnavailable();
      throw error;
    }
    if (!minuteCheck.allowed) {
      return tooManyRequests("rate limit exceeded, slow down", secondsToNextMinute());
    }
    // 子网桶：同一 /24（或 /64）换 IP 轮刷仍受限；全局分钟桶防
    // 分布式刷子在短时间内烧满全局日额度（DoS 抬高成本）。
    try {
      const subnetHash = await hashSubnet(clientIp(request.headers), env);
      const subnetMinute = await checkLimit(
        env, `sm:${subnetHash}:${minuteBucket()}`,
        envLimit(env, "FREE_SUBNET_PER_MINUTE_LIMIT", DEFAULT_SUBNET_PER_MINUTE_LIMIT),
        minuteBucketExpirySec(), { strict: true },
      );
      if (!subnetMinute.allowed) {
        return tooManyRequests("rate limit exceeded, slow down", secondsToNextMinute());
      }
      if (isChat) {
        const globalMinute = await checkLimit(
          env, `gm:${minuteBucket()}`,
          envLimit(env, "FREE_GLOBAL_PER_MINUTE_LIMIT", DEFAULT_GLOBAL_PER_MINUTE_LIMIT),
          minuteBucketExpirySec(), { strict: true },
        );
        if (!globalMinute.allowed) {
          return tooManyRequests("rate limit exceeded, slow down", secondsToNextMinute());
        }
      }
    } catch (error) {
      if (error instanceof RateLimitStoreUnavailable) return rateLimitStoreUnavailable();
      throw error;
    }

    let body = null;
    let refundKeys = [];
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
      // 不烧正常用户的日额度。
      const dailyLimit = envLimit(env, "FREE_DAILY_LIMIT", DEFAULT_DAILY_LIMIT);
      // refundKeys 只记已实际自增的日计数键，拒绝/失败时逐个退回，不多退未扣的。
      refundKeys = [];
      const globalLimit = envLimit(env, "FREE_GLOBAL_DAILY_LIMIT", DEFAULT_GLOBAL_DAILY_LIMIT);
      let dailyCheck;
      let globalCheck;
      try {
        dailyCheck = await checkLimit(
          env,
          `d:${ipHash}:${shanghaiDate()}`,
          dailyLimit,
          shanghaiDayExpirySec(),
          { strict: true },
        );
        refundKeys.push(`d:${ipHash}:${shanghaiDate()}`);
        // 子网日限额在 IP 日限额之后、全局之前查。
        let subnetDaily = { allowed: true };
        if (dailyCheck.allowed) {
          const subnetHash = await hashSubnet(clientIp(request.headers), env);
          const subnetKey = `sd:${subnetHash}:${shanghaiDate()}`;
          subnetDaily = await checkLimit(
            env, subnetKey,
            envLimit(env, "FREE_SUBNET_DAILY_LIMIT", DEFAULT_SUBNET_DAILY_LIMIT),
            shanghaiDayExpirySec(), { strict: true },
          );
          refundKeys.push(subnetKey);
        }
        if (!subnetDaily.allowed) {
          // 子网拒绝不烧已扣的 IP/子网日计数，退回后再 429。
          await refundDaily(env, refundKeys);
          return tooManyRequests("daily free quota exceeded for this network", secondsToShanghaiMidnight());
        }
        // 全局上限最后查，IP/子网已超限时不再占用全局计数。
        globalCheck = dailyCheck.allowed
          ? await checkLimit(env, `g:${shanghaiDate()}`, globalLimit, shanghaiDayExpirySec(), { strict: true })
          : { allowed: true };
        if (dailyCheck.allowed) refundKeys.push(`g:${shanghaiDate()}`);
      } catch (error) {
        // 计数中途故障：已自增的日计数尽力退回，不让故障请求烧额度。
        await refundDaily(env, refundKeys);
        if (error instanceof RateLimitStoreUnavailable) return rateLimitStoreUnavailable();
        throw error;
      }
      if (!dailyCheck.allowed) {
        await refundDaily(env, refundKeys);
        return tooManyRequests("daily free quota exceeded for this IP", secondsToShanghaiMidnight());
      }
      if (!globalCheck.allowed) {
        // 全局拒绝不烧已扣的 IP/子网/全局日计数。
        await refundDaily(env, refundKeys);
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
    let upstream;
    try {
      upstream = await fetchWithTimeout(
        new URL(path, url.origin).toString(),
        { method: request.method, headers, body },
        envLimit(env, "FREE_UPSTREAM_TIMEOUT_MS", DEFAULT_UPSTREAM_TIMEOUT_MS),
      );
    } catch (error) {
      // 上游网络失败/超时不烧日额度：退回已扣的 IP/子网/全局计数。
      await refundDaily(env, refundKeys);
      if (error && error.name === "AbortError") {
        return json({ error: { message: "upstream timeout", type: "free_proxy_error" } }, 504);
      }
      return json({ error: { message: "upstream unavailable", type: "free_proxy_error" } }, 502);
    }
    if (upstream.status >= 500 && refundKeys.length > 0) {
      await refundDaily(env, refundKeys);
    }
    return stripSetCookie(upstream);
  },
};

/**
 * 免费生成参数上限：输出 token 钳到产品上限 640000、n 钳到 1；
 * tools/functions 超量直接报错（静默截断会让模型调不到工具，
 * 比明确 400 更难查）。非 number 的数值字段（字符串 "99999999"
 * 之类）不转发给上游猜，直接 400；null 视为未设置并剥离；
 * 小数向下取整，非正数 400。返回是否改动了请求体。
 */
function capGenerationParams(parsed) {
  let changed = false;
  for (const field of ["max_tokens", "max_completion_tokens", "max_output_tokens", "n"]) {
    if (!(field in parsed) || parsed[field] === undefined) continue;
    if (parsed[field] === null) {
      delete parsed[field];
      changed = true;
      continue;
    }
    if (typeof parsed[field] !== "number" || !Number.isFinite(parsed[field]) || parsed[field] < 1) {
      return { error: `${field} must be a positive number` };
    }
    const cap = field === "n" ? 1 : MAX_OUTPUT_TOKENS;
    const value = Math.min(Math.floor(parsed[field]), cap);
    if (value !== parsed[field]) {
      parsed[field] = value;
      changed = true;
    }
  }
  for (const field of ["tools", "functions"]) {
    if (!(field in parsed) || parsed[field] === undefined || parsed[field] === null) continue;
    if (!Array.isArray(parsed[field])) {
      return { error: `${field} must be an array` };
    }
    if (parsed[field].length > MAX_TOOLS) {
      return { error: `too many ${field}, max ${MAX_TOOLS}` };
    }
  }
  return { changed };
}

/**
 * 客户端自备凭据原文（任一常见鉴权头非空），没有则 null。
 * 原文只用于付费计数键的 HMAC 摘要与原样透传头，绝不进
 * 计数键/日志。空 Bearer / 空 x-api-key 视为没带凭据。
 */
function getClientCredential(headers) {
  const parts = [];
  const authorization = (headers.get("Authorization") || "").trim();
  if (authorization) {
    const bearer = /^Bearer(?:\s+(.+))?$/i.exec(authorization);
    // "Bearer" 后面没令牌不算带凭据；其它形态（Basic 等）原样透传给源站判定。
    if (!bearer || (bearer[1] || "").trim()) parts.push(`authorization:${authorization}`);
  }
  for (const name of ["x-api-key", "x-goog-api-key", "api-key", "api_key"]) {
    const value = (headers.get(name) || "").trim();
    if (value) parts.push(`${name}:${value}`);
  }
  return parts.length > 0 ? parts.join("\n") : null;
}

/**
 * 付费透传限流：IP+凭据摘要每分钟上限为主，IP 每分钟上限
 * 挡轮换伪造凭据撞 Key。计数存储故障/未绑定时 fail-closed
 * 503（显式 ALLOW_MEMORY 的本地开发除外）。超限返回 429
 * 响应，未超限返回 null。
 */
async function checkPaidLimits(request, env, credential) {
  const perMinute = envLimit(env, "PAID_PER_MINUTE_LIMIT", DEFAULT_PAID_PER_MINUTE_LIMIT);
  const ipPerMinute = envLimit(env, "PAID_IP_PER_MINUTE_LIMIT", DEFAULT_PAID_IP_PER_MINUTE_LIMIT);
  if (perMinute <= 0 && ipPerMinute <= 0) return null;
  // 付费透传 fail-closed：计数后端未绑定/故障时 503，不再降级单
  // isolate 内存计数（多 isolate 下等于放行撞 Key/刷上游）。本地
  // 开发可用 FREE_RATE_LIMIT_ALLOW_MEMORY=1 显式降级（生产禁止）。
  const ip = clientIp(request.headers);
  const bucket = minuteBucket();
  const expiry = minuteBucketExpirySec();
  if (perMinute > 0) {
    // 有现有 secret 就用它做 HMAC 盐；没有时以凭据本身为键
    // 材料，摘要同样不暴露 IP/凭据原文。
    const digest = await hmacDigest(env.FREE_GATEWAY_TOKEN || credential, "paid", `${ip}\0${credential}`);
    let check;
    try {
      check = await checkLimit(env, `p:${digest}:${bucket}`, perMinute, expiry, { strict: true });
    } catch (error) {
      if (error instanceof RateLimitStoreUnavailable) return rateLimitStoreUnavailable();
      throw error;
    }
    if (!check.allowed) return tooManyRequests("paid rate limit exceeded, slow down", secondsToNextMinute());
  }
  // IP 单独桶需要加盐摘要才不存可反查的无盐 IP 哈希；secret
  // 未配置时跳过这一桶（生产免费令牌已配置，正常生效）。
  if (ipPerMinute > 0 && env.FREE_GATEWAY_TOKEN) {
    const ipHash = await hashIp(ip, env);
    let check;
    try {
      check = await checkLimit(env, `pi:${ipHash}:${bucket}`, ipPerMinute, expiry, { strict: true });
    } catch (error) {
      if (error instanceof RateLimitStoreUnavailable) return rateLimitStoreUnavailable();
      throw error;
    }
    if (!check.allowed) return tooManyRequests("paid rate limit exceeded, slow down", secondsToNextMinute());
  }
  return null;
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
async function passthrough(request, env, origin, path) {
  // 请求体上限：声明长度已超限直接 413 不回源；谎报/未声明的
  // 在下面流式转发时按实际字节计数，超限中止并 413。
  const maxBodyBytes = envLimit(env, "PAID_MAX_BODY_BYTES", DEFAULT_PAID_MAX_BODY_BYTES);
  const declaredLength = Number(request.headers.get("Content-Length"));
  if (maxBodyBytes > 0 && Number.isFinite(declaredLength) && declaredLength > maxBodyBytes) {
    return json({ error: { message: "request too large", type: "free_proxy_error" } }, 413);
  }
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
  let body = hasBody ? request.body : undefined;
  let bodyTooLarge = false;
  if (hasBody && maxBodyBytes > 0) {
    let seen = 0;
    const counting = new TransformStream({
      transform(chunk, controller) {
        seen += chunk.byteLength;
        if (seen > maxBodyBytes) {
          bodyTooLarge = true;
          controller.error(new Error("request too large"));
          return;
        }
        controller.enqueue(chunk);
      },
    });
    body = request.body.pipeThrough(counting);
  }
  let upstreamRequest;
  try {
    upstreamRequest = new Request(target, {
      method: request.method,
      headers,
      body,
      duplex: hasBody ? "half" : undefined,
      redirect: "manual",
    });
  } catch {
    upstreamRequest = new Request(target, {
      method: request.method,
      headers,
      body,
      redirect: "manual",
    });
  }
  let upstream;
  try {
    upstream = await fetchWithTimeout(
      upstreamRequest, null,
      envLimit(env, "PAID_UPSTREAM_TIMEOUT_MS", DEFAULT_PAID_UPSTREAM_TIMEOUT_MS),
    );
  } catch (error) {
    if (bodyTooLarge) {
      return json({ error: { message: "request too large", type: "free_proxy_error" } }, 413);
    }
    if (error && error.name === "AbortError") {
      return json({ error: { message: "upstream timeout", type: "free_proxy_error" } }, 504);
    }
    return json({ error: { message: "upstream unavailable", type: "free_proxy_error" } }, 502);
  }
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
async function checkLimit(env, key, limit, expiresAtSec, options = {}) {
  if (limit <= 0) return { allowed: true, count: 0 };
  const count = await incrementCounter(env, key, expiresAtSec, options.strict === true);
  return { allowed: count <= limit, count };
}

/** 免费计数存储不可用（未绑定或故障）：免费通道 fail-closed。 */
class RateLimitStoreUnavailable extends Error {}

function rateLimitStoreUnavailable() {
  return json(
    {
      error: {
        message: "free rate limit store unavailable, try again later",
        type: "free_proxy_error",
      },
    },
    503,
    { "Retry-After": "60" },
  );
}

/** 显式允许内存计数的有界降级开关（仅本地开发/测试，生产禁止）。 */
function allowMemoryCounters(env) {
  const raw = String(env.FREE_RATE_LIMIT_ALLOW_MEMORY ?? "").trim().toLowerCase();
  return raw === "1" || raw === "true";
}

/**
 * strict（免费通道）：D1/KV 未绑定或故障直接抛
 * RateLimitStoreUnavailable，由调用方 503 fail-closed，
 * 不降级内存稀释限流；仅显式 ALLOW_MEMORY 时才用内存。
 * 非 strict：仅供内部/测试的内存有界计数；生产免费与付费
 * 通道都传 strict，故障/未绑定一律 fail-closed。
 */
async function incrementCounter(env, key, expiresAtSec, strict) {
  const db = env.FREE_RATE_LIMIT_DB || env.FREE_RATE_LIMIT_D1;
  if (db && typeof db.prepare === "function") {
    try {
      return await incrementD1(db, key, expiresAtSec);
    } catch (error) {
      if (strict) throw new RateLimitStoreUnavailable(String(error && error.message || error));
      return incrementMemory(key, expiresAtSec);
    }
  }
  const kv = env.FREE_RATE_LIMIT_KV;
  if (kv && typeof kv.get === "function" && typeof kv.put === "function") {
    try {
      return await incrementKv(kv, key, expiresAtSec);
    } catch (error) {
      if (strict) throw new RateLimitStoreUnavailable(String(error && error.message || error));
      return incrementMemory(key, expiresAtSec);
    }
  }
  if (strict && !allowMemoryCounters(env)) {
    throw new RateLimitStoreUnavailable("no rate limit store bound");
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

/** IP 只以加盐 HMAC 摘要进计数键，KV/D1/内存里都不存原文。 */
async function hashIp(ip, env) {
  return hmacDigest(env.FREE_GATEWAY_TOKEN || "", "ip", ip);
}

/**
 * 以现有 secret 为键的 HMAC-SHA-256 摘要（截 128 bit 分桶足够）。
 * 无盐 SHA-256(IP) 可枚举整个 IPv4 空间反查，故必须加盐；
 * label 做域分离，IP 桶与付费凭据桶摘要互不通用。不新增
 * 明文 secret，盐就是已有的 FREE_GATEWAY_TOKEN。
 */
async function hmacDigest(secret, label, value) {
  const message = `${label}\0${value}`;
  try {
    const key = await crypto.subtle.importKey(
      "raw",
      new TextEncoder().encode(String(secret)),
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["sign"],
    );
    const signature = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(message));
    return [...new Uint8Array(signature)]
      .slice(0, 16)
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
  } catch {
    // 极少数无 WebCrypto 的运行时：带盐 FNV-1a 兜底，仅作分桶用。
    const salted = `${secret}\0${message}`;
    let hash = 0x811c9dc5;
    for (let i = 0; i < salted.length; i++) {
      hash ^= salted.charCodeAt(i);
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

async function health(env) {
  const tokenConfigured = Boolean(env.FREE_GATEWAY_TOKEN);
  const db = env.FREE_RATE_LIMIT_DB || env.FREE_RATE_LIMIT_D1;
  const kv = env.FREE_RATE_LIMIT_KV;
  let store = "none";
  let storeOk = false;
  if (db && typeof db.prepare === "function") {
    store = "d1";
    try {
      await db.prepare("SELECT 1 AS ok").first();
      storeOk = true;
    } catch { storeOk = false; }
  } else if (kv && typeof kv.get === "function") {
    store = "kv";
    storeOk = true;
  } else if (allowMemoryCounters(env)) {
    store = "memory";
    storeOk = true;
  }
  const ready = tokenConfigured && storeOk;
  return json(
    {
      ok: ready,
      ready,
      token_configured: tokenConfigured,
      rate_limit_store: store,
      rate_limit_store_ok: storeOk,
    },
    ready ? 200 : 503,
  );
}

/** 带超时的 fetch；timeoutMs<=0 表示不设超时（运维显式关闭）。 */
async function fetchWithTimeout(input, init, timeoutMs) {
  if (!timeoutMs || timeoutMs <= 0) return init ? fetch(input, init) : fetch(input);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    if (init) return await fetch(input, { ...init, signal: controller.signal });
    // Request 对象：用其信号与超时信号合并（任一中止即中止）。
    const signal = typeof AbortSignal !== "undefined" && AbortSignal.any
      ? AbortSignal.any([input.signal, controller.signal].filter(Boolean))
      : controller.signal;
    return await fetch(new Request(input, { signal }));
  } finally {
    clearTimeout(timer);
  }
}

/** 子网标识：IPv4 取 /24、IPv6 取 /64 前缀，再 HMAC 摘要分桶。 */
async function hashSubnet(ip, env) {
  let subnet = ip;
  if (/^\d+\.\d+\.\d+\.\d+$/.test(ip)) {
    subnet = ip.split(".").slice(0, 3).join(".") + ".0/24";
  } else if (ip.includes(":")) {
    subnet = ip.split(":").slice(0, 4).join(":") + "::/64";
  }
  return hmacDigest(env.FREE_GATEWAY_TOKEN || "", "subnet", subnet);
}

/** 退回已扣的日计数（上游 5xx/网络失败）；退款失败只吞掉不影响响应。 */
async function refundDaily(env, keys) {
  for (const key of keys) {
    try { await decrementCounter(env, key); } catch { /* 尽力退款 */ }
  }
}

async function decrementCounter(env, key) {
  const db = env.FREE_RATE_LIMIT_DB || env.FREE_RATE_LIMIT_D1;
  if (db && typeof db.prepare === "function") {
    await db.prepare(
      "UPDATE free_rate_limit SET count = MAX(count - 1, 0) WHERE bucket = ?1",
    ).bind(key).run();
    return;
  }
  const kv = env.FREE_RATE_LIMIT_KV;
  if (kv && typeof kv.get === "function" && typeof kv.put === "function") {
    const current = Number(await kv.get(key));
    if (Number.isFinite(current) && current > 0) {
      await kv.put(key, String(current - 1), { expirationTtl: 90000 });
    }
    return;
  }
  const existing = memoryCounters.get(key);
  if (existing && existing.count > 0) existing.count -= 1;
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
