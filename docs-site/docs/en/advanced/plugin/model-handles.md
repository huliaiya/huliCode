# Model Handles and Streaming Calls

Model handles let plugins call user-configured AI providers directly, bypassing chat pages and the host Agent tool loop. For team group chats, multi-model comparisons, batch summaries and other plugin-orchestrated requests.

Handles store only "provider + model + default prompt/parameters", **no conversation history**. Plugins pass full `messages` each request, optionally with tool definitions, tool results, reasoning-signature snapshots and images; tool loops and approval are plugin-driven.

## Declare in the Manifest First

Declare `contributes.modelAccess` with purpose in `plugin.json`; syntax: [Manifest Reference](/en/advanced/plugin/manifest#modelaccess). Install previews note requests count toward provider usage; undeclared calls return `MODEL_ACCESS_NOT_DECLARED`.

## Page and Process APIs

The table uses page-side `hulicode.model.*` signatures. Processes call `hostCall('host.model.<method>', {params})`, parameters in one object:

| Method | Effect |
| --- | --- |
| `listProviders()` | Returns `{providers}`, without keys, addresses or custom headers |
| `listModels({ providerId })` | Returns `{providerId, models}` with window, capability and unit-price metadata |
| `create({ providerId, model, name?, systemPrompt?, params? })` | Returns `{handle}` |
| `close(handleId)` | Returns `{ok}`, cancels the handle's streams; preflight requests cannot start either; process side: `host.model.close({handleId})` |
| `start({ handleId, messages, tools?, systemPrompt?, params? })` | Returns `{streamId}`; events pulled via `read` |
| `read({ streamId, cursor?, maxEvents?, waitMs? })` | Returns `{events, cursor, done, status?, final?, error?}`; `waitMs` 0–20000 ms |
| `cancel(streamId)` | Returns `{ok}`, cancels requests keeping produced events; process side: `host.model.cancel({streamId})` |
| `stream(options, onEvent)` | Page SDK wraps the `start` + `read` loop, callbacking events and returning final read results; processes loop reads themselves |

`listModels` `inputTokens`/`outputTokens` may be `null` (no independent input/output cap data); null-check before display or calculation.

`params` supports `reasoningEffort`, `maxOutputTokens`, `temperature`. When model metadata disallows custom temperature, passing `temperature` returns `PARAM_UNSUPPORTED`; `maxOutputTokens` clamps within model output caps.

`tools` only declares model-available tools; execution: [Tool Loop](#tool-loop).

## Message Format

`messages` supports three roles; `content` is always a required string (may be empty):

| role | Extra fields | Description |
| --- | --- | --- |
| `user` | `images?` | User input; images: [Image Input and Output](#image-input-and-output) |
| `assistant` | `toolCalls?`、`reasoning?`、`providerState?` | Previous model output; return verbatim with tool calls |
| `tool` | `toolCallId`、`name`、`images?` | Tool result; `toolCallId` must match a preceding assistant `toolCalls[].id` |

```js
const messages = [
  {
    role: 'user',
    content: 'Check this error; write conclusions to notes.md if needed',
    images: [{mimeType: 'image/png', path: '~/workspace/error.png'}]
  },
  {
    role: 'assistant',
    content: '',
    reasoning: 'Read logs before deciding',
    providerState: {signature: '...', thinkingBlocksJson: '...'},
    toolCalls: [{id: 'call_1', name: 'readFile', arguments: {path: '~/workspace/app.log'}}]
  },
  {
    role: 'tool',
    toolCallId: 'call_1',
    name: 'readFile',
    content: '2026-11-15 10:00:00 ERROR ...'
  }
]
```

- `toolCalls[].arguments` must be objects; `id`/`name` required; max 32 calls per message.
- `providerState` snapshots provider reasoning signatures: `signature`/`thinkingBlocksJson` both omittable, totaling ≤ 256 KiB. Reasoning providers require verbatim return next round, else signature validation fails or reasoning context is lost.
- `tool` messages whose `toolCallId` finds no preceding assistant call return `PARAM_INVALID`. Return order must be "assistant (with toolCalls) → tool → next start".
- `reasoning` max 64 KiB; beyond returns `PARAM_INVALID`.

## Tool Definitions

`start.tools` is an array, max 64, unique `name`s:

```json
[
  {"type": "app", "name": "writeFile"},
  {
    "type": "custom",
    "name": "team_vote",
    "description": "Let group-chat members vote on given options; return local tallies.",
    "inputSchema": {
      "type": "object",
      "properties": {
        "topic": {"type": "string"},
        "options": {"type": "array", "items": {"type": "string"}}
      },
      "required": ["topic", "options"]
    }
  }
]
```

| type | Host behavior | Plugin responsibility |
| --- | --- | --- |
| `app` | Reads built-in/MCP tool descriptions and parameter schemas from the registry for the model; does not execute | After model `toolCalls`, call `hulicode.tools.execute` / `host.tools.execute` |
| `custom` | Passes only `description`/`inputSchema` to the model; does not execute | Plugin handles calls itself, generating `tool` messages |

- `app` accepts built-in and MCP tools only. `plugin__`-prefixed plugin tools return `TOOL_NOT_ALLOWED`; unknown tools `TOOL_NOT_FOUND`.
- `custom` `name` allows letters, digits, underscores, hyphens, length 1–64; `description` max 600 characters; single `inputSchema` max 64 KiB, all schemas ≤ 256 KiB total. Omitted `inputSchema` sends as empty-object schema.
- The host only forwards definitions to provider function-calling APIs, neither validating model calls against `tools` nor auto-continuing.

## Tool Loop

Tool loops are plugin-driven: `start` → read `final.toolCalls` → execute tools → append assistant/tool messages → `start` again. A reusable page loop:

```js
async function callWithTools(handleId, messages, tools, onEvent, runTool) {
  for (let round = 0; round < 4; round++) {
    const result = await hulicode.model.stream({handleId, messages, tools}, onEvent)
    if (result.status !== 'success') return result
    const calls = result.final.toolCalls || []
    if (calls.length === 0) return result

    messages.push({
      role: 'assistant',
      content: result.final.content || '',
      reasoning: result.final.reasoning,
      providerState: result.final.providerState,
      toolCalls: calls
    })

    for (const call of calls) {
      const output = await runTool(call)
      messages.push({
        role: 'tool',
        toolCallId: call.id,
        name: call.name,
        content: typeof output === 'string' ? output : JSON.stringify(output)
      })
    }
  }
  throw new Error('Tool round limit exceeded')
}
```

Key points:

- Append assistant messages before corresponding tool messages; reversed order or missing assistant returns `PARAM_INVALID` from unmatched `toolCallId`.
- Return `providerState`/`reasoning` verbatim so providers continue reasoning signatures.
- `final.toolCalls[].arguments` are objects; if overlong ones became strings with `argumentsTruncated: true`, re-request or skip — never `JSON.parse` truncated fragments directly.
- Round limits are plugin-decided. The example caps 4 rounds against repeated same-tool calls.

## Host Execution (app Tools)

`app` tools execute via host tool APIs reusing chat-page permission policies:

```js
const {tools} = await hulicode.tools.list({includeSchema: true})
const result = await hulicode.tools.execute(
  'writeFile',
  {path: '~/workspace/notes.md', content: '# Conclusion\n...'},
  {sessionId: 'plugin:demo.team-chat:team-chat', timeoutMs: 120000}
)

if (result.status === 'success') {
  console.log(result.data)
}
```

Tool scope, session namespaces, timeouts and result truncation: [Tool Catalog and Delegated Execution](/en/advanced/plugin/tools-runtime#tool-catalog-and-delegated-execution). Convert tool results to `tool` messages, then let the model continue.

### Approval Flow

When tool permission policies decide ASK, `execute` suspends awaiting user confirmation instead of returning immediately. Requests appear only in the plugin's own session, **never in chat popups or sidebar waiting indicators**; plugin pages show approval bars themselves:

```js
let approval = null
const timer = setInterval(async () => {
  const pending = await hulicode.tools.pending(sessionId).catch(() => null)
  approval = pending ? pending.approval : null
  renderApproval(approval) // hide the approval bar when approval is null
}, 800)

try {
  const result = await hulicode.tools.execute('writeFile', args, {sessionId})
  // execution complete
} finally {
  clearInterval(timer)
  renderApproval(null)
}
```

Buttons call `hulicode.tools.resolve(approval.id, choice)` returning `once` / `reject`; a plugin-returned `always` is downgraded to a one-time allow, so do not offer "Always allow". Approval fields, invalidation and error codes: [Tool Catalog and Delegated Execution](/en/advanced/plugin/tools-runtime#tool-catalog-and-delegated-execution).

## Image Input and Output

### Input

`user`/`tool` messages can carry `images`, each supporting `path` or `base64`:

```js
const messages = [
  {
    role: 'user',
    content: 'Compare these two screenshots',
    images: [
      {mimeType: 'image/png', path: '~/workspace/before.png'},
      {mimeType: 'image/jpeg', base64: '/9j/4AAQSkZJRg...'}
    ]
  }
]
```

| Item | Limit |
| --- | --- |
| Types | `image/png`、`image/jpeg`、`image/webp`、`image/gif`; other types return `IMAGE_TYPE_UNSUPPORTED` |
| `path` | Outranks `base64`; read per host file rules (real paths, `~`, `data://`); max 8 MiB per image, 16 MiB per request total |
| `base64` | Decoded max 1 MiB per image, 2 MiB per request; invalid Base64 returns `PARAM_INVALID` |
| Count | Max 4 per message, 8 per request |
| Request body | Whole `start` `params` max 3 MiB; beyond returns `REQUEST_TOO_LARGE` |

Models must support vision input; check `listModels` `supportsVision` first. Image input applies only to vision providers; unsupported upstreams error.

### Output

`final.images` is the model-direct image array, each `{mimeType, base64}`:

```js
if (result.final.images) {
  for (const image of result.final.images) {
    const img = document.createElement('img')
    img.src = `data:${image.mimeType};base64,${image.base64}`
    bubble.appendChild(img)
  }
}
```

Single-image base64 max 1.5 MiB, per-result total max 2 MiB. Images that do not fit drop whole with `imagesTruncated: true`; `imageCount` is the model's original count, possibly exceeding `images.length`.

## Events and Final Results

`read`-returned `events` may include:

| Event | Fields | Description |
| --- | --- | --- |
| `text` | `text` | Body deltas; the host merges adjacent deltas |
| `reasoning` | `text` | Reasoning deltas |
| `toolCall` | `name` | Model starts producing tool calls; host does not execute; full calls in `final.toolCalls` |
| `retry` | `attempt`、`maxRetries`、`error.code`、`error.statusCode?` | Network retry notice |
| `keySwitch` | `index`、`total` | Multi-key auto-switch notice |

Only when upstream requests ended and buffered events fully returned does `read` return `done: true`. Even after success/failure/cancellation, unread events require continuing with the previous `cursor`; `hulicode.model.stream` completes this loop automatically.

`done: true` carries `status`:

- `success`: `final` fields below.
- `error`: `error` contains stable `code`, `message` and optional `partialContent`.
- `cancelled`: cancelled by `cancel`, page close or plugin disable.

| `final` field | Description |
| --- | --- |
| `content` | Body; beyond 256 KiB truncates with `contentTruncated` |
| `reasoning?` | Reasoning text; beyond 64 KiB truncates with `reasoningTruncated` |
| `toolCalls?` | Max 32; `arguments` objects; singles beyond 64 KiB become truncated strings with `argumentsTruncated`; calls with parameter totals beyond 256 KiB drop with `toolCallsTruncated` |
| `providerState?` | `{signature?, thinkingBlocksJson?}`，return to next-round assistant |
| `images?` / `imageCount?` / `imagesTruncated?` | Model-direct images and drop markers |
| `stopReason?` / `stopDetail?` | Upstream stop reason |
| `usage` | `input`、`output`、`cachedInput`、`cacheCreation` |
| `durationMs` | Request duration |

Combine `usage` with `listModels` unit prices for cost display.

## Boundaries and Limits

- `messages` max 200, single `content` max 128 KiB, body total max 512 KiB; whole `start` `params` max 3 MiB, beyond returns `REQUEST_TOO_LARGE`.
- `tools` max 64; `assistant.toolCalls` max 32 per message, parameters totaling ≤ 64 KiB.
- Handles are stateless; the host saves neither history nor `providerState`. Cross-round context, tool loops and approval display are all plugin-maintained.
- Max 16 handles and 8 concurrent streams per plugin; event buffer 1024 entries / 2 MiB; slow reads end with `STREAM_BUFFER_OVERFLOW`.
- Streams without `read` for 5 minutes auto-cancel; completed streams persist 5 minutes for final reads.
- Plugins cannot create handles for own-registered providers (`SELF_PROVIDER_FORBIDDEN`), avoiding host→plugin-service→host-model-API recursion.
- Keys stay host-side; plugins get model results/metadata only. Requests still pass host `agent.http.before` hooks and AI logs; plugin prompt text enters AI logs (base64 media redacted).
- After providers disable/delete or models leave lists, next requests fail; handle `PROVIDER_DISABLED`, `PROVIDER_NO_KEY`, `MODEL_NOT_AVAILABLE`.

## Common Errors

| Error code | Meaning |
| --- | --- |
| `MODEL_ACCESS_NOT_DECLARED` | Manifest lacks `contributes.modelAccess` |
| `PROVIDER_NOT_FOUND` / `PROVIDER_DISABLED` | Provider missing or disabled |
| `PROVIDER_NO_KEY` | Provider has no usable key, or all keys cooling down |
| `MODEL_NOT_AVAILABLE` / `MODEL_UNSUPPORTED` | Model not in added list, or not a chat model |
| `HANDLE_NOT_FOUND` / `STREAM_NOT_FOUND` | Handle/stream missing, cleaned, or not owned by current plugin |
| `HANDLE_LIMIT` / `STREAM_LIMIT` | Handle or concurrent-stream limit exceeded |
| `CONTEXT_TOO_LARGE` | Estimated input exceeds model window; request not sent |
| `CURSOR_INVALID` | `cursor` before delivered position or beyond current buffer tail |
| `STREAM_BUFFER_OVERFLOW` | Event buffer overflow; reading too slowly |
| `MODEL_ERROR` / `ALL_KEYS_FAILED` | Upstream request failed, or all keys unusable |
| `TOOL_NOT_FOUND` | App tool in `tools` or `tools.execute` tool missing |
| `TOOL_NOT_ALLOWED` | Referenced `plugin__` tools, or called chat-session-dependent tools |
| `SHIZUKU_NOT_DECLARED` / `SHIZUKU_NOT_AUTHORIZED` | Executing `Shizuku` without manifest `contributes.shizuku`, or user authorization in plugin details missing |
| `TOOL_DENIED` / `TOOL_USER_REJECTED` | Permission policy or user rejection |
| `TOOL_TIMEOUT` / `TOOL_APPROVAL_TIMEOUT` | Execution timeout, or authorization-wait timeout |
| `REQUEST_TOO_LARGE` | Whole `start` `params` exceeds 3 MiB |
| `APPROVAL_NOT_FOUND` | Approval expired, handled, or not in current plugin session |
| `SESSION_FORBIDDEN` | `sessionId` outside the `plugin:<plugin-id>` namespace |
| `IMAGE_TOO_LARGE` / `IMAGE_TYPE_UNSUPPORTED` | Image exceeds size limits, or type unsupported |
| `PARAM_INVALID` | Message, tool, image or parameter structure invalid |

## Related

- Host tool catalog and execution details: [AI Tools and Plugin Runtime](/en/advanced/plugin/tools-runtime)
- Full page-bridge method table: [Plugin Pages and Host APIs](/en/advanced/plugin/ui-pages)
