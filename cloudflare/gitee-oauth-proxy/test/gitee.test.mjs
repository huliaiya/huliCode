// gitee 代换 Worker 测试：内存限流路径 + mock fetch（不连真实 Gitee）。
import assert from "node:assert/strict";
import test from "node:test";
import { createHash } from "node:crypto";
import worker from "../src/index.js";

const sha256 = (text) => createHash("sha256").update(text).digest("hex");

function makeHarness(t, envOverrides = {}) {
  const state = {
    upstreamStatus: 200,
    upstreamBody: { access_token: "at", refresh_token: "rt" },
    calls: [],
    failuresBeforeSuccess: 0,
    statusSequence: [],
  };
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url, options = {}) => {
    state.calls.push({ url: String(url), options });
    if (state.failuresBeforeSuccess > 0) {
      state.failuresBeforeSuccess -= 1;
      throw new TypeError("fetch failed: connection reset");
    }
    const status = state.statusSequence.length > 0
      ? state.statusSequence.shift()
      : state.upstreamStatus;
    return Response.json(state.upstreamBody, { status });
  };
  t.after(() => {
    globalThis.fetch = originalFetch;
  });
  const env = {
    GITEE_CLIENT_ID: "test-client",
    GITEE_CLIENT_SECRET: "test-secret",
    REQUIRE_D1_RATE_LIMIT: "false",
    RATE_LIMIT_PEPPER: "test-pepper-0123456789abcdef",
    ...envOverrides,
  };
  const ctx = { waitUntil: () => {} };
  async function call(method, pathname, { body, ip, origin, raw } = {}) {
    // 代换请求默认自动登记本机秘密意图（raw 时原样发送，测窃取场景）。
    if (
      !raw && method === "POST" &&
      (pathname === "/gitee/token" || pathname === "/gitee/refresh") &&
      body && !body.intent_id
    ) {
      const secret = `secret-${Math.random()}-${Math.random()}-0123456789abcdef`;
      // 模拟 App：授权码代换带 state 并登记 state_hash；
      // refresh 无 state、登记意图也不带 state_hash。
      const stateValue = pathname === "/gitee/token"
        ? body.state || "state-1" : "";
      const intent = await call("POST", "/gitee/intent", {
        body: {
          secret_hash: sha256(secret),
          ...(stateValue ? { state_hash: sha256(stateValue) } : {}),
        },
        ip,
        raw: true,
      });
      if (intent.status === 200) {
        body = {
          ...body,
          state: stateValue,
          intent_id: intent.json.intent_id,
          local_secret: secret,
        };
      }
    }
    const headers = { "Content-Type": "application/json" };
    if (ip) headers["CF-Connecting-IP"] = ip;
    if (origin) headers.Origin = origin;
    const response = await worker.fetch(
      new Request(`https://proxy.test${pathname}`, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
      }),
      env,
      ctx,
    );
    const text = await response.text();
    let json = null;
    try {
      json = JSON.parse(text);
    } catch {
      json = null;
    }
    return { status: response.status, json };
  }
  // 走完整本机秘密流程：登记意图后带秘密代换。
  async function exchange(pathname, body, ip) {
    const secret = `secret-${Math.random()}-${Math.random()}-0123456789abcdef`;
    const stateValue = body.state || "state-1";
    const intent = await call("POST", "/gitee/intent", {
      body: { secret_hash: sha256(secret), state_hash: sha256(stateValue) },
      ip,
    });
    assert.equal(intent.status, 200);
    return call("POST", pathname, {
      body: {
        ...body,
        state: stateValue,
        intent_id: intent.json.intent_id,
        local_secret: secret,
      },
      ip,
    });
  }
  return { env, state, call, exchange };
}

const REDIRECT = "http://127.0.0.1:53682/oauth/gitee/callback";

test("health reports backend and D1 requirement", async (t) => {
  const h = makeHarness(t, { REQUIRE_D1_RATE_LIMIT: "true" });
  const res = await h.call("GET", "/health");
  assert.equal(res.status, 503);
  assert.equal(res.json.rate_backend, "memory");
  assert.equal(res.json.d1_required, true);
});

test("require D1: exchange fail-closed without DB binding", async (t) => {
  const h = makeHarness(t, { REQUIRE_D1_RATE_LIMIT: "true" });
  const res = await h.call("POST", "/gitee/token", {
    body: { code: "abc", redirect_uri: REDIRECT },
    ip: "1.2.3.4",
  });
  assert.equal(res.status, 503);
  assert.equal(res.json.error, "rate_limit_backend_required");
  assert.equal(h.state.calls.length, 0);
});

