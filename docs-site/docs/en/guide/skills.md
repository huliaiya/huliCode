# Skills

Skills are specialist capability packs for the AI: write a task type's standard flow, constraints and domain knowledge as Markdown, and the AI loads it on demand for related tasks instead of you repeating background every time.

Entry: "Settings → Skills". Enabled skills appear in the input box `/` menu; trigger directly with `/skill-name`, optionally with arguments (e.g. `/pdf-report a4`); see [Slash Commands](/en/guide/chat#slash-commands).

## Adding Skills

1. Open "Settings → Skills" and tap "+" at the top right.
2. Choose scope: "Global" shared across projects; "Current project" only in the current workspace. Default "Global".
3. Choose how to add:
   - **Create manually**: fill name, description and instruction body to create a skill from scratch.
   - **Import from file**: pick a `.md` file (`.markdown` / `.txt` also supported). The app reads frontmatter `name` / `description`, falling back to the file name when `name` is missing, and writes `<scope>/skills/<name>/SKILL.md`.
   - **Import from archive**: pick a `.zip`. The app imports every directory in the package containing `SKILL.md` (or compatible `CLAUDE.md`); one package can hold multiple skills, common for GitHub repository downloads.
4. After import, a dialog shows "Imported N skills" or lists skip reasons item by item. New skills appear in their group; start a new session for the AI to use the updated skill list.

Importing equals manual creation: files are normalized to `SKILL.md` on disk and can afterwards be modified with the editor or container commands. You can also create skill directories manually in the container, or have the AI install from GitHub.

**Skipped when**:

- Invalid name: contains `/`, `:` or other characters unusable in directory names, empty, or too long.
- A same-named skill already exists in the target scope (never overwritten).
- Empty skill body.
- The archive contains no directory with `SKILL.md` / `CLAUDE.md` at all — the whole import fails.

The dialog lists reasons item by item without affecting other skills.

## Creating and Editing

The edit page has two groups:

- **Basic info**: name, description, scope. The name is the identifier the AI uses to load the skill; lowercase English with hyphens is recommended, e.g. `pdf-report`. The description states "when to use it"; the AI judges loading by it.
- **Instruction body**: the standard flow, constraints and notes for this task type, Markdown supported.

When the soft keyboard pops up the edit area avoids it; long bodies scroll so you can keep editing the end. Both name and body are required to save. Saving writes `<skill directory>/SKILL.md`, fully equivalent to a hand-written skill, modifiable afterwards with the editor or container commands.

Easy pitfalls:

- **Scope is chosen only at creation**. Existing skills show scope grayed out; changing scope means moving the directory yourself in the container.
- **Renaming changes only the `name` in `SKILL.md`, not the directory name**. Skill bodies often reference sibling scripts as `~/.hulicode/skills/<directory>/run.py`; renaming the directory would break those references.
- Editing a GitHub-installed skill that originally uses `CLAUDE.md` instead of `SKILL.md` writes back to the original file, not a second copy.
- Same-named skill in the scope, invalid name, or empty body fails saving with a red notice at the top of the page.

## List and Details

The list shows three collapsible groups: "Current project / Global / Plugin-provided". Each row has icon, name and description summary, with a badge right of the name for enabled/disabled; tap a row for details — three cards: "Enabled", "Summary", "Body"; the body is selectable/copyable, and the pencil at the top right opens the editor.

"+" at the top right adds skills; there is also a "Multi-select" entry at the upper right. Swiping a skill entry left and confirming removes the skill directory directly, **irreversibly**.

### Batch Management

1. Tap "Multi-select" at the list's top right; manageable entries get checkboxes on the left, tapping a row toggles it. "Current project / Global" share one selection set; plugin-provided entries are read-only and do not participate.
2. The top action bar offers "Enable / Disable / Delete" and "Select all / Deselect all"; the rightmost "×" or system Back exits multi-select.
3. "Select all" includes collapsed current-project/global groups, so nothing is missed due to folding.
4. Deletion prompts for confirmation; confirming deletes item by item showing "Deleting…", then refreshes the list and exits multi-select. In remote mode each skill is recursively deleted over SSH; many entries take a while — wait for the notice to disappear before leaving the page.

In multi-select you cannot enter detail pages or swipe-delete single entries.

## Use and Enable/Disable

- Once enabled, the AI auto-loads the skill for related tasks; or trigger manually with `/skill-name` in the input box.
- The "Enabled" switch at the top of the detail page controls participation in AI sessions. Disabled skills no longer appear in the system prompt or `/` menu, reducing context use. Enable state is saved per global/project; a same-named skill disabled at either level no longer loads.
- Plugin-provided skills show read-only in the "Plugin-provided" group and cannot be edited or deleted. To disable or uninstall the whole plugin, go to its detail page under "Settings → Plugins".
- Delete: swipe a skill entry left in the list; confirming removes the skill directory directly, **irreversibly**.

::: details Disable list (skills.json)

Enable state can also be edited manually. The global list is `~/.hulicode/skills.json`; the project-level list is `<workspace>/.hulicode/skills.json` for local workspaces, and in remote mode lives in the phone app's private directory, isolated by server and workspace. The two lists are independent, never auto-migrated or synced; the union applies — disabled in either scope means disabled.

```json
{ "disabled": ["skill-name"] }
```

In local mode the list auto-refreshes within seconds of editing; in remote mode, after editing the server-side list, exit and re-enter the settings page to refresh.
:::

## Skill Tag Injection

Triggering a skill with `/skill-name` in the input box shows only a skill capsule tag in the UI, no longer expanding the body into a long user message. The body injects as a system segment, once per session; the tag is removable, after which the skill no longer injects. Exported conversations exclude skill bodies, and context usage shows skill occupancy separately.

## Where Skills Live

A skill is a directory; containing `SKILL.md` (or compatible `CLAUDE.md`) makes it auto-recognized. Two levels:

- **Global skills**: `~/.hulicode/skills/`, shared across projects, surviving app upgrades. In local mode that is `/root/.hulicode/skills/` in the container; in remote mode the **server's** `~/.hulicode/skills/`, read/written over SSH.
- **Project-level skills**: `<workspace>/.hulicode/skills/`, only in the current workspace, committable to git with the project. In remote mode this is the workspace **on the server**, read/written over SSH.

Same-named skills: project level wins.

In local mode the app watches skill directories; manual add/delete/rename refreshes the list within seconds. Remote mode does not watch server files; after manual edits, exit and re-enter the settings page to refresh; manual server-side changes can also be validated by reopening the `/` menu.

## Built-in App Control Skill

The app ships a built-in skill named `hulicode-control`, released on startup to `~/.hulicode/skills/hulicode-control/SKILL.md` (overwritten with the app version; remote mode sync-uploads it to the server). It lets the AI use the `appControl` tool to:

- Read or modify all configurable items: general, theme/appearance, terminal, language/logs, proxy, updates, notifications, default model selection, security and sync, plus deep-thinking detection switch/method/auxiliary-judging model, send-while-running behavior, goal rounds/token budget/per-round iterations/Pro mode, etc.;
- Query and toggle built-in tools and skills (tool management defaults all on; disabled tools are no longer offered to the AI);
- View installed plugins, search the plugin store, install plugins from local zip / HTTP(S) URL / store, and enable, disable or uninstall plugins;
- View/create/update/delete model providers and enable or disable them; manage each provider's model page: list models with their config, fetch a model config preview, and add/update/rename/delete models. Adding a model automatically fetches its config from the provider (context/input/output windows, image/tool/reasoning capabilities, reasoning levels, pricing) and merges it with the built-in catalog; fields can also be overridden explicitly. Provider keys are only used internally for the fetch and never echoed. Adding a model manually on the provider page auto-fills the same way.

Key counts follow what `list_settings` actually returns: it is a readable snapshot that includes read-only status keys (such as notification/overlay/live-update permission state, device manufacturer, and last automatic-backup time), synonymous alias keys (such as the two key names for the super-island switch), and subagent model keys expanded per tier, so the returned key count is not the number of writable settings; the writable scope is whatever `set_setting` accepts, and writing a read-only key is explicitly rejected. Calls modifying settings or managing plugins need your confirmation by default; password-type settings are write-only and masked on read. This skill only manages HuliCode's own settings and plugins; it does not change the AI's authorization rules for workspace files or commands.

## Built-in official Android skills

The app also ships Google's official Android skills (Apache-2.0), released to `~/.hulicode/skills/` on startup, updated with the app version, and synced to the server in remote mode: `android-cli` (adapted for HuliCode; guides the AI to render Compose Previews and install official skills via the built-in `androidCli` tool), `jetpack-compose-performance`, `android-permissions-security`, `android-jni-security`, `anr-audit-and-fix`, and `adaptive`. The AI loads them on its own for Android UI, performance, security, ANR, and adaptive-layout work; you can also trigger one manually with `/skill-name`. To stop using a built-in skill, turn off "Enabled" on its detail page (deleting the directory just re-releases it on next start).

For more official skills (40+), ask the AI to install them with the `androidCli` tool's `skills_find` / `skills_add`; installed skills sync into the skills directory automatically. See [Build Android apps](/en/advanced/build-android-app#render-compose-previews-with-android-cli).

## FAQ

- **AI cannot see a new skill**: the AI's available-skill list is generated at session start; start a new session. The input `/` menu refreshes on reopen.
- **Import skipped**: check the dialog reasons — name conflicts, illegal characters or empty body; for archives confirm skill directories really exist inside.
- **Remote skill edits do not refresh**: remote mode does not watch server files; exit and re-enter settings, or reopen the `/` menu to trigger validation.
- **Can deletion be undone**: no. Swipe-delete removes the skill directory directly; batch delete is likewise irreversible.
- **Same-named skill in project and global — which is used**: project level wins.

> In local mode, global skills, subagent definitions, custom prompts, and `skills.json`/`agents.json` live in the app's host-private directory (never bound into the container). Paths such as `/root/.hulicode/skills/` inside the container are mirror copies synced at container start, so skill scripts still run; editing those directories directly in the container shell no longer takes effect (the source of truth overwrites them at next container start) — use the app UI or file tools (`~/.hulicode/...` paths) instead. Data left in the bound directory by older versions is migrated automatically on first launch.

Hand-written skill frontmatter supports required_tools (not exposed in the editor, preserved as-is).
