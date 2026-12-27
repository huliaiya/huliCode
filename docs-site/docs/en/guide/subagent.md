# Subagents

::: tip Version note
Subagents are available since 1.11.0.
:::

A subagent is an independent work session spawned from the main session, with its own context and tool capabilities, suited to time-consuming research, multi-module parallel review, or comparing approaches. Once dispatched it works in the background without blocking the current conversation; you can stay in the main session, or enter the sub-session to check progress, add requirements, or pause.

Two kinds: the **default general subagent** automatically inherits the parent session's model configuration and all available tools; **custom subagents** support a specified model, tool allowlist/blocklist and a dedicated prompt.

## Dispatching a Subagent

1. In the main session, state the goal, scope and expected output. For example:
   - "Dispatch a subagent to review `app/build.gradle.kts` and list potential problems by severity"
   - "Dispatch two subagents at once, one researching database migration options, one researching UI component library choices"
   - "Dispatch a read-only research subagent to map the current login and auth flow"
2. At authorization prompts, verify the task scope before agreeing. After starting, a "Subagent task" card appears in chat showing role, model tier and task description; while running it shows status and the latest output snippet, and tapping the card enters the sub-session for live content. The main session need not wait and can keep being used.
3. Tap the task card or the subagent in the sidebar to enter the sub-session, view live progress, ask follow-ups, or stop it. Running subagents show a green status light in the sidebar.

The AI also dispatches proactively: for large projects, cross-module/multi-file changes, long research/review/implementation/verification, or independently parallelizable subtasks, it summons multiple subagents in parallel (batch dispatch), with the main session driving the mainline, coordinating, verifying and integrating results; simple or tightly coupled tasks stay in the main session. Auto-selection follows subagents' purpose descriptions; you can also name one in your instruction, e.g. "Use the Explore subagent to find all network request entry points".

## Viewing and Managing Sub-sessions

- Sessions that spawned subagents show a subagent count and expand arrow at the row end; expanding lists them by parent-child relation.
- The interface inside is the same as a normal session: keep chatting, pause, or regenerate.
- Long-press a subagent item to rename, export or delete. Deleting the main session cleans up all its subagents too.
- Stopping or deleting a running subagent inside its sub-session notifies the main session "manually terminated"; it is not treated as execution failure for auto-redispatch, and the concurrency slot frees immediately.

## How It Cooperates with the Main Session

- **At dispatch**: the AI packages goal, completion criteria, key files, verified background, constraints and editable scope into the initial instruction. When you request dispatch manually, stating these clearly is recommended too.
- **While running**: the main session can append messages to the subagent within authorized scope, repeatedly. Running subagents receive them next round; completed or paused ones are reawakened to continue. Subagents can also proactively report key progress, ask for help or request decisions; the main session can reply directly. The main-session AI can also read a subagent's current status (running / completed / failed / stopped) and live output any time without waiting for the completion notice; opening the sub-session shows live-updating body and tool progress.
- **On completion**: the main session receives a completion notice with a result summary and files changed; read the subagent's final output when a full report is needed. Full tool logs, reasoning and intermediate output are in the sub-session.
- **On failure**: subagent execution failure is also monitored and sent to the main session, with error info and the native `error_code`; the main session decides whether to reawaken it with `task(action="send")`, switch approach, or continue the mainline — never silently lost.

These messages appear as lightweight notice bars, not ordinary chat bubbles. A busy main session follows up automatically after its current operation.

## Built-in Subagent: Explore

On first launch, the system releases the read-only exploration subagent **Explore** (`~/.hulicode/agents/explore.md`) to the global directory, ready out of the box.

It opens only read-only tools — `readFile`, `list`, `search`, `websearch`, `webfetch`, `loadSkill`, etc. — without file-writing or terminal-command tools, suiting code reading and logic mapping without frequent authorization prompts. It inherits the current session model by default; for a cheaper model, fill `provider` / `model` in the definition, or use model tiers in "Settings → Subagent settings" to let the AI pick by task difficulty (tiers do not apply when the definition hardcodes `model`). The file is released only if absent; later modifications survive app upgrades.

## Creating Custom Subagents

Both ways are equivalent; saving produces the same `.md` definition:

1. **Create in-app (recommended)**: "+" at the top right of "Settings → Subagents"; fill name, purpose description, scope, model and reasoning effort, tool allowlist/blocklist, injected fragments and prompt body, then save.
2. **Hand-write a definition file**: put Markdown at global `~/.hulicode/agents/<name>.md`, or the current project's `<workspace>/.hulicode/agents/<name>.md`. Global definitions share across projects and survive upgrades; project-level definitions apply only to the current workspace and can be committed with code. Same name: project level wins. In remote mode both directories are server paths, read/written over SSH.

A working definition example:

```markdown
---
name: researcher
description: Read-only code and technical research: search code broadly, consult web sources and summarize conclusions without modifying files
provider: DeepSeek
model: deepseek-reasoner
reasoningEffort: high
mode: plan
tools: [readFile, list, search, websearch, webfetch]
disallowedTools: [Bash, terminal]
inject: [base, projectRules]
---
You are a senior code research expert. Use search to locate entry points first, then readFile to verify in depth.
Cite exact `file-path:line` references in conclusions; mark unverified inferences as such.
```