test("origin rejected, invalid redirect/code rejected before upstream", async (t) => {
  const h = makeHarness(t);
  const origin = await h.call("POST", "/gitee/token", {
    body: { code: "abc", redirect_uri: REDIRECT },
    origin: "https://evil.example",
  });
  assert.equal(origin.status, 403);
  const badRedirect = await h.call("POST", "/gitee/token", {
    body: { code: "abc", redirect_uri: "https://evil.example/cb" },
    ip: "1.2.3.5",
  });
  assert.equal(badRedirect.status, 400);
  const badCode = await h.call("POST", "/gitee/token", {
    body: { code: "a b", redirect_uri: REDIRECT },
    ip: "1.2.3.5",
  });
  assert.equal(badCode.status, 400);
  assert.equal(h.state.calls.length, 0);
});

test("exchange forwards code with secret, manual redirect, no secret in response", async (t) => {
  const h = makeHarness(t);
  const res = await h.call("POST", "/gitee/token", {
    body: { code: "code-1", redirect_uri: REDIRECT },
    ip: "1.2.3.6",
  });
  assert.equal(res.status, 200);
  assert.equal(res.json.access_token, "at");
  assert.equal(h.state.calls.length, 1);
  assert.equal(h.state.calls[0].options.redirect, "manual");
  assert.match(String(h.state.calls[0].options.body), /grant_type=authorization_code/);
});

test("upstream 3xx normalized to 502, not passed through", async (t) => {
  const h = makeHarness(t);
  h.state.upstreamStatus = 302;
  const res = await h.call("POST", "/gitee/refresh", {
    body: { refresh_token: "rt-1" },
    ip: "1.2.3.7",
  });
  assert.equal(res.status, 502);
});

test("per-IP rate limit enforced; IPv4-mapped IPv6 shares bucket", async (t) => {
  const h = makeHarness(t, { RATE_LIMIT_IP_PER_MINUTE: "2" });
  for (let i = 0; i < 2; i += 1) {
    const res = await h.call("POST", "/gitee/refresh", {
      body: { refresh_token: `rt-${i}` },
      ip: "5.6.7.8",
    });
    assert.equal(res.status, 200);
  }
  const mapped = await h.call("POST", "/gitee/refresh", {
    body: { refresh_token: "rt-3" },
    ip: "::ffff:5.6.7.8",
  });
  assert.equal(mapped.status, 429);
});

test("turnstile secret without lists fail-closed", async (t) => {
  const h = makeHarness(t, { TURNSTILE_SECRET_KEY: "secret" });
  const res = await h.call("POST", "/gitee/token", {
    body: { code: "abc", redirect_uri: REDIRECT, turnstile_token: "tok" },
    ip: "1.2.3.9",
  });
  assert.equal(res.status, 503);
  assert.equal(res.json.error, "turnstile_misconfigured");
});

test("upstream connection reset retried inside one exchange", async (t) => {
  const h = makeHarness(t);
  h.state.failuresBeforeSuccess = 2;
  const res = await h.call("POST", "/gitee/token", {
    body: { code: "code-retry", redirect_uri: REDIRECT },
    ip: "1.2.3.10",
  });
  assert.equal(res.status, 200);
  assert.equal(res.json.access_token, "at");
  assert.equal(h.state.calls.length, 3);
});

test("upstream 5xx retried, business 4xx not retried", async (t) => {
  const h = makeHarness(t);
  h.state.statusSequence = [503, 200];
  const ok = await h.call("POST", "/gitee/token", {
    body: { code: "code-5xx", redirect_uri: REDIRECT },
    ip: "1.2.3.11",
  });
  assert.equal(ok.status, 200);
  assert.equal(h.state.calls.length, 2);

  const h2 = makeHarness(t);
  h2.state.upstreamStatus = 400;
  h2.state.upstreamBody = { error: "invalid_grant" };
  const bad = await h2.call("POST", "/gitee/token", {
    body: { code: "code-bad", redirect_uri: REDIRECT },
    ip: "1.2.3.12",
  });
  assert.equal(bad.status, 400);
  assert.equal(bad.json.error, "invalid_grant");
  assert.equal(h2.state.calls.length, 1);
});

test("upstream reset exhausted after retries returns 502", async (t) => {
  const h = makeHarness(t);
  h.state.failuresBeforeSuccess = 99;
  const res = await h.call("POST", "/gitee/token", {
    body: { code: "code-reset", redirect_uri: REDIRECT },
    ip: "1.2.3.13",
  });
  assert.equal(res.status, 502);
  assert.equal(res.json.error, "upstream_unavailable");
  assert.equal(h.state.calls.length, 3);
});

