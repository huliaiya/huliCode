# Remote SSH Mode

Selecting a "Remote SSH" container puts HuliCode in remote workspace mode: AI file reads/writes, command execution and terminals all happen on the server; the phone is just the interface. It suits servers with a complete toolchain, or modifying remote projects directly.

To only sync files between phone and server without putting the AI on the server, see [Workspace Sync](/en/guide/sync).

## Step 1: Prepare the SSH Connection

Remote SSH uses an `SSH` or `SFTP` channel from "Connections & sync". For direct SSH, create a connection with protocol `SSH`; no SFTP sync or mount needed first. Existing SFTP channels also work for remote SSH.

1. Open "Settings → Runtime → Connections & sync", staying on the "Connection profiles" tab.
2. Tap + at the top right, choose protocol `SSH` (default) or `SFTP`, and fill host, port, username, and password or key.
   - For key auth you can paste the private key directly in the connection form (with passphrase) and choose "Enter private key directly"; or use a key saved on the "SSH host keys" page, no need to add a key first.
3. Saving auto-tests connectivity and syncs the host fingerprint; first connection or a changed fingerprint pops up fingerprint confirmation — verify and tap "Trust and connect"; the fingerprint is then saved and connection completes.
4. You can also tap "Test connectivity" before saving.

FTP channels cannot execute commands and do not appear in the remote SSH picker. Auth follows the channel config: password and SSH private key (including passphrase-protected keys). Remote workspace file access uses the connection's SFTP subsystem, so the server must have SFTP enabled.

## Step 2: Create a Remote SSH Container

1. Open "Settings → Runtime → Containers & images", tap + at the top right, choose "Remote SSH".
2. Enter a name, select the **SSH connection channel** from step 1, and confirm the **remote workspace path**. With no usable SFTP channel, the UI prompts you to configure "Connections & sync" first and Save is disabled.
3. Save, then tap that row in the container list.

The remote workspace path defaults to `~/.hulicode/workspaces`, resolved against that user's real home on the server (e.g. `/root/.hulicode/workspaces` for root); you can change it, and empty means default. Do not enter `~/workspace`; that path is reserved for the current workspace link.

Switching containers prompts for confirmation:

::: warning Switching interrupts the current session
Confirming the backend switch stops running AI tasks and closes terminal tabs. Save your work first.
:::

When the AI switches the remote environment via tool, the approval shows the target host/port/user/workspace and execution re-checks them: if the configuration changed after approval (host/user/workspace mismatch), execution is refused and must be re-confirmed.

Legacy SSH sessions are only auto-rescued into the current workspace when all four segments of the old identity (host/port/username/remote path) exactly match the current configuration, and the original assignment is backed up first; sessions from before a host change on the same profile are never mis-bound to the new server (their data stays in the database, just not auto-shown).

After a successful switch:

- The container name shows in theme color, tagged "SSH" in the list.
- The chat page top shows "SSH: Connecting…", becoming "SSH: Connected" once connected.
- The workspace list comes from the server; if the remote workspace root is empty, the app auto-creates a workspace named `default`.

## Connection Status and Disconnects

- If the app starts in remote mode, it auto-connects the configured SSH in the background; failure does not block the UI, the home SSH status card shows the error, and tapping "Tap to retry connection" retries immediately while auto-reconnect continues.
- On first connection or host fingerprint change, fingerprint confirmation pops up automatically; confirming saves and reconnects immediately, no need to "Test connectivity" on the profiles page first.
- Top status shows "SSH: Connected / Connecting… / Connection failed / Not connected". While not connected the message area shows a waiting hint; remote terminals wait for connection readiness before creating sessions.
- Disconnects auto-reconnect, and returning the app to foreground retries immediately; SSH liveness heartbeats and TCP keepalive keep idle sessions from being dropped by the server or NAT; a silently dead link is detected within about a minute and auto-reconnected, with foreground keepalive held while reconnecting in the background, and a running task is not aborted by the reconnect. On "Connection failed", a "Reconnect" button appears beside it for immediate retry.
- Switching back to a local container closes remote terminal tabs, disconnects remote execution and file access, and stops auto-reconnect; selecting the remote container again reconnects.
- Switching execution backend or changing the current SSH connection stops AI tasks in the old environment and closes old terminal tabs.

While connected, the app periodically collects server status: 1-minute load average, memory usage and CPU usage; CPU needs two samples to compare, first showing about 10 seconds after connecting. Disconnecting or switching to local stops collection and clears the display.

