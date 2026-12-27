# Custom Panel (DIY Dashboard) and Adaptive Cards Design Guide

This document defines the **Adaptive Cards declarative micro-template specification** HuliCode supports in the "Custom Panel (DIY Dashboard)" above the chat input box.

AI assistants and developers can write panel scripts (Python / Node / Shell) outputting structured card JSON per this specification, fully customizing collapsed (Compact) and expanded (Expanded) layout, colors, progress bars, metric cards and details.

Tap the panel title above the chat input to expand/collapse. Expanded bodies take at most ~40% of chat-area available height; scroll within bodies for long content, with title/collapse button fixed on top and the input box below the panel. Short panels show at actual content height; scripts need not truncate detail lists.

---

## 1. Script Locations and Management

### 1.1 Default Location
- **Unified script directory**: `~/.hulicode/scripts/`. Locally the in-container `/root/.hulicode/scripts/`, mapped to host App data directories and preserved across container upgrade/reinstall; remotely `~/.hulicode/scripts/` under server user homes (remote authoritative, reads/writes remote).

### 1.2 Script Authoring and Languages
Scripts only output standard JSON results to **stdout**:
- **Python scripts** (`.py`): automatically run via `python3 <script_path>`;
- **NodeJS scripts** (`.js`): automatically run via `node <script_path>`;
- **Shell scripts** (`.sh` / `.bash`): automatically run via `bash <script_path>`;
- **Binaries / executable scripts**: with execute permission (`chmod +x`), run directly.

### 1.3 Path Resolution Rules
Provider setting "Panel script" supports these path forms:
1. **Bare filenames** (recommended, e.g. `demo_balance.py`): searched in `~/.hulicode/scripts/` automatically;
2. **Relative paths** (e.g. `scripts/my_panel.py` or `.hulicode/scripts/my_panel.py`): expanded from `~/.hulicode/`;
3. **Tilde paths** (e.g. `~/.hulicode/scripts/my_panel.py` or `~/my_script.py`): expanded to current-environment homes (local container `/root`, remote server user homes);
4. **In-container absolute paths** (e.g. `/root/workspace/scripts/quota.py`).

---

## 2. Script Runtime and Injected Environment Variables

HuliCode injects these environment variables when running panel scripts for free consumption and dynamic panels:

### Token Variables

> **On "input tokens"**: `LAST_INPUT_TOKENS` and `TOTAL_INPUT_TOKENS` are API-returned **total input tokens** (`input_tokens` / `prompt_tokens` / `promptTokenCount`), **including cache hits**. `LAST_CACHED_TOKENS` is the server-cache-hit subset. Pure new input = `LAST_INPUT_TOKENS` - `LAST_CACHED_TOKENS`.
>
> **On model variables**: `HULICODE_MODEL_*` below follows the **current channel** — custom windows, unit prices and capability toggles filled under Providers → Models apply directly; unfilled values fall back to auto-detection.

| Environment variable | Example | Description |
| :--- | :--- | :--- |
| `HULICODE_MODEL` | `claude-3-7-sonnet` | Currently selected effective model name |
| `HULICODE_SESSION_ID` | `sess_98a7bc21` | Current session ID |
| `HULICODE_LAST_INPUT_TOKENS` | `1420` | Latest single LLM request input tokens (API total input, **including cache hits**) |
| `HULICODE_LAST_OUTPUT_TOKENS` | `365` | Latest single LLM request output tokens |
| `HULICODE_LAST_CACHED_TOKENS` | `1024` | Latest request server-cache-hit portion (e.g. OpenAI `cached_tokens` / Anthropic `cache_read_input_tokens`). Subset of `LAST_INPUT_TOKENS`; 0 when unavailable |
| `HULICODE_TOTAL_INPUT_TOKENS` | `28540` | Current session cumulative input tokens (API total input, **including cache hits**) |
| `HULICODE_TOTAL_OUTPUT_TOKENS` | `5420` | Current session cumulative output tokens |
| `HULICODE_MODEL_CONTEXT_TOKENS` | `200000` | Current model context window (tokens); 0 without model metadata |
| `HULICODE_MODEL_MAX_INPUT_TOKENS` | `200000` | Model max input token limit; 0 when unavailable |
| `HULICODE_MODEL_MAX_OUTPUT_TOKENS` | `8192` | Model max output token limit; 0 when unavailable |
| `HULICODE_MODEL_INPUT_COST_USD_PER_M` | `3.0` | Model input unit price (USD / million tokens); 0 when unavailable |
| `HULICODE_MODEL_OUTPUT_COST_USD_PER_M` | `15.0` | Model output unit price (USD / million tokens); 0 when unavailable |
| `HULICODE_MODEL_CACHE_READ_COST_USD_PER_M` | `0.3` | Model cache-read unit price (USD / million tokens); 0 when unavailable |
| `HULICODE_MODEL_SUPPORTS_TOOLS` | `true` | Whether the model supports tool calls (`true` / `false`) |
| `HULICODE_MODEL_SUPPORTS_VISION` | `false` | Whether the model supports image input (`true` / `false`) |
| `HULICODE_MODEL_SUPPORTS_REASONING` | `true` | Whether the model supports reasoning modes (`true` / `false`) |
| `HULICODE_MESSAGE_COUNT` | `12` | Current session total messages (user and assistant) |

