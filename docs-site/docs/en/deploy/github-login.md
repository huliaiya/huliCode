# GitHub sign-in setup

GitHub sign-in on the public station needs your own GitHub App (Device Flow). Email-only setups can skip this page, but the gateway's `/health` will report the GitHub audience as unconfigured. For deploying the gateway itself, see [Self-host your own public station](/en/deploy/gateway); for email sign-in, see [Email registration & sending setup](/en/deploy/email-registration).

## Steps

1. GitHub → Settings → Developer settings → GitHub Apps → New GitHub App; fill in a name and homepage URL and tick **Enable Device Flow**.
2. Note the Client ID and generate a Client Secret.
3. Put the Client ID in `GITHUB_OAUTH_CLIENT_ID` in the gateway's `wrangler.toml` (replacing the author's).
4. Set the Client Secret as a secret, never in the repo:

   ```bash
   npx wrangler secret put GITHUB_OAUTH_CLIENT_SECRET
   ```

5. Change the two `GITHUB_APP_CLIENT_ID` constants in the app code (`HuliGatewayClient.kt`, `GitHubDeviceFlowClient.kt`) to the same Client ID, or the gateway's audience check will reject sign-ins.
6. Redeploy the gateway, rebuild the app, and run through GitHub sign-in once: the authorization page opens in the browser, you enter the code shown on the account page, and sign-in completes automatically.

## Notes

- The Client ID is public and can live in config; the Client Secret belongs only in a Worker secret — never commit it or ship it in the app.
- When open registration is closed (see [Admin console](/en/deploy/admin)), a first GitHub sign-in does not create an account, while existing accounts can still sign in.
