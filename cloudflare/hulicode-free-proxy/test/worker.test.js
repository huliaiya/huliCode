import test from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.js";

test("health only reports ok without internal state", async () => {
  const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/health?probe=1"), { FREE_GATEWAY_TOKEN: "x" });
  const body = await res.json();
  assert.deepEqual(body, { ok: true });
  assert.equal("tokenConfigured" in body, false);
});

test("rejects other models before upstream", async () => {
  const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/chat/completions", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ model: "other", messages: [] }),
  }), { FREE_GATEWAY_TOKEN: "x" });
  assert.equal(res.status, 403);
});

test("missing token is 503 not upstream 401", async () => {
  const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/models"), {});
  assert.equal(res.status, 503);
});

/** 把全局 fetch 换成记录回源请求的假源站，测完恢复。 */
async function withUpstream(handler, run) {
  const original = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, init) => {
    // 免费通道传 (url, init)，付费透传传克隆的 Request，统一成同形状断言。
    const call = url instanceof Request
      ? { url: url.url, init: { method: url.method, headers: url.headers }, request: url }
      : { url: String(url), init };
    calls.push(call);
    return handler(call);
  };
  try {
    await run(calls);
  } finally {
    globalThis.fetch = original;
  }
}

test("paid key models passthrough keeps client key and returns all models", async () => {
  await withUpstream(
    () => Response.json({ data: [{ id: "huli-free" }, { id: "paid-model-a" }, { id: "paid-model-b" }] }),
    async (calls) => {
      // 即使免费令牌没配置，付费透传也不受影响。
      const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/models", {
        headers: { Authorization: "Bearer paid-key", Cookie: "session=secret" },
      }), {});
      assert.equal(res.status, 200);
      const body = await res.json();
      assert.deepEqual(body.data.map((m) => m.id), ["huli-free", "paid-model-a", "paid-model-b"]);
      assert.equal(calls.length, 1);
      assert.equal(calls[0].url, "https://aiapi.huliaiya.icu/v1/models");
      assert.equal(new Headers(calls[0].init.headers).get("Authorization"), "Bearer paid-key");
      assert.equal(new Headers(calls[0].init.headers).get("Cookie"), null);
    },
  );
});

test("paid key chat passthrough allows other models without free token injection", async () => {
  await withUpstream(
    () => Response.json({ choices: [] }),
    async (calls) => {
      const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/chat/completions", {
        method: "POST",
        headers: { "Content-Type": "application/json", Authorization: "Bearer paid-key" },
        body: JSON.stringify({ model: "paid-model-a", messages: [] }),
      }), { FREE_GATEWAY_TOKEN: "free-token" });
      assert.equal(res.status, 200);
      assert.equal(calls.length, 1);
      assert.equal(new Headers(calls[0].init.headers).get("Authorization"), "Bearer paid-key");
      const sentBody = await calls[0].request.clone().text();
      assert.equal(JSON.parse(sentBody).model, "paid-model-a");
    },
  );
});

test("empty bearer still uses free channel model lock", async () => {
  const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/chat/completions", {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: "Bearer " },
    body: JSON.stringify({ model: "other", messages: [] }),
  }), { FREE_GATEWAY_TOKEN: "x" });
  assert.equal(res.status, 403);
});

test("keyless models injects free token upstream", async () => {
  await withUpstream(
    () => Response.json({ data: [{ id: "huli-free" }] }),
    async (calls) => {
      const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/models"), {
        FREE_GATEWAY_TOKEN: "free-token",
      });
      assert.equal(res.status, 200);
      assert.equal(calls.length, 1);
      assert.equal(new Headers(calls[0].init.headers).get("Authorization"), "Bearer free-token");
    },
  );
});

/** 免费请求带独立 IP，避免内存计数在用例之间串扰。 */
function freeChat(ip, payload, env = {}) {
  return worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/chat/completions?key=should-not-forward", {
    method: "POST",
    headers: { "Content-Type": "application/json", "cf-connecting-ip": ip },
    body: JSON.stringify(payload),
  }), { FREE_GATEWAY_TOKEN: "free-token", ...env });
}

test("paid key outside endpoint whitelist is 403 before upstream", async () => {
  await withUpstream(
    () => Response.json({}),
    async (calls) => {
      const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/files", {
        headers: { Authorization: "Bearer paid-key" },
      }), {});
      assert.equal(res.status, 403);
      assert.equal(calls.length, 0);
    },
  );
});

test("x-goog-api-key counts as paid credential and query is stripped", async () => {
  await withUpstream(
    () => Response.json({ data: [] }),
    async (calls) => {
      const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/models?key=leak", {
        headers: { "x-goog-api-key": "paid-key" },
      }), {});
      assert.equal(res.status, 200);
      assert.equal(calls.length, 1);
      assert.equal(calls[0].url, "https://aiapi.huliaiya.icu/v1/models");
      assert.equal(new Headers(calls[0].init.headers).get("x-goog-api-key"), "paid-key");
    },
  );
});

