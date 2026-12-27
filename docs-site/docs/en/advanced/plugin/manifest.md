# plugin.json Manifest Reference

`plugin.json` is the plugin's sole entry declaration. The host loads only manifest-listed content; unrecognized fields/contribution types reject installation directly, never silently ignored.

A JSON Schema accompanies manifests (`plugins/schema/plugin.schema.json`): adding `"$schema": "…/plugin.schema.json"` (relative path to that file) in editors red-lines misspelled fields/wrong types with field completion and enum hints. `$schema` is editor-only; the host ignores its content.

Standalone projects outside this repository cannot reach that schema by relative path; copy it into your repository or use the raw address (`https://raw.githubusercontent.com/huliaiya/huliCode/main/plugins/schema/plugin.schema.json`); `plugins/template`-started projects default to in-repository paths — change that line when moving out.

## Top-level Fields

| Field | Required | Description |
| --- | --- | --- |
| `$schema` | No | JSON Schema address, editor-only; host ignores |
| `manifestVersion` | Yes | Fixed integer `1` |
| `id` | Yes | Stable plugin ID, format `publisher.plugin-name` |
| `name` | Yes | Display name, string or per-language object, max 80 characters, no newlines |
| `version` | Yes | Semantic version, e.g. `1.0.0`、`1.1.0-beta.1` |
| `publisher` | Yes | Publisher ID, must equal `id`'s first segment |
| `repository` | Yes | Source repository, must be `https://` without credentials, query or fragment |
| `description` | Yes | Purpose description, string or per-language object, max 600 characters, newlines allowed |
| `license` | Yes | License name, max 100 characters |
| `icon` | No | Plugin list/detail icon: built-in icon name or in-package `.png` / `.webp` relative path |
| `engines` | Yes | Currently accepts only `{"pluginApi": "version-range"}` |
| `runtime` | Required with tools, hooks or action entries | Business process entry and startup |
| `contributes` | Yes | Provided content, at least one item |
| `configPage` | No | Plugin config page, in-package HTML relative path; can also declare in `contributes.configPage` |

### Plugin Icons

`icon` accepts two value kinds:

- Built-in icon names: lowercase-letter start, lowercase letters/digits/hyphens only, max 32 characters, e.g. `terminal`, `book`, `settings`, `cloud`, `tool`, `monitor`, `package`; unknown names fall back to `package`.
- In-package images: relative paths ending `.png`/`.webp`, e.g. `icons/logo.png`. Images must be in-package, single files ≤ 256 KiB; the host sample-decodes at max edge 160px — no multiple sizes needed.

SVG, JPEG and other formats are unsupported; such manifest suffixes reject installation directly. Decode failures or undeclared `icon` show the host default `package` icon. Plugin HTML pages can still use in-package SVG images internally, unrelated to manifest icons.

### id and publisher

- `id` like `community.demo-kit`: both segments lowercase-letter-start, lowercase letters/digits/hyphens only, max 32 characters each;
- `publisher` must equal `id`'s first segment;
- Plugin IDs double as install directory names; do not rely on renaming to distinguish versions after install;
- Local IDs (skills, tools, pages etc.) start with letters, containing letters/digits/underscores/hyphens, max 64 characters, unique within type.

### Multilingual Text

`name`, `description` and contribution `title`/`description` can be strings or language objects:

```json
{
  "name": {"default": "Demo Kit", "zh-CN": "Demo Kit (zh)"},
  "description": {"default": "Demo plugin.", "zh-CN": "Demo plugin (zh)."}
}
```

Resolution order: full language tag (`zh-CN`) → language (`zh`) → `default` → `en` → first item. Tag case and `-`/`_` insensitive; max 16 languages.

### Version Ranges

`engines.pluginApi` supports `^1.1.0`, `~1.1.0`, `>=1.1.0 <2.0.0`, exact `1.1.0`. No `1.x`, `*`, `||` or range shorthand. Host plugin API is `1.1.0`; ranges must include it; old `^1.0.0` remains valid; plugins using `contributes.languages`, `contributes.completions`, `contributes.languageServers` or `uiEntries[].when` should require `^1.1.0`.

Development API versions have not risen yet: `contributes.languageServers` works only on hosts with local LSP support. Older Apps reject that field as unsupported contribution types even when declared ranges include `1.1.0` — do not assume old-version compatibility from ranges.

## runtime

