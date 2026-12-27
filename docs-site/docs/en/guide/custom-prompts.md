# Custom Prompts

HuliCode's system prompt consists of numbered Markdown fragments. Default fragments ship with the app and update on upgrade; you only put fragments you want to change or add into `prompts.custom/` to override or extend, without modifying the app itself.

::: tip Since v1.12.0
`<two digits>-<name>.md` naming, adding fragments by number, `.no-builtin` full disable, and <span v-pre>`{{HULICODE_*}}`</span> variables are supported since v1.12.0. Earlier versions could only override with files exactly matching default fragment names — no numeric additions, `.no-builtin`, or variables.
:::

## Editing in the App

1. Open "Settings → Prompts". The list shows **actually effective** fragments by number, with source badges on the right: **Project / Global / Local / Built-in**.
2. Per number only the highest-priority copy applies: **Project > Global > Local > Built-in**. Tap a row to preview; tap the pencil at the top right to edit.
3. Saving writes back to the layer currently effective for that number by default. Local and built-in sources are unwritable, so the editor defaults to "Global"; with a workspace you can switch to "Current project" in the editor.
4. Saving applies immediately, no app restart. Skill lists, memory and subagent lists still refresh only in new sessions.

"Local" is the copy released from built-in at app start and "Built-in" is the app's bundled resource; both layers are read-only. Persistent modifications write overrides to the project or global layer.

First entering the "Prompts" page auto-pops usage instructions; the help button at the top right reopens them any time.

Other operations:

- **Add**: "+" at the top right; fill a number 00–99, name, summary and body. Same number as a built-in fragment overrides it; an unused number adds a new one; smaller numbers come first.
- **Delete**: swipe a fragment left. Only project/global sources delete; after deletion that number falls back to the next layer automatically.
- **Reorder**: long-press and drag a fragment; on release it renumbers in the new order and saves, changing injection order too.
- **Batch delete**: "Multi-select" at the top right → check project/global fragments → delete; local and built-in fragments are unselectable.
- **Reset**: the circular-arrow "Reset custom prompts" at the top right deletes all numbered fragments in the current project and global layers, irreversibly. It does **not** turn off the "Fully disable built-in prompts" switch, nor delete on-demand fragment overrides under `agent/`.

The editor takes a summary and body. The summary shows only in lists and previews, never injected to the AI; when hand-writing files, a leading `<!-- summary -->` in the body is also recognized and hidden.

## Overriding or Adding via Files

Files live under the app's AI config directory `~/.hulicode/`:

- **Global**: `~/.hulicode/prompts.custom/`, shared by all projects; in local mode that is `/root/.hulicode/prompts.custom/` in the container.
- **Project-level**: `<workspace>/.hulicode/prompts.custom/`, only for the current workspace; local workspaces can commit it to git with the project. Remote workspaces' project-level overrides live on the phone.

::: warning In remote mode prompt files stay on the phone
`prompts.custom/` is read by the app from the local config directory, never written to the SSH server. Editing `~/.hulicode/prompts.custom/` on the server does not affect HuliCode's prompts; edit via "Settings → Prompts".
:::

