# Tool Catalog

The AI reads/writes files, executes commands and operates the device through tools. This page lists all built-in tools; for authorization rules see [Tool Authorization](/en/guide/permissions), and per-tool switches under its "Tool management" (all on by default). Plugin and MCP tools: see [Plugins](/en/guide/plugins) and [MCP Servers](/en/guide/mcp).

## Files and Code

| Tool | Purpose |
| --- | --- |
| `readFile` | Read file content (also reads truncated tool output) |
| `writeFile` | Create or write whole files |
| `editFile` | Local replacement edits by original text |
| `list` | List directories, view the file tree |
| `search` | Search code by keyword/regex (ripgrep) |
| `sendFile` | Send workspace files to chat (per-file default cap 100 MB, adjustable) |
| `viewImage` | Vision: analyze images (max 5 at once; see [Default Models](/en/guide/default-models)) |
| `generateImage` | Generate images with the image model |

Read-only tools pointing outside the workspace or at sensitive paths (e.g. `~/.ssh`, `.env`) confirm per call and cannot be remembered.

## Execution and Terminal

| Tool | Purpose |
| --- | --- |
| `Bash` | Short one-off commands, results returned on completion |
| `terminal` | Long-running/resident/interactive tasks, multi-tab, completion notifications available (see [Terminal](/en/guide/terminal)) |
| `remoteConnection` | Manage remote SSH connections |
| `androidCli` | Google Android CLI: render Compose Previews to PNG for visual checks, manage official skills, analyze APKs, search official docs (see [Build Android apps](/en/advanced/build-android-app#render-compose-previews-with-android-cli)) |

## Web and Browser

| Tool | Purpose |
| --- | --- |
| `websearch` | Web search |
| `webfetch` | Fetch page body text |
| `browser` | Built-in browser: open, click, fill forms, screenshot, run scripts (see [Built-in Browser](/en/guide/browser)). Read actions pass directly; write actions need confirmation |

## Task Orchestration

| Tool | Purpose |
| --- | --- |
| `todo` | Maintain the task list |
| `askUserQuestion` | Ask you a question and wait for selection/input |
| `planMode` | Request entering/exiting PLAN mode |
| `goalStatus` | Report [session goal](/en/guide/goal) achieved/blocked status |
| `task` | Dispatch and message [subagents](/en/guide/subagent) |
| `messageParent` | Subagent reporting to the main session |
| `loadSkill` | Load [skills](/en/guide/skills) on demand |
| `memory` | Read/write [automatic memory](/en/guide/memory) |

## Configuration and Bridge

| Tool | Purpose |
| --- | --- |
| `manageMcp` | Configure MCP servers on your behalf (writes confirm per call; see [MCP](/en/guide/mcp)) |
| `manageCredentials` | Request/manage [credentials](/en/guide/credentials) (per-call confirmation; AI never sees plaintext) |
| `appControl` | App control: read/write HuliCode settings, toggle tools/skills, enable/disable plugins and vendors (see [Built-in App Control Skill](/en/guide/skills#built-in-app-control-skill)) |
| `ImBridgeStatus` / `ImBridgeSend` | Query [message bridge](/en/guide/im-bridge) status; push to bound peers |

## Device Control (high-risk, per-call confirmation)

| Tool | Purpose |
| --- | --- |
| `PhoneControl` | Accessibility phone control: read UI structure, tap/swipe/type (see [App Permissions](/en/guide/app-permissions#accessibility-service)) |
| `Shizuku` | Execute system commands via Shizuku (see [Shizuku Tool](/en/guide/shizuku)) |
| `Root` | Execute host commands as root (rooted devices) |

All three prompt per call in every mode (including AUTO) and cannot be "Always allowed".

## Slash Commands (not tools)

The input `/` menu also has `/init`, `/compress`, `/usage`, `/goal` and enabled skills; see [Chat Interface Tour](/en/guide/chat#slash-commands).