```json
{
  "runtime": {
    "type": "javascript",
    "entry": "dist/main.js",
    "resident": true,
    "dependencies": {"tool": "npm", "file": "package.json"}
  }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `type` | Yes | `javascript` (starts with `node`) or `python` (starts with `python3`) |
| `entry` | Yes | In-package entry file; JavaScript `.js`/`.mjs`/`.cjs`, Python `.py`, max 512 KiB |
| `command` | No | String arrays overriding default start commands, directly to `execve` without shells; max 16 segments, 200 characters each, no absolute paths or `..` |
| `dependencies` | No | Dependency input: `tool` `npm` or `pip`; `file` `.json` (e.g. `package.json`) or `.txt` (e.g. `requirements.txt`) respectively |
| `resident` | No | `true` exempts processes from 10-minute idle reclamation, resident after first start; disable/uninstall/version replacement/App end still close |

`runtime` is required with `contributes.tools`, `contributes.hooks`, `contributes.executionBackends`, `contributes.workflows`, `contributes.sessions` or `handler`-using `uiEntries`. TypeScript source builds: [Runtime and SDK](/en/advanced/plugin/source-build#runtime-and-sdk).

## contributes

`contributes` is an object with keys below. Max 64 per type (`languages`, `completions`, `languageServers` max 16; `themes` max 8); at least one required:

| Key | Type | Purpose |
| --- | --- | --- |
| `skills` | Array | Skill Markdown |
| `agents` | Array | Subagent definitions |
| `languages` | Array | Editor TextMate grammars, max 16 |
| `completions` | Array | Editor completion vocabularies, max 16, no runtime |
| `languageServers` | Array | Local LSP servers, max 16, no runtime |
| `tools` | Array | AI-callable tools |
| `hooks` | Array | Lifecycle hooks |
| `modelAccess` | Object | Declare calling user-configured AI providers |
| `mcp` | Array | MCP server config |
| `executionBackends` | Array | Custom execution backends (files, commands, terminal, workspaces), max 32 |
| `workflows` | Array | Custom Agent workflows, max 32 |
| `sessions` | Array | External session sources (incremental sync, history pagination), max 32 |
| `workspaceTools` | Array | Right project-tools drawer pages |
| `uiEntries` | Array | Page entries mounted in host slots |
| `shizuku` | Object | Declare Shizuku use |
| `overlay` | Object | Declare system overlays |
| `backup` | Object | Declare receiving backup/restore events |
| `configPage` | String | Config page in plugin details |
| `themes` | Array | Standalone static theme packs, 1–8, cannot combine with other contributions |

The host parses strictly: unknown fields and unknown `contributes` keys are always rejected, never silently ignored; known fields likewise strictly validate types and required items. A plugin that pre-emptively writes new-version fields will therefore be rejected outright by old hosts instead of loading partial capabilities. If a plugin must depend on a new-version API, declare the range via `engines.pluginApi` so unsatisfied old hosts explicitly reject installation. Removing required fields old hosts depend on likewise fails old installs; keep deprecated fields during transitions.

### completions

Pure-data vocabularies, no `runtime`. Each matches editor files by extension or filename, at least one required; `id`s unique per plugin, max 16.

```json
{
  "contributes": {
    "completions": [
      {"id": "kotlin-extra", "file": "completions/kotlin.json", "extensions": ["kt", "kts"]}
    ]
  }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, unique per plugin |
| `file` | Yes | In-package UTF-8 JSON vocabulary, max 256 KiB |
| `extensions` | No | Dotless lowercase extensions, max 16 |
| `filenames` | No | Exact-match filenames, max 16 |

Vocabulary structure:

```json
{"words": ["coroutineScope", "launch", "withContext"]}
```

Each `words` item max 64 characters without whitespace/control characters; the host deduplicates, capping 2000 per file and 3000 across vocabularies. Candidates merge with current-file identifiers and built-in language keywords; click candidates or press Enter to insert. Vocabulary read failures affect only that completion, not file opening.

### themes

Theme packs provide appearance resources only. `contributes` can contain only `themes` — even empty other contributions must not appear; top level cannot declare `runtime`/`configPage`. Each item uses existing `{id, file}`: `id` unique per package; `file` a `.json` relative path under the ZIP root.

```json
{
  "contributes": {
    "themes": [{"id": "paper", "file": "themes/paper.json"}]
  }
}
```

Icon-colors-only `themes/paper.json`:

```json
{
  "schemaVersion": 1,
  "name": "Paper Court",
  "iconColors": {
    "light": {"normal": "#44352D", "selected": "#9A5038"},
    "dark": {"normal": "#F0E0D2", "selected": "#FFB59B"}
  }
}
```

Theme JSON cap 128 KiB. `schemaVersion` must be integer `1`; `name` a non-empty single-line name, max 80 characters. Provide at least one appearance item below; all colors opaque `#RRGGBB` — no shorthand, alpha or color names.

| Field | Format |
| --- | --- |
| `app` | Must provide both `light` and `dark`. Each scheme needs 10 color fields:`primary`、`secondary`、`tertiary`、`background`、`surface`、`surfaceVariant`、`onSurface`、`onSurfaceVariant`、`outline`、`outlineVariant`. `background` must match mode (light relative luminance ≥ 0.5, dark < 0.5). |
| `icons` | Max 256 entries. Keys are dot-separated ASCII identifiers, e.g. `chat.menu`; each segment lowercase-letter-start followed by ASCII letters/digits; full keys max 80 characters. Each entry contains at least one of `file`, `lightColor`, `darkColor`. Only host-integrated icons override; unknown keys never show. |
| `iconColors` | Provide icon role colors separately for `light`/`dark`. Roles `normal`, `muted`, `selected`, fill as needed but at least one color value. |
| `terminal` | Provide `background`, `foreground`, `cursor`, `ansi`. `ansi` must be 16 color strings: first 8 standard, last 8 corresponding brights. |
| `editor` | Provide at least one of `light` / `dark`; each provides `background`、`foreground`、`comment`、`string`、`keyword`、`number`、`function`、`type`、`variable`、`constant`、`operator`, optional `selection`. `light` background luminance ≥ 0.5, `dark` < 0.5; missing sides fall back to editor built-in presets. |
| `background` | `file` points to in-package background images; `opacity` omittable, default `0.15`, range `0`–`0.2`. |

Image `file`s are also ZIP-root-relative, not theme-JSON-directory-relative. Icons support alpha static PNG/WebP, file cap 256 KiB, dimensions ≤ 256×256; backgrounds static PNG/JPEG/WebP under the ZIP 4 MiB single-file cap, each edge ≤ 8192px and total ≤ 24 megapixels. No extra thumbnails needed; the host generates them. Themes read no external URLs and execute no scripts/pages.

Theme packs need no runtime SDK and do not support developer sideload. TypeScript projects import `ThemePluginManifest`/`ThemePackSpec` from `@jieapi/plugin-sdk` for type checking. Repository `plugins/samples/theme-demo/` is a directly packageable example. Package/import per [Resource-only Theme Packs](/en/advanced/plugin/packaging#resource-only-theme-packs); after enabling, select whole themes in appearance settings or single-item sources in appearance dropdowns.

### skills / agents

```json
{
  "skills": [{"id": "project-notes", "file": "skills/project-notes/SKILL.md"}],
  "agents": [{"id": "reviewer", "file": "agents/reviewer.md"}]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, unique within type |
| `file` | Yes | In-package `.md` relative path, max 512 KiB |

Skill/subagent formats: [Skills, Subagents and MCP](/en/advanced/plugin/skills-agents-mcp).

### tools

```json
{
  "tools": [
    {
      "id": "echo",
      "title": {"default": "Echo", "zh-CN": "Echo (zh)"},
      "description": {"default": "Echo the text.", "zh-CN": "Echo text (zh)."},
      "inputSchema": "schemas/echo.input.json",
      "handler": "tools.echo"
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, determines part of AI tool names |
| `title` | Yes | Display name, max 80 characters |
| `description` | No | AI-reference purpose, max 600 characters; omitted means empty string |
| `inputSchema` | Yes | In-package `.json` JSON Schema file, max 256 KiB; root must be `{"type": "object"}` |
| `handler` | Yes | Key in entry-script handler table, e.g. `tools.echo` |

Tools need `runtime`. Declaring does not execute handlers; processes start on first call.

### hooks

```json
{
  "hooks": [
    {"id": "run-log", "event": "agent.run.finished", "handler": "hooks.runFinished"},
    {"id": "guard-bash", "event": "agent.tool.before", "handler": "hooks.guardBash", "mode": "transform"},
    {"id": "review", "event": "agent.permission.review", "handler": "hooks.review", "mode": "review"}
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID |
| `event` | Yes | Must be host-supported events; see [Lifecycle Hooks](/en/advanced/plugin/hooks) |
| `handler` | Yes | Key in entry-script handler table |
| `mode` | No | `observe` (default), `transform`, `review`; writable events must explicitly declare corresponding modes; declaration errors reject installation |

`backup.export.before`/`backup.import.finished` carry out full backup packages or write staging; they require simultaneous `contributes.backup` declaration and user authorization; declaring these events without `contributes.backup` rejects installation.

### modelAccess

```json
{
  "modelAccess": {
    "purpose": "Rotate multiple models in team group chat"
  }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `purpose` | Yes | Purpose, max 200 characters; shown in install previews and plugin details |

After declaring, call `host.model.*` / `hulicode.model.*`; requests count toward provider usage; plugins never get keys; undeclared returns `MODEL_ACCESS_NOT_DECLARED`. Usage: [Model Handles and Streaming Calls](/en/advanced/plugin/model-handles).

### mcp

```json
{
  "mcp": [{"id": "project-context", "file": "mcp/project-context.json"}]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID |
| `file` | Yes | In-package `.json` file, max 256 KiB, existing MCP config format |

### executionBackends

`executionBackends` declares max 32 plugin-provided global execution backends; once enabled users switch in workspace/execution environment so file trees, code editors, Git, terminals and built-in tools read/write target environments via plugins. `runtime` required.

```json
{
  "executionBackends": [
    {
      "id": "cloud-box",
      "title": {"default": "Cloud Sandbox", "zh-CN": "Cloud Sandbox (zh)"},
      "description": "Run commands and read/write files in a remote sandbox",
      "capabilities": {
        "filesystem": true,
        "command": true,
        "terminal": true,
        "fileWatch": false,
        "portForward": false,
        "isRemoteEnvironment": true,
        "workspaceDiscovery": "hybrid",
        "projectConfigLocation": "appPrivateDir"
      },
      "handlers": {
        "fs": "backend.fs",
        "exec": "backend.exec",
        "execStream": "backend.execStream",
        "execHealth": "backend.health",
        "terminal": "backend.terminal",
        "workspaceList": "backend.wsList",
        "workspaceCreate": "backend.wsCreate",
        "workspaceDelete": "backend.wsDelete",
        "workspaceSelect": "backend.wsSelect"
      }
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, unique per plugin |
| `title` | Yes | Localized display name, max 80 characters |
| `description` | No | Localized description, max 600 characters |
| `capabilities` | No | Backend capability declaration and workspace behavior; omitted object/subfields use table defaults |
| `handlers` | Yes | Runtime handler mapping, must satisfy enabled capabilities; `fs` and `exec` required by default |

`capabilities` fields:

| Field | Default | Description |
| --- | --- | --- |
| `filesystem` | `true` | File access support; `true` requires `handlers.fs` |
| `command` | `true` | Command execution support; `true` requires `handlers.exec` |
| `terminal` | `false` | Terminal PTY support; `true` requires `handlers.terminal` |
| `fileWatch` | `false` | Plugin-backend file-change watching currently closed; omit or `false` only |
| `portForward` | `false` | Plugin-backend port forwarding currently closed; omit or `false` only |
| `isRemoteEnvironment` | `true` | Whether a remote environment (distinguishing default workspace types/UI display) |
| `workspaceDiscovery` | `"scan"` | Workspace discovery mode: `scan` (host pull), `register` (plugin push) or `hybrid` (both) |
| `projectConfigLocation` | `"appPrivateDir"` | Project-level `.hulicode` storage: `workspaceDir` (workspace directory) or `appPrivateDir` (App private directory), camelCase only; currently `workspaceDir` allowed only for backends explicitly declaring `isRemoteEnvironment: false` |

`handlers` supports optional keys (per declared capabilities):`fs`、`exec`、`execStream`、`execHealth`、`terminal`、`workspaceList`、`workspaceCreate`、`workspaceDelete`、`workspaceSelect`。

With `workspaceDiscovery` `register`/`hybrid`, plugins incrementally maintain backend workspace lists via host methods:

- `host.workspaces.upsert({ backendId, workspaces })`：incrementally insert/update workspaces by required `id`;
- `host.workspaces.remove({ backendId, workspaceIds })`：remove entries by workspace ID;
- `host.workspaces.set({ backendId, workspaces })`：fully replace the backend's workspace list.

Workspace entry structure, parameter limits and [UDS Binary Channel](/en/advanced/plugin/tools-runtime#uds-binary-channel): [Workspaces and External Sessions](/en/advanced/plugin/tools-runtime#workspaces-and-external-sessions).

### workflows

`workflows` declares plugin-taken-over Agent reasoning/tool-loop workflows. After users create/switch session workflows, each turn schedules uniformly via the host runner, mapping plugin-pushed streaming events to standard chat messages and tool-progress cards. `runtime` required.

```json
{
  "workflows": [
    {
      "id": "codex-loop",
      "title": {"default": "Codex Loop", "zh-CN": "Codex Workflow (zh)"},
      "description": "Host single-turn Agent reasoning in an external workflow engine",
      "capabilities": {
        "streaming": true,
        "tools": true,
        "compaction": true,
        "titleGeneration": false,
        "attachments": true
      },
      "handlers": {
        "startTurn": "wf.startTurn",
        "cancelTurn": "wf.cancelTurn",
        "compact": "wf.compact",
        "generateTitle": "wf.title"
      }
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID; registered full workflow ID is `<plugin-id>:<id>` |
| `title` | Yes | Localized name, max 80 characters |
| `description` | No | Localized description, max 600 characters |
| `capabilities` | No | Capability flags: `streaming` (default `true`), `tools` (default `true`), `compaction` (default `false`), `titleGeneration` (default `false`), `attachments` (default `false`; declaring receives this turn's attachment descriptions read in chunks via `host.workflows.readAttachment`) |
| `handlers.startTurn` | Yes | Handler starting single-turn execution |
| `handlers.cancelTurn` | Yes | Handler interrupting specified `turnId` |
| `handlers.compact` | No | Handler answering `/compress` context compaction |
| `handlers.generateTitle` | No | Session-title handler; missing/empty returns fall back to host defaults |

`startTurn` should return events via [UDS Binary Channel](/en/advanced/plugin/tools-runtime#uds-binary-channel) streaming requests (auto-falling back to NDJSON event pushes unconnected); supported event `type`s:`assistant.delta`、`reasoning.delta`、`assistant.message`、`tool.preparing`、`tool.started`、`tool.progress`、`tool.finished`、`retrying`、`keySwitched`、`contextUsage`、`compaction.started`、`compaction.finished`、`compaction.failed`、`modeChanged`、`completed`、`failed`. Attach `workflowState` in responses/end events for host persistence and verbatim next-turn return.

After declaring `capabilities.attachments: true`, `startTurn` arguments gain `attachments` (`[{ id, name, mimeType, size, isImage }]`). `id` is a this-turn-only opaque handle without real paths; plugins chunk-read via `host.workflows.readAttachment` as needed; handles invalidate on turn end/cancel/plugin disable. Undeclared old workflows fail explicitly on attachments, never sending text and silently dropping them. Backward-compatible optional capability: old plugins continue original storage/operation without upgrades; new attachment plugins need HuliCode versions supporting the field. Details: [Workflow and History Attachments](/en/advanced/plugin/tools-runtime#workflow-and-history-attachments).

### sessions

`sessions` declares external session sources showing plugin/remote-hosted session groups in sidebars, paginating history messages, and answering refresh/add/delete/edit/pin operations. `runtime` required.

```json
{
  "sessions": [
    {
      "id": "harness",
      "title": {"default": "Harness", "zh-CN": "External Sessions (zh)"},
      "description": "Sync remote external session lists and history messages",
      "handlers": {
        "refresh": "sessions.refresh",
        "readMessages": "sessions.readMessages",
        "createSession": "sessions.create",
        "deleteSession": "sessions.delete",
        "renameSession": "sessions.rename",
        "pinSession": "sessions.pin",
        "watchMessages": "sessions.watchMessages",
        "readAttachment": "sessions.readAttachment"
      }
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, max 32 declared |
| `title` | Yes | Localized group title, max 80 characters |
| `description` | No | Localized description, max 600 characters |
| `handlers.readMessages` | Yes | Handler paginating specified external-session history |
| `handlers.refresh` | No | Handler called on host-triggered list refresh |
| `handlers.createSession` | No | Handler creating external sessions |
| `handlers.deleteSession` | No | Handler deleting external sessions |
| `handlers.renameSession` | No | Handler renaming external sessions |
| `handlers.pinSession` | No | Handler pinning/unpinning external sessions |
| `handlers.watchMessages` | No | After opening sessions, subscribe remote deltas by stable-message-ID upsert; binary IPC only; omitted keeps history pagination |
| `handlers.readAttachment` | No | Chunk-read read-only bytes by history-attachment identity; declaring shows history attachments as clickable cards; undeclared keeps `[Attachment: name]` text |

`sessions` handles session directories/history reads only, no longer coupling message-send channels; sending in external sessions with bound `workflowId` (or default workflows) schedules corresponding workflows via the host runner with in-memory projection updates. `handlers.watchMessages` is a new optional declaration needing implementing Apps; old plugins without it keep original pagination reads unchanged.

Plugins incrementally maintain external-session groups via host methods:

- `host.sessions.upsert`：merge-add/update session summaries by `sessionId`;
- `host.sessions.remove`：remove specified `sessionIds`;
- `host.sessions.replaceAll`：fully align the source's session list;
- `host.sessions.setLoading`、`host.sessions.setError`、`host.sessions.setThinking`：control group loading states, error banners and session waiting bubbles.

Detailed parameters: [Workspaces and External Sessions](/en/advanced/plugin/tools-runtime#workspaces-and-external-sessions).

### Proactive Authorization Requests

When plugins need user authorization, use native authorization cards:

```ts
const result = await hostCall('host.permissions.request', {
  sessionId: appSessionId,
  requestId: remoteRequestId,
  title: 'Run remote command',
  description: 'Run project tests',
  operation: {kind: 'command', command: 'npm test', workingDirectory: '/project'},
});
if (result.decision === 'allow') {
  // Return this decision to the actual executor.
}
```

`sessionId` must be a current-workspace session ID. Returns `allow` / `deny` / `cancel`, approving this request only without permanent authorization or overriding host tool permission judgments. Cancels on timeout, workspace switch, session removal or plugin disable. Withdraw via `host.permissions.cancel({requestId})`; page equivalents `hulicode.permissions.request(options)` / `cancel(requestId)`. Cards fixedly label plugin sources in-App. Requests wait 2 minutes by default; `timeoutMs` sets 1s–10min.

### workspaceTools

```json
{
  "workspaceTools": [
    {
      "id": "build-apk",
      "title": {"default": "Build APK", "zh-CN": "Build APK (zh)"},
      "description": {"default": "Build the current project.", "zh-CN": "Build current project (zh)."},
      "icon": "hammer",
      "category": "Build",
      "pageFile": "pages/build-apk.html"
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID |
| `title` | Yes | Localized name, max 80 characters |
| `description` | No | Localized description, max 600 characters |
| `icon` | No | Icon name, default `play` |
| `category` | No | Category name, default `General` |
| `pageFile` | Yes | In-package `.html`/`.htm` page, max 512 KiB |

### languages

```json
{
  "languages": [
    {
      "id": "zig",
      "name": "Zig",
      "scopeName": "source.zig",
      "grammar": "syntaxes/zig.tmLanguage.json",
      "extensions": ["zig", "zon"],
      "filenames": ["build.zig.zon"]
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID; languages unique per plugin |
| `name` | Yes | Localized name, max 80 characters |
| `scopeName` | Yes | TextMate scope starting `source.` or `text.`, max 120 characters |
| `grammar` | Yes | In-package TextMate grammar JSON, max 2 MiB |
| `extensions` | At least one | Dotless lowercase extensions, max 16 |
| `filenames` | At least one | Exact-match filenames, max 16, e.g. `Dockerfile` |

After plugin enabling, the host registers unloaded grammars on file open; extension/filename mappings enable TextMate syntax for corresponding files. Pure declarative language packs need no `runtime`.

Built-in grammars win; plugins cannot override built-in scopes; multiple plugins declaring one scope sort stably by plugin ID, first registered effective. Disable/uninstall removes mappings immediately; open editors keep current instances, reopened files degrade to plain text; grammars release from memory only after App restart. Missing/oversized (>2 MiB) declared grammar files fail plugin loading; existing files with JSON parse failures affect only that language, not other capabilities.

### languageServers

Register in-container local LSP servers. Declarations are pure data without `runtime`; installing/enabling plugins never auto-installs, networks or starts servers.

```json
{
  "languageServers": [
    {
      "id": "gopls",
      "name": {"default": "Gopls", "zh-CN": "Gopls"},
      "languageId": "go",
      "extensions": ["go"],
      "filenames": ["go.work"],
      "command": ["gopls", "serve"],
      "install": ["go", "install", "golang.org/x/tools/gopls@latest"],
      "initializationOptions": {"usePlaceholders": true},
      "settings": {"gopls": {"staticcheck": false}}
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, unique per plugin |
| `name` | Yes | Localized name, max 80 characters; display only, not execution identity |
| `languageId` | Yes | LSP languageId, e.g. `go`, `typescriptreact`, max 64 characters |
| `extensions` | At least one | Dotless lowercase extensions, max 16 |
| `filenames` | At least one | Exact-match filenames, max 16 |
| `command` | Yes | Non-empty argv directly to execve without shells |
| `install` | No | argv executed in local containers when users tap install; first item package managers only |
| `initializationOptions` | No | JSON object passed to LSP `initialize`, serialized ≤ 32 KiB |
| `settings` | No | JSON object passed to `workspace/configuration`, serialized ≤ 32 KiB |

Above `initializationOptions`/`settings` are structural illustrations; fill actual keys per server docs; `staticcheck: false` means no extra high-cost checks.

`command` max 16 items. First items must be simple container-`PATH` command names (letter/digit start, letters/digits/`_`/`.`/`+`/`-` only, max 64 characters), e.g. `gopls`, `clangd`; later parameters max 200 characters each without `/`, `\`, `..` or control characters. No absolute/relative/in-package paths; plugin packages cannot carry executables — users install servers into container `PATH` first. Servers speak LSP over stdio without host bridges/page APIs.

`install` max 16 items; first items must be supported package managers:`npm`、`pnpm`、`yarn`、`bun`、`pip`、`pip3`、`pipx`、`uv`、`go`、`cargo`、`rustup`、`gem`、`composer`、`dotnet`、`opam`、`apk`、`apt`、`apt-get`、`dnf`、`yum`、`pacman`、`zypper`. Parameters max 200 characters each without control characters or `..`; the host single-quotes each item before executing, accepting no shell scripts, interpreters or downloaders. Declaring alone installs nothing: plugin-details "Install" buttons or editor install entries when servers lack start commands execute in local containers only after taps, possibly networking and writing container `PATH`; failures show truncated output. Plugin-details installs run as plugins' own terminal tasks (tabs hidden by default); leave pages and keep waiting. Installation supports local PRoot containers only.

`install` is a new field while development `pluginApi` remains `1.1.0`; old hosts that do not know the field reject manifests containing it as an unknown field under strict parsing; after release adjust `engines.pluginApi` per actual compatibility.

Declarations only register candidates without auto-selecting/starting servers. After users select/confirm in editors, the host starts per-workspace processes sending current file full text (including unsaved) to servers; plugin disable/uninstall/version replacement invalidates old descriptions and in-use processes. Full example: `plugins/samples/lsp-gopls/`.

### uiEntries

```json
{
  "uiEntries": [
    {
      "id": "memory",
      "title": {"zh-CN": "Memory (zh)", "en": "Memory"},
      "slot": "settings.ai",
      "page": "pages/memory.html",
      "icon": "book"
    },
    {
      "id": "sync",
      "title": {"zh-CN": "Sync notes (zh)", "en": "Sync notes"},
      "slot": "drawer.footer",
      "icon": "refresh",
      "handler": "actions.sync",
      "confirm": true
    }
  ]
}
```

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID; entries unique per plugin |
| `title` | Yes | Localized name, max 80 characters |
| `slot` | Yes | Host slot, table values only |
| `page` | One of two | In-package `.html`/`.htm` page, max 512 KiB |
| `handler` | One of two | Runtime handler name; requires `runtime` |
| `confirm` | No | Action entries only: confirmation before execution |
| `icon` | No | Icon name, default `book`, max 32 characters |
| `when` | No | `editor.selection.menu` only: show entries by `extensions` / `filenames` |

Except `backup.data`, exactly one of `page`/`handler` must appear. `settings.*` slots accept `page` only; `files.tree.menu`/`editor.selection.menu` `handler` only; `backup.data` data options only (no `page` / `handler` / `confirm`). Action context/return behavior: [Slot Entries](/en/advanced/plugin/ui-pages#slot-entries).

`editor.selection.menu` actions can limit applicable files with `when`; omitted always shows. `when.extensions` are dotless lowercase extensions, `when.filenames` exact filenames; at least one, max 16 each. E.g. JSON formatting only in `.json` / `.jsonc` files:

```json
{
  "id": "format-json",
  "title": "Format JSON",
  "slot": "editor.selection.menu",
  "handler": "editor.formatJson",
  "when": { "extensions": ["json", "jsonc"] }
}
```

| `slot` | Location |
| --- | --- |
| `settings.general` | Settings "General" group end |
| `settings.ai` | Settings "AI Configuration" group end |
| `settings.environment` | Settings "Runtime Environment" group end |
| `settings.permissions` | Settings "Permissions & Background" group end |
| `settings.data` | Settings "Data & Diagnostics" group end |
| `settings.help` | Settings "Help & About" group end |
| `drawer.footer` | Sidebar bottom, above Browser and Settings |
| `chat.header.menu` | Chat top-bar "More" menu bottom |
| `chat.welcome` | Chat empty-state suggestions, max 3 shown |
| `chat.session.menu` | Session long-press menu, before Delete |
| `files.tree.menu` | File-tree file/directory long-press menu; plugin items before Delete |
| `editor.selection.menu` | Code editor selected-text floating menu |
| `backup.data` | Backup page "Select export data" group end; data options only |

One plugin declares max 2 entries per slot (`backup.data` max 1); excess rejects at install. Entry order is host-decided: host items always first; plugin items by plugin display name and declaration order; plugins cannot specify sorting/insertion.

### configPage

```json
{
  "contributes": {
    "configPage": "pages/config.html"
  }
}
```

Or at top level:

```json
{
  "configPage": "pages/config.html",
  "contributes": {"skills": [{"id": "hello", "file": "skills/hello/SKILL.md"}]}
}
```

Config pages appear only in "Settings → Plugins" plugin details, switching with enable/uninstall native items via segmented controls, never in settings main menus. Must be in-package `.html`/`.htm` files.

### shizuku

```json
{
  "contributes": {
    "shizuku": {"purpose": "Toggle Do Not Disturb and query system settings"}
  }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `purpose` | Yes | Purpose, max 200 characters, shown in authorization UI |

Declaring grants no authorization automatically. Users separately enable Shizuku permission in plugin details, and the system Shizuku service must run.

### overlay

```json
{
  "contributes": {
    "overlay": {
      "purpose": "Floating widget and status HUD",
      "surfaces": [
        {"id": "pet", "page": "pages/pet.html", "width": 240, "height": 320, "draggable": true, "snap": "x"}
      ]
    }
  }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `purpose` | Yes | Purpose, max 200 characters |
| `surfaces` | Yes | At least 1, max 3 overlay pages |

Each surface:

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Local ID, unique per plugin |
| `page` | Yes | In-package `.html`/`.htm` page |
| `width` | No | Default width in dp, default 240, range 48–720 |
| `height` | No | Default height in dp, default 320, range 48–1200 |
| `draggable` | No | Draggable, default `true` |
| `snap` | No | Release snap axis: `none`, `x`, `y`, `both`, default `none` |

Overlays need separate user authorization and App "display over other apps" system permission.

### backup

```json
{
  "contributes": {
    "backup": {"purpose": "Export extra data with backups"},
    "hooks": [
      {"id": "before-export", "event": "backup.export.before", "handler": "hooks.onExportBefore"},
      {"id": "after-import", "event": "backup.import.finished", "handler": "hooks.onImport"}
    ],
    "uiEntries": [
      {"id": "extra-data", "title": "Memory / Skills", "slot": "backup.data", "icon": "package"}
    ]
  }
}
```

| Field | Required | Description |
| --- | --- | --- |
| `purpose` | Yes | Purpose, max 200 characters, shown in authorization UI |

Declaring grants no authorization automatically. Users separately enable "Backup and restore events" in plugin details; no dispatch while disabled, resuming on re-enable; uninstall revokes authorization.

After users check `backup.data` options on backup pages, plugins join exports. Staging directories, backup sections and event payloads: [Backup and Restore Events](/en/advanced/plugin/hooks#backup-and-restore-events).

## Rejected Declaration Forms

| Declaration form | Result |
| --- | --- |
| Unsupported fields at top level or in contributions | `UNSUPPORTED_FIELD`，with specific paths |
| `manifestVersion` is not `1` | Reject installation |
| `id` not two segments, or contains uppercase/underscores | `FIELD_INVALID` |
| `publisher` mismatches `id` first segment | `FIELD_INVALID` |
| `repository` not https, or contains credentials/query | `FIELD_INVALID` |
| Skill/subagent `file` not `.md` | `FIELD_INVALID` |
| Tool `inputSchema` not `.json` or root not object | `FIELD_INVALID` / `CONTENT_INVALID` |
| `tools`, `hooks`, `executionBackends`, `workflows` or `sessions` present without `runtime` | `FIELD_MISSING` |
| `executionBackends` capabilities declared but corresponding `handlers.fs` / `exec` / `terminal` missing | `FIELD_MISSING` |
| `executionBackends` `fileWatch`/`portForward` `true`, or remote backends using `workspaceDir` | `FIELD_INVALID` |
| `workflows` missing `handlers.startTurn` / `cancelTurn`, or `sessions` missing `handlers.readMessages` | `FIELD_MISSING` |
| Hook `event` unsupported, or `mode` mismatches event | `FIELD_INVALID` |
| `languageServers` command first item is a path, or parameters contain `/`, `\`, `..`, control characters | `FIELD_INVALID` |
| `languageServers` `extensions` / `filenames` both empty, or JSON parameters exceed 32 KiB | `FIELD_INVALID` |
| Duplicate `id` within type | `DUPLICATE_ID` |
| `contributes` empty or only unsupported types | `FIELD_INVALID` |

Fuller import-error troubleshooting: [Packaging, Import and Troubleshooting](/en/advanced/plugin/packaging).
