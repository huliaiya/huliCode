import test from "node:test";
import assert from "node:assert/strict";
import worker from "../src/worker.js";

test("health reports token configured without leaking it", async () => {
  const res = await worker.fetch(new Request("https://aiapi.huliaiya.icu/health"), { FREE_GATEWAY_TOKEN: "x" });
  const body = await res.json();
  assert.equal(body.ok, true);
  assert.equal(body.tokenConfigured, true);
  assert.equal(JSON.stringify(body).includes('"x"'), false);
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
