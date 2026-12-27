# TypeScript + Vue Development and Build

Write **plugin logic in TypeScript and pages as Vue 3 SFCs**: runtime bundled by esbuild, pages compiled by Vite; the host loads JavaScript and HTML artifacts. First creation and sideloading: [Quick Start](/en/advanced/plugin/quick-start); this page covers source organization and build conventions.

## Project Structure

Main files of the standalone template `plugins/template/`:

```text
my-plugin/
├── plugin.json
├── package.json
├── build.mjs
├── build-pages.mjs
├── tsconfig.json
├── types/
│   └── env.d.ts
├── schemas/
│   └── echo.input.json
├── src/
│   ├── index.ts
│   ├── handlers/
│   │   └── tools.ts
│   └── pages/
│       ├── config.html
│       ├── config.ts
│       └── config.vue
└── dist/
    ├── main.js
    └── pages/
        ├── config.html
        └── assets/
```

- `src/`, `types/` and build scripts are for development; `dist/` is generated output — rebuild after source changes.
- `plugin.json`'s `runtime.entry` points to `dist/main.js`; page entries point to `dist/pages/*.html`.
- Markdown, JSON Schema and MCP config are edited directly and delivered per manifest references.

## Runtime and SDK

Standalone projects use the npm package `@jieapi/plugin-sdk`, current contract version `0.2.0` with dependency range `^0.2.0`, corresponding to manifest `engines.pluginApi: "^1.0.0"`. SDK package version and host plugin API version are different numbering. Register handlers in `src/index.ts`:

```ts
import { definePlugin } from '@jieapi/plugin-sdk';
import { tools } from './handlers/tools';

definePlugin({ handlers: tools });
```

`src/handlers/tools.ts`：

```ts
import { hostCall, type PluginHandler } from '@jieapi/plugin-sdk';

export const tools: Record<string, PluginHandler> = {
  'tools.echo': async (args) => {
    const text = String(args.text ?? '');
    await hostCall('host.fs.write', {
      path: 'data://echo.txt',
      content: text
    });
    return { text };
  }
};
```

Handler keys must match the manifest's `handler`. Tool parameters are described by `inputSchema`; pages can call the same handler via `hulicode.invoke('tools.echo', {text: 'hello'})`.

| SDK export | Purpose |
| --- | --- |
| `definePlugin({ handlers })` | Registers handlers and starts the JSON-RPC message loop; once per process |
| `hostCall<T>(method, params?)` | Calls host `host.*` methods and gets `result`; errors reject the Promise |
| `emit(name, payload?)` | Pushes events to loaded pages of the same plugin |
| `log(message)` | Writes stderr, forwarded by the host into app logs |
| `PluginHandler` / `PluginArgs` | Handler and argument types |

The runtime builds as single-file CommonJS targeting Node 12; the SDK and bundleable pure-JavaScript dependencies enter the artifact together. Host methods and runtime conventions: [AI Tools and Plugin Runtime](/en/advanced/plugin/tools-runtime).

## Page Builds

Each page uses three same-named files in `src/pages/`:

| File | Responsibility |
| --- | --- |
| `config.html` | HTML shell loading host resources and the `.ts` entry |
| `config.ts` | Creates the Vue app and registers the component library |
| `config.vue` | UI written with `<template>`, `<script setup lang="ts">` and `<style>` |

### HTML Shell

`src/pages/config.html`：

```html
<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <link rel="stylesheet" href="/__hulicode/theme.css">
  <link rel="stylesheet" href="/__hulicode/ui.css">
</head>
<body>
  <div id="app"></div>
  <script src="/__hulicode/vue.global.prod.js"></script>
  <script src="/__hulicode/hulicode-ui-vue.js"></script>
  <script src="/__hulicode/hulicode.js"></script>
  <script type="module" src="./config.ts"></script>
</body>
</html>
```

`/__hulicode/*` is host-provided and excluded from bundling. Pages use the host Vue runtime; business code and other resources ship with the plugin.

### Vue Entry

`src/pages/config.ts`：

```ts
import { createApp } from 'vue';
import App from './config.vue';

const app = createApp(App);
if (window.HuliCodeUI) app.use(window.HuliCodeUI);
app.mount('#app');
```

The build script maps `vue` imports to `window.Vue`; page artifacts carry no second Vue runtime.

### Single-file Components

In `src/pages/config.vue` call the typed page bridge directly:

```vue
<template>
  <main class="hulicode-page">
    <hulicode-field label="Name">
      <hulicode-input v-model="name" placeholder="Enter name" />
    </hulicode-field>
    <hulicode-button @click="save">Save</hulicode-button>
    <p>{{ status }}</p>
  </main>
</template>

<script setup lang="ts">
import { ref } from 'vue';

const name = ref('');
const status = ref('');

async function save(): Promise<void> {
  try {
    await hulicode.fs.write('data://config.json', JSON.stringify({ name: name.value }));
    status.value = 'Saved';
  } catch (error) {
    status.value = 'Save failed: ' + (error as Error).message;
  }
}
</script>
```

Vite scans `src/pages/*.html`; each entry needs a same-named `.vue` file. Output HTML references `assets/*.js` and `assets/*.css` by relative path; pages can comprise multiple files. The standalone template outputs to `dist/pages/`; the main-repository toolchain outputs to `pages/` at the plugin root.

Page mount points, bridge APIs and back-key handling: [Plugin Pages and Host APIs](/en/advanced/plugin/ui-pages); themes and components: [Page Styles, Components and Events](/en/advanced/plugin/ui-components).

## Page Type Hints

The template's `types/env.d.ts` already imports:

```ts
import '@jieapi/plugin-sdk/page';
import '@jieapi/plugin-sdk/page/vue';
```

| Type entry | Provides |
| --- | --- |
| `@jieapi/plugin-sdk/page` | `window.hulicode`, global `hulicode`, `HuliCodeUI`, plus bridge methods, return values and event payloads |
| `@jieapi/plugin-sdk/page/vue` | `hulicode-*` components in Vue `GlobalComponents`, props and event types, including `v-model` update events |

Type declarations are development-only and never enter page artifacts. The template's `npm run typecheck` uses `tsc` on `.ts` files; Vue SFCs additionally need Vue editor type hints, page builds and real-device verification.

## Build Commands

Standalone projects, at the project root:

| Command | Purpose |
| --- | --- |
| `npm run build` | Build runtime and pages |
| `npm run watch` | Watch source and rebuild |
| `npm run typecheck` | Check TypeScript types |
| `npm run build -- --minify` | Minify artifacts |

After building, verify via [developer sideload](/en/advanced/plugin/quick-start#_3-developer-sideload); with separate dev/sideload directories, sync the latest artifacts. Release files and size limits: [Packaging docs](/en/advanced/plugin/packaging).

## Third-party Dependencies

Pure JavaScript dependencies install via `npm install <package>` and `import`, bundled into the runtime by esbuild.

Packages with native binaries, dynamic `require` or runtime resources stay runtime dependencies:

1. Declare dependency files in `runtime.dependencies`; syntax: [Dependency preparation](/en/advanced/plugin/tools-runtime#dependency-preparation).
2. Mark these packages esbuild `external` at build time. The standalone template configures this in `build.mjs`; the main-repository toolchain reads plugins declaring `runtime.dependencies` and auto-externals their `package.json` `dependencies`.
3. Keep dependency files when publishing; users tap "Prepare dependencies" in plugin details before running.