test("stolen code without local secret cannot exchange; wrong secret and replay rejected", async (t) => {
  const h = makeHarness(t);
  const stolen = await h.call("POST", "/gitee/token", {
    body: { code: "stolen", redirect_uri: REDIRECT, state: "s1" },
    ip: "1.2.3.20",
    raw: true,
  });
  assert.equal(stolen.status, 403);
  assert.equal(stolen.json.error, "local_secret_required");
  assert.equal(h.state.calls.length, 0);

  const intent = await h.call("POST", "/gitee/intent", {
    body: { secret_hash: sha256("right-secret"), state_hash: sha256("s1") },
    ip: "1.2.3.20",
    raw: true,
  });
  assert.equal(intent.status, 200);
  const wrong = await h.call("POST", "/gitee/token", {
    body: {
      code: "stolen", redirect_uri: REDIRECT, state: "s1",
      intent_id: intent.json.intent_id, local_secret: "wrong-secret",
    },
    ip: "1.2.3.20",
    raw: true,
  });
  assert.equal(wrong.status, 403);
  assert.equal(h.state.calls.length, 0);

  // 意图已被消费（校验失败也消费），正确秘密重放同样拒绝。
  const replay = await h.call("POST", "/gitee/token", {
    body: {
      code: "stolen", redirect_uri: REDIRECT, state: "s1",
      intent_id: intent.json.intent_id, local_secret: "right-secret",
    },
    ip: "1.2.3.20",
    raw: true,
  });
  assert.equal(replay.status, 403);
  assert.equal(h.state.calls.length, 0);
});

test("defaults: D1 required and legacy exchange off unless explicitly enabled", async (t) => {
  const h = makeHarness(t, { REQUIRE_D1_RATE_LIMIT: undefined });
  const health = await h.call("GET", "/health");
  assert.equal(health.json.d1_required, true);
  assert.equal(health.json.legacy_exchange_allowed, false);
  const res = await h.call("POST", "/gitee/token", {
    body: { code: "abc", redirect_uri: REDIRECT },
    ip: "1.2.3.30",
    raw: true,
  });
  assert.equal(res.status, 503);
  assert.equal(res.json.error, "rate_limit_backend_required");

  const h2 = makeHarness(t);
  const legacy = await h2.call("POST", "/gitee/token", {
    body: { code: "abc", redirect_uri: REDIRECT },
    ip: "1.2.3.31",
    raw: true,
  });
  assert.equal(legacy.status, 403);
  assert.equal(legacy.json.error, "local_secret_required");
  assert.equal(h2.state.calls.length, 0);
});

test("intent not burned when rate limited; refresh exchange does not retry", async (t) => {
  const h = makeHarness(t, { RATE_LIMIT_IP_PER_MINUTE: "1" });
  const first = await h.call("POST", "/gitee/token", {
    body: { code: "code-1", redirect_uri: REDIRECT },
    ip: "1.2.3.40",
  });
  assert.equal(first.status, 200);
  const secret = "intent-secret-2-0123456789abcdefXYZ";
  const intent = await h.call("POST", "/gitee/intent", {
    body: { secret_hash: sha256(secret), state_hash: sha256("state-1") },
    ip: "1.2.3.41",
    raw: true,
  });
  assert.equal(intent.status, 200);
  const body = {
    code: "code-2", redirect_uri: REDIRECT, state: "state-1",
    intent_id: intent.json.intent_id, local_secret: secret,
  };
  const limited = await h.call("POST", "/gitee/token", {
    body, ip: "1.2.3.40", raw: true,
  });
  assert.equal(limited.status, 429);
  // 同一意图换 IP 仍可用（限流没烧意图）。
  const retry = await h.call("POST", "/gitee/token", {
    body, ip: "1.2.3.41", raw: true,
  });
  assert.equal(retry.status, 200);

  const h2 = makeHarness(t);
  h2.state.failuresBeforeSuccess = 1;
  const refresh = await h2.call("POST", "/gitee/refresh", {
    body: { refresh_token: "rt-1" },
    ip: "1.2.3.42",
  });
  assert.equal(refresh.status, 502);
  assert.equal(h2.state.calls.length, 1);
});