::: details File connections and SFTP channels
- Terminals and commands use one SSH connection, file access an independent SFTP connection, not affecting each other; file-channel anomalies rebuild automatically without interrupting running commands. Port forwarding uses yet another connection.
- Heavy concurrent file operations auto-add SFTP channels, reclaimed when idle keeping a few. The cap is adjustable in "Settings → General → Preferences → Remote connection", default 3, max 20.
:::

## Workspaces and Paths

- Each workspace is a subdirectory of the "remote workspace path". Missing paths are created automatically.
- `~/workspace` in file tools means the current session's workspace; in shell use relative paths or the server's real paths — do not treat the server's `~/workspace` as the current workspace.
- Workspaces under the same SSH connection can run in parallel; commands and terminals start from their own workspace directories.

## What Lives on the Phone vs the Server

In remote mode, commands, files, terminals and workspaces are on the server; most configuration stays on the phone, with only a few "execution environment resources" following the server.

::: details Where data goes (including built-in docs and skill cache)
**On the phone:**

- Chat history, model and vendor configuration, API keys, app settings, logs.
- Memory; project-level memory is keyed by "project + server", so same-named workspaces on different servers never mix.
- Project-level configuration (tool authorization rules, MCP, skill and subagent disable lists), stored per "project + server" in the app's private directory, never written to the server.

**Following the execution environment; in remote mode the server wins:**

- Global skills, subagents and panel scripts: `~/.hulicode/skills/`, `~/.hulicode/agents/`, `~/.hulicode/scripts/` on the server, independent from the local-mode copies.
- Project-level skills and subagents: `<workspace>/.hulicode/skills/` and `agents/` in the server workspace, committable to Git with the codebase.
- Project rules: global rules from `~/.hulicode/AGENTS.md` (or `CLAUDE.md`) on the server, workspace rules from `AGENTS.md` (or `CLAUDE.md`) at the server workspace root; read once per session, changes apply to new sessions.

After connecting or reconnecting, the app syncs built-in documentation to `~/.hulicode/docs/` on the server in the background. It never bulk-deletes your own docs; if a same-named file differs, the original is backed up to `~/.hulicode/docs/.builtin-docs-backups/` before updating. Before the first sync finishes, the AI may temporarily not read not-yet-uploaded built-in docs.

Remote skills and subagents are cached on the phone, isolated by server, login user and workspace; the server only needs common `sh`, `find`, `sha256sum`, `base64`, `head`, `wc`, `tr` commands, no extra services.
:::

MCP servers are the exception: HTTP type connects directly from the app; stdio type runs on the "default container", see below.

## Default Container

In remote mode some local features still run, e.g. stdio MCP servers. They use the "default container", built-in Alpine by default.

::: details Changing the default container
In "Containers & images", edit any local container, enable "Set as default container" and save. The list entry with the "Default" badge is the current default.

After switching containers (including to remote SSH), stdio MCP disconnects and reconnects with the new container; HTTP MCP is unaffected.
:::

## Opening Server Ports on the Phone

The server's `127.0.0.1` is not the phone's `127.0.0.1`. After starting a remote project, use port forwarding to view pages on the phone without exposing the service to the LAN.

1. Install and enable "Remote Port" from the [plugin store](/en/guide/plugins).
2. Open the remote workspace and tell the AI "Start the project and map the service port to my phone". If the service is already running, just give the actual port.
3. Tap the `http://127.0.0.1:port` address the AI returns. It may differ from the server port; use the returned address.

View or close mappings in the settings environment group. Disconnecting SSH or switching execution environment closes mappings automatically. To develop a port-forwarding plugin, see [Tools and Runtime](/en/advanced/plugin/tools-runtime).

## Git Identity and Credentials

In remote mode, Git identity is written to the server; credentials remain phone-local.

::: details Identity location, auto-injection and upload failures
- **Identity**: username and email saved on the Git page are written to the current execution environment. In remote mode that is the server's Git config (project-level if a project identity exists, otherwise global).
- **Credentials**: the phone-local credential file is the single source. In remote mode "Auto-inject credentials" is on by default (switch at the top of the credentials list) and syncs all saved HTTPS Git credentials in full, injecting before commands, terminals and workspace activation so repositories inside or outside the workspace can `git push`/`clone`; the server's global Git config is untouched, and switching off, disconnecting or changing servers cleans the remote file up. Everything else keeps working over remote SSH: LAN MCP endpoints added on the phone connect directly from the phone (see [MCP Servers](/en/guide/mcp)), and global/plugin MCP, skills and subagents do not stop working in remote mode.
- Credentials upload via SFTP, fully written before replacing the original file; upload failure keeps the original. Remote commands and new terminals inherit the current workspace's Git credential config; the remote helper returns immediately when no matching credential is found, without waiting for a phone prompt; add new credentials on the app credentials page first, then sync.
:::

