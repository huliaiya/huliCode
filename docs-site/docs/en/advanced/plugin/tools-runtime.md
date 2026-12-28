# AI Tools and Plugin Runtime

AI tools let models call plugin code; the same runtime answers hooks and page calls. Register handlers with TypeScript + SDK; source syntax: [Runtime and SDK](/en/advanced/plugin/source-build#runtime-and-sdk); this page covers tool behavior, host APIs and the underlying protocol.

## Declaring Tools

Declare `handler` and `inputSchema` in `contributes.tools` with `runtime`; field syntax: [Tool Manifest](/en/advanced/plugin/manifest#tools).

`inputSchema` points to in-package JSON files, e.g. `schemas/echo.input.json`:

```json
{
  "type": "object",
  "properties": {
    "text": {"type": "string", "description": "Text to echo"}
  },
  "required": ["text"]
}
```

`handler` is a key in the entry script's handler table. AI-exposed tool names are host-generated:

```text
plugin__<sanitized-plugin-id>__<sanitized-tool-id>
```

E.g. `demo.hello`'s `echo` shows as `plugin__demo_hello__echo`. Dots and other illegal characters become underscores; plugins cannot override built-in tool names.

First calls show tool authorization prompts; PLAN mode intercepts as external tools. Every call re-runs permission judgment; prior approvals never auto-pass.

## Runtime Entry

`runtime` supports:

| Type | Start command | Entry suffixes |
| --- | --- | --- |
| `javascript` | `node <entry>` | `.js`、`.mjs`、`.cjs` |
| `python` | `python3 <entry>` | `.py` |

`command` can override start commands; arrays go directly to `execve` without shells. Entry files max 2 MiB; working directory is the plugin's install directory.

`resident: true` exempts processes from 10-minute idle reclamation. Plugin disable/uninstall/version replacement or App process end still closes them. Resident processes continuously occupy memory/container resources; enable only for truly resident services.

Tool calls time out at 120s each. Timeouts/process exceptions end calls returning tool errors; resident processes are not directly terminated for such timeouts.

## Process Protocol

The TypeScript SDK handles messaging; with other languages or custom protocol implementations, host and plugin read/write line-delimited JSON, one message per line, never spanning lines.

Host to plugin:

| Method | Parameters | Description |
| --- | --- | --- |
| `tool.invoke` | `{handler, args}` | Execute AI tools |
| `hook.invoke` | `{handler, args}` | Execute lifecycle hooks |
| `ui.invoke` | `{handler, args}` | Pages call processes via `hulicode.invoke`; editor actions can return `edits` |
| `backend.invoke` | `{handler, args}` | Execute backend file, command, terminal and workspace operations |
| `workflow.invoke` | `{handler, args}` | Execute Agent workflow turns, cancellation, compaction or title generation |

Plugins return `result` or `error` with the same `id`:

```json
{"jsonrpc":"2.0","id":1,"result":{"text":"hello"}}
{"jsonrpc":"2.0","id":2,"error":{"code":"PLUGIN_ERROR","message":"something failed"}}
```

Process-to-host calls use `host.*` requests; SDK `hostCall` generates `id`s matching responses. Custom implementations must also distinguish responses from notifications.

Page events use SDK `emit`; usage: [Plugin Events](/en/advanced/plugin/ui-components#plugin-events). Custom runtimes output id-less notifications per line:

```json
{"jsonrpc":"2.0","method":"plugin.event","params":{"name":"records.changed","payload":{"count":4}}}
```

### UDS Binary Channel

For high-throughput scenarios (`executionBackends` file-byte transfer, streaming command output, `pty` terminals, `workflows` streaming events), the host injects Unix Domain Socket (`AF_UNIX`) channel parameters via environment variables at plugin process startup:

| Environment variable | Description |
| --- | --- |
| `HULICODE_IPC_SOCKET` | In-container Unix Domain Socket file path |
| `HULICODE_IPC_TOKEN` | Auth token for first-frame connection handshake |

With `@jieapi/plugin-sdk` `definePlugin(...)`, the SDK automatically creates a listening server at `HULICODE_IPC_SOCKET` and sends `{"jsonrpc":"2.0","method":"ipc.ready","params":{"socket":...}}` to `stdout` when ready. The host connects and immediately sends a `PING` frame carrying `{"token": "..."}`; validated replies `PONG` complete handshakes; thereafter `hostCall`, `emit` and `backend.invoke` / `workflow.invoke` prefer this binary channel, seamlessly falling back to `stdin`/`stdout` NDJSON when unconnected/unavailable.

Binary frames use 16-byte big-endian headers separating scheduling metadata from raw binary payloads (avoiding Base64/JSON-escape overhead):

```text
+------------+---------+------+----------+----------+------------+-------------------+-------------------+
| Magic (2B) | Ver(1B) | Type | StreamId | MetaLen  | PayloadLen | Meta (UTF-8 JSON) | Payload (Raw)     |
| 0x4143     | 0x01    | 1B   | 4B (u32) | 4B (u32) | 4B (u32)   | MetaLen bytes     | PayloadLen bytes  |
+------------+---------+------+----------+----------+------------+-------------------+-------------------+
```

- **Frame types (`Type`)**:`REQ (1)`、`RESP (2)`、`ERR (3)`、`STREAM_DATA (4)`、`STREAM_END (5)`、`EVENT (6)`、`PING (7)`、`PONG (8)`。
- **Chunking and limits**: `Meta` cap `1 MiB`, single-frame `Payload` cap `16 MiB`, default chunk `64 KiB`. Large flows multiplex by `StreamId` in separate write queues from control frames, avoiding file/log streams blocking cancellation/approval control requests.
- **SDK helpers**: `binaryResult(payload, meta)` returns `Uint8Array` binary payloads directly; `workflow.invoke` handlers can return async generators (`async function*`) `yield`ing workflow events; high-frequency incremental output can micro-batch via `createEventCoalescer`.

## Host API Details

Processes call uniformly via `hostCall('host.<method>', {params})`; some page-bridge methods use positional parameters — do not copy call forms directly.

Method names/arguments have SDK type declarations (`@jieapi/plugin-sdk` `HostMethodMap`): without generics, method names autocomplete, typos error at compile time, parameters/returns infer automatically; explicit return types can still use `hostCall<T>('host.<method>', {params})`, which validates field names/types only, not field-method correspondence — prefer inference over generics.

Custom protocol implementations must use host-supported method names; typos return `METHOD_UNKNOWN` at runtime. Tables below correspond one-to-one with SDK declarations.

### Method Deprecation and Migration

Before removing `host.*` methods the host deprecates them: plugins still compile and calls work, but editors strikethrough call sites with hover showing replacements and planned removal versions (like `1.4.0`). Migrate promptly on such hints: branches truly delete in later versions, after which calls return `METHOD_UNKNOWN`.

`engines.pluginApi` does not rise with single-method deprecations — reporting incompatibility for one or two deprecated methods would reject plugins using only other APIs, so deprecation transitions per-method, not via overall version gates.

### Files

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.fs.read` | `{path}` | `{content, size}`; max 512 KiB per call |
| `host.fs.write` | `{path, content}` | Atomic write; content max 1 MiB |
| `host.fs.list` | `{path}` | `{entries: [{name, isDir, size}]}`; max 500 entries |
| `host.fs.stat` | `{path}` | `{exists, isDir, size}` |
| `host.fs.delete` | `{path}` | Delete files/directories |
| `host.fs.mkdir` | `{path}` | Create directories (including parents) |
| `host.fs.rename` | `{from, to}` | Move/rename; existing targets return `FILE_EXISTS` |
| `host.fs.copy` | `{from, to, overwrite?}` | Copy files/directories; `overwrite` defaults false |
| `host.fs.append` | `{path, content}` | Append text; total ≤ 1 MiB |
| `host.fs.readBinary` | `{path}` | `{base64, size}`; max 512 KiB per call |
| `host.fs.writeBinary` | `{path, base64}` | Base64 write; decoded max 1 MiB |

Host file API path rules match [Page File APIs](/en/advanced/plugin/ui-pages#files): real paths, `~`, `data://`. Processes also get `HULICODE_DATA_DIR`/`HULICODE_WORKSPACE` environment variables; configured GitHub acceleration mirrors in preferences additionally deliver `HULICODE_GITHUB_MIRROR` (usage: [System, Secrets and Network](#system-secrets-and-network)); in SSH mode `host.fs.*` operates remote paths while process-own file operations stay in the phone container.

### Commands and Terminal

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.bash` | `{command, timeout?}` | `{output, exitCode, truncated}`；Default 30s, range 1–300s; commands max 4000 characters |
| `host.terminal.run` | `{command, title?}` | `{tabId, state}`；Commands max 4000 characters |
| `host.terminal.poll` | `{tabId, offset}` | `{output, offset, state, exitCode?, truncated}`；Keeps latest 128 KiB only |
| `host.terminal.stop` | `{tabId}` | Send Ctrl-C; close if not exited in 2s |
| `host.terminal.close` | `{tabId}` | Close tabs |
| `host.terminal.write` | `{tabId, text, appendNewline?}` | Write input to tabs; text max 4000 characters |
| `host.terminal.list` | None | List the plugin's own tabs `{tabId, title, command, state}` |

Terminal tab ownership, display and lifecycle match [Page Terminal APIs](/en/advanced/plugin/ui-pages#commands-and-terminal).

### Sessions and Messages

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.chat.listSessions` | `{includeSubagents?, limit?}` | `{sessions}`；Current workspace only; `limit` defaults 50, cap 200 |
| `host.chat.createSession` | `{title?, mode?}` | `{session}`；`mode` only `build` / `plan` |
| `host.chat.listMessages` | `{sessionId, limit?, before?, after?}` | `{sessionId, messages, hasMore}`；`before` / `after` mutually exclusive |
| `host.chat.sendMessage` | `{sessionId, text}` | `{sessionId, accepted}`；Start regular AI turns; requires live chat page |
| `host.chat.setDraft` | `{text, sessionId?, append?}` | `{sessionId?, accepted}`；Write input box; `append` true appends; requires live chat page |
| `host.chat.stop` | `{sessionId}` | `{sessionId, accepted}`；Stop the session's AI turn |
| `host.chat.openSession` | `{sessionId}` | `{sessionId, accepted}`；Switch chat page current session |
| `host.chat.getSession` | `{sessionId}` | `{session}` |
| `host.chat.renameSession` | `{sessionId, title}` | Rename; titles max 100 characters |
| `host.chat.pinSession` | `{sessionId, pinned}` | Pin/unpin |
| `host.chat.deleteSession` | `{sessionId}` | Delete sessions; requires live chat page |
| `host.chat.getRunState` | `{sessionId}` | `{sessionId, run}` |
| `host.chat.waitForRun` | `{sessionId, timeoutMs?}` | `{timedOut, run}`；Default 120s, range 1–600s |
| `host.chat.listApprovals` | `{sessionId}` | `{tool, question, plan}` |
| `host.chat.resolveToolApproval` | `{sessionId, requestId, choice}` | `once` / `reject`; plugin approval only passes a low-risk allowlist (todo/goalStatus/askUserQuestion/loadSkill/messageParent/readFile/list/search/glob/viewImage); forced per-call confirmation, AUTO/goal sessions, `always` persistent authorization and all other tools are user in-App only; plugin returns get `APPROVAL_FORBIDDEN` (rejection unrestricted) |
| `host.chat.resolveQuestion` | `{sessionId, requestId, answers}` | Answer `AskUserQuestion` |
| `host.chat.resolvePlanApproval` | `{sessionId, requestId, choice}` | Only `refine`; `approve` is user in-App only |

Session scope, message formats, run states and approval behavior: [Page Session APIs](/en/advanced/plugin/ui-pages#sessions-and-messages). Processes await results via `host.chat.waitForRun` or `agent.run.finished` hooks; `sendMessage` only queues. `sendMessage` / `stop` / `openSession` / `deleteSession` need live chat pages, else `CHAT_UI_UNAVAILABLE`.

### System, Secrets and Network

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.notify` | `{title, body, key?}` | Titles max 100 characters, bodies 1000, `key` 64; same `key` overwrites previous |
| `host.tip` | `{title?, text, action?{label, handler}}` | Titles max 80 characters, bodies 500, button text 24; same plugin keeps latest only; queue max 3 |
| `host.app.isForeground` | None | Whether an App Activity is STARTED |
| `host.clipboard.read` / `write` | `{}` / `{text}` | Clipboard text, cap 1 MiB |
| `host.share.text` | `{text, title?}` | Open system share; text max 100000 characters |
| `host.ui.openUrl` | `{url}` | http/https only, max 4096 characters |
| `host.app.info` | None | Package name, version, SDK, language, foreground |
| `host.log` | `{level, message, tag?}` | Write host logs; bodies max 2000 characters |
| `host.secrets.get` / `set` / `delete` | `{key}` / `{key, value}` / `{key}` | Encrypted key-values; values max 64 KiB |
| `host.secrets.list` | None | `{keys}`, key names only |
| `host.http.request` | `{url, method?, headers?, body?, timeout?}` | `{status, headers, body, truncated}`；No redirects, no credential injection |

`host.http.request` accepts http/https only; URLs max 4096 characters, headers max 64 forbidding controlled headers like Host/Content-Length; request/response bodies each max 1 MiB; timeouts 1–60s.

To download from GitHub (release assets, raw files), apply host-preference acceleration mirrors via SDK `githubUrl(url)` instead of maintaining mirror lists:

```ts
import { githubUrl } from '@jieapi/plugin-sdk';

const res = await fetch(githubUrl('https://github.com/owner/repo/releases/download/v1.0.0/tool.zip'));
```

Mirror prefixes deliver via `HULICODE_GITHUB_MIRROR` at process startup; setting changes need plugin-process restarts to refresh; unconfigured `githubUrl` returns verbatim. It rewrites only `github.com`, `raw.githubusercontent.com`, `objects.githubusercontent.com`, `codeload.github.com` addresses; `api.github.com` never mirrors.

### Tools and MCP

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.tools.list` | `{includeSchema?}` | `{tools}`；Max 200 entries, descriptions max 500 characters; `includeSchema` true attaches parameter schemas |
| `host.tools.execute` | `{name, arguments, sessionId?, context?, timeoutMs?}` | Tool results; built-in/MCP tools only; ASK suspends awaiting approval |
| `host.tools.pending` | `{sessionId?}` | `{approval}`；`approval` is `null` without pending requests |
| `host.tools.resolve` | `{requestId, choice}` | `{ok}`；`choice` is `once` / `always` / `reject` |
| `host.mcp.status` | None | `{servers}` connection status |

### Dedicated Capability APIs

| API | Reference |
| --- | --- |
| `host.model.*`：Model lists, handles and streaming requests | [Model Handles and Streaming Calls](/en/advanced/plugin/model-handles#page-and-process-apis) |
| `host.providers.*`：Runtime-register providers, maintain models/credentials | [Runtime-registered Providers](/en/advanced/plugin/shizuku-providers#plugin-providers) |
| `host.shizuku.exec`：Android system commands | [Shizuku](/en/advanced/plugin/shizuku-providers#shizuku) |
| `host.overlay.*`：System overlay management and messages | [Process API](/en/advanced/plugin/overlay#process-api) |

### Port Forwarding

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.ports.forward` | `{port, host?, localPort?}` | `{id, localPort, remoteHost, remotePort, url, direct}`；`host` defaults `127.0.0.1`; occupied `localPort` shifts forward — trust return values |
| `host.ports.close` | `{id}` | `{closed}`；Close only own-plugin mappings |
| `host.ports.list` | None | Own-plugin mapping array |

`host.ports.forward` maps remote-server-view `host:port` to phone `127.0.0.1:localPort`, reusing host SSH connections without plugin access to server credentials. Binds `127.0.0.1` only, never LAN-exposed; same-plugin repeat mappings reuse originals; max 8 per plugin, 32 global.

In local container mode, containers and the App share one network namespace, no tunnel needed: returns `direct: true` with directly accessible `url`. In SSH mode targets probe before tunneling; unlistened targets or server `AllowTcpForwarding no` immediately return `TARGET_UNREACHABLE`; connection drops or environment switches reclaim mappings uniformly, never lingering across connections.

### Workspaces and External Sessions

Activated plugins declaring `contributes.executionBackends` or `contributes.sessions` incrementally maintain own workspaces/external-session groups via these methods (`backendId` / `sourceId` must belong to the current plugin; local IDs or `<plugin-id>:<local-id>` supported):

| Method | Parameters | Description |
| --- | --- | --- |
| `host.workspaces.upsert` | `{backendId, workspaces}` | Incrementally insert/update workspaces by required workspace `id`; max 500 per call |
| `host.workspaces.remove` | `{backendId, workspaceIds}` | Batch-remove workspaces under the execution backend by ID |
| `host.workspaces.set` | `{backendId, workspaces}` | Fully replace workspace lists under the execution backend |
| `host.sessions.upsert` | `{sourceId, sessions}` | Incrementally add/update external session summaries by `sessionId` (partial diff updates) |
| `host.sessions.remove` | `{sourceId, sessionIds}` | Batch-remove specified external sessions by `sessionId` |
| `host.sessions.replaceAll` | `{sourceId, sessions}` | Fully replace the source's session list (first fetch or resync) |
| `host.sessions.setLoading` | `{sourceId, loading}` | Set external-session group loading-indicator state |
| `host.sessions.setError` | `{sourceId, error}` | Set/clear external-session group error prompts (`null` clears) |
| `host.sessions.setThinking` | `{sourceId, sessionId, visible, text?}` | Control external-session chat waiting-thinking bubble display/text |

Each `WorkspaceItem` in `workspaces` contains required `id`, `name`, `path`, plus optional `group`, `available` (default `true`) and nested `capabilities` (optional booleans `createChild`, `delete`, `git`); capability fields cannot flatten at entry top levels. Example:

```json
{
  "backendId": "cloud-box",
  "workspaces": [{
    "id": "demo",
    "name": "Demo",
    "path": "/srv/demo",
    "group": "cloud",
    "available": true,
    "capabilities": { "createChild": true, "delete": false, "git": true }
  }]
}
```

Remove entries via `host.workspaces.remove({backendId: 'cloud-box', workspaceIds: ['demo']})`; the parameter is not `ids`. `host.sessions.setThinking` `visible` is a required boolean.

External session summaries can associate `workflowId`, `backendId`, `workspaceId` metadata for host routing to workflows when users continue messaging in chat. `readMessages` message time fields are `createdAt`; pagination `nextCursor` can be any JSON value (object, array, string, number, boolean or `null`), passed verbatim as `cursor` next page — do not stringify:

```json
{
  "messages": [{
    "id": "m1",
    "role": "assistant",
    "createdAt": 1700000000000,
    "blocks": [{ "type": "text", "text": "Hello" }]
  }],
  "hasMore": true,
  "nextCursor": { "page": 2, "boundary": ["m1", 123] }
}
```

#### External-session Native Structured Q&A (runtime only)

`host.sessions.requestQuestion` / `host.sessions.cancelQuestion` are plugin-process only; page bridges provide no equivalents. `sessionId` must be registered composite `<sourceKey>|<sessionId>`, never bare `sessionId`; questions show via host native single/multi-select cards with per-question "Other" free input.

| Method | Parameters | Returns |
| --- | --- | --- |
| `host.sessions.requestQuestion` | `{sessionId, requestId, questions, timeoutMs?}` | Await user answers;`{requestId, sessionId, status, answers?, reason?}` |
| `host.sessions.cancelQuestion` | `{sessionId, requestId}` | `{requestId, sessionId, status, cancelled}` |

- `questions` 1–4 items, 2–4 options each; `multiSelect` defaults `false`. `timeoutMs` clamps to 5s–10min, default 5min.
- Deduplicated by `requestId` within plugin+session: repeat calls while waiting end with `REQUEST_EXISTS`; short-window retries after terminal states return `already_resolved` with `previousStatus`, never re-carding or re-sending answers. Terminal dedup caches retain ~60s, max 128 entries.
- Answers return once to the first suspended original call. User "Supplement" returns `dismissed`; timeouts `timeout`; remote withdrawal, session removal, plugin disable/reinstall or session backend/workspace changes return `cancelled` with `reason`. `cancelQuestion` `cancelled` indicates whether this call truly withdrew: repeat withdrawals or cancelling answered/timed-out questions return original terminal states with `cancelled: false`, never overwriting; unknown `requestId` returns `not_found`.

```ts
import { sessions } from '@jieapi/plugin-sdk';

const sessionId = 'demo.remote:harness|s1'; // <sourceKey>|<sessionId>
const requestId = 'deploy-choice-1';
const result = await sessions.requestQuestion({
  sessionId,
  requestId,
  questions: [{
    question: 'Choose deployment method',
    header: 'Deploy',
    options: [
      { label: 'Overwrite', description: 'Replace current version directly' },
      { label: 'Canary', description: 'Shift a small traffic slice first' }
    ]
  }],
  timeoutMs: 120000
});

if (result.status === 'answered') {
  // Only this call receives answers; same-requestId retries never re-send.
}

// Actively withdraw before terminal states:
await sessions.cancelQuestion({ sessionId, requestId });
```

### Read-only Passive Subscriptions

Opening external sessions, the host first pulls latest snapshots via `readMessages`. `readMessages` can additionally return `watchCursor` as the snapshot's subscription start; independent from forward-pagination `nextCursor` — never mix. The host then establishes read-only long streams via `watchMessages` over binary IPC:

```json
{
  "sourceId": "harness",
  "sourceKey": "demo.remote:harness",
  "sessionId": "s1",
  "afterCursor": { "seq": 120 }
}
```

`afterCursor` comes from previous `readMessages.watchCursor` or subscription chunks; omittable first time. Handlers return streaming single chunks:

```json
{
  "type": "upsert",
  "message": {
    "id": "m1",
    "role": "assistant",
    "createdAt": 1700000000000,
    "blocks": [{ "type": "text", "text": "Hello" }]
  },
  "cursor": { "seq": 121 }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `type` | Yes | Only `upsert` currently; other types host-ignored |
| `message.id` | Yes | Stable message ID for host merge/dedup; missing/blank chunks never enter chat |
| `message` | Yes | Complete message; bodies may be accumulating snapshots; later same-ID chunks replace in place |
| `cursor` | No | Sequential position after the event, any JSON; host stores without interpreting, returning verbatim as `afterCursor` on reconnect |

Subscription semantics:

- Enabled only with binary IPC; unavailable channels or undeclared handlers fall back to `readMessages` pagination without errors or old-plugin impact.
- The host merges snapshots/deltas and dedups same IDs; duplicate/applied cursors never write updated bodies back to old values. Unique cursors per event recommended; batch sends carry cursor only on the last event.
- Unsubscribing cancels streams only (SDK `context.signal` aborts), never sending/stopping remote tasks; release remote listeners on `signal.aborted`.
- Local `startTurn` turns pause subscriptions; afterwards snapshots re-read reconnecting from new `watchCursor`; leaving/switching sessions discards old sessions' late events.
- Source identity is host-bound; after summary removal or backend/workspace changes, the host stops receiving old bodies/registering old attachments.

Minimal handler (pseudocode, no third-party dependencies):

```js
'sessions.readMessages': async (args) => ({
  messages: await remote.read(args.sessionId, args.cursor),
  nextCursor,
  watchCursor: currentPosition
}),

'sessions.watchMessages': async function* (args, context) {
  const queue = remote.subscribe(args.sessionId, args.afterCursor);
  try {
    while (!context.signal.aborted) {
      const event = await queue.next();
      yield {
        type: 'upsert',
        message: event.message, // { id, role, createdAt, blocks }
        cursor: event.cursor
      };
    }
  } finally {
    queue.close();
  }
}
```

`handlers.watchMessages` needs Apps implementing the interface; old plugins without the handler remain plain pagination reads.

### Workflow and History Attachments

After workflows declare `capabilities.attachments: true` in manifests, the host passes this turn's attachment descriptions in `startTurn.attachments`: `[{ id, name, mimeType, size, isImage }]`. `id` is an opaque handle without real paths or arbitrary file access; plugins read in chunks via the method below, echoing the current turn's `turnId`; handles invalidate immediately on turn end/cancel/plugin disable:

| Method | Parameters | Returns / limits |
| --- | --- | --- |
| `host.workflows.readAttachment` | `{attachmentId, turnId, offset?, maxBytes?}` | `{data, offset, size, eof, name?, mimeType?}`；`data` is Base64, max 256 KiB per chunk; `turnId` must be the current `startTurn`'s; `offset` must match requests; `eof: true` means fully read |

One image in both image and attachment lists generates one handle only; attachment-capable sessions never write phone paths into `userRequest`. Workflows without the capability fail explicitly on attachments; the host never sends text then silently drops attachments.

External-session history attachment blocks can carry stable identity: `{ type: "attachment", id: "a1", name, mimeType, size }` (likewise `file` / `image`). After sources declare `handlers.readAttachment`, native chat shows such blocks as clickable attachment cards, calling handlers on user clicks:

```json
{
  "sourceId": "harness",
  "sourceKey": "demo.remote:harness",
  "sessionId": "s1",
  "messageId": "m1",
  "attachmentId": "a1",
  "offset": 0,
  "maxBytes": 262144
}
```

Handlers return `{ data, offset, size, eof, mimeType? }` under `host.workflows.readAttachment` rules: Base64 `data`, max 256 KiB per chunk, `offset` echoing requests, totals ≤ 32 MiB, final chunks with `eof: true` and lengths aligned to `size`. The host calls only by loaded-message `messageId + attachmentId`, never accepting `path` / `url`; without handlers or block `id`s, old plugins keep showing `[Attachment: name]` text; read failures only prompt users, never writing history.

### Execution Backend Handler Parameters

Backend calls dispatch via `backend.invoke`; `args.backendId` is the full backend ID. Backend `fs` handlers and plugin-called `host.fs.*` are distinct interfaces — never mix operation names/parameters.

Formal `fs` `op`s are `readFile`、`writeFile`、`readBytes`、`writeBytes`、`listFiles`、`listFilesRecursive`、`stat`、`fingerprint`、`permissions`、`resolvePath`、`delete`、`deleteRecursively`、`rename`、`copy`、`move`、`mkdirs`. All operations carry `path`; other parameters:

| Operation | Extra parameters |
| --- | --- |
| `writeFile` | `overwrite: boolean`、`encoding: string`；content via binary payload |
| `writeBytes` | `overwrite: boolean`；bytes via binary payload |
| `readBytes` | optional `maxBytes: number` |
| `listFilesRecursive` | `maxDepth: number` |
| `resolvePath` | `followFinalLink: boolean` |
| `rename` | `newPath: string` |
| `copy`、`move` | `newPath: string`、`overwrite: boolean` |

`permissions` is a formal operation name; the host currently reads permissions from `stat`-returned `permissions` fields. `readFile` / `readBytes` can return content via binary payloads; metadata operations like `stat` / `listFiles` return JSON. File watching and plugin-backend port forwarding are currently closed; manifest `fileWatch` / `portForward` can only be omitted or `false`, never enabled by declaring `true`.

`exec`/`execStream` receive `{backendId, command, projectPath?, timeoutMs, unbounded?}`; working-directory field `projectPath`, timeouts in milliseconds. `unbounded: true` expands synchronous output limits, not infinite timeouts. Synchronous results are `{output, exitCode, truncated?}`; streaming commands return text chunks with exit frames `{type: 'exit', exitCode}`.

Current `terminal` operations: `start`, `status`, `send`, `write`, `writeBytes`, `read`, `stream`, `list`, `close`. `start` uses `command`, optional `title` / `notify` / `sourceSessionId` / `ownerPluginId`; all except `start` / `list` use `tabId`; `send` also needs `input`/`appendNewline`; `write` needs `text`; `writeBytes` uses binary payloads. Do not use closed operations like `open` / `resize`.

### Tool Catalog and Delegated Execution

`host.tools.list({includeSchema?})` returns host-registered tools: `name`, `description`, `type` (`builtin` / `mcp` / `plugin`), `permissionPolicy` (e.g. `ask`, `auto_approve`) and `capabilities`. `includeSchema: true` additionally returns `inputSchema`; single schemas beyond 64 KiB or cumulative beyond 256 KiB omit entries without errors. Max 200 entries.

`host.tools.execute({name, arguments, sessionId?, context?, timeoutMs?})` hands one tool call to the host:

| Item | Behavior |
| --- | --- |
| Tool scope | Built-in and MCP tools only; `plugin__` prefixes return `TOOL_NOT_ALLOWED`; unknown tools `TOOL_NOT_FOUND` |
| Session tools | `askUserQuestion`, `planMode`, `goalStatus`, `todo`, `task`, `messageParent` depend on chat sessions; executing here returns `TOOL_NOT_ALLOWED` |
| Sensitive tools | `manageCredentials`, `manageMcp`, `appControl`, `Root`, `PhoneControl`, `ImBridgeSend`, `remoteConnection`, `browser` cannot execute here (approval returns via plugins; self-approval is no boundary), returning `TOOL_NOT_ALLOWED`; forced confirmation for outside-workspace/sensitive path reads returns `TOOL_DENIED` |
| Capability boundary | `tool_execution` does not bypass ungranted capabilities: `Bash`/`terminal` need `runtime`, file writes need `file_access`, MCP tools need `mcp` (otherwise `CAPABILITY_NOT_GRANTED`); non-low-risk tools judged ASK return `TOOL_DENIED` instead of self-approval and require user confirmation in chat |
| Shizuku | Executing the `Shizuku` tool shares plugin-level authorization with `host.shizuku.exec`: undeclared `contributes.shizuku` returns `SHIZUKU_NOT_DECLARED`; missing user authorization in plugin details returns `SHIZUKU_NOT_AUTHORIZED`; never enters policy evaluation or approval suspension |
| Session namespace | `sessionId` defaults `plugin:<plugin-id>`; only that session or its `:` sub-sessions usable; other values return `SESSION_FORBIDDEN` |
| Context | `context` supports `path`, `selection`, `language`; `projectRoot` is always the current workspace |
| Timeout | `timeoutMs` defaults 120000, range 1000–600000, constraining authorization waits and execution together |
| Result | `{status, data?, message?, code?, images?, imagesTruncated?, dataTruncated?}`; `status` is `success` / `error` / `partial` |

`data` beyond 256 KiB becomes truncated strings with `dataTruncated: true`; result images are `{mimeType, base64, path?}`; singles beyond 1.5 MiB or totals beyond 2 MiB omit whole images with `imagesTruncated: true`. `arguments` beyond 2 MiB return `PARAM_INVALID`.

On ASK permission decisions, `execute` suspends awaiting confirmation; requests never enter chat popup queues or light sidebar waiting indicators. Plugins poll `host.tools.pending({sessionId})`, showing `approval` in own pages:

| Field | Description |
| --- | --- |
| `id` | Request ID, passed to `resolve` |
| `toolName` | Tool name |
| `title` / `summary` | Title and summary |
| `details` / `argsPreview` | Details and argument previews, max 4000 characters each |
| `sessionId` | Requesting plugin session |
| `rememberablePatterns` | Rememberable authorization scopes; empty hides "Always allow" |
| `rememberDisabledReason?` | Reason remembering is unavailable |

After user clicks call `host.tools.resolve({requestId, choice})`, `choice` `once` / `always` / `reject`; a plugin-returned `always` is always downgraded to a one-time allow and never creates persistent authorization (the host cannot distinguish a user click from plugin self-approval) — persistent authorization can only be created by the user in the in-App chat prompt or permission settings, so plugin pages should not offer "Always allow". `pending` returns only specified-session requests; `resolve` accepts only current plugin session-namespace requests.

Authorization-wait timeouts return `TOOL_APPROVAL_TIMEOUT`, execution timeouts `TOOL_TIMEOUT`, policy rejections `TOOL_DENIED`, user rejections `TOOL_USER_REJECTED`; expired/handled/non-own-plugin requests return `APPROVAL_NOT_FOUND`. If users revoke plugin-level authorization while awaiting `Shizuku` approval, pre-execution revalidation returns `SHIZUKU_NOT_AUTHORIZED`.

Tool calls bind initiation-time workspaces/environments. Switching workspaces, local/SSH modes or SSH servers during evaluation/approval waits invalidates old requests; prompt users to re-initiate in new environments, never auto-retrying writes. Invalid requests never execute or write "always allow" into new projects.

Pages use `hulicode.tools.list` / `execute` / `pending` / `resolve`; call forms: [Page Tool APIs](/en/advanced/plugin/ui-pages#tools-and-mcp). Page approval flows and model tool loops: [Model Handles and Streaming Calls](/en/advanced/plugin/model-handles#approval-flow).

## Handler Conventions

Import `hostCall` from the plugin SDK; registration: [Runtime and SDK](/en/advanced/plugin/source-build#runtime-and-sdk).

Handlers can return strings, numbers, booleans, arrays or objects. Thrown exceptions return to the AI as tool errors.

```ts
import { definePlugin, hostCall } from '@jieapi/plugin-sdk';

definePlugin({
  handlers: {
    'tools.notify': async (args) => {
      await hostCall('host.notify', {
        title: String(args.title ?? ''),
        body: String(args.body ?? ''),
        key: args.key === undefined ? undefined : String(args.key)
      });
      return {ok: true, logs: ['notification sent']};
    }
  }
});
```

`logs` max 50 lines, 500 characters each, written to app logs, never shown to the AI as tool results.

Page calls to the same handlers: [Process Calls](/en/advanced/plugin/ui-pages#process-calls). The SDK handles `ui.invoke`; custom protocols missing it return `METHOD_UNKNOWN`.

## Dependency Preparation

For third-party library dependencies, do not commit `node_modules` or virtual environments. Declare dependency inputs:

```json
{
  "runtime": {
    "type": "javascript",
    "entry": "dist/main.js",
    "dependencies": {"tool": "npm", "file": "package.json"}
  }
}
```

Or:

```json
{
  "runtime": {
    "type": "python",
    "entry": "main.py",
    "dependencies": {"tool": "pip", "file": "requirements.txt"}
  }
}
```

Tap "Prepare dependencies" in plugin details; the host creates independent caches by dependency-input/lockfile fingerprints with references in plugin install directories; code replacement never deletes reusable `node_modules`/Python virtual environments. npm installs `dependencies` only, never `devDependencies`; with lockfiles `npm ci --omit=dev`, without `npm install --omit=dev`. Build-time SDK/TypeScript/bundlers can thus live in `devDependencies` without publishing to runtime npm registries; runtime-needed libraries must be in `dependencies` and external at build. Python runtimes prefer cached virtual-environment interpreters. Preparation commands run in plugins' own terminal tabs (hidden by default), continuing after leaving plugin pages; results persist across refresh/restarts; replacement/uninstall during preparation prevents old-task results overwriting new-install state. Containers missing node/npm or python3 only prompt terminal "Environment installation", never auto-installing system packages.

## Resident and Auto-start

Long-running services (local providers, file watching) should set `resident: true` declaring `app.started` hooks:

```json
{
  "runtime": {"type": "javascript", "entry": "dist/main.js", "resident": true},
  "contributes": {
    "hooks": [{"id": "boot", "event": "app.started", "handler": "hooks.boot"}]
  }
}
```

`app.started` dispatches once when the App main process finishes starting; immediate post-install startup needs separate manual entries. Handlers return promptly after initialization while services continue in-process; payload/timeout rules: [Hooks Docs](/en/advanced/plugin/hooks#execution-order-and-timeouts). Uninitialized containers or missing node/python fail hooks with logs; later tool/hook calls still start processes on demand.

## Security Boundaries

- Plugin processes equal Bash level, with in-container file, network and command capabilities;
- Page/host API limits do not sandbox plugin processes;
- Commands/parameters execute verbatim; never concatenate unvalidated user input into `command`;
- Install trusted-source plugins only.

## Related

- Pre/post tool-call interception and rewriting: [Lifecycle Hooks](/en/advanced/plugin/hooks)
- Plugin processes pushing page events: [Page Styles, Components and Events](/en/advanced/plugin/ui-components)
- Register process-started local services as providers: [Shizuku and Plugin Providers](/en/advanced/plugin/shizuku-providers)