::: details Fields and defaults for hand-written definitions
- `name`: subagent identifier; omitted means the file name. Lowercase English recommended, e.g. `researcher`.
- `description`: state when to dispatch it; the main-session AI judges selection by this.
- `provider` / `model` / `reasoningEffort`: omitted inherits the parent session. Reasoning effort: `none` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max`; actual support depends on the model.
- `mode`: default run mode `build` / `plan` / `auto`; omitted inherits the parent session. **It can only be stricter than the parent, never looser**; with the main session in PLAN, writing `build` / `auto` still runs read-only.
- `tools`: tool allowlist; omitted opens all available tools (excluding `task`). `disallowedTools` is the blocklist, taking precedence over the allowlist, supporting `mcp__*` prefix wildcards.
- `inject`: rule fragments to inject — `base` (concise baseline), `mainRules` (full general rules), `skills` (skill list), `memory` (memory summary), `projectRules` (project rules). Default `[base, skills, memory, projectRules]`; `base` and `mainRules` are short and full versions of the same rules — normally pick one; both duplicates rules and wastes context. `inject: [none]` uses only the body prompt.
:::

## Managing in Settings

Manage custom definitions in "Settings → Subagents"; the list groups by "Current project / Global / Plugin-provided", collapsible. Plugin-provided subagents are read-only here; to disable or uninstall the whole plugin, go to "Settings → Plugins". Model tiers and concurrency caps are configured centrally in "Settings → Subagent settings".

- **Create**: "+" at the top right. Scope is selectable only at creation; changing an existing definition's scope means moving it yourself.
- **Edit**: open the detail page, then the pencil at the top right. Renaming also renames the definition file.
- **Enable / disable**: switch at the top of the detail page. Disabled subagents no longer appear in the main session's dispatchable list, but the definition file remains and running sub-sessions are unaffected.
- **Delete**: swipe a list entry left; deletes the corresponding `.md` definition file, irreversibly.
- **Batch management**: "Multi-select" at the top right → check entries → enable / disable / delete; "Select all" includes the collapsed group. In remote mode deletion goes over SSH item by item; with many entries wait for the notice to disappear before leaving. In multi-select you cannot enter detail pages or swipe-delete single entries.

The list and dispatch roster also label each subagent's "file read / file modify / command execution" capabilities, derived from allowlist and blocklist. The AI assigns work accordingly; in PLAN mode the latter two show "No (PLAN read-only)", indicating the current mode's limit rather than the subagent's inability.

## Model Tiers

In "Settings → Subagent settings" you can bind each of three tiers to any model under any enabled vendor; the AI picks a tier by task difficulty when dispatching, instead of one fixed model:

| Tier | Suited work |
| --- | --- |
| Light | Read-only exploration, batch locating, mechanical renames |
| Balanced | Single-file changes, routine bug fixes |
| Powerful | Cross-module refactoring, hard troubleshooting, solution design |

- Each tier can be "Not configured": configure only tiers you use; unconfigured tiers degrade automatically (below).
- Each tier can specify any model under any enabled vendor, searchable by model name — findable even with hundreds of relay models.
- Priority: a model hardcoded in the subagent definition wins (tiers ignored); otherwise the AI's chosen tier applies.
- Degradation order: requested tier unconfigured or its vendor deleted/disabled → fall back to "Balanced" → still unconfigured, inherit the current session model. On degradation the AI receives specifics in the tool result, and you can see in the conversation which model it continues with.
- Deleting a vendor auto-clears tiers referencing it, leaving no dangling model config.

## Limits and FAQ

- **Concurrency cap**: default at most 20 subagents running per session, adjustable to 1–100 in "Settings → Subagent settings → Concurrency cap". Beyond that, wait for tasks to finish or pause manually.
- **No nesting**: subagents cannot spawn another level.
- **Permissions never exceed the main session**: subagents follow the same tool authorization mechanism; writing files or running commands prompts likewise, labeled with the source subagent. Read-only in PLAN mode; custom `mode` can only tighten, never bypass PLAN via subagent. With the main session in AUTO, subagents also stop prompting per call.
- **When definition changes take effect**: after creating, editing or toggling in-app, the main session refreshes its dispatchable list next round. Editing definition files directly: local mode lists auto-refresh within seconds, remote mode needs exiting and re-entering settings; already-open sessions still need a new session to see the new list.
- **Deleting the parent cascades**: deleting the main session clears all its sub-sessions.
- **No progress after dispatch?** Check the "Subagent task" card in the main session or the sidebar expand arrow; subagents run in the background without occupying the main conversation.
- **New subagent missing from the list?** Confirm it is enabled, then start a new session or refresh settings per "when definition changes take effect" above.
- **Subagent cannot modify files or run commands?** Check its tool allowlist/blocklist and whether you are in PLAN mode.