In local mode you can also edit `~/.hulicode/prompts.custom/` directly in the terminal with `vi` / `nano`, have the AI write it, or access the app private directory with a file manager; see [Where workspace files live on the phone](/en/guide/files#where-workspace-files-live-on-the-phone).

### Naming and Priority

- Top-level files must be `<two digits>-<name>.md`, e.g. `25-extra-requirements.md`, `50-my-safety-rules.md`. The number is its identity:
  - Same number as built-in → **overrides** that fragment, suffix name arbitrary;
  - Unused number → **new** fragment, inserted by numeric order.
- Built-in static fragment numbers: `00`, `10`, `15`, `20`, `30`, `40`, `50`, `60`, `70`, `99`.
- Non-conforming files (e.g. `notes.md`) are ignored; with multiple files per number only the alphabetically first is used — keep numbers unique.
- On-demand fragments in the `agent/` subdirectory have no numbers and override by **exact same name**, e.g. `prompts.custom/agent/plan-mode.md`. No project layer here; lookup is "global custom → local → built-in".
- Top-level numeric fragments look up project > global > local > built-in, stopping at the first hit per number; you only place the few files you want to change or add.

A minimal directory example:

```
~/.hulicode/prompts.custom/
├── 25-extra-requirements.md   # new, between 20 and 30
├── 50-my-safety-rules.md      # overrides built-in 50-safety.md
└── agent/
    └── plan-mode.md           # overrides the PLAN mode reminder
```

Manual saves apply immediately, fully equivalent to in-app editing; both ways can mix.

## Fully Disabling Built-in Prompts

Turning on "Fully disable built-in prompts" at the top of "Settings → Prompts" makes the main agent's system prompt consist only of numeric fragments you wrote at the top level of `prompts.custom/`:

- No built-in fragments inject, and skill lists, subagent lists, memory, project rules, workspace and current time are no longer auto-attached.
- Pull back dynamic content as needed with variables in your own fragments.
- Applies to the main agent only; subagents still inject built-in fragments per their definitions.
- With no recognizable numeric fragments in `prompts.custom/`, the main agent's system prompt is empty.

The switch equals placing a `.no-builtin` file in the global `~/.hulicode/prompts.custom/` (presence activates). It can be turned off in-app any time.

::: danger This is a full takeover
Once enabled, the AI's operating rules are entirely your fragments; provide identity, tool descriptions and safety boundaries yourself, or the AI lacks necessary context. Resetting numbered fragments does not auto-disable this switch.
:::

## Available Variables

Write placeholders in fragment bodies; they are replaced with real content at runtime, empty string when lists are empty. Common ones:

::: v-pre

- `{{HULICODE_SKILLS}}` / `{{HULICODE_SUBAGENTS}}`: available skill / subagent lists.
- `{{HULICODE_MEMORY_GLOBAL}}` / `{{HULICODE_MEMORY_PROJECT}}`: global / project memory.
- `{{HULICODE_PROJECT_RULES_GLOBAL}}` / `{{HULICODE_PROJECT_RULES_PROJECT}}`: global / workspace project rules.
- `{{HULICODE_WORKSPACE}}` / `{{HULICODE_ENVIRONMENT}}` / `{{HULICODE_DATE}}`: project root / runtime environment / current date.
- `{{HULICODE_PROJECT_RULES}}`: equals `{{HULICODE_PROJECT_RULES_PROJECT}}`, kept for old fragments.
- `{{HULICODE_SUBAGENT_NAME}}`: current subagent name, valued only in subagent prompts.
:::

Variables substitute pure data only (list lines, file bodies, paths, dates); headings and lead-ins like "Available skills:" are yours to write in the fragment. More placeholders and default layout: open `99-runtime-context.md` and the built-in fragments under `agent/` in the prompt list.

Without a `99-runtime-context.md` override in `prompts.custom/`, runtime context injects via the built-in version as usual; if you override it without variables, that content will not appear.

## Upgrades and Recovery

- `~/.hulicode/prompts/` is overwritten by the built-in version at every launch, so default prompts auto-update with the app; **do not edit that directory directly**.
- `~/.hulicode/prompts.custom/` is never auto-written or deleted by the app; customizations survive upgrades intact.
- If you overrode fragments that update with tool changes, like `60-tools-and-paths.md`, upgrades will not auto-deliver new tool descriptions. Sync manually when needed, or delete the custom version to re-enable the default.
- **Restore one fragment**: swipe-delete the override, or delete that file in `prompts.custom/`. On-demand overrides under `agent/` need manual deletion.
- **Restore all numbered fragments**: use "Reset custom prompts" at the top right. It clears project- and global-layer numbered fragments but keeps `agent/` overrides and the "Fully disable built-in prompts" switch.
- **Fully restore defaults**: delete the whole `prompts.custom/` directory, clearing `agent/` overrides and `.no-builtin` with it; return to settings and confirm "Fully disable built-in prompts" is off.
- **Legacy migration**: `80-plan-mode.md`, `81-auto-mode.md`, `90-subagent-base.md` moved to `prompts/agent/` without numbers since v1.12.0; corresponding custom overrides should use paths like `prompts.custom/agent/plan-mode.md`.

## FAQ

- **No change after editing**: confirm the file is in `prompts.custom/`, not the overwritten `prompts/`; static fragments apply immediately, skill/memory/subagent lists need a new session.
- **File not recognized**: top-level fragments must be `<two digits>-<name>.md`; per number only the alphabetically first file is used; `agent/` overrides must match names exactly.
- **AI cannot use tools after full disable**: add tool descriptions, path conventions and safety boundaries in your fragments, or pull content back with variables. With no numeric fragments in the list, the system prompt is empty.
- **Tool descriptions mismatch reality after upgrade**: you overrode a tool fragment that updates per version; sync manually or delete the override to re-enable built-in.

## Built-in Fragment Reference

Static baseline concatenates by number; on-demand fragments read only in their scenarios.

::: details Static baseline (prompts/ top level)

- `00-identity.md`: AI identity and role definition.
- `10-communication.md`: communication and reply style.
- `15-project-rules.md`: project-rules loading convention (AGENTS.md / CLAUDE.md); see [Memory and Project Rules](/en/guide/memory).
- `20-coding-discipline.md`: coding discipline.
- `30-comments.md`: code comment standards.
- `40-approach.md`: working method and flow.
- `50-safety.md`: safety and trust boundaries.
- `60-tools-and-paths.md`: tool descriptions and path conventions.
- `70-skills-and-mcp.md`: skills and MCP description.
- `99-runtime-context.md`: runtime context, carrying skills, subagents, memory, project rules, workspace and current time via variables.
:::

::: details On-demand fragments (prompts/agent/)

- `plan-mode.md`: PLAN mode reminder.
- `auto-mode.md`: AUTO mode reminder.
- `subagent-base.md`: subagent base operating rules.
- `subagent-context.md`: subagent runtime context (identity, workspace, time).
- `compact-summary.md`: long-conversation context compaction.
- `title-generator.md`: session title generation.
- `commit-generator.md`: generating Conventional Commits messages from Git diffs.
- `goal.md`: goal autonomous loop continuation, completion audit and blocked judgment.
- `init.md`: `/init` command instruction body, analyzing the codebase to generate or improve `AGENTS.md`.
:::
