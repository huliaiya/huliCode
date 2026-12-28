# AI Vendors & Models

HuliCode does not provide models itself — you need to connect at least one model service before you can start chatting. This page covers how to set it up.

The entry point is "Settings → AI Config → AI Vendors".

## Adding a Vendor

Tap + at the top-right to open the add sheet. The first entry is **Huli Public Site**, followed by **Custom Vendor**; it offers search by name, model or tag (the Huli Public Site and Custom entries are filtered too) and 24 presets in total (23 grouped vendors plus Huli Public Site at the top) (**Domestic**: DeepSeek, Zhipu GLM, Doubao, Qwen, Kimi, MiniMax, SiliconFlow, StepFun, Baichuan; **International**: OpenAI, Anthropic, Gemini, xAI, Mistral, Cohere, Groq, NVIDIA NIM, Cloudflare Workers AI, Together, Fireworks; **Local**: Ollama `http://localhost:11434/v1/`, LM Studio `http://localhost:1234/v1`, no API Key needed; **Aggregators**: OpenRouter. **Huli Public Site** is not in a group and stays pinned at the top of the sheet, keeping the "Get Key" and "Fixed daily quota" tags). Each preset shows its official "Get Key" link and tags. 01.AI's open platform shut down on 2026-09-03 and is no longer listed. Picking a preset pre-fills the name, upstream format (OpenAI), Base URL and recommended models, and adapts the thinking parameters for that vendor; everything stays editable. To get a Huli Public Site API key, join the HuliCode QQ group (group number: 992913382); see [Free Vendor](/en/guide/free-providers).

For custom setup, these fields are required:

- **Upstream Format**: grouped into Common protocols (OpenAI Chat Completions, OpenAI Responses, Anthropic Messages, Gemini generateContent), Domestic vendors and International vendors. Vendor entries only handle vendor-specific thinking switches, reasoning_content, cache fields and rate-limit errors; selecting one auto-fills its default Base URL, still editable. For third-party relays, choose OpenAI Chat Completions.
- **API Key**: your key, like `sk-xxx`. Extra spaces or newlines around it are cleaned automatically on save.
- **Base URL**: API root address; including or omitting the trailing `/v1` is handled correctly. Leave it empty to use the official address for the upstream format. Enable **Full URL** when the service requires the exact URL.
- **Name**: a recognizable name for this config, e.g. "My relay". The list auto-matches a brand icon by name (enter DeepSeek and you get DeepSeek's icon).

You can switch presets or go back to Custom any time from **Vendor Preset** under Basic Info on the edit page; saved vendors are never rewritten automatically.

::: warning Plaintext http endpoints
Plaintext `http://` is only allowed for loopback and LAN/private addresses (e.g. `localhost`, `192.168.1.24:3000`, `10.x`, `172.16-31.x`, Tailscale `100.x`, `.local` / `.home.arpa` names); public addresses must use https, and a public http Base URL is rejected with a prompt to switch to https. Naming-convention suffixes such as `.lan`, `.corp`, `.internal`, and `.intranet` do not qualify for plaintext — use a private IP, a `.local` / `.home.arpa` name, or https for such hosts. LAN plaintext is unencrypted, so your API key and conversation are visible on the LAN; use it only on a trusted LAN. When a provider address redirects to a different host, authorization and custom headers are stripped instead of leaking to the new host.
:::

::: tip Local runtimes can skip the API key
If the vendor name or ID contains `ollama` or `lm studio` (`lmstudio` / `lm-studio` also match), or the Base URL uses port `11434` (Ollama default) or `1234` (LM Studio default), the API Key can be left empty and requests are sent without an Authorization header. A bare loopback URL alone does not grant keyless mode — local test servers are treated like any other vendor.
:::

After setup, the vendor appears in the list. Preset vendors already come with recommended models; for a custom vendor, switch to the "Models" tab to fetch or add models, then head back to the home page and start chatting.

## Huli Public Site account sign-in

The top of Settings and Home has an account entry: **Sign in** when signed out, or your avatar, name/email and today's quota when signed in. Tapping it opens a dedicated account page where you choose GitHub or email-code sign-in; once signed in you can change your avatar (stored on this device), edit your name (saved on the server), link accounts, refresh quota or sign out there. The Huli Public Site card in the add-vendor sheet also has a **Sign in to Huli Public Site** entry below it (also available from the vendor preset sheet on the edit page), and all entries share the same sign-in state. The account entry and account page show GitHub and email link status (linked/not linked). Linking is bidirectional with two-step confirmation: email accounts can tap **Link GitHub** and complete the device-code flow, and GitHub accounts can tap **Link email** and enter an email code. Step one previews usage for the current and other accounts and the merged total; if another account exists, you choose which account to keep (when emails differ, the kept account email becomes the sign-in email; or cancel to keep the accounts separate), and only step-two confirmation merges them. After merging, today's usage (and any already recorded against tomorrow) is added together **without a cap**: any excess is kept, so the merged account may already be over today's limit and unable to send, or may consume tomorrow's quota. Tokens of the merged account are revoked, both sign-in methods share one account and quota, and profile/quota refresh immediately. Keeping the current account keeps this sign-in active; keeping the other account automatically saves the newly issued token. A link confirmation expires after 10 minutes and must be restarted if it lapses; if an email released by a merge is used to register a new account, the original account's today/tomorrow usage is seeded back into it, so releasing an email cannot reclaim quota. Ordinary GitHub or email sign-in never merges accounts automatically; if an email account already exists for the verified GitHub email, you are prompted after sign-in to use the linking flow. Unlinking/relinking is not offered. A locally uploaded avatar takes priority over the GitHub avatar, stored only on this device and removable. Once account sign-in is available, you can sign in either way:

- **GitHub**: tap **Sign in with GitHub**, then enter the code shown on the account page on the GitHub authorization page that opens in your browser. The flow continues automatically after you authorize.
- **Email code**: enter your email, tap **Send code**, then enter the code sent to your inbox (if the gateway has no mail service configured, it will ask you to use GitHub instead).

The daily quota is **500 requests / 5,000,000 tokens**; whichever runs out first limits further calls, resetting at midnight Beijing time (UTC+8 calendar day). The account page shows used / limit / remaining for both requests and tokens, plus the reset time.

On success, HuliCode fetches the available models and sets up the Huli Public Site vendor automatically (name, upstream format, Base URL, account token and model list, with the first model selected) — no manual key needed. If a Huli Public Site vendor already exists, it is updated instead of duplicated. Reopen the account page any time to see your account and today's quota (used / limit / remaining and reset time), or refresh the quota. **Sign out** revokes and clears the account token stored on this device but keeps the vendor config and model list; signing in again restores access. Sign-in state, the account token and the local avatar are never included in backups: the token is stripped even when "include secrets" is checked, and you must sign in again after restoring a backup.

The signed-in account page has a **Quota reset notifications** switch (off by default). When on, HuliCode sends a local notification when the daily request and token quota resets at midnight Beijing time (notification permission required; the channel can be turned off separately in system settings; an exact alarm fires it on time, falling back to a background task — possibly slightly delayed — if exact-alarm permission is off in system settings). The body shows today's request and token limits with thousands separators (the token part is omitted when the token limit is 0). Each day's reset notifies only once. If the device was off or asleep at midnight, opening the account page, refreshing the quota, or newly granting notification permission at any time that day delivers the most recent missed reset once; across multiple days only the most recent one is delivered. Tapping the notification opens the account page with today's quota. Signing in, opening the account page and refreshing the quota all reschedule from the server-provided reset time, and the schedule is restored after reboot or app update; turning the switch off, signing out, a revoked token, or deleting the Huli provider cancels it, and signing in again restores it per the switch.

If the account page says sign-in is not available yet, the gateway service has not been deployed. You can still use **Get Key** to get a key from the QQ group and add the vendor manually as before.

### Sign-in network resilience

Public Site sign-in and account requests use multiple entry points and routes, so one reset entry or route does not fail the sign-in outright:

- **Entry points**: `workers.dev` (`https://huli-gateway.huli-1ec.workers.dev`) is the primary entry, with the custom domain `https://gateway.huliaiya.icu` as fallback; the two rotate.
- **Routes**: each entry tries, in turn, the configured proxy, configured proxy IPv4-only, direct IPv4-only, and direct — up to 8 attempts across routes. When a proxy is configured, only proxy routes are used; the app never silently falls back to a direct connection that would expose your source IP. Non-idempotent requests (sign-in, sending/verifying codes, linking) only switch routes when the request definitely was not sent (DNS/connect/handshake failure); if it may have been processed but the response was lost, it is not resent automatically — retry manually as prompted. After GitHub authorization, token exchange prefers the route that just reached GitHub. Only transient network errors and 502/503/504 switch routes; business errors such as a wrong code or unconfigured mail service are reported directly without route switching. A custom gateway entry is used on its own and never combined with the official entries, so credentials are not sent cross-origin.
- **Send-code cooldown means already sent**: if tapping **Send code** again within 60 seconds returns a cooldown, it counts as sent — just enter the code already in your inbox instead of tapping repeatedly (max 3 sends per hour per email).
- **GitHub polling slows down**: if GitHub returns `slow_down` while waiting for authorization, the polling interval grows by 5 seconds each time and keeps waiting instead of failing; the flow continues automatically once you authorize.
- **Successful entry written to Base URL**: after sign-in, the gateway entry that actually succeeded is written into the Huli Public Site vendor's Base URL, and later model requests use that same entry; if it stops working after a network change, signing in again refreshes it.

## Managing the Vendor List

Each row shows the name, upstream format, model count and enabled status.

- Tap a row to open its edit page.
- **Swipe a row left** to reveal a red delete button.
- **Long-press and drag the name or upstream format area** to reorder; the order survives restart.

### Batch operations

The **Select** button at the top right (the check-square icon) lets you handle several vendors at once:

1. Tap **Select** to enter multi-select mode: a checkbox appears on the left of each row and tapping anywhere on the row toggles it.
2. An action bar appears on top with "N selected", **Enable / Disable / Delete**, and an **×** on the right to leave multi-select mode (the system back gesture does the same).
3. **Select All** picks every vendor in the list; tap again to deselect all.
4. **Delete** asks for confirmation first, then removes all selected vendors and leaves multi-select mode.

While in multi-select mode, drag-to-reorder is disabled and tapping a row only toggles selection — leave the mode to edit a vendor.

## Multi-Key Mode

::: tip Version note
Multi-key mode is available since 1.11.0.
:::

If you hold multiple keys for the same service, turn on **Multi-Key Mode** in the "Options" of the edit page. When rate-limited or out of quota, the next key is tried automatically. The single-key input hides once enabled, and keys are managed on the "Multi-Key Management" page (the key you had entered automatically becomes the first entry, nothing is lost).

The management page has three sections:

**Key list**: each key is a collapsible card — collapsed it shows the index and a masked preview, tap to expand. Expanded you can edit that key and set its **weight**. Swipe a card left to delete it; long-press the card header and drag to reorder (the order survives restart). The eye icon toggles plaintext/masked display per key.

Each key can also carry a **custom Base URL**. When set, requests made with that key go to that address only; leave it blank to use the provider's Base URL. This is useful when different keys live behind different relays or self-hosted proxies. Switching keys switches the address along with it, and image generation, model discovery, connectivity tests and the dashboard follow the current key's address.

**Scheduling weight**: each key carries its own weight, default `1`, max `1,000,000`; `≤ 0` keeps the key but excludes it from scheduling. Weight only affects the **round robin** strategy — a higher value means new sessions land on that key more often (smooth proportional distribution, e.g. `1:3` is roughly a one-to-three split).

**Pickup strategy**:

- `Sequential`: always use the first key, and only switch to the next when it becomes unavailable.
- `Round robin`: new sessions start from keys in turn, weighted by each key's weight, to spread quota consumption across keys.

To protect server-side prompt caching and keep a session consistent, **one key is kept within a single session** — no frequent switching that would invalidate the server cache.

**Failover**:

- `Switch threshold`: how many consecutive failures of the same key trigger a switch, default 2.
- `Cooldown`: how long a switched-away key waits before re-joining the candidate pool, default 5 minutes; can also be disabled.

Only errors that indicate **the key itself is the problem** count as failures — auth failure, insufficient permission, rate limiting, or exhausted balance/quota. Server 5xx, timeouts and network issues can't be fixed by switching keys, so they don't consume the failure count or wrongly put a healthy key into cooldown. When a switch actually happens, the error message ends with "Switched to key N/M, retry".

After an app restart, key selection returns to the first key and cooldown records are cleared.

## New Protocol Endpoints

The "Options" in the edit page lets you switch to a vendor's newer protocol:

- **Upstream format OpenAI**: optionally enable the "Responses API";
- **Upstream format Gemini**: optionally enable the "Interactions API".

Keep them off by default. Enable only when you've confirmed the official direct service or relay you're using supports the corresponding new protocol.

When OpenAI's Responses API is enabled, an additional **Responses WebSocket** option is available. It reuses one connection for a single Agent run and sends only new input on follow-up tool turns, which is intended for long tool-heavy runs. It is off by default and requires an upstream that supports Responses WebSocket. If continuation state is lost, HuliCode rebuilds the request from local conversation history. An unexpected disconnect after a request is sent is reported without automatically replaying that turn.

## Other Options

- **Maximum concurrent requests**: defaults to `0` (unlimited). Set a positive integer to queue requests after the vendor reaches that many in-flight AI requests. The chat shows a queue notice with an approximate number ahead; it returns to “Thinking” when a slot opens. Requests release their slot when completed or cancelled. Each vendor configuration has its own limit, shared by chats, vision, image generation, model fetching, and connection tests. A request waiting in retry backoff does not hold a slot, so queued requests can proceed; raising the limit mid-flight immediately releases queued requests, lowering it stops releasing up to the old limit, and requests assembled before the change cannot overwrite the new limit with their old snapshot. The deep-thinking judge does not consume a concurrency slot when it shares the main request's vendor, so a limit of 1 cannot deadlock it behind the main request until the judge times out. Remote vendor-preset updates only accept known presets passing host pinning; bad mirror data falls back to the bundled presets so the Huli Public Site card never disappears.

::: v-pre
- **Custom request headers**: append custom headers to all requests of this vendor, fully overriding same-named defaults (e.g. setting `User-Agent` replaces the default UA). Values support `{{SESSION_ID}}` (current session id) and `{{API_KEY}}` (the key actually used this time) placeholders, substituted before sending. Only needed when a relay gateway validates specific headers.
- **Custom dashboard script**: show a balance or usage card above the input box for this vendor. Scripts live in `~/.hulicode/scripts/`, support Python, Bash and Node, and can be tested with "Run Test" in the edit page.
- **Script arguments**: inject extra environment variable `HULICODE_KEY_<KEY>` into the dashboard script. Values support placeholders like `{{PROVIDER_API_KEY}}` (current key), `{{BASE_URL}}`, `{{MODEL}}`, substituted before the script runs.
:::

## Model Management

Switch to the "Models" tab of the edit page. The editor's bottom bar switches between "Config / Models"; on narrow screens the main bottom navigation hides automatically to avoid overlap and returns when you go back, while large-screen dual-pane layouts keep it visible.

**Fetch models**: tap "Fetch Models" to sync the available list from the server. Results are grouped by brand, collapsible and searchable. Each model shows capability tags: `Image` for image support, `Tools` for tool calls, `↑` followed by context length, `↓` followed by max output.

**Manual add**: relay model lists are sometimes incomplete — tap + and type the model name. In the edit dialog you can also customize:

- **Context window**: affects when automatic context compression kicks in.
- **Output window**: the max length of a single reply.
- **Pricing**: input / output / cache-read / cache-write tiers, in USD per million tokens, used for cost statistics.
- **Capability toggles**: image input, image output, tool calls, reasoning.
- **Reasoning levels**: tick the levels this model really accepts and whether thinking can be turned off. Leave empty to use the built-in capability table; filled values win (useful when a relay renamed the model).

Your values take priority; unfilled ones fall back to auto-detected results. If auto-detection can't match the model name, it retries after stripping common suffixes like `-thinking`, `-preview`, `-high`, and after normalizing channel prefixes such as `us.anthropic.`, `openrouter:` or `vendor/`. Short relay channel prefixes (e.g. `bai-deepseek-…`, `bu-glm-…`) are stripped one layer when the original name doesn't match; the stripped name is accepted only if it starts with a known model family and hits the catalog exactly, so compaction timing uses the model's real window instead of a default — if it still doesn't match, fill the window in manually.

**Thinking effort**: the lightning icon above the input box controls reasoning depth, and the label right of it always shows the level in effect (e.g. **High**; it reads **Off** when thinking is turned off, or the lowest level actually sent when the model can't be turned off). Tapping it opens a sheet with a **Thinking** switch at the top (only shown for models that can actually turn thinking off) and, below it, only the levels the model really supports — the provider default is tagged **Default**.

For OpenAI providers, the same sheet also has a manual **Fast** switch. It is independent of reasoning effort, off by default, and saved per session. Enabled requests use the Fast service tier with either Chat Completions or Responses; this may incur additional charges. OpenAI-compatible relays may ignore or reject the parameter.

- Pick a level above what the model supports and it clamps to the nearest lower level; the sheet states the outcome, e.g. **Effective: High**.
- For models that always think, the sheet says so and marks the level that will actually be sent.
- When the levels can't be detected (relay renamed the model, or a custom model), every level is listed with a "may not take effect" hint.

The choice is remembered and carried over when a new session uses this model. For the per-family support matrix and how to verify a setting really took effect, see [Reasoning modes](/en/advanced/reasoning-modes).

**Test**: every model row has a "Test" button that sends one real request to verify connectivity, with the result shown below the row.

**Reorder**: long-press and drag the model name area to reorder. Changes take effect immediately (the model picker and default model list both follow this order) and survive restart.

**Delete**: swipe a model row left to delete. If a deleted model is in use (the current vendor's selected model, the new-session default, the image recognition / generation / compression / title model, or a model bound to a historical session), related selections fall back to the default model automatically — no more requests go out with the deleted model.

## Cache and multi-key notes

- Anthropic cache breakpoints are on by default; turn them off if a third-party gateway strictly rejects unknown fields.
- OpenAI Chat prompt_cache_key is off by default.
- Multi-key: a configured status code switches to the next key immediately, with no failure threshold. Fetching models and connectivity tests use the first usable key endpoint.
- Model management: fetching removes models no longer on the server (can be disabled in Preferences); total context / input window / output window are independent, total context at least 1024 tokens; multi-select, batch test and batch delete are supported.
- Huli Public Site uses a fixed daily quota (500 requests / 5M tokens); no daily check-in is needed.
