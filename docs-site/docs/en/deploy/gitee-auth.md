# Gitee One-tap Authorization Setup

Gitee one-tap authorization is for Git credentials in the app (cloning/pushing Gitee repos) — separate from public-station account sign-in. If you just use the ready-made build, the author's app and exchange proxy are already built in; tap "one-tap authorization" and skip this page. Follow it when replicating your own build and you want users to authorize with zero manual setup.

## Why an exchange Worker

Gitee only offers the authorization-code flow, exchanging a code requires the Client Secret, and there is no device flow or PKCE. A secret shipped in the app can be extracted, so it lives in a Cloudflare Worker's encrypted environment (repo `cloudflare/gitee-oauth-proxy`): the app sends the one-time code (or refresh token) to the Worker, which exchanges it with Gitee using the secret and returns the token. The Worker never logs codes or tokens.

## Setup steps

1. Register an app at [Gitee third-party applications](https://gitee.com/oauth/applications):
   - Callback URL exactly `http://127.0.0.1:53682/oauth/gitee/callback` (the app waits on a local loopback port; anything else won't come back);
   - Grant repository (projects), Pull Requests and user info (user_info) permissions, matching the app's scope `projects pull_requests user_info`.
2. Note the Client ID and Client Secret.
3. Deploy the exchange Worker:

   ```bash
   cd cloudflare/gitee-oauth-proxy
   # replace GITEE_CLIENT_ID in wrangler.toml with your app's (a public identifier)
   npx wrangler secret put GITEE_CLIENT_SECRET   # paste the Client Secret; never commit it
   npx wrangler deploy
   ```

4. Binding D1 for atomic rate limiting is required (the exchange endpoint is unauthenticated and rate limiting is the main defense; `REQUIRE_D1_RATE_LIMIT="true"` by default, and without D1 the endpoint returns 503):

   ```bash
   npx wrangler d1 create hulicode-gitee-oauth
   # put the printed database_id into wrangler.toml and uncomment the [[d1_databases]] lines
   npx wrangler d1 execute hulicode-gitee-oauth --remote --file=./schema.sql
   npx wrangler deploy
   curl https://your-worker-url/health   # rate_backend should be "d1"
   ```

   `ALLOW_LEGACY_EXCHANGE` defaults to `"false"` (legacy exchange without a local-secret intent is refused; enable it only temporarily during a coordinated rollout, and only together with `ALLOW_LEGACY_EXCHANGE_UNTIL` set to an ISO time within the next 31 days — missing/expired deadlines are treated as disabled). The D1 binding in `wrangler.toml` is commented out with a placeholder database_id: create D1 first, write the real database_id back, and uncomment it before deploying (with `REQUIRE_D1_RATE_LIMIT="true"` and no D1 bound, the code fail-closes with 503 instead of silently falling back to in-memory rate limiting). Whether the deployed Worker actually has D1 bound and legacy disabled must be verified in the Cloudflare console and via `/health` on both entrances; the repo cannot confirm live state.
5. Point the app at your own setup in `GitOAuth.kt` and rebuild:
   - `DEFAULT_GITEE_CLIENT_ID` → your app's Client ID;
   - `DEFAULT_GITEE_PROXY_URL` → your Worker URL. The proxy is only used when the Client ID matches the built-in default, so change both together.
6. Verify in the app: Git tab key icon → add a Gitee credential → one-tap authorization; approve in the browser and it returns to the app and saves the credential. If the proxy is unavailable, the app falls back to the on-device secret flow automatically.

## Without the exchange Worker

You can skip the Worker: each user registers their own Gitee app (same loopback callback URL) and enters its Client ID and Client Secret in the app's Gitee authorization settings. The secret is stored encrypted on-device only, and the app exchanges the code with Gitee directly. The downside is every user must register an app and type the values in.

## Notes

- The Client ID is public and can live in config; the Client Secret belongs only in the Worker secret (or encrypted on the user's device) — never commit it or ship it in the app.
- The endpoint uses one-time intent checks and multi-dimensional rate limits (per IP / per code / global), but without PKCE the server cannot cryptographically bind a code to the original request; one-time short-lived codes and rate limits are the remaining defenses. Adding a Cloudflare Rate Limiting / WAF rule for the Worker is recommended. See `cloudflare/gitee-oauth-proxy/README.md` in the repo for details.
- Full variable reference: the comments in that directory's `wrangler.toml`.
- Upgrade the app and Worker together: the current app registers a one-time intent (`/gitee/intent`) before exchanging. If the deployed Worker is still the old version without the intent endpoint, the app automatically falls back to the legacy no-intent exchange to stay usable, but deploy the repo Worker version soon (bind D1 and make sure the custom domain actually resolves; `/health` on both entrances should report ready) — after upgrading, the fallback no longer triggers.

Legacy no-intent fallback is now disabled: if either entry point still runs an old Worker without the intent endpoint, the app refuses the no-intent exchange and retries the other entry point. After deploying, check `/health` on **both** entry points: identical `version`, `legacy_exchange_allowed=false`, `rate_limit_pepper_configured=true`, and `ready=true`. Set `RATE_LIMIT_PEPPER` (random, at least 16 characters) via `wrangler secret put` before deploying; without it the exchange endpoint returns 503. Turnstile is not yet enabled (the app does not send a token; configuring the secret now would break all exchanges) and `/health` reports `turnstile_enabled` explicitly. Whether the old huli-gateway Worker/D1/domain still exists online must be checked separately in the Cloudflare console; the repository cannot confirm it.
