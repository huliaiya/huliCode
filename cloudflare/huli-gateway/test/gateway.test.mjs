// huli-gateway 自动化测试（node --test）：真实 SQLite 假 D1 + mock fetch，
// 覆盖绑定合并/在途拦截、额度预扣结算与畸形 usage、邮箱规范化、
// 发码/注册全站额度顺序、/health 放量门槛、Turnstile hostname/action、
// GitHub 主邮箱一次性域名与 scope/audience 复核。
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import worker from "../src/index.js";

const here = path.dirname(fileURLToPath(import.meta.url));
const schemaSql = fs.readFileSync(path.join(here, "..", "schema.sql"), "utf8");

// ---- 假 D1：prepare/bind/run/first/all/batch，底层真 SQLite ----
function makeDb() {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec(schemaSql);
  const wrap = (sql, params = []) => ({
    bind: (...args) => wrap(sql, args),
    async run() {
      const info = sqlite.prepare(sql).run(...params);
      return { meta: { changes: Number(info.changes) } };
    },
    async first() {
      return sqlite.prepare(sql).get(...params) ?? null;
    },
    async all() {
      return { results: sqlite.prepare(sql).all(...params) };
    },
    _sql: sql,
    _params: params,
  });
  return {
    sqlite,
    prepare: (sql) => wrap(sql),
    async batch(statements) {
      sqlite.exec("BEGIN");
      try {
        const results = [];
        for (const statement of statements) results.push(await statement.run());
        sqlite.exec("COMMIT");
        return results;
      } catch (error) {
        sqlite.exec("ROLLBACK");
        throw error;
      }
    },
  };
}

function beijingDay() {
  return new Date(Date.now() + 8 * 60 * 60 * 1000).toISOString().slice(0, 10);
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

// ---- 测试装配：env + fetch mock（邮件/GitHub/上游/Turnstile）----
function makeHarness(t, envOverrides = {}) {
  const db = makeDb();
  const state = {
    mails: [],
    mailOk: true,
    githubUser: { id: 424242, login: "octo", name: "Octo", avatar_url: null },
    githubEmails: [],
    githubScopes: null,
    audienceStatus: 200,
    chatUsage: { prompt_tokens: 5, completion_tokens: 5, total_tokens: 10 },
    chatBodies: [],
    chatResponse: null,
    turnstile: { success: true, hostname: "app.example.com", action: "login" },
    upstreamModels: ["test-model"],
  };
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url, options = {}) => {
    const target = String(url);
    if (target === "https://mail.test/send") {
      const body = JSON.parse(options.body);
      state.mails.push(body);
      return state.mailOk
        ? Response.json({ id: "mail-1" })
        : Response.json({ error: "nope" }, { status: 500 });
    }
    if (target === "https://api.github.com/user") {
      const headers = state.githubScopes
        ? { "x-oauth-scopes": state.githubScopes }
        : {};
      return Response.json(state.githubUser, { headers });
    }
    if (target === "https://api.github.com/user/emails") {
      return Response.json(state.githubEmails);
    }
    if (target.includes("api.github.com/applications/")) {
      return state.audienceStatus === 200
        ? Response.json({ app: { client_id: "test-client-id" } })
        : Response.json({ message: "Not Found" }, { status: 404 });
    }
    if (target === "https://challenges.cloudflare.com/turnstile/v0/siteverify") {
      return Response.json(state.turnstile);
    }
    if (target.endsWith("/chat/completions")) {
      state.chatBodies.push(JSON.parse(options.body));
      if (state.chatResponse) return state.chatResponse();
      return Response.json({
        id: "chat-1",
        choices: [{ message: { role: "assistant", content: "hi" } }],
        usage: state.chatUsage,
      });
    }
    if (target.endsWith("/models")) {
      return Response.json({
        data: state.upstreamModels.map((id) => ({ id })),
      });
    }
    throw new Error(`unexpected fetch: ${target}`);
  };
  t.after(() => {
    globalThis.fetch = originalFetch;
  });

  const env = {
    DB: db,
    UPSTREAM_BASE_URL: "https://upstream.test/v1",
    UPSTREAM_API_KEY: "upstream-key",
    MAIL_API_URL: "https://mail.test/send",
    MAIL_API_KEY: "mail-key",
    MAIL_FROM: "huli <noreply@example.com>",
    EMAIL_CODE_PEPPER: "test-pepper-0123456789abcdefXYZ-456",
    ALLOWED_MODELS: "test-model",
    // audience 默认强制：测试默认配齐 client id + secret（mock
    // check-a-token 返回 app.client_id=test-client-id）。
    GITHUB_OAUTH_CLIENT_ID: "test-client-id",
    GITHUB_OAUTH_CLIENT_SECRET: "test-client-secret",
    // 自愈迁移在测试里显式开启；生产默认关（见 ALLOW_AUTO_MIGRATION）。
    ALLOW_AUTO_MIGRATION: "true",
    ...envOverrides,
  };
  const pending = [];
  const ctx = { waitUntil: (promise) => pending.push(Promise.resolve(promise)) };

  async function call(method, pathname, { body, token, ip } = {}) {
    const headers = { "Content-Type": "application/json" };
    if (token) headers.Authorization = `Bearer ${token}`;
    if (ip) headers["CF-Connecting-IP"] = ip;
    const response = await worker.fetch(
      new Request(`https://gateway.test${pathname}`, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
      }),
      env,
      ctx,
    );
    await Promise.allSettled(pending.splice(0));
    let text = "";
    let streamError = null;
    try {
      text = await response.text();
    } catch (error) {
      streamError = error;
    }
    await Promise.allSettled(pending.splice(0));
    let json = null;
    try {
      json = JSON.parse(text);
    } catch {
      json = null;
    }
    return { status: response.status, json, text, streamError };
  }

  function rows(sql, ...params) {
    return db.sqlite.prepare(sql).all(...params);
  }
  function row(sql, ...params) {
    return db.sqlite.prepare(sql).get(...params) ?? null;
  }
  function exec(sql, ...params) {
    return db.sqlite.prepare(sql).run(...params);
  }
  async function seedAccount({
    id,
    githubId = null,
    email = null,
    provider = "email",
    token = null,
  }) {
    const now = Date.now();
    exec(
      `INSERT INTO accounts (id, github_id, email, email_canonical, display_name, avatar_url, provider, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, NULL, ?, ?, ?)`,
      id,
      githubId,
      email,
      email,
      id,
      provider,
      now,
      now,
    );
    if (token) {
      exec(
        `INSERT INTO tokens (id, account_id, token_hash, created_at, expires_at, revoked_at, last_used_at)
         VALUES (?, ?, ?, ?, ?, NULL, NULL)`,
        `token-${id}`,
        id,
        await sha256Hex(token),
        now,
        now + 30 * 24 * 60 * 60 * 1000,
      );
    }
  }
  function lastMailCode() {
    const mail = state.mails[state.mails.length - 1];
    const match = /验证码是：(\d{6})/.exec(mail.text);
    assert.ok(match, "mail contains code");
    return match[1];
  }
  return { db, env, state, call, rows, row, exec, seedAccount, lastMailCode };
}

// ================= /health 放量门槛 =================

test("health ok only with pepper + explicit ALLOWED_MODELS + canonical backfilled + migrations", async (t) => {
  const good = makeHarness(t);
  const okRes = await good.call("GET", "/health");
  assert.equal(okRes.status, 200);
  assert.equal(okRes.json.ok, true);
  assert.equal(okRes.json.migrations.email_canonical_missing, 0);

  const noPepper = makeHarness(t, { EMAIL_CODE_PEPPER: "" });
  const pepperRes = await noPepper.call("GET", "/health");
  assert.equal(pepperRes.status, 503);
  assert.equal(pepperRes.json.ok, false);
  assert.equal(pepperRes.json.configured.email_code_pepper, false);

  const noModels = makeHarness(t, { ALLOWED_MODELS: "" });
  const modelsRes = await noModels.call("GET", "/health");
  assert.equal(modelsRes.status, 503);
  assert.equal(modelsRes.json.configured.allowed_models, false);

  const missing = makeHarness(t);
  missing.exec(
    `INSERT INTO accounts (id, github_id, email, email_canonical, display_name, avatar_url, provider, created_at, updated_at)
     VALUES ('legacy', NULL, 'legacy@example.com', NULL, 'legacy', NULL, 'email', 1, 1)`,
  );
  const missingRes = await missing.call("GET", "/health");
  assert.equal(missingRes.status, 503);
  assert.equal(missingRes.json.migrations.email_canonical_missing, 1);
});

test("auto-migration: missing tables/columns/unique indexes self-heal on health", async (t) => {
  const h = makeHarness(t);
  // 模拟漏跑人工 D1 迁移的旧库：新表整张缺失、旧表缺新列、唯一索引缺失。
  h.db.sqlite.exec(`
    DROP TABLE chat_in_flight;
    DROP TABLE global_usage_daily;
    DROP TABLE account_bind_audit;
    DROP TABLE bind_requests;
    ALTER TABLE usage_daily DROP COLUMN tokens;
    DROP INDEX idx_accounts_email_canonical;
    DROP INDEX idx_email_codes_one_active;
    CREATE UNIQUE INDEX idx_email_codes_one_active ON email_codes (email);
  `);
  const res = await h.call("GET", "/health");
  assert.equal(res.status, 200);
  assert.equal(res.json.ok, true);
  assert.equal(res.json.migrations.ok, true);
  // 补齐后 GitHub 登录链路可用（不再 503 migration_required）。
  const login = await h.call("POST", "/auth/github", {
    body: { github_token: "gh-token" },
    ip: "2.2.2.2",
  });
  assert.equal(login.status, 200);
  assert.ok(login.json.token);
});

// ================= 邮箱规范化 =================

test("canonical: gmail dots/+tag/googlemail/trailing-dot collapse; outlook +tag stripped", async (t) => {
  const h = makeHarness(t);
  const res = await h.call("POST", "/auth/email/request", {
    body: { email: "User.Name+tag@GoogleMail.com." },
    ip: "1.1.1.1",
  });
  assert.equal(res.status, 200);
  assert.equal(h.state.mails[0].to, "user.name+tag@googlemail.com");
  assert.equal(h.row("SELECT email FROM email_codes").email, "username@gmail.com");

  const verify = await h.call("POST", "/auth/email/verify", {
    body: { email: "username@gmail.com", code: h.lastMailCode() },
    ip: "1.1.1.1",
  });
  assert.equal(verify.status, 200);
  assert.equal(verify.json.account.email, "username@gmail.com");

  const outlook = makeHarness(t);
  await outlook.call("POST", "/auth/email/request", {
    body: { email: "bob+promo@outlook.com." },
    ip: "1.1.1.2",
  });
  assert.equal(outlook.row("SELECT email FROM email_codes").email, "bob@outlook.com");
});

test("canonical: unknown domains keep +tag distinct (no false merge)", async (t) => {
  const h = makeHarness(t);
  await h.call("POST", "/auth/email/request", {
    body: { email: "user+tag@example.com" },
    ip: "2.2.2.1",
  });
  const codeA = h.lastMailCode();
  await h.call("POST", "/auth/email/request", {
    body: { email: "user@example.com" },
    ip: "2.2.2.2",
  });
  const codeB = h.lastMailCode();
  assert.deepEqual(
    h.rows("SELECT email FROM email_codes ORDER BY email").map((r) => r.email),
    ["user+tag@example.com", "user@example.com"],
  );
  const a = await h.call("POST", "/auth/email/verify", {
    body: { email: "user+tag@example.com", code: codeA },
    ip: "2.2.2.1",
  });
  const b = await h.call("POST", "/auth/email/verify", {
    body: { email: "user@example.com", code: codeB },
    ip: "2.2.2.2",
  });
  assert.equal(a.status, 200);
  assert.equal(b.status, 200);
  assert.notEqual(a.json.account.id, b.json.account.id);
});

