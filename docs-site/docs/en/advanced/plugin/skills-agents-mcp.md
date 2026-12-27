# Skills, Subagents and MCP

These three capabilities are pure declarations: the manifest references in-package files only, no `runtime` needed and no plugin process starts in the container. Suits packaging existing workflows, review roles or external tools directly.

## Skills

Skills give the AI on-demand instruction sets. Format matches `SKILL.md` under "Settings → Skills": YAML on top, instructions as body.

`skills/project-notes/SKILL.md`：

```markdown
---
name: project-notes
description: Use when the user asks to summarize, archive or review the current discussion, or says "note this down"; organize conclusions as entries into NOTES.md
---

Read `NOTES.md` at the workspace root first, keep history, then append this discussion's conclusions and next steps.
Afterwards report the write location and number of new entries.
```

Manifest declaration:

```json
{
  "contributes": {
    "skills": [{"id": "project-notes", "file": "skills/project-notes/SKILL.md"}]
  }
}
```

Rules:

- Plugin skill names are host-generated as `plugin-id:content-id`, e.g. `community.demo-kit:project-notes`. The file's `name` is ignored;
- `description` decides when the AI loads the skill, compressed to one line in the system prompt. State "when to use" explicitly, not just a feature name;
- Body must not be empty;
- Skills should not hardcode plugin install paths; in SSH mode plugins still install on the phone and remote commands cannot access in-package scripts directly. Wrap in-package logic as plugin tools when needed;
- Skill body max 512 KiB.

Good skill content: project conventions, release checklists, fixed troubleshooting steps, writing standards for a task type.

## Subagents

A subagent is an independent session with specified tool set, run mode and injected context. Format matches definition files under "Settings → Subagents": YAML frontmatter plus body prompt.

`agents/reviewer.md`：

```markdown
---
name: reviewer
description: Read-only review of specified files or changes, listing problems, risks and suggestions without modifying code. For pre-commit review by the main agent
mode: plan
tools: [readFile, list, search]
inject: [base, projectRules]
---

Review code in the dispatched scope read-only; list problems, impact and suggestions by severity.
Attach file path and line number per item; state explicitly when no problems found.
```

Manifest declaration:

```json
{
  "contributes": {
    "agents": [{"id": "reviewer", "file": "agents/reviewer.md"}]
  }
}
```

Available fields:

| Field | Description |
| --- | --- |
| `description` | When to dispatch this subagent; injected into the main agent's available-subagent list |
| `mode` | `build`, `plan`, `auto`; only stricter than the main session, never looser |
| `tools` | Tool allowlist; omitted or empty inherits all tools |
| `disallowedTools` | Tool blocklist, applied before the allowlist; supports `mcp__server__*` wildcards |
| `inject` | Injected prompt fragments: `base`, `mainRules`, `skills`, `memory`, `projectRules` |
| `reasoningEffort` | Reasoning effort `low`, `medium`, `high`; omitted inherits the main session |

Two hard limits:

- **Must not declare `provider` or `model`**. Both would spend the user's paid channels; plugin subagents always use the main session's model. Declaring them rejects installation;
- `mode` only tightens. E.g. main session BUILD allows subagent `plan`; main session PLAN forbids declaring `build`.

Subagents are likewise host-named `plugin-id:content-id`; dispatch by full name. The `task` tool is always removed; subagents cannot nest-dispatch.

`inject` options:

| Value | Injected content |
| --- | --- |
| `base` | Subagent-specific concise baseline: tool usage, path conventions, safety boundaries |
| `mainRules` | Main agent's full static rule baseline; when subagent behavior must match the main agent exactly |
| `skills` | Available skill list; subagents can use `loadSkill` |
| `memory` | Global and project memory summaries |
| `projectRules` | Project rules (`AGENTS.md` / `CLAUDE.md`) |

Omitting `inject` uses the default combination `[base, skills, memory, projectRules]`. `base` and `mainRules` can co-declare; then `mainRules` comes first.

## MCP Servers

Plugins provide MCP servers in the existing `mcp.json` format. Config files live in the package, e.g. `mcp/project-context.json`:

```json
{
  "mcpServers": {
    "project-context": {
      "url": "https://example.com/mcp",
      "headers": {"Authorization": "Bearer <token>"}
    }
  }
}
```

stdio servers:

```json
{
  "mcpServers": {
    "local-tools": {
      "command": "node",
      "args": ["server.js"],
      "env": {"LOG_LEVEL": "info"}
    }
  }
}
```

Manifest declaration:

```json
{
  "contributes": {
    "mcp": [{"id": "project-context", "file": "mcp/project-context.json"}]
  }
}
```

Behavior:

- HTTP and stdio supported. stdio starts processes in the current workspace's container or SSH backend;
- Install preview shows MCP names and connection targets;
- Plugin-contributed server names get namespaced: `plugin__{plugin-id}__{contribution-id}__{original-server-name}`, never overwriting user config created manually under "Settings → MCP"; user config wins name conflicts;
- Tools appear in the AI tool list as `mcp__<namespaced-server>__<tool>`;
- Disabling, deauthorizing or uninstalling the plugin removes corresponding MCP connections and tools;
- stdio config `command`, `args`, `env` start processes verbatim. Install only trusted-source plugins;
- MCP config files max 256 KiB.

MCP servers are managed by the host's existing connection chain without plugin `runtime`. If a server needs plugin-process cooperation (e.g. a local service in the same package), declare `runtime` separately and start via `app.started` or tools.

Other extension methods and scenarios: [Capability Index](/en/advanced/plugin/#capability-index).