### Session State Variables

| Environment variable | Example | Description |
| :--- | :--- | :--- |
| `HULICODE_AGENT_STATE` | `streaming` | Current Agent state: `idle` / `loading` / `streaming` / `result` (done) / `error` |
| `HULICODE_SESSION_MODE` | `build` | Current session mode: `build` / `plan` / `auto` |
| `HULICODE_REASONING_EFFORT` | `high` | Current reasoning effort tier:`none` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max` |
| `HULICODE_REFRESH_REASON` | `llm` | This panel refresh trigger: `session` (enter/switch session, after data ready), `llm` (auto after LLM responses), `done` (auto after AI turns, `HULICODE_AGENT_STATE` final), `manual` (manual refresh/error retry), `button` (in-card refresh button) |

### Workspace Variables

| Environment variable | Example | Description |
| :--- | :--- | :--- |
| `HULICODE_WORKSPACE` | `/root/workspace` | Current workspace in-container root, always `~/workspace` (expanded `/root/workspace`); host real paths never pass to scripts |
| `HULICODE_WORKSPACE_NAME` | `my-app` | Workspace directory name |

### Provider Variables

| Environment variable | Example | Description |
| :--- | :--- | :--- |
| `HULICODE_PROVIDER_NAME` | `OpenAI API` | Provider name |
| `HULICODE_PROVIDER_TYPE` | `OPENAI` | Upstream format (OPENAI / ANTHROPIC / GEMINI) |
| `HULICODE_PROVIDER_API_KEY` | `sk-...` | Provider API key |
| `HULICODE_PROVIDER_BASE_URL` | `https://api.openai.com/` | Current key's Base URL (key custom address when configured, else provider Base URL) |

#### Custom Script Parameters (Panel / DIY Scripts)

Configure any number of custom script parameters (key-value) under "Provider edit → Panel (DIY)".
Each parameter injects as `HULICODE_KEY_<KEY>` environment variables when panel scripts run:

- KEYs normalize to **uppercase**, keeping letters/digits/underscores, e.g. ACCOUNT_ID → HULICODE_KEY_ACCOUNT_ID;
- Same-name keys are case-insensitive; later additions win conflicts;
- Parameter values can reference current-provider config placeholders, avoiding repeated sensitive entry (e.g. API keys).

::: v-pre
| Placeholder | Description |
| :--- | :--- |
| {{PROVIDER_API_KEY}} | Currently effective API key |
| {{PROVIDER_ID}} | Provider record ID |
| {{PROVIDER_NAME}} | Provider name |
| {{PROVIDER_TYPE}} | Upstream format (OPENAI / ANTHROPIC / GEMINI) |
| {{BASE_URL}} | Current key's Base URL (including key custom-address overrides) |
| {{DEFAULT_MODEL}} | Default model |
| {{SELECTED_MODEL}} | Currently selected model |
| {{MODEL}} | Actually effective model (selected first, then default) |
:::

