# Free Vendors

## Free Model (no sign-up)

"Free Model" (免费模型) is a free model preset built into HuliCode. The gateway exposes a single free model with a **1M context window and 640k output limit**, so **no sign-up, no sign-in, and no API key are required**.

It is **preinstalled out of the box — nothing to add**: the "免费模型" (Free Model) vendor is already in the list, so just pick it in the chat model switcher; no API key to fill in. The free-model card at the top of Home shows today's sent/remaining calls. The sign-in entry in Settings currently shows "Not yet available", unrelated to the free quota: the free model does not depend on an account.

::: tip
Up to **1000 calls per day** is a **hard limit enforced by the app** (counted by generation requests actually sent, not tokens; each chat retry, connectivity test, and image request sent counts once), resetting at **midnight Asia/Shanghai time**. Once today's allowance is used up, the app blocks further requests without sending them — try again tomorrow or use your own vendor API key. Server rate limits may still trigger earlier. Model availability and reply quality are not guaranteed, and the gateway may be temporarily unavailable during maintenance.
:::

The free entry defaults to a concurrency of 2, with excess requests queued; when the gateway rate-limits, the app will suggest waiting or using your own key. The same gateway address also accepts a paid API key (e.g. SVIP) for the paid channel with more models: entering a key means paid (no free daily limit or concurrency cap), clearing it returns to the free model. Do not change the free entry's base URL or model — empty-key access no longer applies after such changes. See the [Terms](/en/terms) for fair use.

Keyless access is provided by a server-side proxy that injects the token (`cloudflare/hulicode-free-proxy`); the shared token is never shipped in the app. Without the proxy deployed, the gateway returns 401.
