# Shizuku and Plugin Providers

Shizuku runs Android system commands with plugin-level authorization; plugin providers integrate OpenAI-compatible services, registering into model settings once the plugin enables. Use each as needed.

## Shizuku

### Declaration and Authorization

Fill purpose `purpose` in `contributes.shizuku`; field limits: [Manifest Reference](/en/advanced/plugin/manifest#shizuku). Declaring grants nothing; execution requires:

- Shizuku service running.
- The App holds Shizuku system authorization.
- The user enabled this plugin's Shizuku permission in plugin details.

Once authorized, the plugin runs Shizuku commands directly without per-call confirmation. Purpose text does not limit commands — authorize trusted plugins only.

This authorization is the only plugin Shizuku entry: beyond `host.shizuku.exec`, executing the built-in `Shizuku` tool via `host.tools.execute` passes the same declaration/authorization checks — undeclared returns `SHIZUKU_NOT_DECLARED`, unauthorized `SHIZUKU_NOT_AUTHORIZED`.

### Running Commands

Page call:

```ts
const result = await hulicode.shizuku.exec('settings get global airplane_mode_on', {timeout: 30});
```

Process call:

```ts
import { hostCall } from '@jieapi/plugin-sdk';

const result = await hostCall('host.shizuku.exec', {
  command: 'settings get global airplane_mode_on',
  timeout: 30
});
```

`timeout` in seconds, default 120. Commands run on the Android system; output/exit codes follow host returns; missing permission or stopped service fails and logs. Overlay-page call limits: [System Overlay](/en/advanced/plugin/overlay#overlay-pages).

## Plugin Providers

Providers register dynamically at runtime, not in `plugin.json`. After starting a local service or obtaining an upstream address, call `host.providers.register` (pages: `hulicode.providers.register`) with format, address and new-endpoint options; the host creates a regular "Settings → Providers" entry reusing existing upstream adapters.

```ts
await hostCall('host.providers.register', {
  providerId: 'gateway',          // local ID within this plugin
  name: 'Local Gateway',
  format: 'openai',
  baseUrl: 'http://127.0.0.1:18080/v1'
});
```

`baseUrl` must be an absolute `http` / `https` address without credentials, query or fragment, max 2048 characters.

| `format` | Default upstream | Optional new endpoints |
| --- | --- | --- |
| `openai` | Chat Completions | `options.useResponseApi` uses Responses API; also enabling `options.useResponseWebSocket` uses persistent WebSocket continuation |
| `anthropic` | Messages API | None |
| `gemini` | `generateContent` | `options.useResponseApi` uses Interactions API (`v1beta/interactions`) |

`options` accepts only booleans `useResponseApi` and `useResponseWebSocket`; WebSocket depends on Responses API and applies only to `openai`.

### How It Takes Effect

After registration the host creates a regular "Settings → Providers" entry marked "Plugin":

- Users can rename, edit address/credentials, enable or disable.
- Models can be fetched/selected from the compatible service's `/v1/models`.
- Requests fail directly when the service is not ready, never falling back to other channels.
- Disabling/uninstalling the plugin deletes its registered entries.

Never embed upstream keys in manifests. Credentials are entered by users in provider entries or maintained by plugins via encrypted storage. Plugin provider requests automatically carry the `X-HuliCode-Session-Id` header with the current App session ID; plugin gateways can route requests to sessions with it.

Re-registering the same local ID refreshes only routing fields (format, address, new-endpoint switches), preserving user-edited name, models, key and proxy config; on local port changes, `setBaseUrl` updates the address alone.

### Plugin-maintained Models and Credentials

Pages and processes maintain only own-plugin providers, no `contributes.modelAccess` declaration needed.

| Page call | Process call | Effect |
| --- | --- | --- |
| `hulicode.providers.register(providerId, options)` | `host.providers.register({providerId, name, format, baseUrl, options?})` | Register or update provider; returns `{providerId, format, baseUrl, useResponseApi, useResponseWebSocket, created}` |
| `hulicode.providers.unregister(providerId)` | `host.providers.unregister({providerId})` | Unregister provider; when absent `removed: false` |
| `hulicode.providers.setBaseUrl(providerId, baseUrl)` | `host.providers.setBaseUrl({providerId, baseUrl})` | Update service address alone |
| `hulicode.providers.listModels(providerId)` | `host.providers.listModels({providerId})` | Read config, returns `{providerId, models, selectedModel}`, no upstream access |
| `hulicode.providers.addModel(providerId, model, options?)` | `host.providers.addModel({providerId, model, ...options})` | Append model; duplicate adds succeed, auto-selected when none selected |
| `hulicode.providers.deleteModel(providerId, model)` | `host.providers.deleteModel({providerId, model})` | Returns `{providerId, model, models, selectedModel, removed}`; when absent `removed: false`; deleting the selected model falls back to remaining models |
| `hulicode.providers.setModelContext(providerId, model, contextTokens)` | `host.providers.setModelContext({providerId, model, contextTokens})` | Write model context window |
| `hulicode.providers.setApiKey(providerId, apiKey)` | `host.providers.setApiKey({providerId, apiKey})` | Set single key; empty string clears, value never echoed |

After service startup, sync config from pages:

```ts
await hulicode.providers.register('gateway', {
  name: 'Local Gateway',
  format: 'openai',
  baseUrl: 'http://127.0.0.1:18080/v1'
});
await hulicode.providers.addModel('gateway', 'local-model', {
  contextTokens: 32768,
  supportsTools: true,
  supportsVision: true,
  inputCostUsdPerM: 0,
  outputCostUsdPerM: 0
});
const token = (await hulicode.secrets.get('gateway-token')).value;
await hulicode.providers.setApiKey('gateway', token);
const {models, selectedModel} = await hulicode.providers.listModels('gateway');
```

Processes call corresponding `host.providers.*` via SDK, parameters in one object:

```ts
await hostCall('host.providers.addModel', {
  providerId: 'gateway',
  model: 'local-model',
  contextTokens: 32768,
  supportsReasoning: true,
  reasoningLevels: ['low', 'high']
});
```

`addModel` can write together:`contextTokens`、`displayName`、`inputTokens`、`outputTokens`、`supportsTools`、`supportsVision`、`supportsReasoning`、`supportsCustomTemperature`、`supportsImageOutput`、`modelType`（`chat` / `embedding`）、`reasoningLevels`、`reasoningCanDisable`、`reasoningBudgetMin`、`reasoningBudgetMax`、`reasoningDefaultLevel` and four unit-price fields（`inputCostUsdPerM`、`outputCostUsdPerM`、`cacheReadCostUsdPerM`、`cacheWriteCostUsdPerM`）. Unprovided fields keep auto-resolved values.

Limits and behavior:

- `providerId` accepts local IDs or full IDs from `model.listProviders()`; other plugins' or user-created entries return `PROVIDER_NOT_FOUND`.
- `contextTokens` is a positive integer 1–10000000; other token fields cap at 100000000; unit prices non-negative.
- Max 64 providers per plugin, 500 models per provider, model names max 200 characters.
- `setApiKey` is host-encrypted at rest; with user multi-key mode on, the multi-key list still outranks the single key — users choose to disable multi-key or maintain the list.

### Starting Services

Local compatible services start by the plugin itself; the host does not launch them. For App-startup launch, use `runtime.resident: true` with the `app.started` hook, then register providers and sync models after service start. Declaration: [Resident and Auto-start](/en/advanced/plugin/tools-runtime#resident-and-auto-start).

Hooks should return promptly after initialization while services keep running in-process. For immediate post-install use, offer manual start actions; service addresses must match registered `baseUrl` and be App-reachable.