test("free channel strips query and caps max_tokens and n", async () => {
  await withUpstream(
    () => Response.json({ choices: [] }),
    async (calls) => {
      const res = await freeChat("203.0.113.10", {
        model: "huli-free",
        messages: [],
        max_tokens: 99999999,
        max_completion_tokens: 99999999,
        n: 8,
      });
      assert.equal(res.status, 200);
      assert.equal(calls.length, 1);
      assert.equal(calls[0].url, "https://aiapi.huliaiya.icu/v1/chat/completions");
      const sent = JSON.parse(calls[0].init.body);
      assert.equal(sent.max_tokens, 640000);
      assert.equal(sent.max_completion_tokens, 640000);
      assert.equal(sent.n, 1);
    },
  );
});

test("free channel rejects more than 128 tools", async () => {
  const res = await freeChat("203.0.113.11", {
    model: "huli-free",
    messages: [],
    tools: Array.from({ length: 129 }, () => ({ type: "function" })),
  });
  assert.equal(res.status, 400);
});

test("free channel rejects body over 8MB", async () => {
  const res = await freeChat("203.0.113.12", {
    model: "huli-free",
    messages: [{ role: "user", content: "a".repeat(8 * 1024 * 1024) }],
  });
  assert.equal(res.status, 413);
});

test("free per-minute limit returns 429 with Retry-After", async () => {
  await withUpstream(
    () => Response.json({ data: [{ id: "huli-free" }] }),
    async (calls) => {
      const env = { FREE_GATEWAY_TOKEN: "free-token", FREE_PER_MINUTE_LIMIT: "2" };
      const make = () => worker.fetch(new Request("https://aiapi.huliaiya.icu/v1/models", {
        headers: { "cf-connecting-ip": "203.0.113.13" },
      }), env);
      assert.equal((await make()).status, 200);
      assert.equal((await make()).status, 200);
      const limited = await make();
      assert.equal(limited.status, 429);
      assert.ok(Number(limited.headers.get("Retry-After")) >= 1);
      assert.equal(calls.length, 2);
    },
  );
});

test("free daily limit per IP returns 429 after quota", async () => {
  await withUpstream(
    () => Response.json({ choices: [] }),
    async (calls) => {
      const env = { FREE_PER_MINUTE_LIMIT: "100", FREE_DAILY_LIMIT: "1", FREE_GLOBAL_DAILY_LIMIT: "100000" };
      const payload = { model: "huli-free", messages: [] };
      assert.equal((await freeChat("203.0.113.14", payload, env)).status, 200);
      assert.equal((await freeChat("203.0.113.14", payload, env)).status, 429);
      assert.equal(calls.length, 1);
    },
  );
});

test("KV binding is used for free counters when present", async () => {
  const store = new Map();
  const kv = {
    async get(key) { return store.get(key) ?? null; },
    async put(key, value) { store.set(key, value); },
  };
  await withUpstream(
    () => Response.json({ choices: [] }),
    async () => {
      const env = {
        FREE_RATE_LIMIT_KV: kv,
        FREE_PER_MINUTE_LIMIT: "100",
        FREE_DAILY_LIMIT: "1",
        FREE_GLOBAL_DAILY_LIMIT: "100000",
      };
      const payload = { model: "huli-free", messages: [] };
      assert.equal((await freeChat("203.0.113.15", payload, env)).status, 200);
      assert.equal((await freeChat("203.0.113.15", payload, env)).status, 429);
      // 计数键里不出现 IP 原文。
      for (const key of store.keys()) assert.equal(key.includes("203.0.113.15"), false);
    },
  );
});

test("D1 binding counts atomically and enforces global daily limit", async () => {
  const rows = new Map();
  const db = {
    prepare(sql) {
      return {
        bind(...args) { this.args = args; return this; },
        async run() { return {}; },
        async first() {
          const [bucket] = this.args;
          const count = (rows.get(bucket) || 0) + 1;
          rows.set(bucket, count);
          return { count };
        },
      };
    },
  };
  await withUpstream(
    () => Response.json({ choices: [] }),
    async (calls) => {
      const env = {
        FREE_RATE_LIMIT_DB: db,
        FREE_PER_MINUTE_LIMIT: "100",
        FREE_DAILY_LIMIT: "100",
        FREE_GLOBAL_DAILY_LIMIT: "1",
      };
      const payload = { model: "huli-free", messages: [] };
      assert.equal((await freeChat("203.0.113.16", payload, env)).status, 200);
      // 换一个 IP 仍被全局日上限挡住。
      assert.equal((await freeChat("203.0.113.17", payload, env)).status, 429);
      assert.equal(calls.length, 1);
    },
  );
});
