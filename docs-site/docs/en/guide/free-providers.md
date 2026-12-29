# Free Vendors

## Free Model (no sign-up)

"Free Model" (免费模型) is a free model preset built into HuliCode. The gateway exposes a single free model with a **1M context window and 640k output limit**, so **no sign-up, no sign-in, and no API key are required**.

It is **preinstalled out of the box — nothing to add**: the "免费模型" (Free Model) vendor is already in the list, so just pick it in the chat model switcher; no API key to fill in. The free-model card at the top of Home shows today's sent/remaining calls. The free model does not depend on an account, and Settings home has no sign-in card.

::: tip
Up to **1000 calls per day** is a **hard limit enforced by the app** (counted by generation requests actually sent, not tokens; each chat retry, connectivity test, and image request sent counts once), resetting at **midnight Asia/Shanghai time**. Once today's allowance is used up, the app blocks further requests without sending them — try again tomorrow or use your own vendor API key. Server rate limits may still trigger earlier. Model availability and reply quality are not guaranteed, and the gateway may be temporarily unavailable during maintenance.
:::

The free entry defaults to a concurrency of 2, with excess requests queued; when the gateway rate-limits, the app will suggest waiting or using your own key.

## Dual channel on the same gateway (SVIP and other paid keys)

Entering a paid API key (e.g. SVIP) on the same gateway address (`aiapi.huliaiya.icu`) switches that entry to the **paid channel** with more models:

- **Empty key = free**: pinned free model, 1000/day hard limit, concurrency 2 — unchanged.
- **Key entered = paid**: the key, multiple keys, multiple models and auth headers are all kept; the editor shows a plain note ("Key entered: paid channel, more models available") instead of a red warning; model fetching, connectivity tests and chat all send the key as-is so paid models can be selected and called; no free quota counting, no free concurrency slot, no 1000/day limit.
- **Paid and free coexist**: a paid entry never suppresses the built-in free entry — both stay in the list; clearing the paid entry's key still leaves the free model usable. Paid keys travel only in encrypted backups that include secrets.

Do not change the free entry's base URL or model — empty-key access no longer applies after such changes. See the [Terms](/en/terms) for fair use.

Keyless access is provided by a server-side proxy that injects the token (`cloudflare/hulicode-free-proxy`); the shared token is never shipped in the app. Without the proxy deployed, the gateway returns 401. The proxy splits by credential: keyless requests get the free token injected and stay locked to the free model, while requests carrying your own paid key (e.g. SVIP) pass through to the gateway as-is, so model fetching returns every model that key can use.
