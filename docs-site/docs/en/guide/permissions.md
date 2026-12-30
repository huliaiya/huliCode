# Tool Authorization

Before the AI executes commands or writes files it needs your authorization. This page manages tool switches and saved authorization rules; entry: "Settings → Tool authorization".

Tool auto-approval and task authorization apply separately: even in AUTO mode, hard-to-undo or shared-state-affecting operations (force push, modifying remotes, sending messages, opening/merging PRs) still need your explicit confirmation for that operation. Current requirements, long-term memory and project rules must all respect platform permissions and safety boundaries.

## Where Rules Come From

When the AI requests a tool call in conversation, an authorization prompt appears with two choices:

- **Always allow**: remember an allow rule in the **current project**; matching calls auto-pass afterwards. Rules match precisely (e.g. `git pull`, `rm temp.log`). Commands containing pipes, redirection or command substitution cannot be remembered, only passed once — the prompt states which construct (e.g. "command substitution `$(...)`") prevents remembering.
- **Deny**: rejects only this once, creating no rule.

When denied by a permission rule, the notice the AI receives includes the **matched rule** and the blocked **specific fragment** (e.g. "Matched rule: Bash(git push); trigger fragment: git push origin main"), so it can switch to an allowed form instead of retrying the whole command.

The system also has a built-in allowlist: a few completely harmless, read-only commands that spawn no subprocesses (`ls`, `pwd`, `cat`, `grep`, `top`, `git status`, etc.) pass without prompting; sensitive paths, variable/brace expansion, or patch output (e.g. `git log -p`, `git stash show -p`) still prompt; flag combinations that read archives/hidden files such as `rg -z`, `ack -a/-u` and `grep -d recurse` likewise never auto-pass.

Exceptions: the `Shizuku` tool (operating the host Android system directly) is high-risk — it prompts in every mode, does not support "Always allow", and ignores the built-in allowlist; see [Shizuku Tool](/en/guide/shizuku). `Root` and `PhoneControl` are likewise high-risk: the former runs host commands as root, the latter controls the phone via accessibility; both need per-call confirmation and cannot be remembered. Credential writes (`manageCredentials`), MCP config add/import/update/remove/enable (`manageMcp`), and sensitive app-control writes (`appControl`: credentials, endpoints, plugins, sensitive setting keys, turning off screenshot blocking, etc.) confirm per call, cannot be remembered, and do not silently pass in AUTO; approval prompts show old/new values of sensitive changes (secrets masked). Ordinary settings, session rename/pin/mode/goal, disabling tools/skills, `androidCli` preview/search, and narrowing MCP tool surface or disabling a server pass directly in AUTO without prompting each time. Explicit `deny` rules run first in all modes (including AUTO). Dangerous programs (`curl`, `sudo`, `chmod`, `kill`, etc.), interpreters/wrappers (`python3`, `sh`, `xargs`, etc.) and subcommands like `git push` cannot be "Always allowed", and legacy remembered rules no longer pass them; bare dispatcher rules (e.g. `Bash(git)`) are likewise void. Read-only tools (`readFile`/`list`/`search`, etc.) pointing outside the workspace or at sensitive paths (e.g. `~/.ssh`, `.env`) need per-call confirmation and cannot be remembered. Browser tool read actions (reading text/HTML, listing tabs, etc.) pass directly; write actions (navigate, click, fill forms, run scripts, etc.) need confirmation, with script execution, form filling, dialog handling, click-to-submit, screenshots and opening local files confirming per call and unrememberable; subagent `task send` needs confirmation (no longer auto-approved), as do terminal `key`/`close` and remote-connection switching. Multi-action tools' "Always allow" is remembered per action, never across actions. `manageMcp` listing returns only redacted summaries, never echoing header or environment variable values.

## Authorization with Parallel Sessions

With multiple sessions (including subagents) working simultaneously, each session can suspend one authorization request without blocking others:

- The prompt top labels the **originating session title** (e.g. "Session 'Refactor login module'"), clearly identifying which session it belongs to.
- Prompts show in any session UI; after handling one it auto-advances to the next pending request.
- In the sidebar session list, sessions **waiting for authorization** have a **solid orange** indicator at the row's left (running is green pulsing). Spot suspended background sessions this way and tap in to handle them.

## Page Structure

Rules split into "Current project" and "Global" groups; tap titles to collapse. Each group header has a **+** on the right: tap to pick a tool from the bottom-sheet tool list, adding a **whole-tool deny** rule (shown as `tool name · whole tool · deny`). Denied tools no longer appear in the AI's tool list — the model cannot see or call them in any mode; swipe-delete the rule to lift the ban.

- Tools already added in this group, and tools globally denied in the project group, cannot be re-selected. Global deny applies to all projects; projects cannot override.
- Global rules export/import with the backup "Permission rules" item; project rules live in `<project root>/.hulicode/permissions.json` and back up with workspace files.
- A few base tools are absent from the addable list: `readFile` (reading truncated tool output), `planMode`, `goalStatus`, `messageParent` (channels for mode switching, goal loops and subagent reporting).

Each rule shows a verdict icon (check = allow, cross = deny), tool name, match scope and verdict, e.g. `git pull · allow`, `whole tool · allow`.

- Project rules have a plus icon on the right to **promote to global**, applying to all projects; after promotion it leaves this project's list.
- Swipe a rule row left for the red delete button.

## Disabling Safety Interception

The page top has a "Disable safety interception" switch, off by default.

- Off (default): AUTO is the highest permission level and command interception is entirely skipped — variable expansion (`${...}`), command substitution, subshells, redirection, heredoc script writing, ordinary pipes into interpreters (`echo '{}' | python3 -m json.tool`), and writing ordinary paths outside the workspace all pass directly. Only truly destructive operations prompt once for confirmation (not outright denial, unrememberable): deleting root/system-critical/workspace-root/home directories, formatting or partitioning, shutdown/restart, writing block devices directly, piping downloads/decoded content into shell (`curl … | sh`, including wrappers like `curl … | env sh` and direct download execution), redirecting straight into system config, `find . -type f -delete` wiping workspace files, `truncate`/`shred` on system files, write tools hitting system/credential paths, etc. `Shizuku`, `Root`, `PhoneControl` and credential/sensitive-config writes still confirm per call under AUTO; ordinary config operations pass directly. Strong confirmations (Shizuku/Root/credential/high-risk) carry no Allow button in the local approval notification — open the app to review the full details (Reject remains available); ordinary approvals can be allowed from the notification while unlocked only when the details fit fully, and overlong truncated details likewise remove the Allow button with an explicit truncation notice; the IM bridge and plugin review may only reject, never blindly approve.
- On: the switch actually takes effect — ordinary BUILD tool/command/file operations pass directly without per-call prompts, truly destructive operations prompt once (no longer outright denial); in AUTO, destructive confirmation and `Shizuku` / `Root` / `PhoneControl` host-control confirmation are also cancelled. Explicit `deny` rules, credential/sensitive-config strong confirmation (e.g. turning off screenshot blocking, changing proxy/provider endpoints and keys, installing plugins) and global-memory confirmation are unaffected; PLAN remains a hard block.

Turning the switch on pops a confirmation whose confirm button has a **5-second countdown**, unclickable until it ends, preventing accidental taps.

::: danger Enable only when truly needed
Once on, destructive commands like `rm` in AUTO mode do not even prompt. Turn it on only when you fully understand the risk and truly need it.
:::

## Destructive Command Elevation

In BUILD mode, catastrophic operations like `rm` deleting root, system-critical directories (`/etc`, `/usr`, etc.), workspace root or home are rejected outright by built-in protection. If the AI judges it truly necessary, it retries with `elevate: true` — then instead of outright rejection, a prompt asks your **one-time authorization** (titled "Destructive operation elevation confirmation"). In AUTO mode such operations prompt the same confirmation directly, without needing rejection-then-elevation first.

