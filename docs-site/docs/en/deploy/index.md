# Deployment

This section covers replicating your own HuliCode public station: accounts (GitHub / email-code sign-in), daily quotas, the admin console and the OpenAI-compatible proxy all live in the repo's Cloudflare Worker (`cloudflare/huli-gateway`), and the upstream key stays in the Worker, never shipped to the app. Follow this section to deploy your own email-registration public station.

If you only want the ready-made free service without self-hosting, see [Free Vendors](/en/guide/free-providers).

## In this section

| Page | What it covers |
| --- | --- |
| [Self-host your own public station](/en/deploy/gateway) | The shortest path: clone, create the D1 database, replace settings, set secrets, deploy and self-check, wire it into the app |
| [Email registration & sending setup](/en/deploy/email-registration) | Send email codes with Resend: sign up, verify a sending domain, create an API key, configure the gateway |
| [GitHub sign-in setup](/en/deploy/github-login) | Create your own GitHub App, enable Device Flow, configure the Client ID and secret |
| [Gitee one-tap authorization](/en/deploy/gitee-auth) | Your own Gitee app plus exchange Worker so users authorize Git credentials with zero setup |
| [Admin console](/en/deploy/admin) | Operating the station: model allowlist and auto-sync, quotas, the open-registration switch, user management |

## You need

- A Cloudflare account;
- Node.js locally;
- An OpenAI-compatible upstream (base URL + API key, e.g. a self-hosted new-api);
- Optionally your own domain (for email sending and a custom entry point; without one you can only use Resend's test sender for debugging — open registration requires a verified domain).

## Order of deployment

1. Get the gateway running with [Self-host your own public station](/en/deploy/gateway);
2. For email-code registration, set up Resend via [Email registration & sending setup](/en/deploy/email-registration);
3. For GitHub sign-in, create your own GitHub App via [GitHub sign-in setup](/en/deploy/github-login);
4. For zero-setup Gitee one-tap authorization, create your own Gitee app and exchange Worker per [Gitee one-tap authorization](/en/deploy/gitee-auth);
5. After deploying, open the gateway's `/admin` and tighten the model allowlist, quotas and open-registration switch per [Admin console](/en/deploy/admin) before letting users in.

See `cloudflare/huli-gateway/README.md` in the repo for the full variable and API reference.

::: warning
When replicating, the author's D1 database ID, custom domain, upstream URL, admin password hash and GitHub Client ID must all be replaced with your own; set every secret with `wrangler secret put` and never commit them. Before opening registration, tighten quotas, the site-wide circuit breaker and the model allowlist in the admin console to a cost you can afford.
:::
