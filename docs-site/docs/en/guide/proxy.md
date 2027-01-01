# Network Proxy

::: tip Version note
Network proxy is available since 1.11.0.
:::

"Settings → Runtime → Network proxy" configures a global proxy so all app network requests (AI chat, MCP, model lists, update checks, update package downloads, image downloads, web search) and in-container commands (`curl`, `git`, `npm`, `pip`, etc.) go through the proxy uniformly.

## Proxy Settings

- **Enable proxy**: master switch; turning it off returns all requests to direct connection.
- **Type**: tap to choose HTTP or SOCKS5 from the bottom sheet.
  - **HTTP**: forwards via CONNECT tunnel, proxying all http/https traffic. Local Clash at `127.0.0.1:7890` is this kind.
  - **SOCKS5**: TCP-level forwarding (Clash usually port `7891`). Note npm and pip in the container have limited SOCKS5 support.
- **Server address / port**: the proxy address.
- **Authentication** (optional): fill when the proxy needs a username/password. Local unauthenticated proxies (e.g. Clash) need none.
- **Bypass addresses**: comma-separated; matches connect directly. Supports hostnames, wildcard `*`, subdomains `*.example.com`, `host:port`, and CIDR ranges. Defaults already include localhost and common private ranges.
- **Retry direct when the proxy fails** (on by default): if the proxy cannot reach the target or the TLS handshake fails (for example the node returns `TLSV1_ALERT_UNRECOGNIZED_NAME` for the domain), the request automatically retries once over a direct connection; certificate verification is never relaxed. A direct connection may expose your real IP to the target, so turn this off if you use the proxy for privacy: traffic then only uses the proxy and fails if it is unreachable.
- **Allow direct retry for Git one-tap sign-in** (on by default): when GitLab/Gitee one-tap sign-in token exchange, refresh, or user-info requests fail over the proxy and are retried, retries may alternate to a direct connection to the official and token-exchange domains so a dead proxy does not fail the whole sign-in; a direct connection may expose your real IP to those services. If you use the proxy for privacy, turn this off: sign-in will then only use the proxy and fail if the proxy is unreachable, never silently connecting directly.

Once filled in, a **connectivity test** card appears below:

- **Test address**: defaults to `https://www.google.com`; change to any target.
- **Test proxy**: sends one request to that address through the current proxy to confirm it works. The test does not show your exit IP or send your local IP to third-party services.

## GitHub Download Acceleration Mirrors

Entry: "Settings → Runtime → Network proxy → GitHub download acceleration". Update packages, plugin store index and plugin packages, repository data, model and container image catalogs, and plugin processes share this configuration.

- **Auto speed-test (default)**: each app launch concurrently speed-tests built-in free nodes in the background and auto-selects the fastest available; the sheet shows the current node and latency, and you can tap "Re-test". Built-in candidates include `v6.gh-proxy.org`, `gh-proxy.com`, `gh-proxy.org`, `ghproxy.net`, `ghfast.top`, `ghproxy.io`, `github.cnxiaobai.com`, `gh.zwy.one`, etc.; unavailable nodes are skipped automatically. Free nodes are third-party maintained and may fail or throttle at any time.
- **Custom mirror**: enter any acceleration prefix (e.g. `https://your-mirror/`, supporting the `{url}` placeholder form). Once selected only your address is used; launch-time auto speed-test does not override it.
- **Follow current proxy**: no mirror; update checks and downloads connect to GitHub only through the current global proxy (e.g. `127.0.0.1:7890`) and are never rerouted by auto speed-test.
- **Direct GitHub**: no mirror and no proxy, truly direct.

Your mode choice persists across launches; auto speed-test never overrides a manual selection.

Old GitHub mirror configs migrate automatically: old custom mirrors stay custom, old default mirrors or unconfigured become auto speed-test, old direct stays direct. Update checks and update downloads share this configuration: in auto mode, free mirrors are speed-tested concurrently and only reachable nodes are tried, ranked by latency (ranking cached for 10 minutes); if none are reachable, the app falls back to a direct GitHub connection automatically (Settings shows "Direct GitHub"), so dead mirrors cannot block update checks. Custom mode tries only your mirror; follow-proxy mode uses only the current proxy and direct mode is truly direct, neither tries mirrors. If an update check returns 401 because the local Git token expired, it retries without the token; if the global proxy itself is down, update checks also bypass it and connect directly to `api.github.com` as a fallback (other requests are unaffected). When a mirror is unavailable, plugin packages also auto-retry once via direct connection; repository data falls back to jsDelivr then GitHub direct. Apart from the update-check fallback above, this config affects only GitHub file downloads, not other `api.github.com` API requests; plugin processes can also read it (see [Plugin Runtime](/en/advanced/plugin/tools-runtime#system-secrets-and-network)), and changes need plugin process restart to take effect for already-running ones.

## Per-vendor Proxy

Individual vendors can have dedicated proxies. Under "AI vendors → Edit → Options → Network proxy", the UI is basically the global proxy page (minus "Bypass addresses").

When enabled, that vendor's AI requests use the dedicated proxy and other requests still use the global proxy; when off it follows global. Changes take effect with the vendor edit page's save.

Matching is exact on the vendor Base URL's **host plus path prefix**, so vendors on the same host with different paths can each have different proxies, dispatched by most specific path prefix. Only when multiple vendors share identical host and path (same endpoint, different keys) can they not be distinguished; then the first configured wins.

Suits multiple vendors sharing one gateway domain with different paths, each needing a different exit.

::: tip In-container commands ignore per-vendor proxies
Container commands always use the global proxy.
:::

## When It Takes Effect

All changes **take effect immediately**; new connections use the proxy at once, no app restart needed.

But resident processes already running in the container do not inherit new environment variables; restart that process or the whole container. In-container proxying works via environment variables: HTTP type injects `HTTP_PROXY` / `HTTPS_PROXY` / `ALL_PROXY` / `NO_PROXY`; SOCKS5 injects `ALL_PROXY=socks5h://...` (remote DNS).

::: warning Authenticated proxy password exposure
When the proxy has a username/password, the password enters the container environment variables as userinfo, readable by any process in the container (including commands run by the AI). This is the standard way curl/git and similar tools discover proxies and cannot be hidden from commands while staying visible to tools. Use a dedicated, low-privilege, revocable proxy credential; do not reuse a password from other accounts. On the app side, proxy credentials are only sent to the exact configured proxy (address and port verified), never to another proxy that merely returns 407.
:::

## Notes

- Proxy config lives in the app's private directory and does not affect system proxy settings.
- If the proxy is unavailable (wrong address, proxy not running), requests retry direct when "Retry direct when the proxy fails" is on; with it off, requests fail until you turn off "Enable proxy".
- **In remote SSH mode, server commands do not go through the local proxy**; configure it on the server.
- HTTPS proxies (TLS to the proxy server itself) are not supported.
- The global proxy password is encrypted at rest with the system Keystore on the app side (legacy plaintext is re-encrypted at startup); the in-container environment exposure above is unchanged.