test("disposable blacklist cannot be bypassed with trailing dot or subdomain", async (t) => {
  const h = makeHarness(t);
  for (const email of ["x@mailinator.com.", "x@sub.mailinator.com", "x@yopmail.com."]) {
    const res = await h.call("POST", "/auth/email/request", {
      body: { email },
      ip: "3.3.3.3",
    });
    assert.equal(res.status, 400, email);
    assert.equal(res.json.error.code, "disposable_email_not_allowed");
  }
  assert.equal(h.state.mails.length, 0);
});

// ================= 发码/注册全站额度顺序 =================

test("email code: per-email/per-IP failures do not burn global quota; global failure refunds per-*", async (t) => {
  const h = makeHarness(t, { EMAIL_CODE_GLOBAL_DAILY_LIMIT: "1" });
  const first = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" },
    ip: "4.4.4.1",
  });
  assert.equal(first.status, 200);
  const globalCount = () =>
    h.row(
      "SELECT COALESCE(SUM(count),0) AS n FROM rate_limits WHERE key LIKE 'email_code_global_day:%'",
    ).n;
  assert.equal(globalCount(), 1);

  // 同邮箱冷却失败：专属 code（App 按已发送处理），全站额度不增。
  const cooldown = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" },
    ip: "4.4.4.1",
  });
  assert.equal(cooldown.status, 429);
  assert.equal(cooldown.json.error.code, "email_code_cooldown");
  assert.equal(globalCount(), 1);

  // 另一邮箱 per-* 通过但全站已满：429 email_rate_limited（非冷却，
  // App 不得误报已发送）且其冷却额度被退还（无残留行计数）。
  const blocked = await h.call("POST", "/auth/email/request", {
    body: { email: "b@example.com" },
    ip: "4.4.4.2",
  });
  assert.equal(blocked.status, 429);
  assert.equal(blocked.json.error.code, "email_rate_limited");
  const cooldownTotal = h.row(
    "SELECT COALESCE(SUM(count),0) AS n FROM rate_limits WHERE key LIKE 'email_code_cooldown:%'",
  ).n;
  assert.equal(cooldownTotal, 1); // 只有 a@ 的冷却，b@ 已退还
});

test("email code: mail send failure refunds global quota and cooldown", async (t) => {
  const h = makeHarness(t, { EMAIL_CODE_GLOBAL_DAILY_LIMIT: "1" });
  h.state.mailOk = false;
  const failed = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" },
    ip: "5.5.5.1",
  });
  assert.equal(failed.status, 502);
  assert.equal(failed.json.error.code, "mail_send_failed");
  h.state.mailOk = true;
  // 同邮箱立刻重试：冷却已退还（不撞 email_code_cooldown 误报已发送）、
  // 全站额度已退还（上限 1 仍能发）。
  const retry = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" },
    ip: "5.5.5.1",
  });
  assert.equal(retry.status, 200);
});

test("email code: per-IP limit is email_rate_limited, not cooldown", async (t) => {
  const h = makeHarness(t);
  // 同 IP 每小时 10 次：10 个不同邮箱发满后，第 11 个新邮箱被 IP 限流。
  for (let i = 0; i < 10; i++) {
    const res = await h.call("POST", "/auth/email/request", {
      body: { email: `u${i}@example.com` },
      ip: "5.5.6.1",
    });
    assert.equal(res.status, 200, `u${i}`);
  }
  const blocked = await h.call("POST", "/auth/email/request", {
    body: { email: "u10@example.com" },
    ip: "5.5.6.1",
  });
  assert.equal(blocked.status, 429);
  assert.equal(blocked.json.error.code, "email_rate_limited");
});

test("email code: cooldown is per-purpose (login code does not fake bind code sent)", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "acct", email: "acct@example.com", token: "huli_tok" });
  const login = await h.call("POST", "/auth/email/request", {
    body: { email: "new@example.com" }, ip: "5.5.7.1",
  });
  assert.equal(login.status, 200);
  // 登录码刚发：绑邮箱发码不撞登录冷却，能真正发出绑邮箱码。
  const bind = await h.call("POST", "/auth/bind/email/request", {
    body: { email: "new@example.com" }, token: "huli_tok", ip: "5.5.7.1",
  });
  assert.equal(bind.status, 200);
  // 同 purpose 再发才撞冷却专属 code。
  const again = await h.call("POST", "/auth/bind/email/request", {
    body: { email: "new@example.com" }, token: "huli_tok", ip: "5.5.7.1",
  });
  assert.equal(again.status, 429);
  assert.equal(again.json.error.code, "email_code_cooldown");
});

test("registration: per-IP failure does not burn global; global failure refunds per-IP", async (t) => {
  const h = makeHarness(t, {
    GLOBAL_REGISTRATION_DAILY_LIMIT: "1",
    REGISTRATION_IP_DAILY_LIMIT: "1",
  });
  async function register(email, ip) {
    await h.call("POST", "/auth/email/request", { body: { email }, ip });
    return h.call("POST", "/auth/email/verify", {
      body: { email, code: h.lastMailCode() },
      ip,
    });
  }
  assert.equal((await register("u1@example.com", "6.6.6.1")).status, 200);
  const globalCount = () =>
    h.row(
      "SELECT COALESCE(SUM(count),0) AS n FROM rate_limits WHERE key LIKE 'register_global_day:%'",
    ).n;
  assert.equal(globalCount(), 1);

  // 同 IP 第二个新账号：per-IP 先失败，全站不增。
  const sameIp = await register("u2@example.com", "6.6.6.1");
  assert.equal(sameIp.status, 429);
  assert.equal(globalCount(), 1);

  // 新 IP：per-IP 通过、全站已满 -> 429 且 per-IP 额度退还（总和仍为 1）。
  const newIp = await register("u3@example.com", "6.6.6.2");
  assert.equal(newIp.status, 429);
  const ipTotal = h.row(
    "SELECT COALESCE(SUM(count),0) AS n FROM rate_limits WHERE key LIKE 'register_ip_day:%'",
  ).n;
  assert.equal(ipTotal, 1);
});

// ================= 额度 / usage / 输出字段 =================

async function chatHarness(t, envOverrides = {}) {
  const h = makeHarness(t, envOverrides);
  await h.seedAccount({ id: "acct", email: "acct@example.com", token: "huli_testtoken" });
  return h;
}
function chatBody(extra = {}) {
  return {
    model: "test-model",
    messages: [{ role: "user", content: "hello" }],
    ...extra,
  };
}

test("quota: normal usage settles to actual; malformed usage keeps reserve (no zeroing)", async (t) => {
  const h = await chatHarness(t);
  const ok = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_tokens: 100 }),
    token: "huli_testtoken",
  });
  assert.equal(ok.status, 200);
  let usage = h.row("SELECT count, tokens FROM usage_daily WHERE account_id='acct'");
  assert.equal(usage.count, 1);
  assert.equal(usage.tokens, 10);

  for (const badUsage of [
    { total_tokens: null },
    { total_tokens: 0, prompt_tokens: 0, completion_tokens: 0 },
    { prompt_tokens: "abc", completion_tokens: 5 },
    { total_tokens: "" },
    null,
  ]) {
    const h2 = await chatHarness(t);
    h2.state.chatUsage = badUsage;
    const res = await h2.call("POST", "/v1/chat/completions", {
      body: chatBody({ max_tokens: 100 }),
      token: "huli_testtoken",
    });
    assert.equal(res.status, 200);
    usage = h2.row("SELECT count, tokens FROM usage_daily WHERE account_id='acct'");
    assert.equal(usage.count, 1);
    assert.ok(usage.tokens > 100, `reserve kept for ${JSON.stringify(badUsage)}: ${usage.tokens}`);
  }
});

test("chat: unknown output-limit alias is pre-deducted and normalized; hosted tools rejected", async (t) => {
  const h = await chatHarness(t);
  h.state.chatUsage = { total_tokens: 50 };
  const res = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_tokens: 1, max_output_tokens: 100 }),
    token: "huli_testtoken",
  });
  assert.equal(res.status, 200);
  const forwarded = h.state.chatBodies[0];
  assert.equal(forwarded.max_tokens, 100);
  assert.equal(forwarded.max_output_tokens, undefined);

  const h2 = await chatHarness(t);
  const toolRes = await h2.call("POST", "/v1/chat/completions", {
    body: chatBody({ tools: [{ type: "web_search" }] }),
    token: "huli_testtoken",
  });
  assert.equal(toolRes.status, 400);
  assert.equal(toolRes.json.error.code, "unsupported_capability");
  assert.equal(h2.row("SELECT COUNT(*) AS n FROM usage_daily").n, 0);

  const extraRes = await h2.call("POST", "/v1/chat/completions", {
    body: chatBody({ extra_body: { max_tokens: 99999 } }),
    token: "huli_testtoken",
  });
  assert.equal(extraRes.status, 400);

  const unknownOutputRes = await h2.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_completion_length: 99999 }),
    token: "huli_testtoken",
  });
  assert.equal(unknownOutputRes.status, 400);

  // function 工具与 App 常用字段不受影响。
  const fnRes = await h2.call("POST", "/v1/chat/completions", {
    body: chatBody({
      tools: [{ type: "function", function: { name: "f", parameters: {} } }],
      thinking: { type: "disabled" },
      enable_thinking: false,
      reasoning_effort: "low",
      service_tier: "fast",
      prompt_cache_key: "k",
    }),
    token: "huli_testtoken",
  });
  assert.equal(fnRes.status, 200);
});

// ================= 绑定 =================

async function bindHarness(t) {
  const h = makeHarness(t);
  await h.seedAccount({ id: "initiator", email: "init@example.com", token: "huli_init" });
  await h.seedAccount({
    id: "other",
    githubId: 777,
    email: "other@example.com",
    provider: "github",
    token: "huli_other",
  });
  const day = beijingDay();
  const now = Date.now();
  h.exec(
    "INSERT INTO usage_daily (account_id, day, count, tokens, updated_at) VALUES ('initiator', ?, 400, 4000000, ?)",
    day, now,
  );
  h.exec(
    "INSERT INTO usage_daily (account_id, day, count, tokens, updated_at) VALUES ('other', ?, 300, 3000000, ?)",
    day, now,
  );
  h.exec(
    `INSERT INTO bind_requests (id, initiator_account_id, kind, target_github_id, target_email, other_account_id, status, created_at, expires_at)
     VALUES ('bind-1', 'initiator', 'github', 777, NULL, 'other', 'pending', ?, ?)`,
    now, now + 10 * 60 * 1000,
  );
  return h;
}

test("bind confirm merges usage uncapped (no debt washing), deletes merged account, writes audit", async (t) => {
  const h = await bindHarness(t);
  const res = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1", keep_account_id: "initiator" },
    token: "huli_init",
    ip: "7.7.7.1",
  });
  assert.equal(res.status, 200);
  assert.equal(res.json.merged, true);
  assert.equal(h.row("SELECT COUNT(*) AS n FROM accounts WHERE id='other'").n, 0);
  const usage = h.row(
    "SELECT count, tokens FROM usage_daily WHERE account_id='initiator'",
  );
  assert.equal(usage.count, 700); // 400+300 不封顶，超额保留
  assert.equal(usage.tokens, 7000000);
  assert.equal(h.row("SELECT COUNT(*) AS n FROM account_bind_audit").n, 1);
  assert.equal(
    h.row("SELECT github_id FROM accounts WHERE id='initiator'").github_id,
    777,
  );
});

