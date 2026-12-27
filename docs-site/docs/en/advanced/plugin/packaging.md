# Packaging, Import and Troubleshooting

Runtime and page plugins can first verify via [developer sideload](/en/advanced/plugin/quick-start#_3-developer-sideload); for delivery, zip the manifest and runtime files. Source build conventions: [TypeScript + Vue Development and Build](/en/advanced/plugin/source-build). Resource-only theme packs verify directly via ZIP import.

## Packaging

### Standalone Projects

At the plugin project root, typecheck and build first, then package runtime files. These commands suit the standalone template's default structure:

```bash
npm run typecheck
npm run build
zip -r ../my-plugin-1.0.0.zip plugin.json dist schemas
```

Add directories/files to publish per the manifest:

| Content | In the package? |
| --- | --- |
| `plugin.json`, runtime entry, page HTML and assets | Must include manifest-referenced files and their dependency resources |
| `skills/`, `agents/`, `mcp/`, `schemas/`, etc. | Include when corresponding capabilities are declared |
| `package.json` / lockfile, `requirements.txt` | Keep when using `runtime.dependencies` |
| `src/`, dev types, build scripts | Unused at runtime; can stay in the source repository |
| `node_modules`, virtualenvs, `.git`, caches, test data, secrets | Exclude |

The archive root must directly contain `plugin.json`, not `my-plugin/plugin.json`. Page assets must ship too, not HTML alone.

### Resource-only Theme Packs

Write `plugin.json` and theme JSON per the [theme manifest](/en/advanced/plugin/manifest#themes), then zip referenced images together. E.g. themes in `themes/`, images in `images/`:

```bash
zip -r ../paper-theme-1.0.0.zip plugin.json themes images
```

For colors only, omit `images`. Theme packs need no build and do not support developer sideload; import via ZIP or publish in the store as regular plugins. After confirming install, enable first, then select the whole theme or per-item sources under "Settings → Appearance theme → Theme packs"; enabling does not auto-change current appearance. Selected themes keep applying by the same local ID across updates; only appearance parts the new version still provides are kept. Disabling/uninstalling a theme pack revokes selections from that pack without touching other sources' appearance settings.

Completion-vocabulary plugins are likewise resource-only: declare `contributes.completions` in the manifest and put JSON vocabularies in the ZIP; no `runtime`, no build. See `plugins/samples/editor-completions/`.

Local LSP server declarations (`contributes.languageServers`) likewise need no `runtime` or build; do not zip server binaries — install them to the container `PATH` on the user side. Plugins can declare install commands via `install` for one-tap installation in plugin details or the editor status bar. See `plugins/samples/lsp-gopls/`.

### Main-repository Projects

Projects under `plugins/samples/` can use the packaging script at the repository root, replacing `<dirname>` with the actual directory name:

```bash
python3 scripts/package-plugins.py <dirname>
```

The script builds first, then generates `plugin-packages/<plugin-id>-<version>.zip`; omitting the directory packages all projects. It skips `node_modules`, `.git`, etc., and checks archive size and file count.

## Install Limits

Exceeding any limit rejects the whole package; sideloading is bound by the same limits:

| Item | Limit |
| --- | --- |
| Archive size | 64 MiB |
| File count | 2000 |
| Single file | 32 MiB |
| Total extracted size | 128 MiB |
| Paths | No absolute paths; no `..`, `.`, empty segments or backslashes; length ≤ 200, depth ≤ 8 |
| Duplicate files | Not allowed, including case-only differences |

These caps allow shipping compiled binaries and frontend build artifacts. Note the archive cap counts **compressed** size, while statically linked executables are already packed formats with low compression ratios — plan volume by extracted size.

Declaration files have separate per-file caps:

| Content | Cap |
| --- | --- |
| `plugin.json` | 256 KiB |
| Runtime entry | 2 MiB |
| Skill / subagent Markdown | 512 KiB |
| Page HTML | 2 MiB |
| Tool JSON Schema | 256 KiB |
| MCP config | 256 KiB |
| Theme JSON | 128 KiB |
| Theme icon images | 256 KiB |

## Import and Updates

Transfer the `.zip` to the phone, open "Settings → Plugins", tap import at the top right and choose the file. The install confirmation lists the plugin's capabilities; confirming installs it disabled by default — enable manually in the list or details.

- Same-`id` packages replace the original install directory, overwriting even at the same version; every import re-confirms.
- Disabling only turns capabilities off; uninstalling cleans the plugin directory and `data://` data.
- Plugin data, authorizations and run state are stored separately by the host, never written back to the package.
- Sideloaded projects do not participate in online updates; ordinary `.zip` import still works.

## Import Failure Troubleshooting

| Message | Check |
| --- | --- |
| No plugin.json at archive root | Whether packaging nested an extra directory layer |
| plugin.json missing/invalid fields | Compare field paths in the error against the [Manifest Reference](/en/advanced/plugin/manifest) |
| Fields/content types unsupported in this version | Whether the current host supports that capability; unknown fields reject installation |
| Handler declared without runtime | Tools, hooks and actions with handlers all need `runtime` |
| Invalid uiEntries declaration | Check `slot` with `page` / `handler` combinations per [slot rules](/en/advanced/plugin/manifest#uientries); `backup.data` is a data option |
| Backup events declared without contributes.backup | Add the [backup declaration](/en/advanced/plugin/manifest#backup) |
| Invalid content | Empty Markdown body, subagent `provider` / `model` specified, schema root is object, MCP config valid |
| Manifest-referenced file missing | Paths, build artifacts and case consistency |
| Duplicate id within a type | Skills, tools, pages, etc. name-clashing within their types |
| Unsafe path / file too large / duplicate file | Check package contents against [Install Limits](#install-limits) |

E.g. `contributes.tools[0].inputSchema` points at the first tool's parameter file declaration for direct fixing.

## Logs and Debugging

Open "Settings → Data & diagnostics → Logs", search the plugin ID or `Plugin` for process starts, call failures, hook timeouts and overlay creation errors.

- TypeScript runtimes can write logs via the SDK's `log(message)`; handler `logs` return rules: [handler conventions](/en/advanced/plugin/tools-runtime#handler-conventions).
- On runtime start failure, check the local container has Node.js/Python ready and runtime dependencies installed.
- On blank pages, check the build completed, manifest page paths and assets are complete, and verify host bridge calls on a real HuliCode device.
- When sideload does not update, confirm "Developer sideload" is still on and build results synced to the sideload directory; manually reload in project details if needed.
- On Shizuku, overlay or backup event failures, check separate authorizations in plugin details first; on provider call failures, check the compatible service is ready.

## Pre-release Checklist

- Manifest identifiers, version and repository URL correct; referenced files all exist with consistent case.
- Runtime and pages rebuilt; file sizes within limits.
- Markdown bodies, tool schemas and MCP config pass their rule checks.
- Package includes page assets and necessary dependency files, excluding secrets and dev caches.
- Verify install, enable, tool calls, page operations, disable and uninstall on a real device.
- For GitHub Release publishing, asset names use `{id}_{version}.zip`; multiple plugins can share one source repository but each needs its own asset; update `repository` and `version` in the plugin index.