Example: parameter KEY=ACCOUNT_ID, VALUE=<span v-pre>{{PROVIDER_API_KEY}}</span> injects into scripts
HULICODE_KEY_ACCOUNT_ID=&lt;current API key&gt;.


---

## 3. Design Philosophy and Architecture Principles

- **Declarative UI**: scripts only emit JSON description trees via stdout, never invading Android native drawing code.
- **Pure native Compose rendering**: native Jetpack Compose component trees parse/draw, keeping smooth expand/collapse animation.
- **Automatic theme adaptation**: semantic colors (e.g. `Good`, `Warning`, `Attention`, `Accent`, `Subtle`) follow App light/dark themes intelligently without hardcoded theme sets.
- **Dual-State Architecture**:
  - **Compact View**: compact single-line entries above input boxes (~28–34dp tall) for resident core balances/status.
  - **Expanded View**: rich card panels after tapping (adaptive height) with multi-column grids, detail bills, large metric blocks and action buttons.
- **Event-driven real-time refresh**:
  - **Refresh on every LLM response**: in Agent workflows, each completed single API request (latest input/output tokens) auto re-runs scripts with latest context refreshing panels;
  - **Page entry and manual refresh**: first session entry, settings script changes, or panel refresh taps trigger immediately.

---

## 4. Root Structure (Root Card Schema)

Panel script stdout should output this root structure:

```json
{
  "type": "AdaptiveCard",
  "version": "1.5",
  "compact": {
    "type": "Row",
    "items": [ ... ]
  },
  "body": [ ... ]
}
```

### Root Field Properties

| Field | Type | Required | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `type` | String | Yes | - | Fixed `"AdaptiveCard"` |
| `version` | String | No | `"1.5"` | Specification version, `"1.5"` recommended |
| `compact` | Container | No | `null` | **Compact** content definition (single-line compact container). Omitted, the system intelligently generates from `body`'s first 2–3 main metrics |
| `body` | Array | Yes | `[]` | **Expanded** card body containers/component trees. Interactive elements like buttons also go in `body` (see `ActionButton` below) |

---

## 5. Elements Reference

### 5.1 Containers and Layout

> **Universal `visible`**: all components accept `"visible": false` hiding elements, skipped at parse without rendering. For environment-variable-driven visibility.

#### `ColumnSet` (multi-column grid container)
Arranges children in horizontal columns; core container for multi-period metrics and left/right comparison cards.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"ColumnSet"` | - |
  | `columns` | Array<Column\> | `[]` | Contained column objects |
  | `spacing` | String / Number | `"Medium"` | Column spacing enum or number (e.g. `8`, `"10dp"`) |
  | `gap` | Number / String | `null` | Exact inter-column spacing (e.g. `8`, `"12dp"`; outranks `spacing`) |
  | `padding` | Number / Array / Object | `null` | Container padding (e.g. `8`, `[4, 8]` or `{ "top": 4, "right": 8 }`) |
  | `margin` | Number / Array / Object | `null` | Container margin |
  | `minHeight` | Number / String | `null` | Minimum height constraint (e.g. `48`, `"48dp"`) |
  | `horizontalAlignment` | String | `"Left"` | Horizontal alignment:`"Left"`, `"Center"`, `"Right"` |

#### `Column`(single column)
`ColumnSet` child; stacks content components vertically inside.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Column"` | - |
  | `width` | String / Number | `"stretch"` | Width mode: <br>• `"auto"`：content-adaptive minimum width<br>• `"stretch"`：shares remaining space equally<br>• `"1"`, `"2"`, `"3"` etc.: flex weight ratios<br>• `"50px"`, `"50dp"`：fixed width |
  | `separator` | Boolean | `false` | `true` shows a thin vertical divider from the previous column |
  | `spacing` | String | `"None"` | In-column child vertical spacing enum: `"None"`, `"Small"`, `"Medium"`, `"Large"` |
  | `gap` | Number / String | `null` | Exact in-column child vertical spacing(e.g. `4`、`"6dp"`; outranks `spacing` ) |
  | `padding` | Number / Array / Object | `null` | Column padding(e.g. `4`、`[2, 4]` etc.) |
  | `minHeight` / `maxHeight` | Number / String | `null` | Min/max height constraints |
  | `minWidth` / `maxWidth` | Number / String | `null` | Min/max width constraints |
  | `verticalContentAlignment` | String | `"Top"` | In-column vertical alignment: `"Top"`, `"Center"`, `"Bottom"` |
  | `items` | Array<Element\> | `[]` | Vertically arranged in-column components |