test("bind confirm blocked while either account has in-flight chat; succeeds after slot release", async (t) => {
  const h = await bindHarness(t);
  const now = Date.now();
  h.exec(
    "INSERT INTO chat_in_flight (id, account_id, created_at, expires_at) VALUES ('slot-1', 'other', ?, ?)",
    now, now + 60000,
  );
  const blocked = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1", keep_account_id: "initiator" },
    token: "huli_init",
    ip: "7.7.7.2",
  });
  assert.equal(blocked.status, 409);
  assert.equal(blocked.json.error.code, "bind_in_flight_chat");
  assert.equal(h.row("SELECT COUNT(*) AS n FROM accounts").n, 2);

  h.exec("DELETE FROM chat_in_flight WHERE id='slot-1'");
  const ok = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1", keep_account_id: "initiator" },
    token: "huli_init",
    ip: "7.7.7.2",
  });
  assert.equal(ok.status, 200);
});

test("bind cleanup: expired/cancelled clear target email; old terminal rows deleted deterministically", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "initiator", email: "init@example.com", token: "huli_init" });
  const now = Date.now();
  h.exec(
    `INSERT INTO bind_requests (id, initiator_account_id, kind, target_email, status, created_at, expires_at)
     VALUES ('bind-expired', 'initiator', 'email', 'target@example.com', 'pending', ?, ?)`,
    now - 20 * 60 * 1000, now - 10 * 60 * 1000,
  );
  h.exec(
    `INSERT INTO bind_requests (id, initiator_account_id, kind, target_email, status, created_at, expires_at)
     VALUES ('bind-old', 'initiator', 'email', 'old@example.com', 'cancelled', ?, ?)`,
    now - 31 * 24 * 60 * 60 * 1000, now - 31 * 24 * 60 * 60 * 1000,
  );
  h.exec(
    `INSERT INTO bind_requests (id, initiator_account_id, kind, target_email, status, created_at, expires_at)
     VALUES ('bind-cancel', 'initiator', 'email', 'cancel@example.com', 'pending', ?, ?)`,
    now, now + 10 * 60 * 1000,
  );
  const cancel = await h.call("POST", "/auth/bind/cancel", {
    body: { bind_id: "bind-cancel" },
    token: "huli_init",
    ip: "7.7.7.3",
  });
  assert.equal(cancel.status, 200);
  const expired = h.row("SELECT status, target_email FROM bind_requests WHERE id='bind-expired'");
  assert.equal(expired.status, "expired");
  assert.equal(expired.target_email, null);
  assert.equal(
    h.row("SELECT target_email FROM bind_requests WHERE id='bind-cancel'").target_email,
    null,
  );
  assert.equal(h.row("SELECT COUNT(*) AS n FROM bind_requests WHERE id='bind-old'").n, 0);
});

test("bind github preview: disposable primary email is not used as verified email", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "initiator", email: "init@example.com", token: "huli_init" });
  h.state.githubEmails = [
    { email: "x@mailinator.com.", primary: true, verified: true },
    { email: "real@example.com", primary: false, verified: true },
  ];
  const res = await h.call("POST", "/auth/bind/github", {
    body: { github_token: "gho_test" },
    token: "huli_init",
    ip: "7.7.7.4",
  });
  assert.equal(res.status, 200);
  assert.equal(res.json.preview.target.verified_email, "real@example.com");
  assert.deepEqual(res.json.preview.target.verified_emails, ["real@example.com"]);
});

// ================= Turnstile / GitHub token policy =================

test("turnstile hostname/action enforced when expected lists configured", async (t) => {
  const env = {
    TURNSTILE_SECRET_KEY: "secret",
    TURNSTILE_EXPECTED_HOSTNAMES: "app.example.com",
    TURNSTILE_EXPECTED_ACTIONS: "login",
  };
  const wrongHost = makeHarness(t, env);
  wrongHost.state.turnstile = { success: true, hostname: "evil.example.com", action: "login" };
  const res1 = await wrongHost.call("POST", "/auth/email/request", {
    body: { email: "a@example.com", turnstile_token: "tok" },
    ip: "8.8.8.1",
  });
  assert.equal(res1.status, 403);

  const wrongAction = makeHarness(t, env);
  wrongAction.state.turnstile = { success: true, hostname: "app.example.com", action: "signup" };
  const res2 = await wrongAction.call("POST", "/auth/email/request", {
    body: { email: "a@example.com", turnstile_token: "tok" },
    ip: "8.8.8.1",
  });
  assert.equal(res2.status, 403);

  const good = makeHarness(t, env);
  const res3 = await good.call("POST", "/auth/email/request", {
    body: { email: "a@example.com", turnstile_token: "tok" },
    ip: "8.8.8.1",
  });
  assert.equal(res3.status, 200);
});

test("github token scope allowlist and audience check enforced when configured", async (t) => {
  const scoped = makeHarness(t, {
    GITHUB_TOKEN_ALLOWED_SCOPES: "read:user,user:email",
  });
  scoped.state.githubScopes = "repo, read:user";
  const res1 = await scoped.call("POST", "/auth/github", {
    body: { github_token: "gho_test" },
    ip: "9.9.9.1",
  });
  assert.equal(res1.status, 401);
  assert.equal(res1.json.error.code, "github_token_scope_not_allowed");

  const audience = makeHarness(t, {
    GITHUB_OAUTH_CLIENT_ID: "test-client-id",
    GITHUB_OAUTH_CLIENT_SECRET: "client-secret",
  });
  audience.state.audienceStatus = 404;
  const res2 = await audience.call("POST", "/auth/github", {
    body: { github_token: "gho_other_app" },
    ip: "9.9.9.2",
  });
  assert.equal(res2.status, 401);
  assert.equal(res2.json.error.code, "github_token_audience_mismatch");

  audience.state.audienceStatus = 200;
  const res3 = await audience.call("POST", "/auth/github", {
    body: { github_token: "gho_ours" },
    ip: "9.9.9.2",
  });
  assert.equal(res3.status, 200);
  assert.ok(res3.json.token);
});

test("profile update changes display name for token account only", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "acct", email: "acct@example.com", token: "huli_testtoken" });
  const res = await h.call("POST", "/auth/profile", {
    body: { display_name: "  新名字  " },
    token: "huli_testtoken",
  });
  assert.equal(res.status, 200);
  assert.equal(res.json.account.display_name, "新名字");
  const me = await h.call("GET", "/auth/me", { token: "huli_testtoken" });
  assert.equal(me.json.account.display_name, "新名字");
  const bad = await h.call("POST", "/auth/profile", {
    body: { display_name: "   " },
    token: "huli_testtoken",
  });
  assert.equal(bad.status, 400);
  const anon = await h.call("POST", "/auth/profile", {
    body: { display_name: "x" },
  });
  assert.equal(anon.status, 401);
});


// ================= ALLOWED_MODELS 通配 =================

test("ALLOWED_MODELS wildcard/prefix is not explicit: health 503 and /v1 fail-closed", async (t) => {
  for (const allowed of ["*", "test-*,other-model", ""]) {
    const h = makeHarness(t, { ALLOWED_MODELS: allowed });
    await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
    const health = await h.call("GET", "/health");
    assert.equal(health.status, 503, `ALLOWED_MODELS=${allowed}`);
    assert.notEqual(health.json.configured.allowed_models_mode, "explicit");
    const models = await h.call("GET", "/v1/models", { token: "huli_tok" });
    assert.equal(models.status, 503);
    assert.equal(models.json.error.code, "allowed_models_not_explicit");
    const chat = await h.call("POST", "/v1/chat/completions", {
      body: { model: "test-model", messages: [{ role: "user", content: "hi" }] },
      token: "huli_tok",
    });
    assert.equal(chat.status, 503);
    // /auth 不受模型清单闸门影响。
    const me = await h.call("GET", "/auth/me", { token: "huli_tok" });
    assert.equal(me.status, 200);
  }
});

test("gateway not ready: missing pepper or unbackfilled canonical blocks business", async (t) => {
  const noPepper = makeHarness(t, { EMAIL_CODE_PEPPER: "" });
  await noPepper.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  const me = await noPepper.call("GET", "/auth/me", { token: "huli_tok" });
  assert.equal(me.status, 503);
  assert.equal(me.json.error.code, "gateway_not_ready");

  const h = makeHarness(t);
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  h.exec("UPDATE accounts SET email_canonical = NULL WHERE id = 'acct'");
  const me2 = await h.call("GET", "/auth/me", { token: "huli_tok" });
  assert.equal(me2.status, 503);
  assert.equal(me2.json.error.code, "gateway_not_ready");
});

test("github PAT rejected; default scope allowlist applies without env config", async (t) => {
  const h = makeHarness(t);
  const pat = await h.call("POST", "/auth/github", {
    body: { github_token: "ghp_secret" }, ip: "9.9.9.3",
  });
  assert.equal(pat.status, 401);
  assert.equal(pat.json.error.code, "github_token_type_not_allowed");
  h.state.githubScopes = "repo";
  const scoped = await h.call("POST", "/auth/github", {
    body: { github_token: "gho_wide" }, ip: "9.9.9.4",
  });
  assert.equal(scoped.status, 401);
  assert.equal(scoped.json.error.code, "github_token_scope_not_allowed");
  // 默认清单与 wrangler.toml 一致、只读：user（含写）/offline_access 拒绝。
  for (const [scopes, ip] of [["user", "9.9.9.5"], ["offline_access", "9.9.9.6"]]) {
    h.state.githubScopes = scopes;
    const res = await h.call("POST", "/auth/github", {
      body: { github_token: "gho_wide" }, ip,
    });
    assert.equal(res.status, 401, scopes);
    assert.equal(res.json.error.code, "github_token_scope_not_allowed", scopes);
  }
  h.state.githubScopes = "read:user, user:email";
  const readonly = await h.call("POST", "/auth/github", {
    body: { github_token: "gho_readonly" }, ip: "9.9.9.7",
  });
  assert.equal(readonly.status, 200);
  assert.ok(readonly.json.token);
});

test("email code purpose binding: login code cannot bind email", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "acct", email: "acct@example.com", token: "huli_tok" });
  const req = await h.call("POST", "/auth/email/request", {
    body: { email: "new@example.com" }, ip: "6.6.6.1",
  });
  assert.equal(req.status, 200);
  const bind = await h.call("POST", "/auth/bind/email", {
    body: { email: "new@example.com", code: h.lastMailCode() },
    token: "huli_tok", ip: "6.6.6.1",
  });
  assert.equal(bind.status, 400);
  assert.equal(bind.json.error.code, "invalid_code");
});

test("released email re-registration inherits merged usage (tombstone)", async (t) => {
  const h = await bindHarness(t);
  const res = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1", keep_account_id: "initiator" },
    token: "huli_init", ip: "7.7.7.9",
  });
  assert.equal(res.status, 200);
  // other@example.com 已释放：重新注册应继承 other 的今日用量 300 次/300 万 token
  const req = await h.call("POST", "/auth/email/request", {
    body: { email: "other@example.com" }, ip: "6.6.6.2",
  });
  assert.equal(req.status, 200);
  const verify = await h.call("POST", "/auth/email/verify", {
    body: { email: "other@example.com", code: h.lastMailCode() }, ip: "6.6.6.2",
  });
  assert.equal(verify.status, 200);
  const usage = h.row(
    "SELECT count, tokens FROM usage_daily WHERE account_id = ?",
    verify.json.account.id,
  );
  assert.equal(usage.count, 300);
  assert.equal(usage.tokens, 3000000);
});

