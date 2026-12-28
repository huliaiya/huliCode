# Self-host your own public station

The public-station gateway is the Cloudflare Worker in the repo (`cloudflare/huli-gateway`); anyone can replicate their own. See `cloudflare/huli-gateway/README.md` in the repo for the full variable and API reference; below is the shortest path that gets it running. Email sending and GitHub sign-in details live in [Email registration & sending setup](/en/deploy/email-registration) and [GitHub sign-in setup](/en/deploy/github-login).

**You need**: a Cloudflare account, Node.js locally, an OpenAI-compatible upstream (base URL + API key, e.g. a self-hosted new-api), and optionally your own domain (for email sending and a custom entry point).

## 1. Clone and log in to Cloudflare

```bash
git clone https://github.com/huliaiya/huliCode.git
cd huliCode/cloudflare/huli-gateway
npx wrangler login
npx wrangler d1 create huli-gateway
```

Put the printed `database_id` into `[[d1_databases]]` in `wrangler.toml` (the repo contains the author's database ID — replace it with yours).

## 2. Replace the author's settings in `wrangler.toml`

Otherwise you deploy onto the author's domain/upstream or fail outright:

- `routes`: remove the author's custom domain, or use your own domain on Cloudflare;
- `UPSTREAM_BASE_URL`: your upstream URL (with or without `/v1`);
- `ALLOWED_MODELS`: a comma-separated explicit model list (cheap models only; wildcard/empty makes the API return 503). You can start with any one upstream model and later pick models or enable upstream auto-sync in the admin console;
- `ADMIN_USERNAME` / `ADMIN_PASSWORD_HASH`: admin username and password hash — **must be changed** (generation in step 5);
- `GITHUB_OAUTH_CLIENT_ID`: your own GitHub App's client ID (see [GitHub sign-in setup](/en/deploy/github-login));
- quotas, concurrency, open registration and model auto-sync as needed; all are commented.

## 3. Create tables

```bash
npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
```

Safe to re-run; the code also auto-creates missing tables/columns after deploy, but running it first is safer.

## 4. Configure sign-in methods

- **Email-code registration/sign-in**: set up Resend sending via [Email registration & sending setup](/en/deploy/email-registration);
- **GitHub sign-in**: create your own GitHub App via [GitHub sign-in setup](/en/deploy/github-login). Email-only setups can skip this, but `/health` will report the GitHub audience as unconfigured.

## 5. Set secrets

Never commit them; run each and paste the value:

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

## 6. Deploy and self-check

```bash
npx wrangler deploy
curl https://huli-gateway.<your-subdomain>.workers.dev/health
```

Only `ok:true` means ready; if `false`, fix what the `configured` / `migrations` details report (commonly a missing pepper, a non-explicit model list, or a missing GitHub secret). For a custom domain, add it under `routes` in `wrangler.toml` and redeploy.

## 7. Wire it into the app

Change `DEFAULT_HULI_GATEWAY_URL` (and the custom-domain constant) in `HuliGatewayClient.kt` to your gateway URL and rebuild the app. Then open `https://<your-gateway>/admin`, sign in with the admin username/password, pick the open models or enable upstream auto-sync on the Models tab, and adjust quotas and the open-registration switch on the Settings tab (see [Admin console](/en/deploy/admin)). Finally run through email sign-in in the app once — code received and sign-in succeeds means your replica works.

::: warning
When replicating, the author's D1 database ID, custom domain, upstream URL, admin password hash and GitHub Client ID must all be replaced with your own; set every secret with `wrangler secret put` and never commit them. Before opening registration, tighten quotas, the site-wide circuit breaker and the model allowlist in the admin console to a cost you can afford.
:::
