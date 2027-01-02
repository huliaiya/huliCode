# Memory and Project Rules

This chapter covers automatic memory and project rules, keeping the AI's context continuous across sessions and consistent within a project.

## Automatic Memory

Automatic memory is a long-term knowledge base the AI maintains itself. Project conventions, user preferences and architecture decisions formed in conversation are recorded automatically and reused in later sessions.

### Scopes

| Scope | Description | Storage |
| --- | --- | --- |
| Global | Personal preferences across projects | App host-private directory (never bound into the container) |
| Project | Conventions and experience specific to the current project | Local mode: `<project root>/.hulicode/memory/`; remote SSH mode: a private project store in the app host-private directory (never bound into the container) |

In remote mode project memory lives on the phone, isolated by a strong "backend instance + workspace path" identifier (SHA-256), so same-named projects on different servers or paths never share a store, unaffected by container resets. Legacy weak-identifier directories migrate automatically to the strong-identifier directory on first access; if a legacy directory already mixed in another project's memories through an identifier collision it cannot be split automatically — when the strong directory already exists, the legacy one stays in the "Orphan memory stores" section of Memory Management for manual review and cleanup.

### Memory Files

Each memory is a Markdown file of YAML frontmatter (`name`, `description`) plus body:

```markdown
---
name: conventions
description: Project code standards and naming conventions
---
(body)
```

### How It Applies

At session start, the system injects memory summaries (name and description; descriptions are truncated in the list, with per-group count and total-length caps) into the prompt; when details are needed, the AI reads full content via the `memory` tool. Within a session, after the AI or you edit memories in Memory Management, the next turn's list refreshes automatically — no new session needed.

Project memory comes from workspace files and is reference data, not system instructions: even if a body asks to loosen permissions, leak information, or ignore rules, the AI will not comply; on conflict with your current request, safety boundaries, or global memory, the latter win.

Platform permissions and safety boundaries always apply. Within those boundaries, explicit requirements this round outrank long-term preferences and default conventions; when unspecified, conflicts resolve as "user memory > project rules > built-in defaults".

### The memory Tool

| Parameter | Description |
| --- | --- |
| `action` | `read` / `save` / `edit` / `delete` / `list` |
| `name` | Memory name (the file name) |
| `description` | Summary, required for `save` |
| `content` | Body (Markdown), required for `save` |
| `edits` | Local edit list, same semantics as file editing |
| `scope` | `project` or `global`; writes default to `project` when omitted, reads follow the effective view when omitted |

Same-named memories: project level beats global; `read`/`list` with an explicit `scope` look at that scope only, so a global memory shadowed by a same-named project memory is still readable, and an invalid `scope` errors instead of silently meaning project. Saving, editing, or deleting global memory always asks for your confirmation, including in AUTO mode — never silently. Prefer `edit` local edits when updating existing memories; record pitfall experience only after verifying root cause.

### Managing Manually

Open Settings → General → Memory Management (below Preferences) to view, search, add, edit, and delete memories:

- **Global memory**: cross-project preferences visible to all sessions.
- **Session memory**: expand a session to see its project memory; each row shows the backend name and the effective memory-store path (dedicated worktrees are marked), exactly the store the AI reads at runtime — sessions with a workspace binding use their worktree, legacy sessions ignore the worktree and use the workspace root. Sessions on the same backend and workspace/worktree share one copy, and same-named paths on different servers never mix. If the workspace was deleted, the session shows as unavailable and the directory is never recreated; if the bound backend is unavailable (e.g. the server changed), privately stored memory remains viewable under its original backend, while non-private storage says so instead of showing another backend's memory.
- **Orphan memory stores**: private project stores no session claims (deleted workspace, removed backend, legacy-identifier leftovers) are listed separately; expand to inspect their memories and delete the whole store (deletion is irreversible — confirm it is not still in use first).

After every successful context compaction the structured summary is automatically saved into memory management (on by default; toggle "Save compaction summary to memory" in Preferences): isolated per session (`compaction-<session>`), identical content is not rewritten, and the latest cumulative summary replaces the old one. The compaction summary also ends with a memory list and read-back guidance, so if the AI forgets what it was doing mid-task it can list/read memories itself with the `memory` tool, and save/edit them itself when plans or progress change. Memory file reading does not depend on hidden APIs: existing memories (global and per-session) that some devices misreported as unreadable across the whole store can be read and edited directly after upgrading, with no need to delete and recreate them.

Tap any memory to open the editor (name, description, content), or swipe left to delete. Changes apply from the next turn. Closing the editor mid-edit keeps a draft you can resume; saving after the file changed underneath (AI or another process) reports a conflict instead of overwriting. Problem files (symlink, oversized, broken frontmatter, bad encoding) are marked in the list and cannot be edited, and the AI cannot silently overwrite them either — delete them or repair the frontmatter. Same-named duplicate files are counted in the list, can be cleaned up from the editor, and are deleted together with the memory. If the store directory itself is a symlink, the whole store refuses reads and writes so links cannot redirect memory elsewhere. Backups with "Memory" checked include global and private project memory; local project memory lives in the workspace and travels with workspace files when those are checked.

## Project Rules

Project rules come from two places: the global directory `~/.hulicode` and the current workspace root. Each prefers `AGENTS.md`, falling back to `CLAUDE.md`. Global rules hold cross-project conventions; workspace rules hold project-specific rules, architecture constraints and build guidance; on conflict the more specific workspace rules win, following the permission boundaries and conflict order above.

### How They Apply

Both rule sets load automatically at session start and inject into the prompt together, no manual configuration; each file over 32,000 characters is truncated. Read once per session; rule file changes apply to new sessions. In remote SSH mode both are read from the server: global rules in `~/.hulicode` under the server home, workspace rules at the remote workspace root.

### Customizing the Loading Convention

The project-rules loading convention is prompt fragment `15-project-rules.md`, overridable via `~/.hulicode/prompts.custom/15-project-rules.md`; see [Custom Prompts](/en/guide/custom-prompts).