test("chat: unknown top-level fields stripped, nested unpriced media rejected", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  const ok = await h.call("POST", "/v1/chat/completions", {
    body: {
      model: "test-model",
      messages: [{ role: "user", content: "hi" }],
      service_tier: "priority",
      evil_extension: { max_tokens: 999999 },
    },
    token: "huli_tok",
  });
  assert.equal(ok.status, 200);
  const forwarded = h.state.chatBodies[h.state.chatBodies.length - 1];
  assert.equal(forwarded.service_tier, undefined);
  assert.equal(forwarded.evil_extension, undefined);
  const bad = await h.call("POST", "/v1/chat/completions", {
    body: {
      model: "test-model",
      messages: [{ role: "user", content: [{ type: "input_file", file_id: "f1" }] }],
    },
    token: "huli_tok",
  });
  assert.equal(bad.status, 400);
  assert.equal(bad.json.error.code, "unsupported_capability");
});

test("turnstile secret without hostname/action lists fail-closed", async (t) => {
  const h = makeHarness(t, { TURNSTILE_SECRET_KEY: "secret" });
  const res = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com", turnstile_token: "tok" },
    ip: "7.7.7.1",
  });
  assert.equal(res.status, 503);
  assert.equal(res.json.error.code, "turnstile_misconfigured");
});

test("chat: store stripped, thinking budget added to reserve, deep nesting rejected", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  h.state.chatUsage = null;
  const res = await h.call("POST", "/v1/chat/completions", {
    body: {
      model: "test-model",
      messages: [{ role: "user", content: "hi" }],
      max_tokens: 100,
      thinking: { type: "enabled", budget_tokens: 50 },
      store: true,
    },
    token: "huli_tok",
  });
  assert.equal(res.status, 200);
  assert.equal(h.state.chatBodies[0].store, undefined);
  const usage = h.row("SELECT tokens FROM usage_daily WHERE account_id = 'acct'");
  // 输入估算约 17 + 输出 100 + 思考 50 相加预扣，usage 缺失保留预扣。
  assert.ok(usage.tokens >= 150, `reserve ${usage.tokens}`);

  let deep = { leaf: 1 };
  for (let i = 0; i < 80; i += 1) deep = { nested: deep };
  const deepRes = await h.call("POST", "/v1/chat/completions", {
    body: {
      model: "test-model",
      messages: [{ role: "user", content: "hi" }],
      metadata: deep,
    },
    token: "huli_tok",
  });
  assert.equal(deepRes.status, 400);
});

test("bind confirm reproof enforced when REQUIRE_BIND_CONFIRM_REPROOF=true", async (t) => {
  const h = makeHarness(t, { REQUIRE_BIND_CONFIRM_REPROOF: "true" });
  await h.seedAccount({ id: "initiator", email: "init@example.com", token: "huli_init" });
  const now = Date.now();
  h.exec(
    `INSERT INTO bind_requests (id, initiator_account_id, kind, target_github_id, target_email, other_account_id, status, created_at, expires_at)
     VALUES ('bind-1', 'initiator', 'github', 424242, NULL, NULL, 'pending', ?, ?)`,
    now, now + 10 * 60 * 1000,
  );
  const noProof = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1" },
    token: "huli_init",
  });
  assert.equal(noProof.status, 403);
  assert.equal(noProof.json.error.code, "bind_reproof_required");
  const ok = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1", github_token: "gho_proof" },
    token: "huli_init",
  });
  assert.equal(ok.status, 200);
});

// ================= 审查修复回归 =================

test("github audience required by default: missing secret fail-closed even REQUIRE=false", async (t) => {
  const h = makeHarness(t, {
    GITHUB_OAUTH_CLIENT_SECRET: "",
    REQUIRE_GITHUB_AUDIENCE: "false",
  });
  const res = await h.call("POST", "/auth/github", {
    body: { github_token: "gho_other_app" }, ip: "9.9.8.1",
  });
  assert.equal(res.status, 503);
  assert.equal(res.json.error.code, "github_audience_not_configured");
  const health = await h.call("GET", "/health");
  assert.equal(health.status, 503);
  assert.equal(health.json.ok, false);
  assert.equal(health.json.configured.github_token_audience_check, false);
  assert.equal(health.json.configured.github_audience_required, true);
  // 邮箱登录不受 audience 配置影响。
  const mail = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" }, ip: "9.9.8.1",
  });
  assert.equal(mail.status, 200);
});

test("email codes isolated by purpose: login and bind codes do not invalidate each other", async (t) => {
  const h = makeHarness(t);
  await h.seedAccount({
    id: "acct", githubId: 555, provider: "github", token: "huli_tok",
  });
  const loginReq = await h.call("POST", "/auth/email/request", {
    body: { email: "new@example.com" }, ip: "6.6.7.1",
  });
  assert.equal(loginReq.status, 200);
  const loginCode = h.lastMailCode();
  const bindReq = await h.call("POST", "/auth/bind/email/request", {
    body: { email: "new@example.com" }, token: "huli_tok", ip: "6.6.7.1",
  });
  assert.equal(bindReq.status, 200);
  const bindCode = h.lastMailCode();
  assert.deepEqual(
    h.rows(
      "SELECT purpose FROM email_codes WHERE consumed_at IS NULL ORDER BY purpose",
    ).map((r) => r.purpose),
    ["bind", "login"],
  );
  // 绑邮箱码可用（登录码未被它失效，反之亦然）。
  const bind = await h.call("POST", "/auth/bind/email", {
    body: { email: "new@example.com", code: bindCode },
    token: "huli_tok", ip: "6.6.7.1",
  });
  assert.equal(bind.status, 200);
  const login = await h.call("POST", "/auth/email/verify", {
    body: { email: "new@example.com", code: loginCode }, ip: "6.6.7.1",
  });
  assert.equal(login.status, 200);
});

test("email code cooldown is sliding: based on last send time, not fixed window", async (t) => {
  const h = makeHarness(t);
  const first = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" }, ip: "6.6.8.1",
  });
  assert.equal(first.status, 200);
  // 把上次发送时刻挪到 59 秒前：固定窗口边界已跨过也仍在冷却内。
  h.exec(
    "UPDATE rate_limits SET window_start = ? WHERE key LIKE 'email_code_cooldown:%'",
    Date.now() - 59_000,
  );
  const blocked = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" }, ip: "6.6.8.1",
  });
  assert.equal(blocked.status, 429);
  assert.equal(blocked.json.error.code, "email_code_cooldown");
  // 61 秒前则可再发。
  h.exec(
    "UPDATE rate_limits SET window_start = ? WHERE key LIKE 'email_code_cooldown:%'",
    Date.now() - 61_000,
  );
  const ok = await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" }, ip: "6.6.8.1",
  });
  assert.equal(ok.status, 200);
});

test("quota: data URL media precharged by decoded size; remote image rejected", async (t) => {
  const h = await chatHarness(t);
  h.state.chatUsage = null; // 保留预扣便于断言
  const bigImage = `data:image/png;base64,${"A".repeat(400_000)}`;
  const res = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({
      max_tokens: 100,
      messages: [{
        role: "user",
        content: [
          { type: "text", text: "hi" },
          { type: "image_url", image_url: { url: bigImage } },
        ],
      }],
    }),
    token: "huli_testtoken",
  });
  assert.equal(res.status, 200);
  const usage = h.row("SELECT tokens FROM usage_daily WHERE account_id='acct'");
  // 400k base64 ≈ 300KB 解码，按体积/2 预扣约 15 万，远超旧的每张 4000。
  assert.ok(usage.tokens >= 140_000, `reserve ${usage.tokens}`);

  const remote = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({
      messages: [{
        role: "user",
        content: [{
          type: "image_url",
          image_url: { url: "https://example.com/huge.png" },
        }],
      }],
    }),
    token: "huli_testtoken",
  });
  assert.equal(remote.status, 400);
  assert.equal(remote.json.error.code, "unsupported_capability");
});

test("quota: multiple thinking budgets keep one forwarded; reserve aligned", async (t) => {
  const h = await chatHarness(t);
  h.state.chatUsage = null;
  const res = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({
      max_tokens: 100,
      thinking: { type: "enabled", budget_tokens: 50 },
      reasoning: { max_tokens: 999999 },
      output_config: { max_tokens: 8888 },
      generation_config: { maxOutputTokens: 7777 },
    }),
    token: "huli_testtoken",
  });
  assert.equal(res.status, 200);
  const forwarded = h.state.chatBodies[0];
  assert.equal(forwarded.max_tokens, 100);
  assert.equal(forwarded.thinking.budget_tokens, 50);
  assert.equal(forwarded.reasoning.max_tokens, undefined);
  assert.equal(forwarded.output_config.max_tokens, undefined);
  assert.equal(forwarded.generation_config.maxOutputTokens, undefined);
  const usage = h.row("SELECT tokens FROM usage_daily WHERE account_id='acct'");
  assert.ok(usage.tokens >= 150 && usage.tokens < 1000, `reserve ${usage.tokens}`);

  // 思考启用但无预算字段：按 cap 预扣思考部分，结算退回。
  const h2 = await chatHarness(t);
  h2.state.chatUsage = null;
  const res2 = await h2.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_tokens: 100, reasoning_effort: "high" }),
    token: "huli_testtoken",
  });
  assert.equal(res2.status, 200);
  assert.equal(h2.state.chatBodies[0].max_tokens, 100);
  const usage2 = h2.row("SELECT tokens FROM usage_daily WHERE account_id='acct'");
  assert.ok(usage2.tokens > 16000, `reserve ${usage2.tokens}`);
});

test("quota: settlement debt spreads over future days capped per day", async (t) => {
  const h = await chatHarness(t, { DAILY_TOKEN_LIMIT: "1000" });
  h.state.chatUsage = { total_tokens: 3500 };
  const res = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_tokens: 100 }),
    token: "huli_testtoken",
  });
  assert.equal(res.status, 200);
  const rows = h.rows(
    "SELECT day, tokens FROM usage_daily WHERE account_id='acct' ORDER BY day",
  );
  assert.ok(rows.length >= 3, JSON.stringify(rows));
  for (const row of rows) {
    assert.ok(row.tokens <= 1000, `day ${row.day} tokens ${row.tokens}`);
  }
  const total = rows.reduce((sum, row) => sum + row.tokens, 0);
  assert.equal(total, 3500);
});

test("stream: byte/duration limits truncate, keep reserve, release slot", async (t) => {
  const sse = (chunks, hang = false) => () => new Response(
    new ReadableStream({
      start(controller) {
        const encoder = new TextEncoder();
        for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
        if (!hang) controller.close();
      },
    }),
    { headers: { "Content-Type": "text/event-stream" } },
  );

  const h = await chatHarness(t, { STREAM_MAX_BYTES: "10" });
  h.state.chatResponse = sse(['data: {"choices":[{"delta":{"content":"hello world"}}]}\n\n']);
  const res = await h.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_tokens: 100, stream: true }),
    token: "huli_testtoken",
  });
  assert.ok(res.streamError, "stream truncated by byte limit");
  const usage = h.row("SELECT count, tokens FROM usage_daily WHERE account_id='acct'");
  assert.equal(usage.count, 1);
  assert.ok(usage.tokens > 100, `reserve kept ${usage.tokens}`);
  assert.equal(h.row("SELECT COUNT(*) AS n FROM chat_in_flight").n, 0);

  const h2 = await chatHarness(t, { STREAM_MAX_DURATION_MS: "50" });
  h2.state.chatResponse = sse(['data: {"choices":[]}\n\n'], true);
  const res2 = await h2.call("POST", "/v1/chat/completions", {
    body: chatBody({ max_tokens: 100, stream: true }),
    token: "huli_testtoken",
  });
  assert.ok(res2.streamError, "stream truncated by duration limit");
  assert.equal(h2.row("SELECT COUNT(*) AS n FROM chat_in_flight").n, 0);
});