## Troubleshooting Connection Failures

1. Return to "Connections & sync → Connection profiles" and "Test connectivity" on that SSH/SFTP channel. Unconfirmed host fingerprints, wrong port/password, or SFTP disabled on the server all surface here.
2. Check the remote workspace path exists and the current user can write to it.
3. Watch the chat page top status: stuck on "Connecting…" usually means network or port unreachable; switching back to a local container stops reconnecting — fix the config, then switch back.
4. If file operations report insufficient channels, lower the "SFTP channel cap" in "Settings → General → Preferences → Remote connection". Default 3, max 20; setting it above the server's `MaxSessions` (OpenSSH default 10) makes excess channels fail to create.

## InstaBox

Remote SSH channels can use InstaBox cloud machines directly:

1. In the InstaBox Dashboard machine details, create an SSH token and copy the whole `ssh -p 2222 ibssh_...@ssh.instabox.sh` command line.
2. Open "Settings → Runtime → Connections & Sync", create a connection, and paste the whole command into "InstaBox SSH command"; host, port and token fill in automatically with `InstaBox Token` auth selected.
3. Save, then create a remote SSH container under "Containers & images" selecting that connection; InstaBox's remote workspace path defaults to `/data/home/workspace`, and first connection auto-creates that directory and the default workspace. Even a previously saved old default path is auto-corrected to InstaBox's persistent directory.

InstaBox tokens use SSH `none` authentication, with the token itself as the SSH username; when a token expires, regenerate it in the Dashboard and update the connection.

### Sandbox Keepalive

Keepalive runs on two channels and is on by default while SSH is connected:

- **Activity lease**: renewed every 16 minutes, aligned with the 4-minute activity beat to merge phone radio wakeups (lease TTL 3600 seconds). It only prevents idle suspension; it does not count as "use" and cannot extend the free tier's per-run runtime. The lease is released when keepalive is turned off or the connection drops.
- **Real activity**: every 4 minutes a sustained 75-second workload runs over SSH and is waited to completion. The free plan is 4 cores / 8 GB, where a constant single-core hash barely moves the machine-wide curve, so the workload fluctuates on both CPU and memory: two nice-priority workers step their duty cycle every 5 seconds (about 0.7-1.9 vCPU total, never saturating all 4 cores or stealing CPU from your tasks) while memory allocation swings between 25% and 100% of a cap set to 18% of available memory, at most 1.5 GB (about 0.3-1.3 GB of swing on an idle 8 GB machine, shrinking automatically when your tasks use memory). The platform extends free-plan runtime based on minutes in use within the last 30 minutes (5+ minutes extends), and instant commands such as `uptime` do not register as use, so the sandbox would be paused into cooldown for having almost no activity; the sustained workload accumulates about 9 minutes of use per 30-minute window.

Keepalive stops on disconnect, switching servers, or switching back to a local container. When the runtime cap triggers a cooldown (`409 machine_cooldown`), the app waits out the server-provided cooldown before waking instead of retrying frequently; waking waits at most about 45 seconds and shows a "waking" state meanwhile. Keepalive status and the latest result are visible in settings.

The toggle is "InstaBox sandbox keepalive" under "Settings → General → Preferences → Remote connection". It only affects InstaBox hosts; toggling never disconnects the current connection nor affects other servers.

If the connection drops unexpectedly during command execution, the app auto-reconnects: commands not yet sent to the server resend automatically, already-sent side-effect-free read-only commands may rerun once, and write commands never repeat; after reconnecting you can continue without manual reconnection.

The InstaBox SSH token is stored encrypted with the system Keystore in the connection credentials (legacy records that kept the token as a plaintext username are migrated and encrypted at startup); backups without secrets do not carry the token.

Remote server stats collection is on by default and can be turned off via general.remoteSystemStatsEnabled.


SSH liveness is verified with a real exec probe every 15 seconds, and connecting only reports connected after an exec check passes; half-open connections and cooldown gateways that accept auth but never answer exec are treated as failed instead of showing as connected. InstaBox keepalive renews the activity lease every 16 minutes and runs a sustained 75-second CPU+memory fluctuating workload every 4 minutes, because the free plan extends a run based on minutes in use within the last 30 minutes and instant commands do not register. Max-runtime cooldown cannot be bypassed: the chat header shows the cooldown end time, reconnect attempts pause during cooldown, and the sandbox is woken and reconnected automatically when it ends.
