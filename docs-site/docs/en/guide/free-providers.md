# Free Vendors

## Free Model (no sign-up)

"Free Model" (免费模型) is a free model preset built into HuliCode. The gateway exposes a single free model with a **1M context window and 640k output limit**, so **no sign-up, no sign-in, and no API key are required**.

It is **preinstalled out of the box — nothing to add**: the "免费模型" (Free Model) vendor is already in the list, so just pick it in the chat model switcher; no API key to fill in. The free-model card at the top of Home shows today's sent/remaining calls. The free model does not depend on an account, and Settings home has no sign-in card.

::: tip
Up to **1000 calls per day, subject to server-side rate limiting** (the server may limit earlier and its decision prevails; the in-app count — by generation requests actually sent, not tokens, with each chat retry, connectivity test, and image request sent counting once — is a local reference only), resetting at **midnight Asia/Shanghai time**. Once the local count is used up, the app blocks further requests without sending them — try again tomorrow or use your own vendor API key. Model availability and reply quality are not guaranteed, and the gateway may be temporarily unavailable during maintenance.
:::

The free entry defaults to a concurrency of 2, with excess requests queued; when the gateway rate-limits, the app will suggest waiting or using your own key.

The server proxy enforces anti-abuse rate limits (counting only keyless free generation requests; paid requests with your own key are not counted): 20 per minute and 1000 per day per IP (Asia/Shanghai), plus a global cap of 20000 per day, returning 429 when exceeded; `max_tokens` is clamped to 640k, each request generates a single completion, and tool count and request-body size are capped too. Counts are stored precisely in D1, so people sharing one egress IP share that IP quota — wait and retry, or use your own key.

## Dual channel on the same gateway (SVIP and other paid keys)

Entering a paid API key (e.g. SVIP) on the same gateway address (`aiapi.huliaiya.icu`) switches that entry to the **paid channel** with more models:

- **Empty key = free**: pinned free model, up to 1000/day subject to server-side rate limiting (in-app count is a local reference only), concurrency 2.
- **Key entered = paid**: the key, multiple keys, multiple models and auth headers are all kept; the editor shows a plain note ("Key entered: paid channel, more models available") instead of a red warning; model fetching, connectivity tests and chat all send the key as-is so paid models can be selected and called; no free quota counting, no free concurrency slot, no 1000/day limit.
- **Paid and free coexist**: a paid entry never suppresses the built-in free entry — both stay in the list; entering a paid key into the built-in free entry forks it into a separate paid entry on save (the free entry stays), and app updates never clear a saved paid key, so it never needs re-entering; clearing the paid entry's key still leaves the free model usable. Paid keys travel only in encrypted backups that include secrets.

Do not change the free entry's base URL or model — empty-key access no longer applies after such changes. See the [Terms](/en/terms) for fair use.

Keyless access is provided by a server-side proxy that injects the token (`cloudflare/hulicode-free-proxy`); the shared token is never shipped in the app. Without the proxy deployed, the gateway returns 401. Whether the live Worker is deployed and its secret/D1/routes are in place must be verified via `/health` and the Cloudflare console; the repository cannot confirm live state, so do not treat repo configuration as deployed. The proxy splits by credential: keyless requests get the free token injected and stay locked to the free model, while requests carrying your own paid key (e.g. SVIP) pass through to the gateway as-is, so model fetching returns every model that key can use.

::: warning Paid key upgrade notice
Paid aiapi keys that were already cleared by v1.22.3-rc.24/rc.25 (database migrations 73/74) **cannot be recovered by later versions**; please re-enter the paid key in provider settings. Devices that have not yet upgraded to those versions snapshot and restore paid entries automatically during upgrade (including attached fields such as script/proxy settings on keyless rows); if the snapshot fails or the database version cannot be read, the app blocks opening with your data untouched and retries on next launch — it never runs the migration without a snapshot and clears paid keys.
:::

Anti-abuse note: besides per-IP limits, the server applies subnet (IPv4 /24, IPv6 /64) minute/daily limits and a global per-minute cap; users behind one egress share quota. Upstream failures (5xx/timeout) do not consume the daily quota. The unauthenticated free channel can still be saturated by many IPs, in which case it is temporarily rate-limited; using your own key is unaffected.