test("tombstone consume is atomic: batch failure keeps tombstone for next login", async (t) => {
  const h = await bindHarness(t);
  const confirm = await h.call("POST", "/auth/bind/confirm", {
    body: { bind_id: "bind-1", keep_account_id: "initiator" },
    token: "huli_init", ip: "7.7.8.1",
  });
  assert.equal(confirm.status, 200);
  const tombstones = () => h.row(
    "SELECT COUNT(*) AS n FROM rate_limits WHERE key LIKE 'released_email_%'",
  ).n;
  assert.ok(tombstones() > 0);

  // 注入 batch 故障：消费失败时墓碑必须保留、用量不种回也不丢失。
  const realBatch = h.env.DB.batch.bind(h.env.DB);
  h.env.DB.batch = async (statements) => {
    if (statements.some((s) => String(s._sql).includes("FROM rate_limits"))) {
      throw new Error("d1 down");
    }
    return realBatch(statements);
  };
  await h.call("POST", "/auth/email/request", {
    body: { email: "other@example.com" }, ip: "7.7.8.2",
  });
  const verify = await h.call("POST", "/auth/email/verify", {
    body: { email: "other@example.com", code: h.lastMailCode() }, ip: "7.7.8.2",
  });
  assert.equal(verify.status, 200);
  assert.ok(tombstones() > 0, "tombstone kept after failed consume");

  // 故障恢复后再次登录：墓碑被消费、用量种回。
  h.env.DB.batch = realBatch;
  h.exec("DELETE FROM rate_limits WHERE key LIKE 'email_code_cooldown:%'");
  await h.call("POST", "/auth/email/request", {
    body: { email: "other@example.com" }, ip: "7.7.8.3",
  });
  const verify2 = await h.call("POST", "/auth/email/verify", {
    body: { email: "other@example.com", code: h.lastMailCode() }, ip: "7.7.8.3",
  });
  assert.equal(verify2.status, 200);
  const usage = h.row(
    "SELECT count, tokens FROM usage_daily WHERE account_id = ?",
    verify2.json.account.id,
  );
  assert.equal(usage.count, 300);
  assert.equal(usage.tokens, 3000000);
  assert.equal(tombstones(), 0);
});

// ================= 管理后台 /admin =================

const ADMIN_TOKEN = "test-admin-token-0123456789abcdef";

test("admin: not configured 503, page served, wrong token 401", async (t) => {
  const h = makeHarness(t);
  const page = await h.call("GET", "/admin");
  assert.equal(page.status, 200);
  assert.match(page.text, /管理后台/);
  // 左上角三条杠弹出抽屉式侧边栏（不常驻）+ 点击不出现蓝色覆盖。
  assert.match(page.text, /id="menu-btn"[^>]*aria-controls="sidebar"/);
  assert.match(page.text, /<aside class="sidebar" id="sidebar" aria-hidden="true">/);
  assert.match(page.text, /transform:translateX\(-105%\)/);
  assert.match(page.text, /id="drawer-backdrop"/);
  assert.match(page.text, /-webkit-tap-highlight-color:transparent/);
  const noConfig = await h.call("GET", "/admin/api/overview", {
    token: ADMIN_TOKEN,
  });
  assert.equal(noConfig.status, 503);
  assert.equal(noConfig.json.error.code, "admin_not_configured");

  const h2 = makeHarness(t, { ADMIN_TOKEN });
  const wrong = await h2.call("GET", "/admin/api/overview", {
    token: "wrong-token-wrong-token",
  });
  assert.equal(wrong.status, 401);
  const login = await h2.call("POST", "/admin/api/login", {
    body: { token: ADMIN_TOKEN },
  });
  assert.equal(login.status, 200);
  const overview = await h2.call("GET", "/admin/api/overview", {
    token: ADMIN_TOKEN,
  });
  assert.equal(overview.status, 200);
  assert.equal(overview.json.admin_tables_ready, true);
  assert.equal(overview.json.settings.effective.daily_request_limit, 500);
});

test("admin: settings override models/limits/pause, wildcard rejected, clear restores env", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  const put = (values) => h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values },
  });
  const wildcard = await put({ allowed_models: ["*"] });
  assert.equal(wildcard.status, 400);

  const saved = await put({
    allowed_models: ["other-model"],
    daily_request_limit: 7,
    daily_token_limit: 12345,
  });
  assert.equal(saved.status, 200);
  assert.deepEqual(saved.json.settings.effective.allowed_models, ["other-model"]);
  const me = await h.call("GET", "/auth/me", { token: "huli_tok" });
  assert.equal(me.json.quota.daily_limit, 7);
  assert.equal(me.json.quota.daily_token_limit, 12345);
  // 白名单换掉后旧模型被拒。
  const denied = await h.call("POST", "/v1/chat/completions", {
    token: "huli_tok",
    body: { model: "test-model", messages: [{ role: "user", content: "hi" }] },
  });
  assert.equal(denied.status, 403);
  assert.equal(denied.json.error.code, "model_not_allowed");

  await put({ chat_enabled: false });
  const paused = await h.call("POST", "/v1/chat/completions", {
    token: "huli_tok",
    body: { model: "other-model", messages: [{ role: "user", content: "hi" }] },
  });
  assert.equal(paused.status, 503);
  assert.equal(paused.json.error.code, "service_paused");

  const cleared = await put({
    allowed_models: null, daily_request_limit: null,
    daily_token_limit: null, chat_enabled: null,
  });
  assert.equal(cleared.status, 200);
  assert.deepEqual(cleared.json.settings.effective.allowed_models, ["test-model"]);
  assert.equal(cleared.json.settings.effective.daily_request_limit, 500);
  assert.equal(cleared.json.settings.effective.chat_enabled, true);
});

test("admin: restore env default skips models missing upstream", async (t) => {
  // env 清单含上游已不存在的 ghost-model：恢复 env 默认不能把它加回来。
  const h = makeHarness(t, {
    ADMIN_TOKEN,
    ALLOWED_MODELS: "test-model,ghost-model",
  });
  const put = (values) => h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values },
  });
  assert.equal(
    (await put({ allowed_models: ["other-model"] })).status, 200,
  );
  const restored = await put({ allowed_models: null });
  assert.equal(restored.status, 200);
  assert.deepEqual(restored.json.models_restore.kept, ["test-model"]);
  assert.deepEqual(restored.json.models_restore.dropped, ["ghost-model"]);
  assert.deepEqual(
    restored.json.settings.effective.allowed_models, ["test-model"],
  );

  // env 默认在上游全不存在：报错并保留现有白名单，不清空不加幽灵模型。
  const h2 = makeHarness(t, {
    ADMIN_TOKEN,
    ALLOWED_MODELS: "ghost-only",
  });
  const put2 = (values) => h2.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values },
  });
  assert.equal(
    (await put2({ allowed_models: ["other-model"] })).status, 200,
  );
  const failed = await put2({ allowed_models: null });
  assert.equal(failed.status, 400);
  assert.equal(failed.json.error.code, "env_models_not_in_upstream");
  const models = await h2.call("GET", "/admin/api/models", {
    token: ADMIN_TOKEN,
  });
  assert.deepEqual(models.json.allowed_models, ["other-model"]);
});

test("admin: user management limits/reset/disable/delete + model usage stats", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  await h.seedAccount({ id: "acct2", email: "b@example.com", token: "huli_tok2" });
  const chat = () => h.call("POST", "/v1/chat/completions", {
    token: "huli_tok",
    body: { model: "test-model", messages: [{ role: "user", content: "hi" }] },
  });
  assert.equal((await chat()).status, 200);
  // 模型维度统计按实际 usage 记账。
  const models = await h.call("GET", "/admin/api/models", { token: ADMIN_TOKEN });
  const model = models.json.models.find((m) => m.id === "test-model");
  assert.equal(model.allowed, true);
  assert.equal(model.today_count, 1);
  assert.equal(model.today_tokens, 10);

  const users = await h.call("GET", "/admin/api/users?q=a@example.com", {
    token: ADMIN_TOKEN,
  });
  assert.equal(users.json.total, 1);
  assert.equal(users.json.users[0].today_count, 1);
  const detail = await h.call("GET", "/admin/api/users/acct", {
    token: ADMIN_TOKEN,
  });
  assert.equal(detail.json.totals.tokens, 10);

  const act = (id, body) => h.call("POST", `/admin/api/users/${id}/action`, {
    token: ADMIN_TOKEN, body,
  });
  // 单独额度 1 次/天：已用 1 次，再发被限。
  assert.equal((await act("acct", { action: "set_limits", request_limit: 1 })).status, 200);
  const me = await h.call("GET", "/auth/me", { token: "huli_tok" });
  assert.equal(me.json.quota.daily_limit, 1);
  assert.equal((await chat()).status, 429);
  // 重置今日用量后可再发。
  const reset = await act("acct", { action: "reset_usage" });
  assert.equal(reset.json.freed.count, 1);
  assert.equal((await chat()).status, 200);
  // 停用：令牌失效且不能重新登录。
  assert.equal((await act("acct", { action: "disable" })).status, 200);
  assert.equal((await h.call("GET", "/auth/me", { token: "huli_tok" })).status, 401);
  await h.call("POST", "/auth/email/request", {
    body: { email: "a@example.com" }, ip: "9.9.9.1",
  });
  const relogin = await h.call("POST", "/auth/email/verify", {
    body: { email: "a@example.com", code: h.lastMailCode() }, ip: "9.9.9.1",
  });
  assert.equal(relogin.status, 403);
  assert.equal(relogin.json.error.code, "account_disabled");
  assert.equal((await act("acct", { action: "enable" })).status, 200);
  // 删除与审计。
  assert.equal((await act("acct2", { action: "delete" })).status, 200);
  assert.equal(h.row("SELECT id FROM accounts WHERE id = 'acct2'"), null);
  const audit = await h.call("GET", "/admin/api/audit", { token: ADMIN_TOKEN });
  assert.ok(audit.json.audit.some((row) => row.action === "user.delete"));
  const usage = await h.call("GET", "/admin/api/usage?days=7", {
    token: ADMIN_TOKEN,
  });
  assert.equal(usage.json.daily.length, 7);
  assert.ok(usage.json.models.some((m) => m.model === "test-model"));
});

test("admin: whitelist account token can access, others cannot", async (t) => {
  const h = makeHarness(t, { ADMIN_EMAILS: "boss@example.com" });
  await h.seedAccount({ id: "boss", email: "boss@example.com", token: "huli_boss" });
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  assert.equal(
    (await h.call("GET", "/admin/api/overview", { token: "huli_boss" })).status,
    200,
  );
  assert.equal(
    (await h.call("GET", "/admin/api/overview", { token: "huli_tok" })).status,
    401,
  );
});

test("admin: missing admin tables self-heal online, business unaffected", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  for (const table of [
    "admin_settings", "account_admin", "model_usage_daily", "admin_audit",
  ]) {
    h.exec(`DROP TABLE ${table}`);
  }
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  const chat = await h.call("POST", "/v1/chat/completions", {
    token: "huli_tok",
    body: { model: "test-model", messages: [{ role: "user", content: "hi" }] },
  });
  assert.equal(chat.status, 200);
  const overview = await h.call("GET", "/admin/api/overview", {
    token: ADMIN_TOKEN,
  });
  assert.equal(overview.status, 200);
  // 在线自动迁移已把后台表建回，写操作直接可用。
  assert.equal(overview.json.admin_tables_ready, true);
  const put = await h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values: { daily_request_limit: 7 } },
  });
  assert.equal(put.status, 200);
  assert.equal(put.json.settings.effective.daily_request_limit, 7);
});