#### `Container`(general block container)
Packages elements into standalone cards, highlight blocks or grouped backgrounds.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Container"` | - |
  | `style` | String | `"Default"` | Container style: `"Default"`, `"Subtle"`, `"Emphasis"`, `"Good"`, `"Warning"`, `"Attention"`, `"Accent"` |
  | `bleed` | Boolean | `false` | Extend to parent container edges |
  | `spacing` | String / Number | `"None"` | Spacing from elements above |
  | `gap` | Number / String | `null` | Vertical gaps between container children(e.g. `6`、`"8dp"` ) |
  | `padding` | Number / Array / Object | `null` | Container padding |
  | `margin` | Number / Array / Object | `null` | Container margin |
  | `cornerRadius` | Number / String | `null` | Custom background/border corner radius(e.g. `8`、`"8dp"` ) |
  | `minHeight` / `maxHeight` | Number / String | `null` | Container height constraints |
  | `minWidth` / `maxWidth` | Number / String | `null` | Container width constraints |
  | `items` | Array<Element\> | `[]` | Child component tree in container |

#### `Row`(single-row horizontal)
Compactly arranges small elements (labels + status dots + text) in one row; common in `compact` state.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Row"` | - |
  | `spacing` | String / Number | `"Small"` | In-row child spacing enum or value |
  | `gap` | Number / String | `null` | Exact child spacing(e.g. `4`、`"6dp"` ) |
  | `padding` / `margin` | Number / Array / Object | `null` | Padding/margin |
  | `verticalAlignment` | String | `"Center"` | Vertical alignment: `"Top"`, `"Center"`, `"Bottom"` |
  | `items` | Array<Element\> | `[]` | Horizontally arranged child elements |

> **Row child weight**: each Row child can pass numeric `"weight"` controlling flex width ratios. E.g. `{ "type": "TextBlock", "text": "...", "weight": 2 }` gives that text block 2 width shares. Column/ColumnSet without `weight` default `weight=1`; other types do not stretch by default.

#### `Spacer`(blank spacer)
Explicit blank spacing for precise element gaps in Row / Column / Container.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Spacer"` | - |
  | `height` | Number / String | `null` | Fixed height (dp), effective in Column / Container |
  | `width` | Number / String | `null` | Fixed width (dp), effective in Row |

> Both omitted defaults to `Small` height. For Row flex placeholders use Row child `weight`.

#### `FlowRow`(wrapping flow layout)
Children arrange horizontally wrapping automatically; for badge groups, tag lists and variable counts.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"FlowRow"` | - |
  | `items` | Array<Element\> | `[]` | Child element list |
  | `gap` | Number / String | `null` | Horizontal spacing (dp) |
  | `verticalGap` | Number / String | `null` | Vertical spacing after wrapping (dp) |
  | `padding` / `margin` | Number / Array / Object | `null` | Padding/margin |
  | `minHeight` / `maxHeight` | Number / String | `null` | Height constraints |

#### `ScrollRow`(horizontal scroll container)
Children arrange horizontally with swipe scrolling; for content beyond screen width.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"ScrollRow"` | - |
  | `items` | Array<Element\> | `[]` | Child element list |
  | `gap` | Number / String | `null` | Child spacing (dp) |
  | `padding` / `margin` | Number / Array / Object | `null` | Padding/margin |
  | `minHeight` / `maxHeight` | Number / String | `null` | Height constraints |