- The elevation parameter is for BUILD mode; AUTO prompts are the one-time confirmation for truly destructive operations plus per-call confirmation for high-risk/sensitive tools.
- Elevation applies to a single call only and creates no remembered rule ("Always allow" unavailable).
- PLAN mode remains a hard block, unaffected by elevation.

## About "Deny" Rules

Authorization prompts have no "Deny" option (denial affects only that once), so conversation itself never creates deny rules.

Below on the page is the "Tool management" group: built-in tools listed individually (name + description), all on by default, individually toggleable. Disabled tools are no longer offered to the AI; if the AI calls one it is explicitly told it is disabled in tool management; re-enabling restores it. The AI can also query and toggle tools via `appControl`'s `list_tools` / `set_tool_enabled`, manage skills via `list_skills` / `set_skill_enabled`, and read settings (including deep-thinking detection, auxiliary model, goal Pro mode, etc.) via `list_settings` / `get_setting` and modify them via `set_setting` (secret-type settings write-only, never echoed; the `list_settings` snapshot includes read-only status and alias keys, so its key count is not the writable count — see the [built-in app-control skill](/en/guide/skills#built-in-app-control-skill)).

Whole-tool deny rules are added via the **+** on the "Authorization rules" group header; patterned denies (e.g. `Bash(rm -rf /)`) for a project can be edited manually in `<project root>/.hulicode/permissions.json`, and the app auto-detects changes within seconds. Global rules and project trust records live in the app's host-private directory (never bound into the container, so container processes cannot rewrite them to grant themselves access) and are managed in settings only; copies left in the container directory by older versions are migrated on first launch and deleted.

Project-bundled `allow` rules are **untrusted and inactive by default** (a cloned repository cannot authorize for you); `deny` rules always apply. Review project rules on this page and tap "Trust" to trust the current project rule set; choosing "Always allow" in a prompt trusts only that approved rule, not other pre-set `allow` entries in the project file. Untrusted entries do not apply, and newly added `allow` entries in the authorization file need re-confirmation. A corrupted permission file denies tool execution (fail-closed); fix or delete the file to recover. The AI cannot modify authorization files via tools or commands (including path-deformation spellings).

Config file format:

```json
{
  "permissions": {
    "allow": ["Bash(git pull)", "writeFile"],
    "deny": ["Bash(rm -rf /)"]
  }
}
```

::: tip Global deny beats project allow
Rules in `deny` block same-named `allow` rules. For example, globally denying `Bash(rm -rf /)` means no project can pass that command. For extra safety backstop, add rules to global `deny`.
:::

## Strong confirmation for sensitive changes

Sensitive changes made through `appControl` (proxy/push endpoints, plugin sources, container profiles, provider endpoints and keys, installing/uninstalling/enabling plugins, enabling skills/tools, turning off approval notifications, enabling goal Pro mode, etc.) require strong confirmation: the approval dialog shows old vs. new values (secrets masked, webhook/plugin-source URLs reduced to host name, plugin installs previewed for permissions and origin first). Strong confirmations (likewise Shizuku/Root/credential/high-risk operations) carry no Allow button in the local approval notification — open the app to review the full details (Deny remains available); ordinary approvals with overlong truncated details likewise lose the Allow button with an explicit truncation notice; the message bridge and plugin review can only deny, never blind-approve. If detail loading fails the change is still treated as sensitive rather than downgraded. Read-only queries (settings snapshot, provider list, container profiles, permission rules) return redacted values without secrets, token-bearing URLs, or account plaintext.

> Project trust records (permissions and MCP) are now HMAC-signed: unsigned trust records from older versions (including ones migrated out of the container-bound directory) are void after upgrading, so affected project rules/MCP servers need one re-confirmation in settings; after that they work as before.

Entry: Settings, Permissions and Background, Tool Permissions.