test("admin: username/password login issues session, page adapts theme", async (t) => {
  // 夹具哈希对应测试密码 test-admin-password（1000 迭代，仅测试用）。
  const h = makeHarness(t, {
    ADMIN_USERNAME: "huli",
    ADMIN_SESSION_SECRET: "test-session-secret-0123456789abcdef",
    ADMIN_PASSWORD_HASH:
      "pbkdf2-sha256$1000$MDEyMzQ1Njc4OWFiY2RlZg==$inGITOex53dGs1OkaBKy6WWfcnM1kFrU924QG8EEp6A=",
  });
  const page = await h.call("GET", "/admin");
  assert.equal(page.status, 200);
  assert.match(page.text, /prefers-color-scheme:dark/);
  assert.match(page.text, /id="login-username"/);
  assert.match(page.text, /id="login-password"/);

  const wrongPassword = await h.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "wrong" },
  });
  assert.equal(wrongPassword.status, 401);
  const wrongUser = await h.call("POST", "/admin/api/login", {
    body: { username: "nobody", password: "test-admin-password" },
  });
  assert.equal(wrongUser.status, 401);

  const login = await h.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "test-admin-password" },
  });
  assert.equal(login.status, 200);
  assert.match(login.json.session_token, /^adm2\.\d+\.[0-9a-f]{64}$/);
  const overview = await h.call("GET", "/admin/api/overview", {
    token: login.json.session_token,
  });
  assert.equal(overview.status, 200);
  assert.equal(overview.json.configured.admin_password, true);

  const tampered = login.json.session_token.replace(/.$/, (c) =>
    c === "0" ? "1" : "0");
  const denied = await h.call("GET", "/admin/api/overview", {
    token: tampered,
  });
  assert.equal(denied.status, 401);
});

test("admin: registration switch blocks new accounts, existing login ok", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  // 先注册一个已有账号。
  await h.call("POST", "/auth/email/request", {
    body: { email: "old@example.com" }, ip: "5.5.5.1",
  });
  const first = await h.call("POST", "/auth/email/verify", {
    body: { email: "old@example.com", code: h.lastMailCode() },
    ip: "5.5.5.1",
  });
  assert.equal(first.status, 200);
  // 邮箱首登建号标记 + 建议绑 GitHub；公开状态默认开放。
  assert.equal(first.json.is_new_account, true);
  assert.equal(first.json.bind_suggestion.kind, "github");
  const cfgOpen = await h.call("GET", "/auth/config", { ip: "5.5.5.9" });
  assert.equal(cfgOpen.status, 200);
  assert.equal(cfgOpen.json.registration_enabled, true);
  assert.equal(cfgOpen.json.models_enabled, true);

  // 后台关闭注册。
  const put = await h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN,
    body: { values: { registration_enabled: false } },
  });
  assert.equal(put.status, 200);
  assert.equal(put.json.settings.effective.registration_enabled, false);
  // 软件打开登录页即可看到注册关闭（公开状态），不用先尝试。
  const cfgClosed = await h.call("GET", "/auth/config", { ip: "5.5.5.9" });
  assert.equal(cfgClosed.json.registration_enabled, false);

  // 新邮箱连验证码都发不了，明确报注册关闭。
  const blocked = await h.call("POST", "/auth/email/request", {
    body: { email: "new@example.com" }, ip: "5.5.5.2",
  });
  assert.equal(blocked.status, 403);
  assert.equal(blocked.json.error.code, "registration_closed");

  // GitHub 首登建号同样拒绝。
  const github = await h.call("POST", "/auth/github", {
    body: { github_token: "gh-token" }, ip: "5.5.5.3",
  });
  assert.equal(github.status, 403);
  assert.equal(github.json.error.code, "registration_closed");

  // 已有账号登录不受影响（GitHub 已有账号 + 邮箱已有账号发码不被拦）。
  await h.seedAccount({
    id: "gh-acct", githubId: 424242, provider: "github", token: "huli_gh",
  });
  const relogin = await h.call("POST", "/auth/github", {
    body: { github_token: "gh-token" }, ip: "5.5.5.3",
  });
  assert.equal(relogin.status, 200);
  assert.equal(relogin.json.account.id, "gh-acct");
  // 已有账号复登不是新账号；未绑邮箱建议绑邮箱。
  assert.equal(relogin.json.is_new_account, false);
  assert.equal(relogin.json.bind_suggestion.kind, "email");
  const again = await h.call("POST", "/auth/email/request", {
    body: { email: "old@example.com" }, ip: "5.5.5.1",
  });
  assert.notEqual(again.status, 403); // 冷却 429 可以，注册关闭拦截不行

  // 重新开放后新邮箱可注册。
  const reopen = await h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN,
    body: { values: { registration_enabled: true } },
  });
  assert.equal(reopen.json.settings.effective.registration_enabled, true);
  const allowed = await h.call("POST", "/auth/email/request", {
    body: { email: "new@example.com" }, ip: "5.5.5.2",
  });
  assert.equal(allowed.status, 200);
});

test("admin: models switch closes all models, whitelist kept on reopen", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  await h.seedAccount({ id: "m-acct", email: "m@example.com", token: "huli_m" });
  const put = (values) => h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values },
  });

  // 关闭模型使用：公开状态、模型列表、对话都明确关闭，白名单保留。
  const closed = await put({ models_enabled: false });
  assert.equal(closed.status, 200);
  assert.equal(closed.json.settings.effective.models_enabled, false);
  assert.ok(closed.json.settings.effective.allowed_models.length > 0);
  const cfg = await h.call("GET", "/auth/config", { ip: "5.5.6.1" });
  assert.equal(cfg.json.models_enabled, false);
  assert.equal(cfg.json.allowed_model_count, 0);
  const models = await h.call("GET", "/v1/models", { token: "huli_m" });
  assert.equal(models.status, 200);
  assert.equal(models.json.models_enabled, false);
  assert.deepEqual(models.json.data, []);
  const chat = await h.call("POST", "/v1/chat/completions", {
    token: "huli_m",
    body: { model: "test-model", messages: [{ role: "user", content: "hi" }] },
  });
  assert.equal(chat.status, 403);
  assert.equal(chat.json.error.code, "models_closed");

  // 重新开放恢复原白名单。
  const reopened = await put({ models_enabled: true });
  assert.equal(reopened.json.settings.effective.models_enabled, true);
  const cfg2 = await h.call("GET", "/auth/config", { ip: "5.5.6.1" });
  assert.equal(cfg2.json.models_enabled, true);
  assert.ok(cfg2.json.allowed_model_count > 0);
});

test("admin: model auto-sync keeps approved intersection, new models pending", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  const put = (values) => h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values },
  });
  const models = () => h.call("GET", "/admin/api/models", {
    token: ADMIN_TOKEN,
  });
  // 默认关：上游变化不影响白名单。
  h.state.upstreamModels = ["test-model", "new-model"];
  let res = await models();
  assert.equal(res.json.auto_sync.enabled, false);
  assert.deepEqual(res.json.allowed_models, ["test-model"]);

  // 开启即同步：上游新增只进待审，绝不自动开放。
  const on = await put({ model_auto_sync_enabled: true });
  assert.equal(on.status, 200);
  assert.equal(on.json.settings.effective.model_auto_sync_enabled, true);
  assert.deepEqual(on.json.sync.added, []);
  assert.deepEqual(on.json.sync.pending, ["new-model"]);
  assert.deepEqual(on.json.settings.effective.allowed_models, ["test-model"]);
  res = await models();
  assert.equal(
    res.json.models.find((m) => m.id === "new-model").pending, true,
  );
  assert.equal(
    res.json.models.find((m) => m.id === "new-model").allowed, false,
  );

  // 管理员勾选保存 = 批准待审模型，之后同步保留。
  const approve = await put({ allowed_models: ["test-model", "new-model"] });
  assert.equal(approve.status, 200, JSON.stringify(approve.json));
  h.state.upstreamModels = ["new-model", "third-model"];
  const pending = [];
  await worker.scheduled({}, h.env, {
    waitUntil: (promise) => pending.push(Promise.resolve(promise)),
  });
  await Promise.allSettled(pending);
  res = await models();
  // test-model 上游已删被移除；third-model 待审不开放。
  assert.deepEqual(res.json.allowed_models, ["new-model"]);
  assert.deepEqual(res.json.auto_sync.status.removed, ["test-model"]);
  assert.deepEqual(res.json.auto_sync.status.pending, ["third-model"]);
  assert.ok(res.json.auto_sync.last_at > 0);

  // 上游清单为空：保留现有白名单，不清空。
  h.state.upstreamModels = [];
  const empty = await h.call("POST", "/admin/api/models/sync", {
    token: ADMIN_TOKEN, body: {},
  });
  assert.equal(empty.status, 502);
  res = await models();
  assert.deepEqual(res.json.allowed_models, ["new-model"]);

  // 关闭后 Cron 不再同步；手动「立即同步」同样只做已批准∩上游。
  await put({ model_auto_sync_enabled: false });
  h.state.upstreamModels = ["only-model"];
  await worker.scheduled({}, h.env, { waitUntil: () => {} });
  res = await models();
  assert.deepEqual(res.json.allowed_models, ["new-model"]);
  const manual = await h.call("POST", "/admin/api/models/sync", {
    token: ADMIN_TOKEN, body: {},
  });
  assert.equal(manual.status, 200);
  // 已批准模型上游全没了：显式空清单，不回退 env 重新开放。
  assert.deepEqual(manual.json.sync.models, []);
  assert.deepEqual(manual.json.sync.pending, ["only-model"]);
  assert.deepEqual(manual.json.sync.removed, ["new-model"]);
  res = await models();
  assert.deepEqual(res.json.allowed_models, []);
});

test("admin: users list with frontend query params", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  await h.seedAccount({ id: "acct", email: "a@example.com", token: "huli_tok" });
  const res = await h.call(
    "GET",
    "/admin/api/users?q=&sort=today_tokens&page=1&page_size=20",
    { token: ADMIN_TOKEN },
  );
  assert.equal(res.status, 200);
  assert.equal(res.json.total, 1);
  assert.equal(res.json.users[0].id, "acct");
  assert.equal(res.json.users[0].disabled, 0);
  assert.equal(res.json.users[0].active_tokens, 1);
  for (const sort of ["today_count", "total_tokens", "created", "last_used"]) {
    const sorted = await h.call(
      "GET", `/admin/api/users?sort=${sort}&page=1&page_size=20`,
      { token: ADMIN_TOKEN },
    );
    assert.equal(sorted.status, 200, sort);
  }
});

test("admin: extra settings token ttl/registration/email/upstream timeout", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  const put = await h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN,
    body: { values: {
      token_ttl_days: 2, token_max_active: 3,
      registration_ip_daily_limit: 5,
      global_registration_daily_limit: 50,
      global_registration_hourly_limit: 20,
      email_code_global_daily_limit: 60,
      email_code_global_hourly_limit: 30,
      upstream_timeout_ms: 60000,
    } },
  });
  assert.equal(put.status, 200);
  const eff = put.json.settings.effective;
  assert.equal(eff.token_ttl_days, 2);
  assert.equal(eff.token_max_active, 3);
  assert.equal(eff.registration_ip_daily_limit, 5);
  assert.equal(eff.global_registration_daily_limit, 50);
  assert.equal(eff.email_code_global_daily_limit, 60);
  assert.equal(eff.upstream_timeout_ms, 60000);
  // 令牌有效期设置真实生效：邮箱登录签发的令牌约 2 天过期。
  await h.call("POST", "/auth/email/request", {
    body: { email: "ttl@example.com" }, ip: "6.6.6.1",
  });
  const verify = await h.call("POST", "/auth/email/verify", {
    body: { email: "ttl@example.com", code: h.lastMailCode() },
    ip: "6.6.6.1",
  });
  assert.equal(verify.status, 200);
  const expires = Date.parse(verify.json.expires_at);
  const days = (expires - Date.now()) / 86400000;
  assert.ok(days > 1.9 && days < 2.1, `ttl days=${days}`);
  // 页面侧边栏为左上角三条杠弹出抽屉，不常驻。
  const page = await h.call("GET", "/admin");
  assert.match(page.text, /手机上同样点左上角三条杠弹出抽屉/);
});


