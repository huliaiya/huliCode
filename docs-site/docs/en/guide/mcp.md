# MCP Servers

MCP (Model Context Protocol) lets the AI connect external tools, e.g. querying databases, searching the web, or operating a browser. Once connected, these tools appear in the AI's tool list like built-in tools.

Entry: "Settings → MCP servers".

## Adding a Server

1. Tap "+" at the top right to open "Add MCP server".
2. Choose scope at the top: "Global" shared by all projects; "Project" only for the current workspace. New entries default to "Project"; editing keeps the original scope; same-named project servers override global ones.
3. Choose how to add: the "GitHub official MCP" preset, "Fill manually", or "Paste config to import".
4. After saving, back in the list the status shows "Connecting…", "Connected" or "Connection failed"; connected servers also show tool counts.

::: tip Configuration lives on the phone
Global MCP needs no manual trust and is not bound to any workspace: once enabled it works directly in sessions of every workspace and is never rejected for switching workspaces. Global config is shared by all projects and stored in the app's host-private directory (never bound into the container, so container processes cannot read it); env/header values are encrypted at rest with the system Keystore. Edit it in settings — do not look for the file inside the container. Global config and project trust records left in the container directory by older versions are migrated to the private directory on first launch and the old copies are deleted. Project-level config affects only the current workspace; for local workspaces it is `<workspace>/.hulicode/mcp.json`, committable to git with the project. **Project-level config is untrusted by default and never auto-connects**: opening a repository is not consent to run local commands or connect endpoints it declares. Untrusted entries show "Pending trust" in the list; open one, review the launch command/endpoint, and tap "Trust and connect" to activate; modifying the config invalidates trust automatically and requires re-confirmation. Entries you edit-save or import yourself in settings count as confirmed; merely enabling, batch-enabling, reconnecting or refreshing tools does not trust an entry — untrusted entries still need review and "Trust and connect". In remote SSH mode config is still managed on the phone, never written to the server; stdio servers run in the current container in local mode and in the "default container" in remote SSH mode.

**LAN MCP and remote mode**: LAN endpoints added on the phone (e.g. `http://192.168.x.x:port`, `.local`, Tailscale ranges) always connect directly from the phone, bypassing global/vendor proxies and custom NO_PROXY — they are never sent to a proxy or to the remote SSH server, so they keep working with a proxy on. Switching execution backend (local container ↔ remote SSH, changing containers) auto-reloads MCP incrementally and reconnects instead of staying pinned to the old backend. Remote project-level stdio does not bind server paths and runs in the local default container (it cannot see remote project files); `localhost` in an address means the phone itself, not the remote server.
:::

### GitHub Official MCP Preset

The first item in the add sheet is a preset for GitHub's official [github/github-mcp-server](https://github.com/github/github-mcp-server) remote hosted endpoint. Tapping it opens a prefilled edit page: name `github`, address `https://api.githubcopilot.com/mcp/`, Streamable HTTP, with OAuth authentication already enabled; scope follows the choice at the top of the add sheet.

GitHub's authorization server does not support dynamic client registration, so generic browser OAuth cannot work here (it fails with "dynamic registration not supported"). The preset therefore skips browser sign-in and **reuses your GitHub one-tap authorization token from Credentials** (hulicode-app): finish the github.com one-tap authorization there and install hulicode-app first (All repositories recommended; accept new permissions in the installation settings after changing them), then save the preset or tap "Sign in / Re-authorize" in the edit page to connect; tools appear in the AI tool list as `mcp__github__*`. The token is sent host-side only to `api.githubcopilot.com`, never into the container, and auto-refreshes on expiry. "Sign out" only stops this entry reusing the credential; it does not delete the GitHub authorization in Credentials. Importing a config or having the AI add this official address via manageMcp also enables OAuth automatically and uses the same reuse.

Alternatives: use a personal access token — turn off "OAuth authentication" in the edit page, add a custom header `Authorization` with value `Bearer <PAT>`, then save, creating the token with least privilege; or enter your own registered GitHub App / OAuth App `client_id` under "Advanced OAuth options" (register callback `http://127.0.0.1:8765/callback`) for browser authorization.

### Filling Manually

**Name** is just an alias, but it is embedded in the tool name given to the model, `mcp__name__tool`, so it may contain only ASCII letters, digits, underscores and hyphens. Chinese or other characters error and cannot save.

**Remote HTTP**:

- **Transport**: usually "Streamable HTTP"; choose "SSE (legacy)" for older services.
- **Server address**: the HTTP address the service provides.
- **Custom headers**: key-value pairs, e.g. `Authorization: Bearer <token>`.
- For OAuth, enable "OAuth authentication", save, then log in; see "OAuth Login" below.

