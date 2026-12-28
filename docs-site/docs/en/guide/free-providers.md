# Free Vendor

## Huli Public Station

Huli Public Station is HuliCode's free model service, built in as an AI vendor preset pinned at the top of the add-vendor sheet (above Custom Vendor).

### Account sign-in (recommended, no key to enter)

Sign-in entries sit at the top of Settings, at the top of Home, and below the Huli Public Station card in the add-vendor sheet; all share the same state. Tap **Sign in** to open the account page and choose either:

- **GitHub**: enter the code shown on the account page on the GitHub authorization page that opens in your browser; the flow continues automatically; if the network hiccups while exchanging the public-site token, the authorization result is kept and retried automatically without re-entering the code (same when binding GitHub). Your GitHub avatar is shown by default.
- **Email code**: enter your email, tap **Send code**, then enter the code from your inbox. You can upload a local avatar, which takes priority over the GitHub avatar and is stored only on this device.

Either method creates your account automatically on first sign-in (the app shows "Account created"); you can then link the other sign-in method on the account page, and both share one account and quota. When registration is closed, the sign-in page immediately shows that registration is closed while existing accounts can still sign in; when models are closed that is also shown up front, sign-in still works, and tapping Refresh quota on the account page after reopening syncs the model list (closed models are removed, a still-open selected model is kept). On success, available models are fetched and the Huli Public Station vendor is configured automatically — no manual key needed. Sign-in uses multi-entry, multi-route resilience: `gateway.huliaiya.icu` as the primary entry and `workers.dev` as fallback, up to 8 attempts (with a proxy configured only proxy routes are used, never a silent direct fallback); sending and verifying codes both retry safely (verification carries an idempotent request id, so a lost response does not burn the code), and the send button counts down 60 seconds — enter the code in your inbox during the cooldown. Signing out clears the token on this device but keeps the vendor config; sign-in state, token and local avatar are never included in backups, so sign in again after restoring one. See [AI Vendors & Models](/en/guide/providers#huli-public-site-account-sign-in) for details.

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

### Self-hosting / operators

To replicate your own public station (your own email registration, GitHub sign-in, admin console and quotas), or to manage models, users and the open-registration switch as an operator, see the dedicated [Deployment section](/en/deploy/): [Self-host your own public station](/en/deploy/gateway), [Email registration & sending setup](/en/deploy/email-registration), [GitHub sign-in setup](/en/deploy/github-login), [Admin console](/en/deploy/admin).

## Huli Public Site limits

- Account tokens last 30 days by default; only 1 active token is kept, so signing in on another device signs out the previous one.
- Default limits: 20 requests/minute, 3 concurrent requests, output clamped to 16384 tokens; models are allowlisted and unpriced capabilities (audio output, web search) are rejected.
- Email codes are valid 10 minutes, 60-second cooldown, max 3 sends/hour per email, max 5 attempts per code; disposable email domains are rejected.
- A site-wide daily budget can block requests even if your quota remains. Requests are pre-charged (images estimated by actual size; remote image URLs are rejected) then settled by usage; overage may be spread over future days. 429 consumes a request; timeouts/5xx/disconnects may consume a request plus input estimate; only clear 4xx errors are fully refunded. Streaming replies have total duration/size limits and are truncated beyond them.
- Sign-in entries: Home top, Settings top, and the Add Provider panel.