test("admin P0: session cannot be forged from password hash; missing session secret fail-closed", async (t) => {
  const hash =
    "pbkdf2-sha256$1000$MDEyMzQ1Njc4OWFiY2RlZg==$inGITOex53dGs1OkaBKy6WWfcnM1kFrU924QG8EEp6A=";
  // 只有哈希、没配会话 secret：密码登录 503，健康检查不放量。
  const noSecret = makeHarness(t, {
    ADMIN_USERNAME: "huli", ADMIN_PASSWORD_HASH: hash,
  });
  const blocked = await noSecret.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "test-admin-password" },
    ip: "7.7.7.1",
  });
  assert.equal(blocked.status, 503);
  assert.equal(blocked.json.error.code, "admin_session_not_configured");
  const health = await noSecret.call("GET", "/health");
  assert.equal(health.status, 503);
  assert.equal(health.json.configured.admin_session_secret, false);

  // 配了会话 secret 后，拿哈希当 HMAC 密钥伪造 adm1/adm2 都拒绝。
  const h = makeHarness(t, {
    ADMIN_USERNAME: "huli",
    ADMIN_PASSWORD_HASH: hash,
    ADMIN_SESSION_SECRET: "test-session-secret-0123456789abcdef",
  });
  const expiresAt = Date.now() + 60 * 60 * 1000;
  const forge = async (payload) => {
    const key = await crypto.subtle.importKey(
      "raw", new TextEncoder().encode(hash),
      { name: "HMAC", hash: "SHA-256" }, false, ["sign"],
    );
    const sig = await crypto.subtle.sign(
      "HMAC", key, new TextEncoder().encode(payload),
    );
    return [...new Uint8Array(sig)]
      .map((b) => b.toString(16).padStart(2, "0")).join("");
  };
  const forgedV1 = `adm1.${expiresAt}.${await forge(`huli-admin-session:${expiresAt}`)}`;
  const forgedV2 = `adm2.${expiresAt}.${await forge(`huli-admin-session:v2:huli:${expiresAt}`)}`;
  for (const token of [forgedV1, forgedV2]) {
    const res = await h.call("GET", "/admin/api/overview", { token });
    assert.equal(res.status, 401);
  }
  // 仓库配置里不得再有密码哈希赋值。
  const toml = fs.readFileSync(
    path.join(here, "..", "wrangler.toml"), "utf8",
  );
  assert.ok(!/^ADMIN_PASSWORD_HASH\s*=/m.test(toml));
  // 登录失败写审计。
  const wrong = await h.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "wrong" }, ip: "7.7.7.2",
  });
  assert.equal(wrong.status, 401);
  const audit = h.rows(
    "SELECT action FROM admin_audit WHERE action = 'admin.login_failed'",
  );
  assert.ok(audit.length >= 1);
});

test("switches: invalid boolean env and settings values fail-closed", async (t) => {
  const h = makeHarness(t, {
    ADMIN_TOKEN, REGISTRATION_ENABLED: "flase", MODELS_ENABLED: "yes",
  });
  const cfg = await h.call("GET", "/auth/config", { ip: "7.7.8.1" });
  assert.equal(cfg.json.registration_enabled, false);
  assert.equal(cfg.json.models_enabled, false);
  const bad = await h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values: { registration_enabled: "false" } },
  });
  assert.equal(bad.status, 400);
});

test("settings read failure without last-known: switches fail-closed", async (t) => {
  const h = makeHarness(t);
  // 保持 DB 对象身份（最后已知按绑定对象隔离），只让设置读失败。
  const realPrepare = h.env.DB.prepare;
  h.env.DB.prepare = (sql) => {
    if (sql.includes("FROM admin_settings")) {
      return {
        bind() { return this; },
        async all() { throw new Error("d1 unavailable"); },
        async first() { throw new Error("d1 unavailable"); },
        async run() { throw new Error("d1 unavailable"); },
      };
    }
    return realPrepare(sql);
  };
  const cfg = await h.call("GET", "/auth/config", { ip: "7.7.9.1" });
  assert.equal(cfg.json.registration_enabled, false);
  assert.equal(cfg.json.models_enabled, false);
  assert.equal(cfg.json.chat_enabled, false);
  const health = await h.call("GET", "/health");
  assert.equal(health.json.configured.admin_settings_degraded, true);
  assert.equal(health.status, 503);
});

test("admin: deleting disabled account leaves tombstone, re-register blocked", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  await h.seedAccount({ id: "bad", email: "bad@example.com", token: "huli_bad" });
  const act = (body) => h.call("POST", "/admin/api/users/bad/action", {
    token: ADMIN_TOKEN, body,
  });
  assert.equal((await act({ action: "disable" })).status, 200);
  assert.equal((await act({ action: "delete" })).status, 200);
  await h.call("POST", "/auth/email/request", {
    body: { email: "bad@example.com" }, ip: "7.7.10.1",
  });
  const relogin = await h.call("POST", "/auth/email/verify", {
    body: { email: "bad@example.com", code: h.lastMailCode() },
    ip: "7.7.10.1",
  });
  assert.equal(relogin.status, 403);
  assert.equal(relogin.json.error.code, "account_disabled");
});

test("admin: users search escapes LIKE wildcards; token cap enforced", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN, TOKEN_MAX_ACTIVE: "9999" });
  await h.seedAccount({ id: "pct", email: "a%b@example.com", token: "t1" });
  await h.seedAccount({ id: "plain", email: "axb@example.com", token: "t2" });
  const res = await h.call("GET", "/admin/api/users?q=%25", {
    token: ADMIN_TOKEN,
  });
  assert.equal(res.json.total, 1);
  assert.equal(res.json.users[0].id, "pct");
  const overview = await h.call("GET", "/admin/api/overview", {
    token: ADMIN_TOKEN,
  });
  assert.equal(overview.json.settings.effective.token_max_active, 20);
});

test("auto-migration DDL off by default: missing table stays fail-closed", async (t) => {
  const h = makeHarness(t, { ALLOW_AUTO_MIGRATION: "false" });
  h.exec("DROP TABLE chat_in_flight");
  const res = await h.call("GET", "/health");
  assert.equal(res.status, 503);
  assert.equal(res.json.migrations.ok, false);
  assert.equal(
    h.row("SELECT name FROM sqlite_master WHERE name = 'chat_in_flight'"),
    null,
  );
});

test("login: no LIMIT bind parameter (real D1 rejects it, local SQLite does not)", () => {
  const src = fs.readFileSync(path.join(here, "..", "src", "index.js"), "utf8");
  assert.ok(!/LIMIT\s+\?/.test(src), "LIMIT ? bind breaks login on real D1");
  assert.ok(!/OFFSET\s+\?/.test(src), "OFFSET ? bind breaks on real D1");
});

test("email verify: same request_id replay reissues token, code alone cannot replay", async (t) => {
  const h = makeHarness(t);
  await h.call("POST", "/auth/email/request", {
    body: { email: "replay@example.com" }, ip: "7.7.7.1",
  });
  const code = h.lastMailCode();
  const first = await h.call("POST", "/auth/email/verify", {
    body: { email: "replay@example.com", code, request_id: "req-replay-1234567890" },
    ip: "7.7.7.1",
  });
  assert.equal(first.status, 200);
  assert.ok(first.json.token);
  // 响应丢失后同 request_id 重试：重新签发新令牌，旧令牌被撤销。
  const replay = await h.call("POST", "/auth/email/verify", {
    body: { email: "replay@example.com", code, request_id: "req-replay-1234567890" },
    ip: "7.7.7.1",
  });
  assert.equal(replay.status, 200);
  assert.ok(replay.json.token);
  assert.notEqual(replay.json.token, first.json.token);
  const meOld = await h.call("GET", "/auth/me", { token: first.json.token });
  assert.equal(meOld.status, 401);
  const meNew = await h.call("GET", "/auth/me", { token: replay.json.token });
  assert.equal(meNew.status, 200);
  // 只有验证码、没有或换了 request_id：一律不能重放。
  const noId = await h.call("POST", "/auth/email/verify", {
    body: { email: "replay@example.com", code }, ip: "7.7.7.1",
  });
  assert.equal(noId.status, 400);
  const wrongId = await h.call("POST", "/auth/email/verify", {
    body: { email: "replay@example.com", code, request_id: "req-other-1234567890" },
    ip: "7.7.7.1",
  });
  assert.equal(wrongId.status, 400);
});

// ================= 05d76f38 网关/Gitee 报告回归 =================

const ADMIN_HASH_A =
  "pbkdf2-sha256$1000$MDEyMzQ1Njc4OWFiY2RlZg==$inGITOex53dGs1OkaBKy6WWfcnM1kFrU924QG8EEp6A=";
const ADMIN_HASH_B =
  "pbkdf2-sha256$1000$ZmVkY2JhOTg3NjU0MzIxMA==$Q08Bq6KfGjF2PyqSZ+BHpRMhB7Y4UGvv3glxE7h0kdI=";
const ADMIN_SESSION = "test-session-secret-0123456789abcdef";

test("P1-1/P2: legacy hash override residue fail-closed; hash rotation revokes sessions", async (t) => {
  // 旧名残留（哪怕新名已配新哈希）：密码登录拒绝、health 不放量。
  const legacy = makeHarness(t, {
    ADMIN_USERNAME: "huli",
    ADMIN_PASSWORD_HASH: ADMIN_HASH_A,
    ADMIN_PASSWORD_HASH_OVERRIDE: ADMIN_HASH_B,
    ADMIN_SESSION_SECRET: ADMIN_SESSION,
  });
  const blocked = await legacy.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "test-admin-password" },
    ip: "8.8.1.1",
  });
  assert.equal(blocked.status, 503);
  assert.equal(blocked.json.error.code, "admin_legacy_hash_present");
  const health = await legacy.call("GET", "/health");
  assert.equal(health.status, 503);
  assert.equal(
    health.json.configured.admin_password_hash_legacy_override, true,
  );

  // 只轮换哈希（会话 secret 不变）：旧会话立即作废。
  const h = makeHarness(t, {
    ADMIN_USERNAME: "huli",
    ADMIN_PASSWORD_HASH: ADMIN_HASH_A,
    ADMIN_SESSION_SECRET: ADMIN_SESSION,
  });
  const login = await h.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "test-admin-password" },
    ip: "8.8.1.2",
  });
  assert.equal(login.status, 200);
  const before = await h.call("GET", "/admin/api/overview", {
    token: login.json.session_token,
  });
  assert.equal(before.status, 200);
  h.env.ADMIN_PASSWORD_HASH = ADMIN_HASH_B;
  const after = await h.call("GET", "/admin/api/overview", {
    token: login.json.session_token,
  });
  assert.equal(after.status, 401);
});