#### `TabSet`(tab container)
Tab-switches multiple content groups in limited space; paging balances, tokens, costs etc.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"TabSet"` | - |
  | `tabs` | Array<Tab\> | `[]` | Tab array |
  | `tabPosition` | String | `"top"` | Tab bar position: `"top"`(top)/ `"bottom"`(bottom) |
  | `tabStyle` | String | `"primary"` | Tab bar style: `"primary"`(Material indicator)/ `"pills"`(pill buttons) |
  | `indicatorColor` | String | `null` | Selected-state accent (semantic or Hex), affecting indicator/pills/selected text |
  | `tabBackgroundColor` | String | `null` | Tab bar background (semantic or Hex) |
  | `tabContentColor` | String | `null` | Unselected tab text color (semantic or Hex) |
  | `cornerRadius` | Number / String | `null` | Pill corner radius under `pills` style (dp) |
  | `padding` / `margin` | Number / Array / Object | `null` | Padding/margin |

- **Tab child properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Tab"` | - |
  | `label` | String | `""` | Tab title text |
  | `icon` | String | `null` | Tab icon name(e.g. `"external-link"`、`"copy"`、`"help"` ) |
  | `badge` | String | `null` | Small top-right tab badge text(e.g. `"3"`、`"!"` ) |
  | `color` | String | `null` | Tab selected accent (semantic or Hex; outranks TabSet `indicatorColor`) |
  | `items` | Array<Element\> | `[]` | Child components under the tab |

> **Compact behavior**: in compact state TabSet renders no tab bar, showing only the first Tab's content.

---

### 5.2 Core Display Components

#### `TextBlock`(text block)
The most basic and common text layout component.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"TextBlock"` | - |
  | `text` | String | `""` | Text content (lightweight syntax: bold `**text**`, inline code \`code\` etc.) |
  | `size` | String / Number | `"Default"` | Font size: <br>• semantic tiers: `"Micro"`(10sp), `"Small"`(12sp), `"Default"`(14sp), `"Medium"`(16sp), `"Large"`(18sp), `"ExtraLarge"`(22sp)<br>• arbitrary numbers: pass directly `15`, `24` or `"24sp"` |
  | `lineHeight` | Number / String | `null` | Line height: supports `20`、`"20sp"`for multi-line layout or icon vertical centering |
  | `weight` | String | `"Default"` | Font weight: `"Lighter"` (light), `"Default"` (regular), `"Bolder"` (bold) |
  | `color` | String | `"Default"` | Text color: semantic or `#10B981` Hex colors |
  | `isSubtle` | Boolean | `false` | `true` auto-reduces opacity for secondary gray text |
  | `maxLines` | Int | `null` | Max lines; overflow shows ellipsis (`...`) |
  | `horizontalAlignment` | String | `"Left"` | Alignment: `"Left"`, `"Center"`, `"Right"`, `"Justify"` |
  | `padding` / `margin` | Number / Array / Object | `null` | Padding/margin |

#### `ProgressBar`(progress bar)
Visualizes quota usage, countdowns or token consumption progress.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"ProgressBar"` | - |
  | `value` | Float / Int | `0` | Current percentage (`0`–`100`). Floats supported, e.g. `82.5` |
  | `color` | String | `"Accent"` | Progress highlight fill (semantic or custom Hex) |
  | `trackColor` | String | `null` | Progress track background; default translucent gray |
  | `height` | Int / String | `6` | Progress thickness (dp); compact suggested `3`~`4`expanded suggested `6`~`8` |
  | `animated` | Boolean | `true` | Smooth transition animation on value changes |
  | `cornerRadius` | Int / String | `null` | Track corner radius (dp); default full pill (`CircleShape`) |
  | `showPercent` | Boolean | `false` | Center percentage values inside tracks |
  | `text` | String | `null` | Custom centered track text (e.g. `"80% used"`) |
  | `textColor` | String | `null` | Embedded track text color (default adaptive to background) |

#### `Metric`(metric value card / StatBlock)
Large-number data component designed for panels, with standard "title + large main value + change/unit + subtext" combinations.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Metric"` | - |
  | `label` | String | `""` | Small label title above (e.g. `"5h remaining"`, `"Current balance"`) |
  | `value` | String | `""` | Central core large text (e.g. `"$12.45"`, `"80%"` ) |
  | `unit` | String | `""` | Small unit/suffix after values (e.g. `"CNY"`, `"Tokens"`, `"/ 5h"` ) |
  | `subText` | String | `""` | Bottom subtext (e.g. `"≈ ¥89.32"`, `"Today $0.83"`) |
  | `percent` | Float | `null` | Percentages auto-attach rounded progress bars below values |
  | `color` | String | `"Default"` | Theme color (affects values and progress highlights) |
  | `trend` | String | `null` | Trend marker: `"Up"` (▲ green), `"Down"` (▼ red), `"Neutral"` |

