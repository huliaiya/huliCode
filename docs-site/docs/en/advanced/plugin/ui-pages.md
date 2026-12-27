# Plugin Pages and Host APIs

Write pages in **Vue 3 + TypeScript**; built HTML loads in WebViews. Pages read/write data, run commands and subscribe to changes via the host-injected `window.hulicode` bridge; source structure: [Page Builds](/en/advanced/plugin/source-build#page-builds).

This page covers entry behavior and page-bridge APIs. Manifest fields and slot values: [plugin.json Manifest Reference](/en/advanced/plugin/manifest).

## Page Entries

| Type | Declaration | Entry | Typical use |
| --- | --- | --- | --- |
| Workspace tools | `contributes.workspaceTools` | Right project-tools drawer, opened after user adds | Build, clean, deploy, project status |
| Slot entries | `contributes.uiEntries` | Settings groups, sidebar bottom, chat top-bar menu, empty-state suggestions, session long-press, file-tree long-press, editor selection menu, backup page | Memory management, quick actions, tool panels |
| Plugin config page | `configPage` | Plugin details under "Settings → Plugins" | Plugin parameters, keys, toggles |

All three use the same bridge/theme, differing in entry location and lifecycle.

### Workspace Tools

Declare `pageFile` via `contributes.workspaceTools`; syntax: [Workspace Tool Fields](/en/advanced/plugin/manifest#workspacetools). Users add in the right project-tools drawer, open pages, then trigger page operations.

Short commands use `hulicode.bash`; sustained tasks use shared terminals; APIs: [Commands and Terminal](#commands-and-terminal).

### Slot Entries

`contributes.uiEntries` mounts pages/actions at fixed host positions. `page` opens HTML; `handler` calls runtime `ui.invoke`; slot values, entry counts and combination rules: [Slot Fields](/en/advanced/plugin/manifest#uientries). `backup.data` is the host-rendered backup-data toggle; flow: [Backup and Restore Events](/en/advanced/plugin/hooks#backup-and-restore-events).

`editor.selection.menu` actions can declare `when` to show by current file extension/name; e.g. JSON formatting only in `.json` / `.jsonc` files. Filter fields: [Slot Fields](/en/advanced/plugin/manifest#uientries); undeclared always shows.

Action entries can use `confirm: true` for pre-execution confirmation. Handler returns `{message: "..."}` show as host toasts; failures should throw, converted by the SDK to JSON-RPC errors. Action `args` include `entryId`, `slot`, and slot-provided `sessionId`, `path`, `isDirectory`, `selection`, `language`, `lineStart`, `lineEnd`. Editor selection actions additionally carry `startColumn`, `endColumn`, `selectionTruncated`, `editorSessionId`, `documentVersion`, and current-document `lineCount`, `dirty`, `documentText`; `documentText` is the editor's current full text (possibly unsaved), omitted beyond 1M characters with `documentTruncated: true`. Handlers can call `host.*`.

Editor selection actions can also return `edits` modifying the currently open file directly:

```json
{
  "message": "Formatted",
  "edits": [
    {"startLine": 1, "startColumn": 1, "endLine": 1, "endColumn": 5, "newText": "foo"}
  ]
}
```

Coordinates are 1-based rows/columns with half-open `end`; max 100 entries, 1M characters each, 2M total. The host validates document changes via action-start `documentVersion`, rejecting out-of-bounds or overlapping ranges; any validation failure abandons the batch with a prompt, no partial writes. `edits` modify only editor buffers, not disk, until users save; effective only at `editor.selection.menu` action entries.

Sidebar-bottom plugin groups default collapsed; clicking group headers expands, scrolling within groups beyond height limits; top-bar menus hide wholly without plugin items.

Entries appear after the plugin is enabled (new installs are disabled by default; installing alone shows no entry) and vanish on disable/uninstall. On large screens, pages from sidebar/top-bar/session-menu/file-tree show in the right workbench; settings entries use settings' split layout; narrow screens use fullscreen pages; editor selection entries open in editor floating menus.

File-tree/editor action `path`s are real current-environment paths: container paths locally, remote server paths in SSH, passable directly to `host.fs.*`; directory items carry `isDirectory`.

### Plugin Config Pages

Specify pages via `configPage`; declaration: [Config Page Fields](/en/advanced/plugin/manifest#configpage).

Config pages appear only in "Settings → Plugins" plugin details, switching with enable/uninstall native items via segmented controls, never mixing into settings main menus. For API keys, toggles and options, they load only when plugins are enabled and config tabs first open; staying on native management tabs never pre-executes page scripts. Disable/uninstall/replacement invalidates old page bridges and cancels their in-flight tasks, file subscriptions and model streams; after re-enabling, reopen pages — old bridges never regain authorization.

### One Loader, Multiple Views

Multiple entries can share HTML shells and startup scripts:

1. Point `uiEntries[].page` and `configPage` at the same HTML loader.
2. Distinguish entries via `hulicode.context().pageId`; config pages are `config`.
3. Select Vue Router hash routes per entry; split views into separate `.vue` files sharing styles.

The host still creates page bridges/caches per entry; different entries open their views directly.

## Loading Resources

Full HTML shell syntax: [Page Builds](/en/advanced/plugin/source-build#html-shell). `/__hulicode/theme.css` provides theme variables, `/__hulicode/hulicode.js` injects the page bridge, `/__hulicode/vue.global.prod.js` and `hulicode-ui-vue.js` provide Vue and the component library.

Page entries use in-package `.html` / `.htm`; resources load via the host virtual domain; page size limits: [Install Limits](/en/advanced/plugin/packaging#install-limits).

## Page Routing

The host also provides `/__hulicode/vue-router.global.prod.js` (Vue Router 4.x official global prod build). Pages needing routing include it after Vue:

```html
<script src="/__hulicode/vue.global.prod.js"></script>
<script src="/__hulicode/vue-router.global.prod.js"></script>
```

Create routers via `VueRouter.createRouter({history: VueRouter.createWebHashHistory(), routes})` with `<router-view>` in components. Hash mode is mandatory: `createWebHistory()` paths get intercepted by WebView main-frame navigation. Page back handling: [Back Key](#back-key).

## Security Boundaries and Resource Caching

Each plugin page runs under its own virtual domain `https://p<plugin-id digest>.plugin.hulicode.invalid` (per-plugin origin; storage and same-origin requests do not cross plugins); the host restricts script sources and bridge visibility:

- Page scripts should ship in plugin packages. HTML responses carry `Content-Security-Policy`: `script-src` allows only the virtual domain and inline scripts; remote scripts, `<iframe>` and `<object>` are blocked outright; for networking use `fetch` / `XMLHttpRequest` (`connect-src` allows https only, targets resolving to private/loopback addresses are blocked, and `wss:` is not allowed) or `hulicode.http.request`. WebView DOM storage is disabled; persist via host secrets / data directories.
- The `window.hulicode` bridge works only for virtual-domain main frames. With WebView WebMessageListener support, the host validates `isMainFrame` and origin scheme/host in callbacks, discarding sub-frame/other-origin calls; without system support it falls back to `addJavascriptInterface`, making the bridge visible to all frames — security then relies on the CSP allowing only in-package scripts.
- Plugin-package and host `/__hulicode/` resources cache bytes in-process, avoiding disk reads per intercepted request: plugin resources by canonical path + mtime + size, host resources by path, LRU cap ~64 entries / 8 MiB. Response headers remain `Cache-Control: no-store`; same-version plugin overwrites and APK updates never hit stale browser caches; `/__hulicode/theme.css` generates dynamically per theme, uncached.

## Host APIs

Host requests return Promises, rejecting Errors with `code` and `message` on failure. `events.on` synchronously returns unsubscribe functions; `ui.onBack` Promises resolve to them. Every host request validates the page's plugin remains enabled from the same install; disabled/replaced old pages cannot keep calling host capabilities.

TypeScript pages can use the SDK `@jieapi/plugin-sdk/page` entry directly: it declares `window.hulicode` per this page's method tables with payload types for `fs.changed`, `chat.run.finished` etc.; setup: [Page Type Hints](/en/advanced/plugin/source-build#page-type-hints).

### Basics

| Method | Effect |
| --- | --- |
| `hulicode.context()` | Returns `pluginId`、`pageId`、`slot`、`sessionId`、`path`、`isDirectory`、`selection`、`language`、`lineStart`、`lineEnd`、`version`、`languageTag`、`theme`、`workspaceName`、`contextKey`、`visible`、`home`、`workspace`、`dataDir`; unused fields absent |
| `hulicode.toast(message)` | Lightweight toast |
| `hulicode.tip({title?, text, action?{label, handler}})` | Show dismissible tip bars in conversations; button clicks callback same-plugin process `handler`s |
| `hulicode.app.isForeground()` | Whether the App is currently foreground (an Activity is STARTED) |
| `hulicode.ui.close()` | Close plugin pages returning to pre-open positions (settings, sidebar or top-bar chat pages) |
| `hulicode.ui.setOverlay(visible, rect)` | Open/close in-page fullscreen overlays reporting rectangles; host cuts holes in the global background |
| `hulicode.ui.onBack(handler)` | Take over in-page back; `handler` synchronously returning `true` means handled; Promise resolves to unregister function |
| `hulicode.applyTheme(variables)` | Set CSS variables and dispatch `hulicode:theme` events |

Regular-page context type is `HuliCodePageContext`; overlay pages return `HuliCodeOverlayContext` with only `pluginId`, `overlayId`, `pageId`, `version`, `density`. Distinguish in TypeScript via `'overlayId' in context`; overlay capabilities: [Overlay Pages](/en/advanced/plugin/overlay#overlay-pages).

### Files

| Method | Effect |
| --- | --- |
| `hulicode.fs.read(path, options?)` | Read files, returns `{content, size}` |
| `hulicode.fs.write(path, content, options?)` | Atomically write files |
| `hulicode.fs.list(path, options?)` | List directories, returns `{entries: [{name, isDir, size}]}` |
| `hulicode.fs.delete(path, options?)` | Delete files or directories |
| `hulicode.fs.stat(path, options?)` | Returns `{exists, isDir, size}` |
| `hulicode.fs.mkdir(path, options?)` | Create directories (including parents) |
| `hulicode.fs.rename(from, to, options?)` | Move/rename; existing targets return `FILE_EXISTS` |
| `hulicode.fs.copy(from, to, options?)` | Copy files/directories; `options.overwrite` defaults false |
| `hulicode.fs.append(path, content, options?)` | Append text; total file size ≤ 1 MiB |
| `hulicode.fs.readBinary(path, options?)` | Read binary, returns `{base64, size}`; cap 512 KiB |
| `hulicode.fs.writeBinary(path, base64, options?)` | Write Base64 binary; cap 1 MiB |
| `hulicode.fs.watch(path, options?, handler)` | Subscribe to file-source changes; Promise resolves to unsubscribe |

File paths are real absolute paths in the current execution environment: container paths locally, remote server paths in SSH. `~` expands to current home; bare relative paths mount at workspace roots. Plugin data directories have stable virtual root `data://`, independent of plugin ID and environment.

| Location | Path syntax | Access |
| --- | --- | --- |
| Plugin data directory, cleaned on uninstall | `data://…` or `context().dataDir` | Read/write |
| Current workspace | `context().workspace` | Read/write |
| AI config directory | `context().home + '/.hulicode'` | Read/write |
| Other container/server paths | Absolute paths directly | Read/write |

Single-read cap 512 KiB, write cap 1 MiB, directories return max 500 entries. Locally the host maps only container rootfs, workspaces and `~/.hulicode`; other App-private directories have no container paths and are unreachable.

File methods accept `{contextKey}` in the last `options` parameter. Changed contexts return `STALE_CONTEXT`, intercepting queued old-project operations:

```js
const ctx = await hulicode.context();
const file = await hulicode.fs.read(ctx.workspace + '/README.md', {contextKey: ctx.contextKey});
```

### Commands and Terminal

| Method | Effect |
| --- | --- |
| `hulicode.bash(command, options?)` | Run one-off commands in the current workspace, returns `{output, exitCode, truncated}`; `options.timeout` seconds, default 30, cap 300 |
| `hulicode.terminal.run(command, options?)` | Create shared terminal tabs, returns `{tabId, state}`; `options.title` optional |
| `hulicode.terminal.poll(tabId, offset)` | Returns `{output, offset, state, exitCode?, truncated}`; `state` is `running` / `finished` / `cancelled` |
| `hulicode.terminal.stop(tabId)` | Send Ctrl-C; close tabs still running after 2s |
| `hulicode.terminal.close(tabId)` | Close tabs |
| `hulicode.terminal.write(tabId, text, options?)` | Write input to tabs with Enter; `options.appendNewline` defaults true; text cap 4000 characters |
| `hulicode.terminal.list()` | List tabs created by the current plugin `{tabId, title, command, state}` |

`hulicode.bash` suits short commands like version checks/status queries; do not start resident/interactive programs. Command-environment initialization is the terminal page's job; uninitialized exit codes are `null` with guidance in output.

Terminal output polls by offset; the host keeps only the latest 128 KiB, beyond which `truncated` is true. Closing pages does not stop commands; plugin disable/uninstall closes all its tabs.

Tabs hide from terminal pages by default; enable under "Settings → Terminal settings → Show plugin runs". Tabs belong to creating plugins; other plugins and AI terminal tools must not operate them.

### Sessions and Messages

Plugins can create sessions in the current workspace, read sessions/messages, and send user messages starting AI turns. Sent messages follow manual input paths exactly: persisting normally, entering context, consuming tokens, passing tool authorization, PLAN/AUTO modes, hooks and queues, never bypassing host approval.

| Method | Effect |
| --- | --- |
| `hulicode.chat.listSessions(options?)` | Returns `{sessions}`; `options.includeSubagents` defaults false; `options.limit` defaults 50, cap 200 |
| `hulicode.chat.createSession(options?)` | Returns `{session}`; `options.title` max 100 characters; `options.mode` supports only `build` / `plan` (`auto` is user-manual only) |
| `hulicode.chat.listMessages(sessionId, options?)` | Returns `{sessionId, messages, hasMore}`; `options.limit` defaults 50, cap 200; `options.before` / `options.after` millisecond timestamps, mutually exclusive |
| `hulicode.chat.sendMessage(sessionId, text)` | Append user messages to sessions starting AI turns; `text` max 32000 characters |
| `hulicode.chat.setDraft(text, options?)` | Write text into the input box; `options.sessionId` defaults to current session; `options.append` true appends. Requires live chat page |
| `hulicode.chat.stop(sessionId)` | Stop the session's running AI turn |
| `hulicode.chat.openSession(sessionId)` | Switch the chat page to that session |
| `hulicode.chat.getSession(sessionId)` | Return a single session |
| `hulicode.chat.renameSession(sessionId, title)` | Rename; titles max 100 characters |
| `hulicode.chat.pinSession(sessionId, pinned)` | Pin/unpin |
| `hulicode.chat.deleteSession(sessionId)` | Returns `{sessionId, accepted}` meaning deletion queued; chat pages cancel in-flight tasks and delete sessions/messages |
| `hulicode.chat.getRunState(sessionId)` | Returns `{sessionId, run}`; `run` contains `running`、`status`、`startedAt`、`finishedAt`、`error?` |
| `hulicode.chat.waitForRun(sessionId, options?)` | Wait for this turn to end; `options.timeoutMs` defaults 120000, range 1000–600000; returns `{timedOut, run}` |
| `hulicode.chat.listApprovals(sessionId)` | Returns `{tool, question, plan}` for pending tools, questions and plan approvals |
| `hulicode.chat.resolveToolApproval(sessionId, requestId, choice)` | `choice` is `once` / `reject`; forced per-call confirmation, AUTO/goal sessions and `always` can only be confirmed by users in-App |
| `hulicode.chat.resolveQuestion(sessionId, requestId, answers)` | `answers` is `[{question, selected: [...], customText?}]` |
| `hulicode.chat.resolvePlanApproval(sessionId, requestId, choice)` | Only `refine`; plan approval is user in-App only |

Session/message reads limit to the current workspace; cross-workspace session IDs return `SESSION_FORBIDDEN`. `sendMessage` / `stop` / `openSession` need live chat-page ViewModels (satisfied when the App main UI exists), else `CHAT_UI_UNAVAILABLE`; full request queues return `CHAT_BUSY`. Common errors also include `PLUGIN_INACTIVE`, `WORKSPACE_UNAVAILABLE`, `SESSION_NOT_FOUND`, `MODE_UNSUPPORTED`, `PARAM_INVALID`.

`sendMessage` only means requests queued, not AI completion. Plugins can listen to page `chat.run.finished` events, existing `agent.run.finished` hooks (payloads include `sessionId`), or call `waitForRun` / `listMessages`. Message objects contain `id`, `role`, `content`, `timestamp`, `toolName`, `isError`, compaction markers, token counts, plus optional `reasoning` (max 8000 characters), `toolCalls` (max 50, single parameters max 4000 characters) and `attachments` (max 20, no host local paths).

```js
const created = await hulicode.chat.createSession({title: 'Plugin quick question', mode: 'build'});
await hulicode.chat.openSession(created.session.id);
await hulicode.chat.sendMessage(created.session.id, 'Introduce the current project in one sentence');
```

AI started by `sendMessage` may call authorization-requiring tools. With fullscreen WebView plugin pages, chat authorization popups are invisible; plugins should declare `agent.permission.review` showing allow/reject cards in-page, or handle via `listApprovals` + `resolveToolApproval` in-page. Plan approval and `AskUserQuestion` likewise go through `plan` / `question` and corresponding resolve methods. Otherwise turns stall awaiting authorization until users handle or timeout.

Pages also receive `chat.run.started` / `chat.run.finished` events (payloads with `sessionId`, `status`, `error?`), judging turn completion without plugin runtimes.

### Model Handles

After declaring `contributes.modelAccess`, use `hulicode.model.*` to call configured models directly. Method tables, message formats, streaming events and tool loops: [Model Handles and Streaming Calls](/en/advanced/plugin/model-handles).

### Plugin Providers

Use `hulicode.providers.*` to register/maintain own providers at runtime; APIs: [Runtime-registered Providers](/en/advanced/plugin/shizuku-providers#plugin-providers). Distinct from configured-model-reading `model.*`; no `contributes.modelAccess` needed.

### Tools and MCP

| Method | Effect |
| --- | --- |
| `hulicode.tools.list(options?)` | List host-registered tools; `options.includeSchema` true attaches parameter schemas |
| `hulicode.tools.execute(name, args, options?)` | Delegated-execute one tool call; `options.sessionId` / `context` / `timeoutMs` optional |
| `hulicode.tools.pending(sessionId?)` | Returns `{approval}`; `approval` is `null` without pending requests |
| `hulicode.tools.resolve(requestId, choice)` | Return approval results; `choice` is `once` / `always` / `reject` |

`execute` accepts built-in and MCP tools only; ASK permission policies suspend awaiting page handling without chat approval popups. Pages poll `pending`, show approval bars themselves, then call `resolve` returning decisions.

Session namespaces, tool scope, result formats and error codes: [Tool Catalog and Delegated Execution](/en/advanced/plugin/tools-runtime#tool-catalog-and-delegated-execution); page approval usage: [Approval Flow](/en/advanced/plugin/model-handles#approval-flow). `hulicode.mcp.status()` returns MCP server connection status.

### System, Secrets and Network

| Method | Effect |
| --- | --- |
| `hulicode.clipboard.read()` / `write(text)` | Read/write the system clipboard, cap 1 MiB |
| `hulicode.share.text(text, {title?})` | Open system share panels; text max 100000 characters |
| `hulicode.ui.openUrl(url)` | Open http/https links in system browsers; max 4096 characters |
| `hulicode.app.info()` | Returns package name, version, SDK, language and foreground state |
| `hulicode.log.write(level, message, {tag?})` | Write host logs; `level` debug/info/warn/error; body max 2000 characters |
| `hulicode.secrets.get(key)` / `set(key, value)` / `delete(key)` / `list()` | Plugin-private encrypted key-value storage; values max 64 KiB; `list` returns key names only |
| `hulicode.http.request({url, method?, headers?, body?, timeout?})` | Host-proxied HTTP requests; http/https only, no redirects, no host credentials injected; response body cap 1 MiB |

Secret values are Android Keystore-encrypted in plugin-private directories; plaintext exists in memory only at request instants; never store API keys plaintext in `data://`. HTTP headers are plugin-provided; avoid logging secrets.

### Process Calls

| Method | Effect |
| --- | --- |
| `hulicode.invoke(handler, args)` | Call same-plugin resident-process handlers, returning their `result` |

Only the current page's plugin process is callable, never cross-plugin. The host starts plugin runtimes on demand; single-wait cap 60s. Plugin processes must handle `ui.invoke`.

### Shizuku

Run Android commands via `hulicode.shizuku.exec`; declaration, authorization and parameters: [Shizuku](/en/advanced/plugin/shizuku-providers#shizuku).

### Overlay

Manage windows, sizes, dragging and messages via `hulicode.overlay.*`; APIs and overlay-specific limits: [System Overlay](/en/advanced/plugin/overlay).

### Events

| Method | Effect |
| --- | --- |
| `hulicode.events.on(handler)` | Listen to plugin-process-pushed and host lifecycle events; returns unsubscribe |

Events include plugin-process pushes, file-subscription `fs.changed`, page-lifecycle `ui.lifecycle`, conversation runs, and host workspace/App-foreground/session state changes. Details: [Page Styles, Components and Events](/en/advanced/plugin/ui-components).

## Back Key

Back keys process in this order:

1. WebView own history (e.g. hash routing);
2. `hulicode.ui.onBack` handlers, later-registered first;
3. Exit plugin pages.

With multi-layer views, take over back via `onBack`; at the outermost layer return `false` for host exit. Custom top-bar back buttons should call `hulicode.ui.close()` on home views and own route-back on sub-pages.

```js
const off = await hulicode.ui.onBack(() => {
  if (drawerOpen) {
    drawerOpen = false;
    return true;
  }
  return false;
});
```

## Pages and Processes

| Pages (WebView) | Plugin runtime (container process) |
| --- | --- |
| Has DOM; forms, lists, previews, interaction | No DOM; file processing, background tasks, cross-page shared state |
| Access execution environments via host bridges like `hulicode.fs` | Process logic via SDK `hostCall` or own capabilities |
| Call same-plugin handlers via `hulicode.invoke` | Respond to `ui.invoke`; can push page events actively |

Closing pages does not stop runtimes; process reclamation/resident behavior: [Runtime Entry](/en/advanced/plugin/tools-runtime#runtime-entry). Config-page Vue syntax: [Single-file Components](/en/advanced/plugin/source-build#single-file-components).

Config to retain after uninstall can live in own namespaces under `context().home + '/.hulicode'`; `data://` data cleans on uninstall.