test("P3: weak session secret / malformed hash / weak pepper fail-closed, no 500", async (t) => {
  const weakSession = makeHarness(t, {
    ADMIN_USERNAME: "huli",
    ADMIN_PASSWORD_HASH: ADMIN_HASH_A,
    ADMIN_SESSION_SECRET: "a".repeat(40),
  });
  const res1 = await weakSession.call("POST", "/admin/api/login", {
    body: { username: "huli", password: "test-admin-password" },
    ip: "8.8.2.1",
  });
  assert.equal(res1.status, 503);
  assert.equal(res1.json.error.code, "admin_session_not_configured");

  for (const badHash of [
    "pbkdf2-sha256$999999$MDEyMzQ1Njc4OWFiY2RlZg==$inGITOex53dGs1OkaBKy6WWfcnM1kFrU924QG8EEp6A=",
    "pbkdf2-sha256$1000$AAAA$inGITOex53dGs1OkaBKy6WWfcnM1kFrU924QG8EEp6A=",
    "not-a-hash",
  ]) {
    const h = makeHarness(t, {
      ADMIN_USERNAME: "huli",
      ADMIN_PASSWORD_HASH: badHash,
      ADMIN_SESSION_SECRET: ADMIN_SESSION,
    });
    const res = await h.call("POST", "/admin/api/login", {
      body: { username: "huli", password: "test-admin-password" },
      ip: "8.8.2.2",
    });
    assert.equal(res.status, 503, badHash);
  }

  const weakPepper = makeHarness(t, { EMAIL_CODE_PEPPER: "short" });
  const health = await weakPepper.call("GET", "/health");
  assert.equal(health.status, 503);
  assert.equal(health.json.configured.email_code_pepper, false);
  const biz = await weakPepper.call("POST", "/auth/email/request", {
    body: { email: "weak@example.com" }, ip: "8.8.2.3",
  });
  assert.equal(biz.status, 503);
});

test("P1-2: stock DB without consumed_request_hash, auto-migration off stays 503 until manual ALTER", async (t) => {
  const h = makeHarness(t, { ALLOW_AUTO_MIGRATION: "false" });
  h.exec("ALTER TABLE email_codes DROP COLUMN consumed_request_hash");
  const health = await h.call("GET", "/health");
  assert.equal(health.status, 503);
  assert.equal(health.json.migrations.ok, false);
  const biz = await h.call("POST", "/auth/email/request", {
    body: { email: "stock@example.com" }, ip: "8.8.3.1",
  });
  assert.equal(biz.status, 503);
  assert.equal(biz.json.error.code, "migration_required");
  // 未鉴权请求没有触发 DDL 自愈补列。
  const cols = h.rows("PRAGMA table_info(email_codes)").map((r) => r.name);
  assert.ok(!cols.includes("consumed_request_hash"));
  // 手动 ALTER 后恢复（换 DB 包装对象绕过 1 秒未就绪缓存）。
  h.exec("ALTER TABLE email_codes ADD COLUMN consumed_request_hash TEXT");
  h.env.DB = { ...h.db };
  const recovered = await h.call("GET", "/health");
  assert.equal(recovered.status, 200);
  assert.equal(recovered.json.ok, true);
});

test("P2 switches: corrupt stored values and missing table fail-closed; last-known TTL", async (t) => {
  const corrupt = makeHarness(t, { ADMIN_TOKEN });
  corrupt.exec(
    `INSERT INTO admin_settings (key, value, updated_at) VALUES
       ('registration_enabled', 'yes', 1), ('allowed_models', '*', 1)`,
  );
  const cfg = await corrupt.call("GET", "/auth/config", { ip: "8.8.4.1" });
  assert.equal(cfg.json.registration_enabled, false);
  assert.equal(cfg.json.models_enabled, false);
  assert.equal(cfg.json.allowed_model_count, 0);
  const health = await corrupt.call("GET", "/health");
  assert.equal(health.status, 503);
  assert.equal(health.json.configured.admin_settings_degraded, true);
  assert.ok(
    health.json.configured.admin_settings_invalid_keys
      .includes("registration_enabled"),
  );

  const missing = makeHarness(t, { ALLOW_AUTO_MIGRATION: "false" });
  missing.exec("DROP TABLE admin_settings");
  const cfg2 = await missing.call("GET", "/auth/config", { ip: "8.8.4.2" });
  assert.equal(cfg2.json.registration_enabled, false);
  assert.equal(cfg2.json.models_enabled, false);
  assert.equal(cfg2.json.chat_enabled, false);
  const health2 = await missing.call("GET", "/health");
  assert.equal(health2.status, 503);
  assert.equal(health2.json.configured.admin_settings_ready, false);

  // 最后已知 TTL：读失败 5 分钟内沿用，过期后开关关闭。
  const h = makeHarness(t);
  const open = await h.call("GET", "/auth/config", { ip: "8.8.4.3" });
  assert.equal(open.json.registration_enabled, true);
  const realPrepare = h.env.DB.prepare;
  h.env.DB.prepare = (sql) => {
    if (sql.includes("FROM admin_settings")) {
      return {
        bind() { return this; },
        async all() { throw new Error("d1 unavailable"); },
        async first() { throw new Error("d1 unavailable"); },
        async run() { throw new Error("d1 unavailable"); },
      };
    }
    return realPrepare(sql);
  };
  const realNow = Date.now;
  try {
    const base = realNow();
    // 越过 2 秒设置缓存、仍在 5 分钟最后已知 TTL 内：沿用最后已知。
    Date.now = () => base + 3_000;
    const soft = await h.call("GET", "/auth/config", { ip: "8.8.4.3" });
    assert.equal(soft.json.registration_enabled, true);
    Date.now = () => base + 6 * 60 * 1000;
    const expired = await h.call("GET", "/auth/config", { ip: "8.8.4.3" });
    assert.equal(expired.json.registration_enabled, false);
    assert.equal(expired.json.models_enabled, false);
  } finally {
    Date.now = realNow;
    h.env.DB.prepare = realPrepare;
  }
});

test("P2 audit: PII reads and probes audited; audit failure rolls back settings", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  await h.seedAccount({ id: "pii", email: "pii@example.com", token: "huli_pii" });
  assert.equal((await h.call("GET", "/admin/api/overview", {
    token: ADMIN_TOKEN,
  })).status, 200);
  assert.equal((await h.call("GET", "/admin/api/users", {
    token: ADMIN_TOKEN,
  })).status, 200);
  assert.equal((await h.call("GET", "/admin/api/users/pii", {
    token: ADMIN_TOKEN,
  })).status, 200);
  const piiRows = h.rows(
    "SELECT actor, target FROM admin_audit WHERE action = 'admin.pii_read'",
  );
  assert.equal(piiRows.length, 3);
  assert.ok(piiRows.some((r) => r.target === "pii"));

  const probe = await h.call("GET", "/admin/api/overview", {
    token: "forged-token", ip: "8.8.5.9",
  });
  assert.equal(probe.status, 401);
  assert.ok(h.row(
    "SELECT id FROM admin_audit WHERE action = 'admin.auth_failed'",
  ));

  // 审计写入失败：设置变更整批回滚，不静默无审计生效。
  h.exec(
    `CREATE TRIGGER fail_audit BEFORE INSERT ON admin_audit
     BEGIN SELECT RAISE(ABORT, 'audit down'); END`,
  );
  const put = await h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values: { daily_request_limit: 7 } },
  });
  assert.equal(put.status, 503);
  assert.equal(put.json.error.code, "audit_unavailable");
  assert.equal(
    h.row("SELECT value FROM admin_settings WHERE key = 'daily_request_limit'"),
    null,
  );
  h.exec("DROP TRIGGER fail_audit");
});

test("P2 audit: admin login rate limit (429) audited", async (t) => {
  const h = makeHarness(t, {
    ADMIN_USERNAME: "huli",
    ADMIN_PASSWORD_HASH: ADMIN_HASH_A,
    ADMIN_SESSION_SECRET: ADMIN_SESSION,
  });
  let last;
  for (let i = 0; i < 11; i += 1) {
    last = await h.call("POST", "/admin/api/login", {
      body: { username: "huli", password: "wrong" }, ip: "8.8.6.1",
    });
  }
  assert.equal(last.status, 429);
  assert.ok(h.row(
    "SELECT id FROM admin_audit WHERE action = 'admin.login_rate_limited'",
  ));
});

test("P2/P3 sync: degraded blocks sync, CAS protects admin save, GET sync attribution", async (t) => {
  const h = makeHarness(t, { ADMIN_TOKEN });
  const put = (values) => h.call("PUT", "/admin/api/settings", {
    token: ADMIN_TOKEN, body: { values },
  });
  assert.equal((await put({ model_auto_sync_enabled: true })).status, 200);

  // GET 模型页触发同步：审计归因管理员 + trigger 标明页面。
  h.state.upstreamModels = ["test-model", "new-model"];
  const models = await h.call("GET", "/admin/api/models", {
    token: ADMIN_TOKEN,
  });
  assert.equal(models.status, 200);
  const syncAudit = h.row(
    `SELECT actor, detail FROM admin_audit
      WHERE action = 'models.auto_sync' ORDER BY created_at DESC LIMIT 1`,
  );
  assert.equal(syncAudit.actor, "admin_token");
  assert.match(syncAudit.detail, /admin_models_page/);

  // 设置 degraded（存量值损坏）：同步拒绝，白名单不变。
  h.exec(
    `INSERT INTO admin_settings (key, value, updated_at)
     VALUES ('daily_request_limit', 'x', 1)
     ON CONFLICT(key) DO UPDATE SET value = 'x'`,
  );
  const degradedSync = await h.call("POST", "/admin/api/models/sync", {
    token: ADMIN_TOKEN, body: {},
  });
  assert.equal(degradedSync.status, 503);
  assert.equal(degradedSync.json.error.code, "admin_settings_unavailable");
  h.exec("DELETE FROM admin_settings WHERE key = 'daily_request_limit'");

  // CAS：同步写入瞬间管理员已改白名单，同步冲突放弃不覆盖。
  const realDb = h.env.DB;
  h.env.DB = {
    prepare(sql) {
      const stmt = realDb.prepare(sql);
      if (sql.includes("UPDATE admin_settings SET value")) {
        return {
          bind: (...args) => ({
            async run() {
              h.exec(
                `UPDATE admin_settings SET value = 'admin-choice',
                        updated_at = updated_at + 1
                  WHERE key = 'allowed_models'`,
              );
              return stmt.bind(...args).run();
            },
          }),
        };
      }
      return stmt;
    },
    batch: (statements) => realDb.batch(statements),
  };
  const conflict = await h.call("POST", "/admin/api/models/sync", {
    token: ADMIN_TOKEN, body: {},
  });
  assert.equal(conflict.status, 409);
  assert.equal(conflict.json.error.code, "model_sync_conflict");
  assert.equal(
    h.row("SELECT value FROM admin_settings WHERE key = 'allowed_models'")
      .value,
    "admin-choice",
  );
});

test("P3: http entry rejected; quota 429 carries reset header", async (t) => {
  const h = makeHarness(t);
  const httpRes = await worker.fetch(
    new Request("http://gateway.test/health"), h.env, { waitUntil() {} },
  );
  assert.equal(httpRes.status, 400);
  assert.equal((await httpRes.json()).error.code, "https_required");

  await h.seedAccount({ id: "quota", email: "q@example.com", token: "huli_q" });
  h.exec(
    `INSERT INTO usage_daily (account_id, day, count, tokens, updated_at)
     VALUES ('quota', ?, 500, 0, ?)`,
    beijingDay(), Date.now(),
  );
  const chat = await worker.fetch(
    new Request("https://gateway.test/v1/chat/completions", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: "Bearer huli_q",
      },
      body: JSON.stringify({
        model: "test-model",
        messages: [{ role: "user", content: "hi" }],
      }),
    }),
    h.env,
    { waitUntil() {} },
  );
  assert.equal(chat.status, 429);
  assert.ok(chat.headers.get("Retry-After"));
  assert.ok(chat.headers.get("X-Quota-Reset-At"));
  assert.equal((await chat.json()).error.code, "daily_quota_exceeded");
});