#### `Badge` / `Tag`(pill badge)
Status labels (e.g. `"Pay as you go"`, `"Enterprise"`, `"Quota sufficient"`, `"Resetting soon"`).

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Badge"` | - |
  | `text` | String | `""` | Short in-badge text |
  | `style` | String | `"Default"` | Style: `"Good"` (light-green bg, green text), `"Warning"` (light-yellow bg, yellow text), `"Attention"` (light-red bg, red text), `"Accent"` (light-blue bg, blue text), `"Subtle"` (gray bg, black text) |
  | `icon` | String | `null` | Badge leading icon name |

#### `StatusDot`(status breathing dot)
Minimal status dot; compact-state connectivity/balance health at a glance.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"StatusDot"` | - |
  | `color` | String | `"Good"` | Dot color (`"Good"`, `"Warning"`, `"Attention"`, or Hex) |
  | `size` | Int | `6` | Dot diameter (dp, default 6dp) |

#### `FactSet`(key-value detail list)
Neat multi-item detail data (reset times, RPM/TPM limits, bill details).

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"FactSet"` | - |
  | `facts` | Array<Fact\> | `[]` | Key-value array; each `{ "title": "Title", "value": "Content" }` |

#### `Image`(icon element)
Renders built-in vector icons. Currently supported names (case-insensitive): `external-link`、`copy`、`help`。

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Image"` | - |
  | `icon` | String | `null` | Icon name (e.g. `"external-link"`、`"copy"`、`"help"` ) |
  | `size` | Int | `16` | Icon size (dp) |
  | `color` | String | `"Default"` | Icon color (semantic or Hex) |
  | `padding` / `margin` | Number / Array / Object | `null` | Padding/margin |

#### `Divider`(divider)
Horizontal dividers separating card content sections.

- **Properties**:
  | Property | Type | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Fixed `"Divider"` | - |
  | `spacing` | String | `"Medium"` | Divider vertical margins: `"Small"`, `"Medium"`, `"Large"` |

---

### 5.3 Interactive Actions

### 5.3 Interactive Buttons (ActionButton)

Buttons are ordinary elements anywhere in `body` (Row / Column / Container / FlowRow etc.), replacing old root-level `actions`.

#### `ActionButton`(clickable button)
Tap to open external links or copy text to clipboard.

- **Properties**:
  | Property | Type | Required | Default | Description |
  | :--- | :--- | :--- | :--- |
  | `type` | String | Yes | - | Fixed `"ActionButton"` (aliases `"button"`, `"action"`) |
  | `title` | String | Yes | - | Button text (e.g. `"Top up"`, `"Copy key"`) |
  | `action` | String | No | `"openUrl"` | Behavior: `"openUrl"` (open link) / `"copy"` (copy text) / `"refresh"` (refresh panel) |
  | `url` | String | Conditional | - | Required for `action=openUrl`; full HTTP/HTTPS link |
  | `value` | String | Conditional | - | Required for `action=copy`; text to copy |
  | `icon` | String | No | `null` | Button leading icon name (e.g. `"external-link"`, `"copy"`) |
  | `style` | String | No | `"Default"` | Button background style: `"Default"` (solid pale), `"Subtle"`, `"Good"`, `"Warning"`, `"Attention"`, `"Accent"` |
  | `color` | String | No | `"Accent"` | Button text/icon color (semantic or Hex) |
  | `padding` / `margin` | Number / Array / Object | No | `null` | Padding/margin |

Example:

```json
{
  "type": "Row",
  "items": [
    { "type": "TextBlock", "text": "Low balance?", "weight": 1 },
    {
      "type": "ActionButton",
      "title": "Top up",
      "action": "openUrl",
      "url": "https://api.openai.com",
      "icon": "external-link",
      "style": "Accent",
      "color": "Accent"
    }
  ]
}
```

---

## 6. Color Specification and Theme Mapping

