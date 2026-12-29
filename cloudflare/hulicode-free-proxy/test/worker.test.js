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
