# Quick Start

Create a **TypeScript + Vue** plugin from the standalone template, build, sideload and verify it first. Source and build details: [TypeScript + Vue Development and Build](/en/advanced/plugin/source-build).

## 1. Create the Project

In a dev environment with Node.js 18+ and npm:

```bash
npx degit huliaiya/huliCode/plugins/template my-plugin
cd my-plugin
npm install
```

Or copy the repository's `plugins/template/` manually. The template uses the published `@jieapi/plugin-sdk` for standalone development.

Change project identifiers:

| File | What to change |
| --- | --- |
| `plugin.json` | `id`、`publisher`、`repository`、`name`、`description`、`version` |
| `package.json` | `name`、`version` |

`publisher` must match the first segment of `id`; `repository` is your own HTTPS repository URL. Full field rules: [Manifest Reference](/en/advanced/plugin/manifest).

## 2. Build

In the project directory:

```bash
npm run typecheck
npm run build
```

The template generates these runtime files:

```text
my-plugin/
├── plugin.json
├── schemas/
└── dist/
    ├── main.js
    └── pages/
        ├── config.html
        └── assets/
```

The manifest already points `runtime.entry` to `dist/main.js` and `contributes.configPage` to `dist/pages/config.html`. When changing output locations, manifest paths must adjust too.

## 3. Developer Sideload

Sideloading verifies plugins during development; the project root must contain `plugin.json`. Resource-only theme packs do not support sideloading — verify via [ZIP import](/en/advanced/plugin/packaging#resource-only-theme-packs).

1. In HuliCode "Settings → Plugins", tap the settings button at the top right and enable "Developer sideload".
2. Put the project in `~/.hulicode/plugin-dev/my-plugin/` with the latest build artifacts.
3. Back on the plugins page, open the project details in the "In development" tab and tap "Install"; after installing, enable via the list switch or details page.

In local mode the sideload directory is in the phone container; in remote SSH mode, in the remote server's user home. When dev and sideload directories differ, sync the manifest, build artifacts and other manifest-referenced files over.

Sideloading skips `node_modules`, `.git`, etc.; runtime dependencies use "Prepare dependencies" — see [Dependency preparation](/en/advanced/plugin/tools-runtime#dependency-preparation). Sideloaded projects do not participate in online updates; pull the "In development" list to rescan.

## 4. Verify and Modify

Open the config page in plugin details; confirm the page loads, config saves, and runtime calls return results. Then call the plugin tool in AI chat, confirming tool authorization as prompted.

Modify source by function:

| Content | Location |
| --- | --- |
| Runtime entry and handlers | `src/index.ts`、`src/handlers/*.ts` |
| Vue pages | `src/pages/*.vue`, sibling `.ts` and `.html` |
| Tool parameters | `schemas/*.json` |
| Capability and entry declarations | `plugin.json` |

For continuous development run:

```bash
npm run watch
```

Keep "Developer sideload" on; saved build artifacts auto-reload, or tap "Reload" in project details manually. The host reads build artifacts — edit `src/`, never the generated `dist/` directly.

Pages and bridge APIs need verification in HuliCode. On runtime failure, troubleshoot per [Logs and Debugging](/en/advanced/plugin/packaging#logs-and-debugging).

## 5. Package and Deliver

After features verify, prepare a `.zip` per [Packaging, Import and Troubleshooting](/en/advanced/plugin/packaging) and import-verify on a real device. For other capabilities, return to the [Capability Index](/en/advanced/plugin/#capability-index) for reference pages.
