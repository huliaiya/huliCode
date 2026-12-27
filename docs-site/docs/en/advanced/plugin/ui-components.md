# Page Styles, Components and Events

Plugin pages can use host themes, the Vue component library and file subscriptions to match the App and refresh on data changes.

## Themes

Reference theme/component styles in page HTML shells; unified Vue/bridge script inclusion: [Page Builds](/en/advanced/plugin/source-build#html-shell):

```html
<link rel="stylesheet" href="/__hulicode/theme.css">
<link rel="stylesheet" href="/__hulicode/ui.css">
```

Available CSS variables:

| Variable | Purpose |
| --- | --- |
| `--hulicode-bg` | Page background |
| `--hulicode-surface` | Card/input surfaces |
| `--hulicode-on-surface` | Body text |
| `--hulicode-primary` | Primary color |
| `--hulicode-error` | Error color |
| `--hulicode-success` | Success color |
| `--hulicode-warning` | Warning color |
| `--hulicode-radius-*` | Corner radius |
| `--hulicode-space-*` | Spacing |
| `--hulicode-font-scale` | Font scaling |

On light/dark switches the host updates variables directly without reloading pages; rely on CSS variables, never cache concrete colors in scripts. `hulicode.applyTheme(variables)` temporarily overrides variables and dispatches `hulicode:theme` events.

### Layout

For centered, max-width content, set `box-sizing: border-box; width: 100%; max-width: 860px; margin: 0 auto;` together so it fills available width from first display. Max-width plus auto margins alone shrink to content in vertical Flex layouts, expanding only after async data returns.

```css
.page {
  box-sizing: border-box;
  width: 100%;
  max-width: 860px;
  margin: 0 auto;
  padding: 16px;
}
```

## Vue Component Library

After registering `HuliCodeUI` per [Vue Entry](/en/advanced/plugin/source-build#vue-entry), use `hulicode-*` in SFCs:

```vue
<template>
  <hulicode-field label="Description">
    <hulicode-textarea v-model="description" placeholder="Enter description" />
  </hulicode-field>
</template>

<script setup lang="ts">
import { ref } from 'vue';

const description = ref('');
</script>
```

Component names/props type hints: [Page Type Hints](/en/advanced/plugin/source-build#page-type-hints).

### Inputs

`hulicode-input`/`hulicode-textarea` match App inputs: radius, outline, text spacing, light/dark, focus and disabled states.

- One input component per `hulicode-field`;
- Empty and unfocused, labels show inside the box; focused or filled, labels float to the border and placeholders appear after floating;
- Clicking labels also focuses inputs;
- When `disabled`, background stays, text/borders fade;
- `type="password"` hides content by default with an automatic show/hide toggle at right; toggling changes display only, preserving content/cursor; disabled inputs disable the toggle too.

### Dialogs

`hulicode-dialog` matches App centered dialogs: title, content and bottom text buttons in sections, cancel left, confirm right.

Text confirmation:

```html
<hulicode-dialog v-model="confirmOpen" title="Confirm action"
  message="Continue execution?" @confirm="runAction"></hulicode-dialog>
```

Input forms:

```html
<hulicode-dialog v-model="editOpen" title="Rename" confirm-text="Save"
  :confirm-disabled="!name.trim()" @confirm="saveName">
  <hulicode-field label="Name">
    <hulicode-input v-model="name" placeholder="Enter name"></hulicode-input>
  </hulicode-field>
</hulicode-dialog>
```

- Text confirmations show explanations via `message`;
- Input dialogs place inputs in the default slot; input backgrounds show dialog color through;
- Overlong content scrolls only the content area; bottom buttons stay visible;
- `confirm-disabled` `true` blocks confirmation;
- Confirm fires `confirm` and closes; cancel button, scrim, back key or Escape fires `cancel` and closes;
- Input values are page `v-model`-managed; restoring originals on cancel is page-decided.

`hulicode-bottom-sheet` serves bottom-sheet content: expanding from bottom on narrow screens, centered on wide. Simple inputs/text confirmations should use `hulicode-dialog` directly.

### Custom Fullscreen Overlays

Page-drawn fullscreen overlays should call `hulicode.ui.setOverlay` in open/close pairs so the host cuts rectangular holes in the global background image:

```js
const rect = element.getBoundingClientRect();
await hulicode.ui.setOverlay(true, {
  left: rect.left,
  top: rect.top,
  width: rect.width,
  height: rect.height,
  topRadius: 16,
  bottomRadius: 16,
  coversBottom: false
});

// on close
await hulicode.ui.setOverlay(false);
```

`HuliCodeBottomSheet`/`HuliCodeDialog` auto-report overlay rectangles and call `setOverlay(true, rect)` on open, restoring on close. Page-drawn overlays should not rely on those components' behavior.

## Plugin Events

Plugin processes push events via SDK:

```ts
import { emit } from '@jieapi/plugin-sdk';

emit('records.changed', {count: 4});
```

Page side:

```js
const off = hulicode.events.on((event) => {
  if (event.name === 'records.changed') {
    console.log(event.payload);
    refreshRecords();
  }
});
```

- Events go only to same-plugin, currently loaded pages;
- Discarded without pages, never queued;
- No cross-plugin forwarding, session injection or new AI inference;
- Call `off()` on page close or host destruction.

Event-push scenarios: process background-task completion, timer state, overlay interaction results.

## File Subscriptions

All plugin HTML pages can subscribe to file sources they read, without runtimes or hook declarations. Subscriptions only notify "data may have changed"; pages decide what to re-read; the host never reloads WebViews.

```js
const stopWatching = await hulicode.fs.watch('data://records', {recursive: false}, (change) => {
  if (change.error) {
    console.error(change.error.code, change.error.message);
    return;
  }
  refreshRecords();
});

const stopLifecycle = hulicode.events.on((event) => {
  if (event.name === 'ui.lifecycle' && event.payload.visible) {
    refreshRecords();
  }
});

await refreshRecords();

// Clean up on page-app unmount; the host auto-pauses listening on temporary page exit.
await stopWatching();
stopLifecycle();
```

Rules:

- `watch(path, options?, handler)` returns a Promise resolving to an unsubscribe function; unsubscribe returns a Promise and is repeatable;
- `watch(path, handler)` also supported;
- Paths are real absolute paths in the current execution environment; `data://` maps to the plugin's data directory; local mode container paths, SSH mode remote paths;
- `recursive` defaults `false`; uncreated paths wait as directories; to watch uncreated files, subscribe to parent directories;
- Callbacks receive `{subscriptionId, path, contextKey, changes: [{path, kind}], truncated}`, `kind` being `created`, `modified` or `deleted`;
- Paths return in plugin-passed form, without host-private directories;
- First successful remote scans also send one `changes: []` calibration notice; do not refresh only on non-empty details;
- `truncated` `true` means re-read the whole subscription range; `error` presence means subscription errors — do not clear existing data for it;
- Locally reuses filesystem notifications, batching ~300ms by default, plus ~2s file-snapshot checks as fallback;
- SSH workspaces/config directories use ~2s on-demand remote snapshot checks; multiple subscriptions in one remote workspace share one workspace-root poll, filtering events by subpath, judging changes by mtime/size; consecutive rewrites within time precision at identical size may be indistinguishable — recalibrate on page re-display;
- Listen while pages visible; pause leaving pages or App backgrounding; resume on return; rebuild on workspace, execution-mode or SSH-server changes;
- Max 16 subscriptions per page; choose necessary small ranges, avoid recursively watching whole workspaces;
- File subscriptions are range-limited: no recursive subscriptions of whole filesystems, home or `~/.hulicode` roots, avoiding whole-tree scans.

File subscriptions cover only specified file sources, never inferring database, HTTP API or other plugin data changes. Such data still pushes via plugin-process `plugin.event`, or self-calibrates on page display.

## Page Lifecycle

`ui.lifecycle` payloads are `{visible, reason, contextKey}`; `reason`:

| Value | Meaning |
| --- | --- |
| `shown` | Page first displayed |
| `resumed` | Returning foreground from background/hidden |
| `hidden` | Page hidden or App backgrounded |
| `contextChanged` | Workspace, execution mode or SSH server changed |

First loads still fetch data actively; re-display, foreground return and context switches calibrate caches. Do not rely on one Vue `mounted` alone.

## Run Events

After pages start AI turns, they additionally receive host `chat.run.started`/`chat.run.finished` events:

```js
hulicode.events.on((event) => {
  if (event.name === 'chat.run.finished') {
    console.log(event.payload.sessionId, event.payload.status, event.payload.error);
  }
});
```

`status` is `running` / `success` / `error` / `cancelled`; these events state turn status only; bodies still read via `hulicode.chat.listMessages`.

Visible pages can also listen to `chat.messages.changed`, emitted when a current-workspace session has persisted messages, payload `sessionId` only; use it to trigger incremental reads without timed polling. Workspace, foreground, session selection, model, mode and approval events likewise arrive via `events.on`; fields: [Lifecycle Hooks](/en/advanced/plugin/hooks#event-contents). On first page open/restore, still read current state actively.

`hulicode.context()` returns current `contextKey` and `visible`. File methods accept `{contextKey}` in the last `options` parameter; changed contexts return `STALE_CONTEXT`, intercepting queued old-project operations. Async refresh results should still verify context page-side; inputs being edited must not be directly overwritten by refreshes.

```js
let loading = false;

async function refreshRecords() {
  if (loading) return;
  loading = true;
  try {
    const ctx = await hulicode.context();
    const result = await hulicode.fs.read('data://records.json', {contextKey: ctx.contextKey});
    const current = await hulicode.context();
    if (!current.visible || current.contextKey !== ctx.contextKey) return;
    render(JSON.parse(result.content));
  } catch (error) {
    if (error.code === 'STALE_CONTEXT') return;
    console.error(error.code, error.message);
  } finally {
    loading = false;
  }
}
```

Page bridge, file read/write and security boundaries: [Plugin Pages and Host APIs](/en/advanced/plugin/ui-pages).
