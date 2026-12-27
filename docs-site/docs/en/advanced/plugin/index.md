# Plugin Development

Plugins add skills, subagents, AI tools, editor syntax and completion vocabularies, local language servers, pages, MCP, providers, hooks, execution backends, agent workflows, external session sources, system overlays or themes to HuliCode via `.zip` packages, enabled/disabled and uninstalled centrally under "Settings → Plugins". Regular plugins can combine multiple capabilities; theme packs provide only static appearance resources.

::: warning Preview feature
The plugin system is evolving rapidly. Enabling a plugin means trusting all its declarations; verify the source before installing. API versions and manifest limits: [plugin.json Manifest Reference](/en/advanced/plugin/manifest).
:::

## Recommended Stack: TypeScript + Vue

| Part | Recommended approach | Deliverable |
| --- | --- | --- |
| Plugin logic | TypeScript + plugin SDK | esbuild-generated JavaScript runtime entry |
| Page UI | Vue 3 SFCs + TypeScript, prefer host `hulicode-*` components | Vite-generated HTML, JavaScript and CSS |
| Project start | Standalone `plugins/template/` in the repository | Manifest, runtime and pages packaged together |

The host runs built JavaScript and HTML; developers maintain source. For skills/subagents/MCP config only, write Markdown/JSON directly and add runtime/pages as needed.

## Development Flow

| Stage | Read |
| --- | --- |
| Get it running | [Quick Start](/en/advanced/plugin/quick-start): create the template project, build and sideload-verify |
| Write features | [TypeScript + Vue Development and Build](/en/advanced/plugin/source-build): source structure, SDK, page builds and type hints |
| Deliver the plugin | [Packaging, Import and Troubleshooting](/en/advanced/plugin/packaging): release files, install limits, logs and checklists |

Look up manifest fields in the [plugin.json Manifest Reference](/en/advanced/plugin/manifest) as needed; pick capabilities from the table below.

## Capability Index

| Goal | Declaration or API | Reference |
| --- | --- | --- |
| Add operating rules, review roles or external tool services | `skills`, `agents`, `mcp` | [Skills, Subagents and MCP](/en/advanced/plugin/skills-agents-mcp) |
| Let AI call plugin logic | `tools` + `runtime` | [AI Tools and Plugin Runtime](/en/advanced/plugin/tools-runtime) |
| Add editor completion vocabulary | `completions` | [Completion vocabulary](/en/advanced/plugin/manifest#completions) |
| Connect local language servers (LSP) to the editor | `languageServers` | [Local language servers](/en/advanced/plugin/manifest#languageservers) |
| Observe runs, intercept requests, delegated review or extend backups | `hooks`, `backup` + `runtime` | [Lifecycle Hooks](/en/advanced/plugin/hooks) |
| Add workspace tools, settings pages, menu actions or config pages | `workspaceTools`, `uiEntries`, `configPage` | [Plugin Pages and Host APIs](/en/advanced/plugin/ui-pages) |
| Read/write files, run commands, manage sessions, store secrets or request network | Page `hulicode.*` / process `host.*` | [Page APIs](/en/advanced/plugin/ui-pages#host-apis), [Process APIs](/en/advanced/plugin/tools-runtime#host-api-details) |
| Adapt plugin pages to host styling; components, events, file subscriptions | `hulicode-*`, `events`, `fs.watch` | [Page Styles, Components and Events](/en/advanced/plugin/ui-components) |
| Publish app colors, icons, terminal/editor schemes or backgrounds | `themes` | [Theme manifest](/en/advanced/plugin/manifest#themes), [Resource-only theme packs](/en/advanced/plugin/packaging#resource-only-theme-packs) |
| Call configured models directly and orchestrate tool loops | `modelAccess` + `model.*` | [Model Handles and Streaming Calls](/en/advanced/plugin/model-handles) |
| Create floating windows outside the app | `overlay` | [System Overlays](/en/advanced/plugin/overlay) |
| Execute Android commands or connect model upstreams at runtime | `shizuku` + `providers.*` | [Shizuku and Plugin Providers](/en/advanced/plugin/shizuku-providers) |
| Connect custom execution backends (remote sandboxes, containers, workspaces) | `executionBackends` + `runtime` | [Execution backend manifest](/en/advanced/plugin/manifest#executionbackends), [Workspace APIs](/en/advanced/plugin/tools-runtime#workspaces-and-external-sessions) |
| Connect custom agent workflows | `workflows` + `runtime` | [Agent workflow manifest](/en/advanced/plugin/manifest#workflows) |
| Connect external session lists and history | `sessions` + `runtime` | [External session source manifest](/en/advanced/plugin/manifest#sessions), [External session APIs](/en/advanced/plugin/tools-runtime#workspaces-and-external-sessions) |
| Transfer large files and high-frequency streams via UDS binary channel | `HULICODE_IPC_SOCKET` | [UDS binary channel](/en/advanced/plugin/tools-runtime#uds-binary-channel) |

Capability declarations live in `contributes`; `runtime` sits separately at the manifest top level. Tools, hooks and action entries with `handler`, plus execution backends, workflows and external session sources, all need `runtime` declared; pure pages can call the host bridge directly.

## Three-axis Extension Capabilities

For remote environments, external agent engines and external session hosting, the plugin system splits three responsibilities into orthogonal capability axes, declarable alone or combined:

| Axis | Manifest field | Responsibility boundary | Host takeover and reuse |
| --- | --- | --- | --- |
| **Execution backend** | `contributes.executionBackends` | File read/write, command execution, optional terminal PTY, workspace discovery | Reuses workspace file tree, code editor, Git, built-in tools and workspace switching |
| **Agent workflow** | `contributes.workflows` | Receives this round's user input and context, drives reasoning/tool loops, emits streaming events | Unified run hosting, background keepalive, concurrency mutex, abort and permission approval |
| **External session source** | `contributes.sessions` | Syncs external session lists, pages history, handles create/delete/rename/pin | Independent sidebar group with incremental diff refresh, transport-agnostic |

Common combinations:

- **`executionBackends` only**: connect remote machines, cloud sandboxes or custom containers to HuliCode; file browsing, editor, Git and the built-in agent reasoning loop remain host-provided.
- **`workflows` only**: run an external agent engine on local or existing remote workspaces; session lists and messages stay in the host local database.
- **`executionBackends` + `workflows` + `sessions`**: fully connect an existing external runtime's workspaces, history sessions and streaming execution to HuliCode.

## Trust and Authorization

- Enabling only grants low-risk capabilities: declarative contributions and runtime/tools take effect on enable, and even a pure page can read/write/delete workspace files, send messages/delete sessions, change provider configuration, read the clipboard, and make HTTP requests via the host bridge (see the capability table in the [plugin guide](/en/guide/plugins)); plugin processes have in-container file, network and command capabilities.
- Sending messages to sessions consumes tokens normally and passes host mode/tool permission judgment; model-handle requests count toward the corresponding vendor's usage.
- High-risk capabilities are per-item opt-in and off by default: rewrite hooks (transform/review/delegated approval), MCP, model access, execution backends, workflows, external sessions, and language servers. Shizuku, system overlays, backup/restore events, and chat-display transforms also need separate user authorization in plugin details.
- Delegated review can approve pending calls; HTTP hooks can read and rewrite request bodies. Boundaries: [Hooks docs](/en/advanced/plugin/hooks).

## Demo Plugins

The repository's `plugins/samples/` provides demo plugins; browse source as needed.
