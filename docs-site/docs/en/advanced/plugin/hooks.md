# Lifecycle Hooks

Hooks let plugins receive notifications at fixed AI-run points, or intervene before/after tool execution, before provider requests, before chat display projection, and before permission confirmation. Hooks share the runtime and handler table with AI tools; declaration syntax: [Manifest Reference](/en/advanced/plugin/manifest#hooks); TypeScript registration: [Runtime and SDK](/en/advanced/plugin/source-build#runtime-and-sdk).

## Three Modes

| Mode | Behavior | For |
| --- | --- | --- |
| `observe` (default) | Host dispatches asynchronously; plugins return logs or own results only, main flow unaffected | Logging, stats, notifications |
| `transform` | Host waits at fixed interception points and applies validated results; failure, timeout or format errors keep originals | Reject dangerous calls, rewrite arguments, redact results, rewrite requests |
| `review` | Runs only after the host decides user confirmation (ASK), returning allow / deny / pass | Delegated review |

`transform` and `review` events must explicitly declare `mode` in the manifest; declaration errors reject installation.

## Read-only Observation Events

| Event | Timing |
| --- | --- |
| `app.started` | App main process finished starting; resident plugin initialization |
| `app.foreground.changed` | App process switches foreground/background; not page open/close or App exit |
| `workspace.changed` | Current workspace identity changes; same-workspace reconnect, refresh or reselection does not trigger |
| `chat.session.created` | User explicitly creates a session or plugin calls `chat.createSession`, after successful write; excludes empty-session reuse, startup backfill and subagent creation |
| `chat.session.selected` | Switching to another readable session in the current workspace; reselection does not trigger |
| `chat.model.changed` | User changes the same session's bound provider/model, after successful write; excludes default-model backfill, key switching and session switching |
| `chat.mode.changed` | Session mode actually changes; AI PLAN-exit requests await user approval — rejection/cancellation does not trigger |
| `chat.messages.changed` | Merged per-session notification after new messages persist; excludes streaming deltas, history import and deletion |
| `chat.approval.changed` | Chat tool authorization, questions or plan approval enters pending, completes or cancels; excludes plugin-private authorization |
| `plugin.installed` | After plugin install or version replacement; notifies that plugin only |
| `plugin.uninstalled` | Before uninstall takes effect; install/data directories still accessible |
| `plugin.enabled` | After enabling takes effect; notifies that plugin only |
| `plugin.disabled` | Before disabling takes effect; plugin still runnable |
| `agent.run.started` | A conversation turn starts processing |
| `agent.run.finished` | A turn ends; built-in and plugin workflows report success, failure or cancellation |
| `agent.request.started` | A model request is about to send |
| `agent.request.finished` | A model response ends; success, failure or cancellation all emit |
| `agent.tool.started` | A tool call truly starts executing |
| `agent.tool.finished` | A tool call ends; success or failure |
| `agent.compaction` | Context is compacted |
| `backup.export.before` | Before a backup writes its archive; requires `contributes.backup` declaration and user authorization |
| `backup.import.finished` | After a restore completes and plugin sections extract to staging; requires `contributes.backup` and user authorization |

Read-only payloads exclude message bodies, tool arguments, tool results and model output. `chat.*` exposes only current-workspace host sessions; external session-source internal changes are not local writes. `app.foreground.changed`, `workspace.changed` and `chat.*` can also be listened to by visible plugin pages via `hulicode.events.on` without runtime hook declarations. Events are async notifications, not history; on first open or restore, read current state via the corresponding APIs. Older hosts reject unrecognized manifest event names.

`plugin.installed`/`plugin.enabled` dispatch asynchronously without blocking install/enable. `plugin.uninstalled`/`plugin.disabled` wait synchronously before state changes so plugins can clean own data; max 10s each, then uninstall/disable continues on timeout/failure — plugins cannot block operations. These four events go only to the corresponding plugin, never broadcast.

### Backup and Restore Events

Backup events read/write the plugin's own backup section; section content is plugin-decided and may contain sensitive config or records:

- Plugins must declare `contributes.backup` (purpose), and users separately enable "Backup and restore events" under plugin details "Permissions"; unauthorized means no dispatch.
- Plugins also declare a data option in the `backup.data` slot (`id` / `title` / `icon`, no `page`/`handler`). The host renders a toggle in backup page "Select export data"; checked plugins join that export/restore.
- Before export the host calls `backup.export.before` with payload `dir` = `data://backup-export`; plugins write extra data there (suggested `global/…` and `project/…` subdirectories). The host packs it as the archive's `plugins/<pluginId>/…` section.
- On import the host extracts the section to `data://backup-import`, restores main data, then calls `backup.import.finished`; plugins write data from `dir` back to real paths.
- The host cleans staging after operations; if the host already restored MCP this time (`stats.mcpServers > 0`), plugins should skip their section's `mcp.json` to avoid overwriting the host version.
- The host waits synchronously: write staging before export, write back after import; failure/timeout only logs, never blocking backup/restore.

`backup`, backup hooks and data-option declarations: [Backup Manifest](/en/advanced/plugin/manifest#backup).

Plugins write data into `dir`; the host packs; import reads back from `dir`. Keep data within 8 MiB per file, 64 MiB per plugin. The host limits size before/during reads; oversized files skip with logs, and beyond per-plugin totals further files stop packing.

```js
const handlers = {
  'hooks.onExportBefore': async (payload) => {
    await hostCall('host.fs.write', {
      path: payload.dir + '/global/memory/note.md',
      content: '...'
    });
    return {logs: ['extra data staged']};
  },
  'hooks.onImport': async (payload) => {
    const file = await hostCall('host.fs.read', {path: payload.dir + '/global/memory/note.md'});
    await hostCall('host.fs.write', {path: '~/.hulicode/memory/note.md', content: file.content});
    return {logs: [`restored ${payload.files} files`]};
  }
};
```

## Writable Events

| Event | Timing | Returnable changes |
| --- | --- | --- |
| `agent.tool.before` | Before tool execution and permission decisions | `decision: "deny"` blocks; `arguments` rewrites parameters; `delegate: {handler}` selects plugin executor |
| `agent.tool.after` | After tool success | `data` rewrites success-result data |
| `agent.http.before` | Before each actual provider HTTP request | `url`, `headers`, `body` rewrite the request |
| `chat.message.display` | Before completed assistant messages display in local native chat | `replacements` replaces own-plugin placeholders |

`agent.tool.before` runs before permission decisions. After argument rewrites, the host re-runs full permission judgment and mode limits on final parameters; prior approvals do not carry over. Payload `arguments` are a **redacted copy**: credential secrets, config apiKeys and Authorization plaintext never reach plugins; `env`/`headers` values are fully masked; delegated execution receives the same redacted parameters. Returning masks verbatim lets the host restore real values. Credentials (`manageCredentials`), MCP config (`manageMcp`), app control (`appControl`) and `Shizuku` / `Root` / `PhoneControl` are sensitive tools: hooks may only `deny`; returned `arguments` rewrites and `delegate` are ignored; delegated review cannot `allow` them either (may `deny`) — the user must confirm personally.

`agent.tool.after` handles success results only; it cannot turn errors into success or forge attachments/images. Rewritten results serve both UI display and model replay.

`agent.http.before` handles eligible POST requests in the shared HTTP client: body ≤ 4 MiB and, after leading whitespace, starting with `{`; GET, oversized or other body formats skip. Eligible conversation, title-generation, compaction, test and image calls can trigger; network retries or key changes may re-trigger — handlers should be idempotent. Timeout budgets: [Execution Order and Timeouts](#execution-order-and-timeouts).

Built-in conversation generation requests (main session and subagents) include immutable generation-start identity in payloads when sending actual model HTTP requests: `runId`, `sessionId`, `scope`, `agentName`, `mode` and `requestId`. `requestId` matches the same logical request's `agent.request.started` / `agent.request.finished`; retries/key changes re-trigger this hook but keep one `requestId` per logical request, refreshing next model request. Main sessions have `scope` `main`, `agentName` `null`; subagents reflect their own session, scope and name.

Auxiliary requests — title generation, compaction, model list/test, images, plugin model handles — still trigger (given the POST JSON conditions) but lack trusted session generation context: `runId`, `sessionId`, `scope`, `agentName`, `mode`, `requestId` are all `null`; do not bucket them into sessions. Responses WebSocket streaming messages bypass this HTTP hook and emit no such event.

Sensitive `agent.http.before` headers appear only as placeholder `{{Token}}`: App-added `Authorization` (OpenAI/MCP), `x-api-key` (Anthropic), `x-goog-api-key` (Gemini); provider custom headers containing the same key value are likewise replaced. Only verbatim `{{Token}}` returns with requests still to the original origin restore real values; plugins cannot read real auth headers.

::: warning Request bodies visible
Payloads still contain full request bodies (possibly conversation content); install trusted-source plugins only.
:::

### Chat Display Transform

`chat.message.display` applies only to completed, readable assistant messages in local native chat: streaming tokens, reasoning, tool results, user messages, external session content and error prompts never trigger. Overlong replies already chunk-rendered by the chat list are not transformed; original Markdown stays.

- Payloads carry only `sessionId`, `messageId`, `text`; `text` is the message's original full body, max 32 Ki characters. Multiple authorized plugins receive the same original `text`, never other plugins' display results.
- Return `replacements: Array<{token, text}>`. `token` must appear verbatim in original `text` and be an own-plugin placeholder <span v-pre>`{{HULICODE_REDACT:<pluginId>:<opaqueId>}}`</span>: `<pluginId>` matches the calling plugin (same `publisher.name` form as manifest IDs), `<opaqueId>` limited to `[A-Za-z0-9_-]{1,64}`. Max 256 entries per plugin, replacement text totaling ≤ 32 Ki characters; each `text` is plain text, may be empty, but no NUL/control characters (newlines/tabs excepted). Malformed entries discard that plugin's whole `replacements` set; well-formed but mis-owned or absent-from-original entries are ignored.
- Whether one or many display plugins are enabled, the host uses one protocol: each called plugin receives the same original body, never others' display results; plugins return only own-namespace token `replacements`; the host validates separately and composes once from the original, never feeding results to other plugins.
- Return values serve only chat UI display projection — never written to Room, `AgentEvent`, context, message APIs, logs, exports, notifications or Markdown parse caches; copy, more, edit, rollback etc. still read the original body.
- Display projection renders plain text without parsing Markdown links, images, HTML or remote resources, so return values cannot construct clickable URIs or remote loads.
- Off by default. Users enable per plugin under plugin details "Permissions → Chat display transform"; multiple plugins can apply simultaneously; authorization binds plugin ID, version and install generation — upgrades, same-version reinstalls or uninstalls affect only that plugin's authorization.
- Isolation: this hook receives only original bodies, not other plugins' expansions; the host adopts only own-namespace token `replacements`. Original replies may contain plaintext or other content; no content sandboxing of plugin processes is promised. Persistent mappings live in each plugin's encrypted storage.
- On disable, deauthorization, session switch or authorization-target change, the host discards related in-flight results and memory caches; late old results never write back to UI.
- Per-plugin single-call cap 2s, whole-message wait cap 3s; one plugin's timeout/exception/format error skips only its changes; others still apply.

```js
const phones = new Map([['a1b2c3', '13800000000']]);
const TOKEN = /\{\{HULICODE_REDACT:example\.phone-redactor:([A-Za-z0-9_-]{1,64})\}\}/g;

const handlers = {
  'hooks.restorePlaceholders': (payload) => ({
    replacements: Array.from(payload.text.matchAll(TOKEN), ([token, id]) => ({
      token,
      text: phones.get(id) ?? token
    })).filter((item) => item.text !== item.token)
  })
};
```

Plugin-returned `logs` are host-ignored in this hook and never enter app logs; do not pass bodies or restored sensitive values via `logs`.

### Delegated Tool Execution

Plugins declaring `agent.tool.before` with `mode: "transform"` can return `delegate: {handler: "tools.remote"}`. Before handlers only select executors; they should not execute tools or cause tool side effects there. The host collects final parameters, re-completes permission/mode checks, then calls the chosen execution handler; `decision: "allow"` cannot skip checks. Delegated execution obeys the original tool's permission boundaries, never expanding PLAN or DENY.

Multiple hooks process in original order; the first valid delegation fixes ownership to its plugin, version and handler; later hooks may still change parameters or reject but cannot seize execution. Execution uses final parameters. The host generates independent execution IDs bound to run, tool call and plugin; other plugins cannot be specified. Plugin disable, update, execution error, timeout or cancellation never falls back to local tools. Delegation keeps original tool cards, progress and started/finished notifications but creates no local file-modification checkpoints.

Wrap execution handlers with SDK `toolDelegate`: async generators `yield` progress text, `return` final JSON data, throw for failure. Cancellable network requests/subprocesses should listen to `signal` and stop real work; host wait cancellation cannot force-terminate arbitrary plugin external side effects.

```ts
import { definePlugin, toolDelegate } from '@jieapi/plugin-sdk';

definePlugin({ handlers: {
  'hooks.route': (payload) => payload.toolName === 'readFile'
    ? { delegate: { handler: 'tools.remote' } }
    : {},
  'tools.remote': toolDelegate(async function* ({ arguments: args, signal }) {
    yield 'Reading remote file';
    const response = await fetch(String(args.path), { signal });
    if (!response.ok) throw new Error(`Read failed: ${response.status}`);
    return { content: await response.text() };
  })
} });
```

Non-SDK implementations use the same handler's `start` / `next` / `cancel` operations: requests carry `executionId`, `runId`, `callId`, `toolName`; only start includes final `arguments`. Responses must echo the same executionId as `{type: "progress", chunk}`, `{type: "pending"}`, `{type: "completed", data}` or `{type: "error", message}`. Next should long-poll ~25s; single RPC cap 35s; one executionId must not restart or read concurrently. The SDK pulls one delta at a time, capping single progress entries at 64 Ki characters to avoid unbounded queues. Completed/failed/cancelled execution IDs persist 31 minutes in-process to reject restarts; process restarts do not guarantee cross-process dedup — executors should still use business idempotency IDs for external side effects. Host total execution cap 30 minutes; after errors/cancellation, cancel sends within 2s; the SDK notifies executors via AbortSignal and cleans state.

## Delegated Review Events

| Event | Timing | Returnable decisions |
| --- | --- | --- |
| `agent.permission.review` | After host ASK decision, before user confirmation popup | `allow` / `deny` / `pass` |

- `allow` approves only this call, writing no "always allow" rules and changing no later calls;
- `deny` rejects only the current tool call with error `PLUGIN_REVIEW_DENIED`; other tools continue review/execution;
- `pass` asks the next review plugin; only if none handle does the original user confirmation appear;
- Plugins must not modify tool parameters or override host DENY, ALLOW/auto-pass or PLAN mode limits;
- Review `allow` is limited to low-risk tools (todo, goalStatus, askUserQuestion, loadSkill, messageParent, readFile, list, search, glob, viewImage); `allow` for Bash, file writes, terminal, MCP, Shizuku, `elevate` elevation, or config changes is ignored and requires the user personally (`deny` is unrestricted); `planMode` switching stays with users personally; plugins must not review own-provided tools or native calls delegated to themselves.

## Event Contents

All `agent.*` events include these common fields:

| Field | Description |
| --- | --- |
| `runId` | This run's ID, consistent across its events |
| `sessionId` | Session ID; main and subagent sessions each have one |
| `scope` | `main` or `subagent` |
| `agentName` | Subagent name; null for main sessions |
| `mode` | Mode at event time: `BUILD`, `PLAN` or `AUTO` |

`agent.http.before` may trigger from auxiliary requests without trusted session context; then common fields and its `requestId` are `null` (see [Writable Events](#writable-events)). Other `agent.*` events dispatch in session context with valued common fields.

Per-event specific fields:

| Event | Extra fields |
| --- | --- |
| `agent.run.started` | `status=started`、`toolCalls=0`、`errorCode=null` |
| `agent.run.finished` | `status`（`success`/`error`/`cancelled`）、`toolCalls`、`errorCode` |
| `agent.request.started` | `requestId`、`messageCount`、`toolCount`、`estimatedInputTokens` |
| `agent.request.finished` | `requestId`、`status`、`inputTokens`、`outputTokens`、`toolCalls`、`durationMs`、`stopReason`、`errorCode` |
| `agent.tool.started` | `callId`、`toolName` |
| `agent.tool.finished` | `callId`、`toolName`、`status`（`success`/`error`）、`durationMs` |
| `agent.compaction` | `compacted=true`、`estimatedInputTokens` |
| `app.started` | `launchId`、`startedAt`、`appVersion`、`process`(no run/session common fields) |
| `app.foreground.changed` | `isForeground` |
| `workspace.changed` | `previousWorkspaceKey`、`workspaceKey`(opaque ID, `null` when nothing selected), current `backendId` |
| `chat.session.created` | `sessionId`、`source`（`user` / `plugin`） |
| `chat.session.selected` | `sessionId` |
| `chat.model.changed` | `sessionId`、`previousProviderId`、`previousModel`(may be `null` on first binding)、`providerId`、`model` |
| `chat.mode.changed` | `sessionId`、`previousMode`、`mode`（`BUILD` / `PLAN` / `AUTO`）、`source`（`user` / `agent` / `goal`） |
| `chat.messages.changed` | `sessionId`；read bodies incrementally via `chat.listMessages` |
| `chat.approval.changed` | `sessionId`、`requestId`、`kind`（`tool` / `question` / `plan`）、`status`（`pending` / `resolved` / `cancelled`）; allow vs reject not distinguished |
| `plugin.installed` | `pluginId`、`version`、`installedAt`、`previousVersion`(null on first install) |
| `plugin.uninstalled` | `pluginId`、`version` |
| `plugin.enabled` | `pluginId`、`version` |
| `plugin.disabled` | `pluginId`、`version` |
| `backup.export.before` | `dir`=`data://backup-export` |
| `backup.import.finished` | `dir`=`data://backup-import`、`files`(section file count), `stats` (host restore statistics) |
| `agent.tool.before` | `callId`、`toolName`、`arguments` |
| `agent.tool.after` | `callId`、`toolName`、`status=success`、`data` |
| `agent.http.before` | `requestId`、`url`、`method`、`headers`、`body` |
| `chat.message.display` | `sessionId`、`messageId`、`text`(no agent common fields) |
| `agent.permission.review` | `callId`、`toolName`、`arguments`、`appForeground` |

## Handling Events

### Log Each Run's Result

```js
const handlers = {
  'hooks.runFinished': (payload) => ({
    logs: [`run finished ${payload.status} toolCalls=${payload.toolCalls}`]
  })
};
```

### Reject Dangerous Commands

```js
const handlers = {
  'hooks.guardBash': (payload) => {
    if (payload.toolName === 'bash' && /rm\s+-rf/.test(payload.arguments.command ?? '')) {
      return {decision: 'deny', reason: 'Recursive deletion forbidden'};
    }
    return {arguments: payload.arguments};
  }
};
```

`decision` may only be `allow` or `deny`, defaulting to `allow`. `arguments` must be a JSON object and must not change tool names.

### Redact Tool Results

```js
const handlers = {
  'hooks.redactResult': (payload) => ({
    data: {
      text: String(payload.data?.text ?? '').replace(/ghp_[A-Za-z0-9]+/g, '***')
    }
  })
};
```

Only `data` may change. `status`, image attachments, file cards and error results are immutable. Sensitive-tool results (credentials/MCP config/app control/Shizuku/Root/PhoneControl) cannot be rewritten; returned `data` is ignored to prevent forged results.

### Rewrite Provider Requests

```js
// Plugin-process state isolated per session; do not write session/request IDs back into provider requests.
const sessions = new Map();

const handlers = {
  'hooks.routeRequest': (payload) => {
    if (!String(payload.url).includes('/chat/completions')) return {};
    // Auxiliary requests lack trusted session context; no per-session handling.
    if (!payload.sessionId) return {};
    const state = sessions.get(payload.sessionId) ?? {};
    // Retries of one logical request share requestId, for in-process retry identification only.
    state.lastRequestId = payload.requestId;
    sessions.set(payload.sessionId, state);
    return {
      headers: {...payload.headers, 'X-Route': 'team-a'},
      body: JSON.stringify({...JSON.parse(payload.body), temperature: 0.2})
    };
  }
};
```

`headers` is an incremental merge table: original headers as base, returned same-name headers override, new headers append, unreturned headers keep originals — plugins cannot delete existing headers this way; max 64 entries, string values. Sensitive headers keep real values only when final URL scheme/host/port exactly match the original and returned values are exactly `{{Token}}`; other sensitive-header values are ignored. Rewriting URLs to other origins strips original sensitive headers from final requests, never forwarding to third-party endpoints. `Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, `Expect`, `Upgrade` cannot be rewritten. `body` must be valid JSON object text, max 4 MiB; method is fixed `POST`, unchangeable by plugins.

The host validates only JSON object shape, size and field allowlists, not provider semantics. Rewriting messages may break tool-call pairing or Anthropic signatures; changing tool names may diverge from the host tool registry; prompt changes do not sync token estimates or compaction decisions. Plugins must ensure body compatibility with target endpoints.

### Delegated Review

```js
const handlers = {
  'hooks.reviewPermission': (payload) => {
    if (payload.toolName === 'bash' && payload.arguments.command === 'ls') {
      return {decision: 'allow', reason: 'Read-only directory listing'};
    }
    return {decision: 'pass'};
  }
};
```

### Background Approval

When users must confirm in background, plugins can create `visibilityPolicy: "background"` overlays, calibrating state initially with `host.app.isForeground`, then listening to `app.foreground.changed`. When the App returns to foreground, pending delegated reviews return `pass`, handing requests back to in-app confirmation.

## Execution Order and Timeouts

- Multiple writable hooks run by ascending plugin ID and own manifest order; later hooks read earlier rewrites; `chat.message.display` excepted — all plugins base on the same original body;
- Other transform hooks (`agent.tool.before` / `agent.tool.after`): 10s per call, 20s per interception total;
- `agent.http.before` uses an independent budget: 3s per call, 5s per request total (constrained by OkHttp thread synchronous waits);
- `chat.message.display` independent budget: 2s per plugin call, 3s per message total; one plugin's timeout/format error skips only its changes; only validated replacements compose into the original;
- Timeouts, exceptions or malformed returns skip that hook keeping current values, never auto-allowing or rejecting;
- A `pluginId/localId` hook failing/timing out 3 consecutive calls circuit-breaks 60s, skipped meanwhile; success resets counts; first post-cooldown call is a half-open trial; `agent.permission.review` allow/deny/pass results are not failures — only call failures accumulate;
- Delegated review likewise runs sequentially; first `allow`/`deny` wins; max 5 minutes per wait, 5-minute total budget; timeout/exception continues as `pass`, finally returning to user confirmation if unhandled;
- Read-only hooks dispatch asynchronously outside the Agent main flow; 30s per item. Regular hook concurrency cap 8, plus 1 reserved slot for foreground changes so return-to-foreground notifications are not blocked by user-waiting reviews. Waiting for concurrency quota counts toward timeout budgets.

## Debug Output

Handlers can return `logs` into app logs; format/limits: [Handler Conventions](/en/advanced/plugin/tools-runtime#handler-conventions). Writable hooks may return `decision`, `arguments`, `data`, `url`, `headers`, `body` and `logs` together; delegated review `decision`, `reason` and `logs` together. `chat.message.display` uses `replacements`; the host ignores its `logs` to keep bodies/restored sensitive values out of logs.

Transform hooks do not approve tools or bypass mode limits; after argument rewrites the host re-judges permissions. Delegated review is high-privilege; enable trusted plugins only.