Adaptive Cards use semantic colors ensuring excellent contrast/aesthetics in Light and Dark modes:

| Semantic color (Color Key) | Light theme | Dark theme | Business scenarios |
| :--- | :--- | :--- | :--- |
| **`Good`** | Emerald `#10B981` | Fresh bright green `#34D399` | Sufficient balance/quota, normal service |
| **`Warning`** | Amber orange `#F59E0B` | Bright orange-yellow `#FBBF24` | Quota below 20%, rate limits approaching |
| **`Attention`** | Rose/alert red `#EF4444` | Light alert red `#F87171` | Quota exhausted, arrears suspension, script query errors |
| **`Accent`** | Brand blue/tech purple `#3B82F6` | Light tech blue `#60A5FA` | Main metric highlights, secondary periods, regular progress |
| **`Default`** | Dark gray-black `#1F2937` | Pure white-gray `#F3F4F6` | Main titles, core large amounts |
| **`Subtle`** | Muted gray `#6B7280` | Secondary light gray `#9CA3AF` | Auxiliary units, sub-descriptions, conversion rates |

---

## 7. Classic Template Examples

### Scenario A: Subscription Multi-period Panel (5h + 7d + 1m monthly)

```json
{
  "type": "AdaptiveCard",
  "version": "1.5",
  "compact": {
    "type": "ColumnSet",
    "spacing": "Medium",
    "columns": [
      {
        "type": "Column",
        "width": "stretch",
        "items": [
          { "type": "TextBlock", "text": "5h 80%", "size": "Small", "weight": "Bolder", "color": "Good" },
          { "type": "ProgressBar", "value": 80, "color": "Good", "height": 3 }
        ]
      },
      {
        "type": "Column",
        "width": "stretch",
        "items": [
          { "type": "TextBlock", "text": "7d 65%", "size": "Small", "weight": "Bolder", "color": "Accent" },
          { "type": "ProgressBar", "value": 65, "color": "Accent", "height": 3 }
        ]
      },
      {
        "type": "Column",
        "width": "stretch",
        "items": [
          { "type": "TextBlock", "text": "1m 92%", "size": "Small", "weight": "Bolder", "color": "Subtle" },
          { "type": "ProgressBar", "value": 92, "color": "Subtle", "height": 3 }
        ]
      }
    ]
  },
  "body": [
    {
      "type": "ColumnSet",
      "columns": [
        {
          "type": "Column",
          "width": "stretch",
          "items": [
            { "type": "TextBlock", "text": "5h period", "size": "Small", "isSubtle": true },
            { "type": "TextBlock", "text": "80%", "size": "Medium", "weight": "Bolder", "color": "Good" },
            { "type": "ProgressBar", "value": 80, "color": "Good" },
            { "type": "TextBlock", "text": "4.0 / 5.0 hours", "size": "Small", "isSubtle": true }
          ]
        },
        {
          "type": "Column",
          "width": "stretch",
          "separator": true,
          "items": [
            { "type": "TextBlock", "text": "7d period", "size": "Small", "isSubtle": true },
            { "type": "TextBlock", "text": "65%", "size": "Medium", "weight": "Bolder", "color": "Accent" },
            { "type": "ProgressBar", "value": 65, "color": "Accent" },
            { "type": "TextBlock", "text": "4.5 / 7.0 days", "size": "Small", "isSubtle": true }
          ]
        },
        {
          "type": "Column",
          "width": "stretch",
          "separator": true,
          "items": [
            { "type": "TextBlock", "text": "1m period", "size": "Small", "isSubtle": true },
            { "type": "TextBlock", "text": "92%", "size": "Medium", "weight": "Bolder", "color": "#8B5CF6" },
            { "type": "ProgressBar", "value": 92, "color": "#8B5CF6" },
            { "type": "TextBlock", "text": "27.6 / 30 days", "size": "Small", "isSubtle": true }
          ]
        }
      ]
    }
  ]
}
```

---

### Scenario B: Spending Bill + Model/Token Dashboard