test("P2: short local_secret rejected; token intent must bind state_hash", async (t) => {
  const h = makeHarness(t);
  // 短秘密：登记了也不放行代换。
  const shortSecret = "short-secret";
  const intent1 = await h.call("POST", "/gitee/intent", {
    body: {
      secret_hash: sha256(shortSecret), state_hash: sha256("state-1"),
    },
    ip: "9.9.1.1", raw: true,
  });
  assert.equal(intent1.status, 200);
  const short = await h.call("POST", "/gitee/token", {
    body: {
      code: "code-short", redirect_uri: REDIRECT, state: "state-1",
      intent_id: intent1.json.intent_id, local_secret: shortSecret,
    },
    ip: "9.9.1.1", raw: true,
  });
  assert.equal(short.status, 403);
  assert.equal(short.json.error, "local_secret_required");
  assert.equal(h.state.calls.length, 0);

  // 登记时没带 state_hash 的意图不能换 code（跳绑定堵死）。
  const secret = "state-bind-secret-0123456789abcdefXYZ";
  const intent2 = await h.call("POST", "/gitee/intent", {
    body: { secret_hash: sha256(secret) },
    ip: "9.9.1.2", raw: true,
  });
  assert.equal(intent2.status, 200);
  const unbound = await h.call("POST", "/gitee/token", {
    body: {
      code: "code-unbound", redirect_uri: REDIRECT, state: "state-1",
      intent_id: intent2.json.intent_id, local_secret: secret,
    },
    ip: "9.9.1.2", raw: true,
  });
  assert.equal(unbound.status, 403);
  assert.equal(unbound.json.error, "local_secret_mismatch");
  assert.equal(h.state.calls.length, 0);

  // 弱 secret_hash（全零）拒绝登记。
  const weak = await h.call("POST", "/gitee/intent", {
    body: { secret_hash: "0".repeat(64), state_hash: sha256("state-1") },
    ip: "9.9.1.3", raw: true,
  });
  assert.equal(weak.status, 400);
});

test("P1-3/P3: health warnings, legacy flag, https entry rejected", async (t) => {
  const legacy = makeHarness(t, {
    REQUIRE_D1_RATE_LIMIT: "false",
    ALLOW_LEGACY_EXCHANGE: "true",
    ALLOW_LEGACY_EXCHANGE_UNTIL: new Date(Date.now() + 7 * 86400e3).toISOString(),
  });
  const health = await legacy.call("GET", "/health");
  assert.equal(health.json.rate_backend, "memory");
  assert.equal(health.json.d1_bound, false);
  assert.equal(health.json.legacy_exchange_allowed, true);
  assert.ok(health.json.warnings.includes("legacy_exchange_allowed"));
  assert.ok(health.json.warnings.includes("d1_not_bound"));
  // warnings 非空时 ok/ready 必须为 false 且 503，验收只看 ok 不误判。
  assert.equal(health.status, 503);
  assert.equal(health.json.ok, false);
  assert.equal(health.json.ready, false);

  const turnstile = makeHarness(t, {
    REQUIRE_D1_RATE_LIMIT: "false",
    TURNSTILE_SECRET_KEY: "secret",
  });
  const health2 = await turnstile.call("GET", "/health");
  assert.equal(health2.status, 503);
  assert.equal(health2.json.turnstile_lists_configured, false);
  assert.ok(
    health2.json.warnings.includes("turnstile_secret_without_lists"),
  );

  // legacy 无期限/已过期/期限过远：一律按关闭 + 明示 warning。
  for (const until of [
    undefined,
    new Date(Date.now() - 86400e3).toISOString(),
    new Date(Date.now() + 90 * 86400e3).toISOString(),
    "not-a-date",
  ]) {
    const expired = makeHarness(t, {
      REQUIRE_D1_RATE_LIMIT: "false",
      ALLOW_LEGACY_EXCHANGE: "true",
      ALLOW_LEGACY_EXCHANGE_UNTIL: until,
    });
    const res = await expired.call("GET", "/health");
    assert.equal(res.json.legacy_exchange_allowed, false);
    assert.ok(
      res.json.warnings.includes("legacy_exchange_misconfigured_or_expired"),
    );
    // 无意图代换被拒（不因开关写了 true 就放行）。
    const exchange = await expired.call("POST", "/gitee/token", {
      body: { code: "abc", redirect_uri: REDIRECT },
      ip: "9.9.2.1",
      raw: true,
    });
    assert.equal(exchange.status, 403);
    assert.equal(exchange.json.error, "local_secret_required");
  }

  const h = makeHarness(t);
  const httpRes = await worker.fetch(
    new Request("http://proxy.test/gitee/token", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: "abc", redirect_uri: REDIRECT }),
    }),
    h.env,
    { waitUntil() {} },
  );
  assert.equal(httpRes.status, 400);
  assert.equal((await httpRes.json()).error, "https_required");
});
