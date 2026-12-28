# Admin console

The site operator can open the gateway's `/admin` page and sign in with the operator username and password (an admin token or allowlisted account token also works). The page follows the system light/dark mode by default and can be switched manually; tabs live in the hamburger drawer at the top left. Setting the admin username/password is covered in steps 2 and 5 of [Self-host your own public station](/en/deploy/gateway); see "管理后台" in `cloudflare/huli-gateway/README.md` in the repo for configuration details (run `schema.sql` before deploying to create the admin tables).

## What you can manage

- **Models**: pick which models the allowlist opens, each row showing open/closed; there is also a **models master switch** — closing it disables every model (the app's model list becomes empty and chat returns `models_closed`) while keeping the allowlist, so reopening restores it; optionally enable upstream auto-sync — the allowlist only converges to approved ∩ upstream, new upstream models stay pending and never open automatically (check and save to approve), removed ones are dropped; "restore env default" only accepts an explicit env list filtered against upstream and refuses wildcard/unset env;
- **Quotas & concurrency**: per-user and site-wide daily quotas and concurrency limits;
- **Open-registration switch**: open or close new-user registration. When closed, the app's sign-in page immediately shows "registration is closed, existing accounts can still sign in"; new users cannot register (new emails cannot request a code, first GitHub sign-in creates no account) while existing accounts can still sign in;
- **Pause service**: pause chat during maintenance;
- **Users**: inspect each user's daily usage, and disable, individually limit, reset usage for, or delete users (deleting a disabled account leaves an identity tombstone, so the same email/GitHub cannot immediately re-register to wash off the disable);
- **Usage & audit**: site-wide usage statistics and the admin action log (sign-in success/failure is audited too; audit is kept for 1 year). If admin settings cannot be read, switches fail closed (registration/models/chat close or keep last-known values) instead of reopening.

After admin adjustments, the default quotas and available models in [Free Vendors](/en/guide/free-providers) follow what the account page actually shows.

::: tip
Before opening registration, tighten quotas, the site-wide circuit breaker and the model allowlist in the admin console to a cost you can afford, then turn registration on.
:::
