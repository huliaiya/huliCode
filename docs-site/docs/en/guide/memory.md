# Memory and Project Rules

This chapter covers automatic memory and project rules, keeping the AI's context continuous across sessions and consistent within a project.

## Automatic Memory

Automatic memory is a long-term knowledge base the AI maintains itself. Project conventions, user preferences and architecture decisions formed in conversation are recorded automatically and reused in later sessions.

### Scopes

| Scope | Description | Storage |
| --- | --- | --- |
| Global | Personal preferences across projects | `~/.hulicode/memory/` |
| Project | Conventions and experience specific to the current project | Local mode: `<project root>/.hulicode/memory/`; remote SSH mode: `~/.hulicode/memory/projects/<project name>-<id hash>/` |

In remote mode project memory lives on the phone, isolated by "project name + server identity", unaffected by container resets.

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

At session start, the system injects all memories' summaries (name and description) into the prompt; when details are needed, the AI reads full content via the `memory` tool.

Platform permissions and safety boundaries always apply. Within those boundaries, explicit requirements this round outrank long-term preferences and default conventions; when unspecified, conflicts resolve as "user memory > project rules > built-in defaults".

### The memory Tool

| Parameter | Description |
| --- | --- |
| `action` | `read` / `save` / `edit` / `delete` / `list` |
| `name` | Memory name (the file name) |
| `description` | Summary, required for `save` |
| `content` | Body (Markdown), required for `save` |
| `edits` | Local edit list, same semantics as file editing |
| `scope` | `project` (default) or `global` |

Same-named memories: project level beats global. Prefer `edit` local edits when updating existing memories; record pitfall experience only after verifying root cause.

### Managing Manually

Open Settings → General → Memory Management (below Preferences) to view, search, add, edit, and delete memories:

- **Global memory**: cross-project preferences visible to all sessions.
- **Session memory**: expand a session to see its project memory, stored per bound backend and workspace (the session worktree wins when present); sessions on the same backend and workspace/worktree share one copy, and same-named paths on different servers never mix. If a session's bound backend is unavailable (e.g. the server changed), the page says so instead of showing another backend's memory.

Tap any memory to open the editor (name, description, content), or swipe left to delete. Changes take effect from the next session.

## Project Rules

Project rules come from two places: the global directory `~/.hulicode` and the current workspace root. Each prefers `AGENTS.md`, falling back to `CLAUDE.md`. Global rules hold cross-project conventions; workspace rules hold project-specific rules, architecture constraints and build guidance; on conflict the more specific workspace rules win, following the permission boundaries and conflict order above.

### How They Apply

Both rule sets load automatically at session start and inject into the prompt together, no manual configuration; each file over 32,000 characters is truncated. Read once per session; rule file changes apply to new sessions. In remote SSH mode both are read from the server: global rules in `~/.hulicode` under the server home, workspace rules at the remote workspace root.

### Customizing the Loading Convention

The project-rules loading convention is prompt fragment `15-project-rules.md`, overridable via `~/.hulicode/prompts.custom/15-project-rules.md`; see [Custom Prompts](/en/guide/custom-prompts).

