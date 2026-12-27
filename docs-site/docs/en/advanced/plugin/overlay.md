# System Overlay

System overlays are host-managed Android floating windows; pages remain in-package HTML. For desktop pets, status HUDs, background approval panels and other components shown outside the App.

## Declaration

Declare purpose and surfaces via `contributes.overlay`; fields, size ranges and count limits: [Manifest Reference](/en/advanced/plugin/manifest#overlay). At most 8 plugin overlay windows globally at once; windows cannot be fullscreen and do not guarantee covering secure UI.

## Authorization

Declaring does not auto-create windows; both conditions must hold:

1. The user separately enables this plugin's overlay authorization in plugin details;
2. The App holds the system "display over other apps" permission.

If either fails, `overlay.create` returns `OVERLAY_NOT_AUTHORIZED` or `OVERLAY_SYSTEM_PERMISSION_MISSING`. Disabling, uninstalling or deauthorizing closes its windows.

## Create and Update

Regular pages create manifest surfaces via `hulicode.overlay.create({surface?, width?, height?, visibilityPolicy?})`:

```js
const overlay = await hulicode.overlay.create({
  surface: 'pet',
  width: 120,
  height: 120,
  visibilityPolicy: 'always'
});
```

Returns `OverlayInfo` with `overlayId`, `pluginId`, size, position, drag, snap and visibility policy. Width/height in dp; creation result `x` / `y` are screen pixels, without `density`/`foreground`. Unspecified size uses manifest defaults; beyond 48–720 × 48–1200 returns `PARAM_INVALID`.

Update:

```js
await hulicode.overlay.update(overlay.overlayId, {
  width: 160,
  height: 160,
  visible: true,
  visibilityPolicy: 'foreground',
  dx: 12,
  dy: -8
});
```

Close:

```js
await hulicode.overlay.close(overlay.overlayId);
// inside overlay pages, omit id to close itself
await hulicode.overlay.close();
```

Overlay pages read `OverlaySelfInfo` via `self()`, additionally including `density` and `foreground`, with `x` / `y` as current display position in dp:

```js
const self = await hulicode.overlay.self();
// { overlayId, pluginId, width, height, x, y, density, draggable, snap, visibilityPolicy, foreground }
```

Window positions auto-save per `pluginId:surfaceId`, restored on restart or auto-launch. Dragging or `moveBy` updates saved positions.

## Process API

Processes call via SDK `hostCall`:

| Method | Parameters | Effect |
| --- | --- | --- |
| `host.overlay.create` | `{surface?, width?, height?, visibilityPolicy?}` | Returns `{overlayId, width, height, ...}` |
| `host.overlay.update` | `{overlayId, width?, height?, visible?, visibilityPolicy?, dx?, dy?}` | Update window |
| `host.overlay.close` | `{overlayId}` or `{surface}` | Close window |
| `host.overlay.postMessage` | `{overlayId?, surface?, payload}` | Send message to overlay page |

## Overlay Pages

Overlays likewise recommend Vue + TypeScript; HTML shell and builds: [Page Builds](/en/advanced/plugin/source-build#page-builds). Overlay `context()` returns `HuliCodeOverlayContext` with only plugin/window identifiers, page ID, version and density — no regular-page workspace/file APIs; hand file/command work to the plugin process via messages.

Transparent background and interactions in `.vue`:

```vue
<template>
  <button class="ball" @click="sendClick">{{ label }}</button>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue';

const label = ref('AI');
const off = hulicode.overlay.onMessage((message) => {
  if (message.type === 'state') label.value = message.busy ? 'Busy' : 'AI';
});

onMounted(async () => {
  const rect = document.body.getBoundingClientRect();
  await hulicode.overlay.setDragRegion({left: 0, top: 0, width: rect.width, height: rect.height});
});
onUnmounted(off);

async function sendClick(): Promise<void> {
  await hulicode.overlay.postMessage({type: 'click'});
}
</script>

<style>
html, body, #app {
  margin: 0;
  width: 100%;
  height: 100%;
  overflow: hidden;
  background: transparent;
}
.ball {
  width: 100%;
  height: 100%;
  border: 0;
  border-radius: 50%;
  background: var(--hulicode-primary);
  color: var(--hulicode-on-surface);
}
</style>
```

Overlay pages support:

- `overlay.self()` reads own id, size, position and density;
- `overlay.setDragRegion(rect)` declares host-drag regions in CSS pixels;
- `overlay.resize(width, height, options?)` resizes own window in dp;
- `overlay.setVisibilityPolicy(policy)` sets visibility timing;
- `overlay.moveBy(dx, dy)` requests movement;
- `overlay.onMessage(handler)` receives `state`, `resize`, `appState`, `click`, `dragStart`, `dragEnd`, `longPress`, `snap`;
- `overlay.postMessage(payload)` returns interactions to the plugin process's `overlay.message` handler.

Overlay pages must not call Shizuku, Shell or terminal. Send such requests via `postMessage` to the plugin process.

## Edge Snapping

`surface.snap` declares snap axes after drag release:

| Value | Behavior |
| --- | --- |
| `none` | No snap; release position is final (default) |
| `x` | Snap to left or right edge |
| `y` | Snap to top or bottom edge |
| `both` | Snap to nearest edge within 40dp |

Snapping triggers only within 40dp of a screen edge; releasing mid-screen stays put. The host performs snapping: nearest edge within 40dp, 280ms transition, final position saved. Plugins do no window geometry and need no screen size.

Pages receive an event when snapping starts:

```js
{type: 'snap', edge: 'left' | 'right' | 'top' | 'bottom', x, y}
```

`x`/`y` are target dp coordinates matching `self()`. Switch edge presentation by `edge` — flip orientation, lying-down animation, drawing only in the edge half. The host only guarantees edge contact, never off-screen windows.

`dragEnd` `x`/`y` are likewise dp, consistent with `snap`/`self()`; listen to `dragStart` to restore non-edge forms once dragging begins.

```js
let edge = null;

hulicode.overlay.onMessage((message) => {
  if (message.type === 'snap') {
    edge = message.edge;
    document.body.dataset.edge = edge;
  } else if (message.type === 'dragStart') {
    edge = null;
    delete document.body.dataset.edge;
  }
});
```

After snapping, `overlay.resize` keeps the window on the same edge; explicit `options.x`/`options.y` win.

## Size Animation

`overlay.resize` without `options` applies immediately; with `{animate: true}` the host transitions size and position synchronously over 280ms in the original window without reloading the page.

```js
await hulicode.overlay.resize(320, 480, {animate: true, x: 40, y: 120});
```

- `options.x/y` are target positions in dp, same as `self()` positions;
- The host clamps target windows on-screen;
- On completion pages receive `{type: "resize", width, height, x, y}` with final dp coordinates;
- Call return does not mean animation ended;
- System windows relayout only at morph start/end, transitioning via content clipping/translation between; Android 14+ disables extra system position transitions;
- Pages should use fixed content size with clipping/fading, avoiding repeated layout during animation;
- New size requests continue from current state; closing stops animation.

## Visibility Timing

`visibilityPolicy` is plugin-decided; the host presets no business logic:

| Value | Behavior |
| --- | --- |
| `always` | Always shown |
| `foreground` | Only while App foreground |
| `background` | Only while App background |

App foreground state follows `ProcessLifecycleOwner`. Plugins may also poll `hulicode.app.isForeground()` or process `host.app.isForeground`.

## Auto-start

Plugins can read own settings in the `app.started` hook, then call `host.overlay.create`. Manifest hook and resident config: [Resident and Auto-start](/en/advanced/plugin/tools-runtime#resident-and-auto-start); handler example:

```ts
import { definePlugin, hostCall } from '@jieapi/plugin-sdk';

definePlugin({
  handlers: {
    'hooks.boot': async () => {
      const enabled = await hostCall<{content: string}>('host.fs.read', {path: 'data://enabled'})
        .then((result) => result.content.trim() === 'true')
        .catch(() => false);
      if (!enabled) return {logs: ['overlay disabled']};
      await hostCall('host.overlay.create', {
        surface: 'ball',
        visibilityPolicy: 'always'
      });
      return {logs: ['overlay created']};
    }
  }
});
```

The host only dispatches events at App startup; creation, size and count are plugin-decided. Without overlay authorization or system permission, creation fails and logs.

## Reference Source

Overlay plugin reference: [`huliaiya/huliCode-plugin-desktop-pet`](https://github.com/huliaiya/huliCode-plugin-desktop-pet).
