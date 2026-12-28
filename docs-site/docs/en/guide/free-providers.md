# Free Vendor

## Huli Public Station

Huli Public Station is HuliCode's free model service, built in as an AI vendor preset pinned at the top of the add-vendor sheet (above Custom Vendor).

### Account sign-in (recommended, no key to enter)

Sign-in entries sit at the top of Settings, at the top of Home, and below the Huli Public Station card in the add-vendor sheet; all share the same state. Tap **Sign in** to open the account page and choose either:

- **GitHub**: enter the code shown on the account page on the GitHub authorization page that opens in your browser; the flow continues automatically; if the network hiccups while exchanging the public-site token, the authorization result is kept and retried automatically without re-entering the code (same when binding GitHub). Your GitHub avatar is shown by default.
- **Email code**: enter your email, tap **Send code**, then enter the code from your inbox. You can upload a local avatar, which takes priority over the GitHub avatar and is stored only on this device.

On success, available models are fetched and the Huli Public Station vendor is configured automatically — no manual key needed. Sign-in uses multi-entry, multi-route resilience: `workers.dev` as the primary entry and `gateway.huliaiya.icu` as fallback, up to 8 attempts (with a proxy configured only proxy routes are used, never a silent direct fallback; non-idempotent requests only auto-switch routes when definitely not sent); a send-code cooldown means the code was already sent — enter the code in your inbox instead of tapping send repeatedly. Signing out clears the token on this device but keeps the vendor config; sign-in state, token and local avatar are never included in backups, so sign in again after restoring one. See [AI Vendors & Models](/en/guide/providers#huli-public-site-account-sign-in) for details.

### Daily quota and reset notifications

- Daily quota: **500 requests / 5,000,000 tokens**; whichever runs out first limits further calls, resetting at midnight Beijing time (UTC+8 calendar day).
- The account page shows used / limit / remaining for requests and tokens plus the reset time, and can be refreshed manually there (where you can also edit your avatar and name).
- **Quota reset notifications** are off by default; when on, a local notification fires when the quota resets (midnight Beijing time, via an exact alarm with a background-task fallback), once per day. If midnight was missed, opening the account page, refreshing quota, or newly granting notification permission at any time that day delivers the most recent reset once (across multiple days, only the most recent one). Tapping the notification opens the account page with today's quota; signing out, a revoked token, or deleting the Huli provider stops further notifications.

### Linking and merging accounts

The account page shows GitHub and email link status. Email accounts can link GitHub and GitHub accounts can link email, both with two-step confirmation: first preview usage for both accounts and the merged total, choose which account to keep if one already exists (or cancel to keep them separate), then confirm to merge. After merging, today's usage (and any already recorded against tomorrow) is added together **without a cap**: any excess is kept, so today may already be over the limit or tomorrow's quota may be partly consumed. The merged account's tokens are revoked and both sign-in methods share one account and quota. Link confirmations expire after 10 minutes; re-registering with an email released by a merge seeds the original today/tomorrow usage back, so quota cannot be reclaimed that way. Ordinary sign-in never merges automatically. Unlinking/relinking is not offered.

### Get a key from the QQ group (fallback)

You can also join the HuliCode QQ group (group number: 992913382 — search the number in QQ) to get an API key. Open "Settings → AI Vendors", choose the "Huli Public Station" preset, enter the key, then fetch models.

::: tip
Available models follow the account page's fetched list and QQ group announcements. Do not share your API key with others.
:::

### Operators: admin console

The site operator can open the gateway's `/admin` page and sign in with the operator username and password (an admin token or allowlisted account token also works) to manage the model allowlist (with optional auto-sync from upstream: new upstream models open automatically and removed ones are dropped), per-user and site-wide quotas and concurrency, pause the service, open or close new-user registration (when closed, new users cannot register in the app while existing accounts can still sign in), inspect each user's daily usage, and disable, individually limit, reset usage for, or delete users. The page follows the system light/dark mode by default and can be switched manually. See "管理后台" in `cloudflare/huli-gateway/README.md` in the repo for setup (admin tables are created automatically after deploy). After admin adjustments, the default quotas and available models above follow what the account page actually shows.

### Self-host your own public station

The public-station gateway is the Cloudflare Worker in the repo (`cloudflare/huli-gateway`); anyone can replicate their own: accounts (GitHub / email-code sign-in), daily quotas, the admin console and the OpenAI-compatible proxy are all in it, and the upstream key stays in the Worker, never shipped to the app. See `cloudflare/huli-gateway/README.md` in the repo for the full variable and API reference; below is the shortest path that gets it running.

**You need**: a Cloudflare account, Node.js locally, an OpenAI-compatible upstream (base URL + API key, e.g. a self-hosted new-api), and optionally your own domain (for email sending and a custom entry point).

1. **Clone and log in to Cloudflare**

   ```bash
   git clone https://github.com/huliaiya/huliCode.git
   cd huliCode/cloudflare/huli-gateway
   npx wrangler login
   npx wrangler d1 create huli-gateway
   ```

   Put the printed `database_id` into `[[d1_databases]]` in `wrangler.toml` (the repo contains the author's database ID — replace it with yours).

2. **Replace the author's settings in `wrangler.toml`** (otherwise you deploy onto the author's domain/upstream or fail outright):
   - `routes`: remove the author's custom domain, or use your own domain on Cloudflare;
   - `UPSTREAM_BASE_URL`: your upstream URL (with or without `/v1`);
   - `ALLOWED_MODELS`: a comma-separated explicit model list (cheap models only; wildcard/empty makes the API return 503). You can start with any one upstream model and later pick models or enable upstream auto-sync in the admin console;
   - `ADMIN_USERNAME` / `ADMIN_PASSWORD_HASH`: admin username and password hash — **must be changed** (generation below);
   - `GITHUB_OAUTH_CLIENT_ID`: your own GitHub App's client ID (step 5);
   - quotas, concurrency, open registration and model auto-sync as needed; all are commented.
3. **Create tables**: `npx wrangler d1 execute huli-gateway --remote --file=./schema.sql` (safe to re-run; the code also auto-creates missing tables/columns after deploy, but running it first is safer).
4. **Email registration/sign-in (Resend sends the codes)**:
   1. Sign up at [resend.com](https://resend.com) (GitHub/Google or email).
   2. **Domains → Add Domain**: add your sending domain or subdomain (e.g. `mail.example.com`; subdomains and the root domain are verified separately).
   3. Add the DKIM / SPF records Resend shows to Cloudflare DNS exactly as given; CNAME records must be **DNS only** (grey cloud, no proxy) and values must not be truncated.
   4. Wait until the domain shows **Verified** in Resend (usually minutes, up to hours with slow DNS).
   5. **API Keys → Create API Key**: create a sending-only key.
   6. In `wrangler.toml` set `MAIL_API_URL = "https://api.resend.com/emails"` and `MAIL_FROM = "hulicode@mail.example.com"` (an address on your verified domain; a display name like `huli <noreply@mail.example.com>` works), and set the key as a secret (step 6). Do not switch `MAIL_FROM` before the domain is verified or Resend will reject sending. Without your own domain you can only use Resend's test sender to mail your own account address for debugging; open registration requires a verified domain.
5. **GitHub sign-in (your own GitHub App)**: GitHub → Settings → Developer settings → GitHub Apps → New GitHub App; fill in a name and homepage URL, tick **Enable Device Flow**, then note the Client ID and generate a Client Secret. Put the Client ID in `GITHUB_OAUTH_CLIENT_ID` in `wrangler.toml` and set the secret as a secret. Also change the two `GITHUB_APP_CLIENT_ID` constants in the app code (`HuliGatewayClient.kt`, `GitHubDeviceFlowClient.kt`) to the same Client ID, or the gateway's audience check will reject sign-ins. Email-only setups can skip this, but `/health` will report the GitHub audience as unconfigured.
6. **Set secrets** (never commit them; run each and paste the value):

   ```bash
   npx wrangler secret put UPSTREAM_API_KEY            # upstream API key
   npx wrangler secret put MAIL_API_KEY                # Resend API key
   npx wrangler secret put EMAIL_CODE_PEPPER           # long random string for code hashing, required
   npx wrangler secret put GITHUB_OAUTH_CLIENT_SECRET  # GitHub App client secret
   ```

   Generate the admin password hash like this (replace `your-password`; iterations must not exceed 100000):

   ```bash
   node -e "const c=require('crypto');const s=c.randomBytes(16);const h=c.pbkdf2Sync('your-password',s,100000,32,'sha256');console.log('pbkdf2-sha256\$100000\$'+s.toString('base64')+'\$'+h.toString('base64'))"
   ```

   Put the output in `ADMIN_PASSWORD_HASH` in `wrangler.toml`, or set it with `npx wrangler secret put ADMIN_PASSWORD_HASH_OVERRIDE` (keeps the hash out of the repo and takes precedence).
7. **Deploy and self-check**:

   ```bash
   npx wrangler deploy
   curl https://huli-gateway.<your-subdomain>.workers.dev/health
   ```

   Only `ok:true` means ready; if `false`, fix what the `configured` / `migrations` details report (commonly a missing pepper, a non-explicit model list, or a missing GitHub secret). For a custom domain, add it under `routes` in `wrangler.toml` and redeploy.
8. **Wire it into the app**: change `DEFAULT_HULI_GATEWAY_URL` (and the custom-domain constant) in `HuliGatewayClient.kt` to your gateway URL and rebuild the app. Then open `https://<your-gateway>/admin`, sign in with the admin username/password, pick the open models or enable upstream auto-sync on the Models tab, and adjust quotas and the open-registration switch on the Settings tab. Finally run through email sign-in in the app once — code received and sign-in succeeds means your replica works.

::: warning
When replicating, the author's D1 database ID, custom domain, upstream URL, admin password hash and GitHub Client ID must all be replaced with your own; set every secret with `wrangler secret put` and never commit them. Before opening registration, tighten quotas, the site-wide circuit breaker and the model allowlist in the admin console to a cost you can afford.
:::

## Huli Public Site limits

- Account tokens last 30 days by default; only 1 active token is kept, so signing in on another device signs out the previous one.
- Default limits: 20 requests/minute, 3 concurrent requests, output clamped to 16384 tokens; models are allowlisted and unpriced capabilities (audio output, web search) are rejected.
- Email codes are valid 10 minutes, 60-second cooldown, max 3 sends/hour per email, max 5 attempts per code; disposable email domains are rejected.
- A site-wide daily budget can block requests even if your quota remains. Requests are pre-charged (images estimated by actual size; remote image URLs are rejected) then settled by usage; overage may be spread over future days. 429 consumes a request; timeouts/5xx/disconnects may consume a request plus input estimate; only clear 4xx errors are fully refunded. Streaming replies have total duration/size limits and are truncated beyond them.
- Sign-in entries: Home top, Settings top, and the Add Provider panel.