```json
{
  "type": "AdaptiveCard",
  "version": "1.5",
  "compact": {
    "type": "Row",
    "items": [
      { "type": "StatusDot", "color": "Good" },
      { "type": "TextBlock", "text": "Available balance $18.42", "weight": "Bolder" },
      { "type": "TextBlock", "text": "(today $0.45)", "size": "Small", "isSubtle": true }
    ]
  },
  "body": [
    {
      "type": "ColumnSet",
      "columns": [
        {
          "type": "Column",
          "width": "stretch",
          "items": [
            { "type": "TextBlock", "text": "Current available balance", "size": "Small", "isSubtle": true },
            { "type": "TextBlock", "text": "$18.42", "size": "ExtraLarge", "weight": "Bolder", "color": "Good" },
            { "type": "TextBlock", "text": "≈ ¥132.60 CNY", "size": "Small", "isSubtle": true }
          ]
        },
        {
          "type": "Column",
          "width": "stretch",
          "separator": true,
          "items": [
            { "type": "TextBlock", "text": "This month total", "size": "Small", "isSubtle": true },
            { "type": "TextBlock", "text": "$6.58", "size": "ExtraLarge", "weight": "Bolder", "color": "Accent" },
            { "type": "TextBlock", "text": "Today spent $0.45", "size": "Small", "isSubtle": true }
          ]
        }
      ]
    },
    { "type": "Divider" },
    {
      "type": "FactSet",
      "facts": [
        { "title": "Current model", "value": "claude-3-7-sonnet" },
        { "title": "This request tokens", "value": "↑ 1,420 / ↓ 365" },
        { "title": "Session total tokens", "value": "28,540" }
      ]
    },
    {
      "type": "Row",
      "items": [
        { "type": "TextBlock", "text": "", "weight": 1 },
        {
          "type": "ActionButton",
          "title": "Admin console",
          "action": "openUrl",
          "url": "https://api.openai.com",
          "icon": "external-link"
        }
      ]
    }
  ]
}
```

---

## 8. Design Advice for AI-written Panel Scripts

1. **Use injected environment variables**:
   Read real per-request token data via `os.environ.get("HULICODE_LAST_INPUT_TOKENS", "0")` etc., seamlessly assembling request token usage, cache hit rates or cost estimates.
2. **Layer information**:
   - `compact` stays single-line concise (e.g. `[🟢 OK] 5h: 80% | $18.42`);
   - `body` provides multi-column expansion, bill details and action buttons.
3. **Error fallback**:
   On network timeouts or API errors, output cards with `StatusDot(color="Attention")` friendly-flagging anomalies.

---

### Scenario C: Multi-row Tag Flow + Horizontal-scroll Metrics

```json
{
  "type": "AdaptiveCard",
  "version": "1.5",
  "compact": {
    "type": "Row",
    "items": [
      { "type": "StatusDot", "color": "Good" },
      { "type": "TextBlock", "text": "OK", "weight": "Bolder" },
      { "type": "TextBlock", "text": "", "weight": 1 },
      { "type": "Badge", "text": "Pro", "style": "Accent", "icon": "external-link" }
    ]
  },
  "body": [
    {
      "type": "Container",
      "style": "Subtle",
      "cornerRadius": 8,
      "items": [
        { "type": "TextBlock", "text": "Available models", "weight": "Bolder", "size": "Medium" },
        { "type": "Spacer", "height": 4 },
        {
          "type": "FlowRow",
          "gap": 6,
          "verticalGap": 4,
          "items": [
            { "type": "Badge", "text": "GPT-4o", "style": "Accent" },
            { "type": "Badge", "text": "Claude 3.7", "style": "Good" },
            { "type": "Badge", "text": "Gemini 2.0", "style": "Warning" },
            { "type": "Badge", "text": "DeepSeek", "style": "Subtle" }
          ]
        }
      ]
    },
    { "type": "Spacer", "height": 8 },
    {
      "type": "ScrollRow",
      "gap": 12,
      "items": [
        { "type": "Metric", "label": "Balance", "value": "$18.42", "color": "Good" },
        { "type": "Metric", "label": "Today", "value": "$0.45", "color": "Accent" },
        { "type": "Metric", "label": "This month", "value": "$6.58", "color": "Warning" },
        { "type": "Metric", "label": "Quota", "value": "82%", "color": "Attention" }
      ]
    }
  ]
}
```