**Local stdio**:

- **Launch command**: e.g. `npx`, `node`, `python`.
- **Command arguments**: added item by item, e.g. `-y`, `@modelcontextprotocol/server-xxx`.
- **Environment variables**: key-value pairs passed to the process, e.g. `API_KEY`.
- stdio servers run in the container. Switching containers auto-disconnects all stdio servers and reconnects with the new container; HTTP servers are unaffected.

The "Enabled" toggle at the top of the edit page controls whether the server participates in connections; off keeps the config but does not connect.

### Paste Config to Import

Suits migrating from other MCP clients, or pasting a vendor's whole config prompt directly. Tap "Paste config to import"; supported: standard `mcpServers` JSON, single-server objects, JSON embedded in code fences/explanatory text, a bare remote URL (optionally with an `Authorization:` line), and a one-line local command (e.g. `npx -y package`). Auto-detection: an http(s) address imports as remote HTTP, never bridged to a local command; only local commands become stdio. Before importing, preview each server's name, remote/local kind and address or command; confirm, then import. Same-named servers in the same scope are overwritten.

::: details JSON config example
```json
{
  "mcpServers": {
    "fetch": {
      "url": "https://mcp.example.com/mcp",
      "headers": {
        "Authorization": "Bearer <token>"
      }
    },
    "filesystem": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "/root/workspace"]
    }
  }
}
```

`url` parses as Streamable HTTP by default; add `"type": "sse"` for legacy SSE. `command`, `args`, `env`, `headers`, `auth` and `disabledTools` can all be written directly in JSON.
:::

### Baota Panel MCP

Baota Panel 13.0+ with the [Baota MCP Service] installed uses Streamable HTTP at an address like `https://<panel public IP>:8765/bt-mcp-<instance id>/mcp`, authenticated with header `Authorization: Bearer <token>`. Baota MCP may stream progress notifications and the final result as `text/event-stream`; HuliCode is compatible with that streaming response.

1. Install [Baota MCP Service] from the Baota [App Store], follow official guidance to allow TCP `8765`, configure the panel HTTPS certificate, and in [Access & Experience] whitelist the public egress IP your phone uses to reach Baota.
2. Get the MCP address and token under [Security Authorization].
3. In HuliCode "Settings → MCP servers" tap +, choose "Fill manually": transport type "Remote HTTP", transport "Streamable HTTP", enter the `/mcp` address above; in "Custom headers" add `Authorization` with value `Bearer <token>`.
4. Save and wait for status "Connected", then check the "Tools" tab to confirm Baota tools loaded.

Or import directly:

```json
{
  "mcpServers": {
    "baota-mcp": {
      "url": "https://<panel public IP>:8765/bt-mcp-<instance id>/mcp",
      "headers": {
        "Authorization": "Bearer <token>"
      }
    }
  }
}
```

::: tip Troubleshooting
On `401`, check the Bearer token; on `403 ip denied`, check the Baota MCP IP whitelist contains your phone's current public egress IP; on certificate errors, apply for a trusted certificate in Baota — HuliCode does not skip HTTPS verification. The exact HTTP status and response body of connection failures are written to the MCP log.
:::

### OAuth Login

Some remote services require OAuth; connecting returns 401 and the list shows "Login required".

1. Enable "OAuth authentication" on the edit page and save.
2. Tap "Log in / Re-authorize"; the app opens the system browser to the service's login page.
3. Authorize with your account; the browser says "Authorization complete, you can return to HuliCode".
4. Return to the app; the server auto-reconnects with the new token and status becomes "Connected".

Most services support automatic client registration with nothing extra to fill. If a service does not support dynamic registration, enter a pre-registered client ID in `client_id` under "Advanced OAuth options", or turn OAuth off and use an `Authorization` header token; leave "Authorization server" empty normally, filling it manually only if auto-discovery fails. The official GitHub MCP server is the exception: it reuses your one-tap authorization from Credentials (see "GitHub Official MCP Preset"), no `client_id` needed.

You can tap "Cancel authorization" while it is in progress; expired tokens auto-refresh, and to switch accounts, "Log out" first then re-authorize. Tokens bind to the server address, `client_id` and authorization server at authorization time: changing any of them stops the old token being sent to the new config and requires re-authorization; "Log out" clears only the current server, not others sharing the same authorization server. Authorization tokens and client secrets live in the app's private directory encrypted via the system Keystore, never in the container filesystem; authorization endpoints must be https (loopback excepted).

## Confirming Tools Work

After connecting, tap the server to open its edit page and switch to the "Tools" tab:

- One card per tool, showing description and parameter names.
- Search by tool name or description at the top; "Enable all / Disable all" for quick batch management.
- Turning a tool's switch off removes it from what the model is offered, saving some context.
- If no tools are detected, tap refresh at the top right to re-fetch; if still empty, check the log.
- The log button at the edit page's top right jumps to the "Logs" page auto-filtered by this server's name — very useful for connection failures.

MCP tools use the same permission mechanism as built-in tools: by default every call needs your confirmation; choose "Always allow" in the prompt to remember.

## Managing Servers

- Each list row shows name, scope, type, connection status and tool count; unconnected local stdio shows its launch command, and login-required shows "Login required".
- With many servers, the top search box filters by name, address or command.
- Tap a row to edit; swipe left for delete, which applies to that row's labeled scope.
- Top-right "Reconnect" reconnects all servers; "+" adds a new one.
- Multi-select mode batch-enables, disables, reconnects or deletes; "Select all" checks only **current search results**, and entries filtered out by changing the search term auto-uncheck. Batch delete prompts for confirmation. In multi-select you cannot enter edit pages or swipe-delete single entries.
- After editing the config file directly, the app notices within seconds: globally added/enabled auto-connect, deleted/disabled auto-disconnect, no restart needed. Project-level added/changed entries need trust confirmation in the list before connecting.

## Letting the AI Configure It

Send complex MCP configuration to the AI as a whole; its native `manageMcp` tool parses the original text into MCP config, for global or project scope (adds default to project; `list` without a scope shows both global and project, and enable/update/remove without a scope auto-locates the existing entry's scope so global entries never fall into project scope). With a remote `http(s)` address it uses HTTP MCP config directly with `headers` auth, never bridging through local stdio like `npx mcp-remote`; only local-command servers use stdio. When one server offers a remote address, a LAN address, and a local command, the AI passes all candidates at once (`url` + `fallback_urls` + `command`) or imports the original text, and the system probes in **remote → LAN → local** order (initialize handshake; 401 counts as reachable, auth required), normally using remote and automatically switching with an explanation when a route is unreachable or incompatible; if every HTTP route fails and there is no local candidate, the remote entry is still saved disabled. The approval details list every candidate and the probe order. Global additions/removals take effect in the **next session**; manual saves or direct config edits reconnect immediately. AI-written project-level config is untrusted by default; review it in the MCP list and tap "Trust and connect" to activate.

The AI can also enable/disable existing servers, update their URL/command/args/env/headers (values never echoed; endpoint changes auto-disable and clear OAuth), and disable individual tools via `manageMcp`; untrusted project-level entries still will not connect until you trust them manually.

`manageMcp` write approvals list the exact command/args/url and env/header key names to be written (values hidden): every value is quoted with control/bidi characters escaped, args count and length are capped, and over-limit writes are refused — what you approve is what gets written.

## When It Won't Connect

- **Connection failed**: check the address or launch command and network reachability; stdio servers also need the container initialized with the right runtime. The edit page's top-right log filters by server name.
- **Shows "Login required"**: enable "OAuth authentication" and complete browser authorization. Expired tokens auto-refresh; re-authorize if refresh fails.
- **Shows "Pending trust"**: the entry comes from project-level config and is unconfirmed. Open it, review the launch command or endpoint, and tap "Trust and connect" if trustworthy; later config changes return it to pending trust. Enabling or reconnecting does not replace this confirmation.
- **401 after the server revokes an OAuth token**: the app force-refreshes the token once and retries; if it still returns 401 the entry shows "Login required" and you can re-authorize. Disabling or deleting a server cancels its in-flight requests.
- **No tools**: save and connect successfully first, then tap refresh at the top right; if the server itself offers no tools, the list stays empty.
- **Name won't save**: check for Chinese, spaces or other special characters; names may contain only ASCII letters, digits, underscores and hyphens.
- **Tools invisible after AI added them**: new config takes effect next session; start a new session.
- **stdio disconnects after switching containers**: normal; it auto-reconnects with the new container; HTTP servers are unaffected.
- **Connection drops midway**: after a stdio subprocess exits or an SSE stream breaks, the next call auto-reconnects and handshakes first; the in-flight call is not auto-resent (avoiding duplicate tool execution) — retry after failure. Handshake and tool-listing timeout is 2 minutes, single tool calls up to 30 minutes, so long tasks are not killed by mistake; stopping generation cancels in-flight MCP requests immediately.
- **Half-open connection**: if the server process lives but stops responding, or writes stall, that call times out and the connection is marked invalid; the next call auto-reconnects and re-handshakes. If the tool list changed after reconnecting it re-registers automatically, and settings status/tool counts update — no more false "Connected".

Only MCP tools are supported; sampling, roots, prompts and resources are not.
