# Session Management

Entry: "Settings → Data & diagnostics → Session management". Because chat UI and terminal bind strongly to a single workspace while working, cross-workspace organization lives here.

## Viewing Local and Remote Sessions

All chat sessions and message records live in the phone's local database; even in local mode (or before connecting a remote SSH server) you can see here:

- **Current-environment workspaces**: workspaces under the current execution backend (local internal workspaces, external local directories, or connected remote SSH workspaces).
- **Remote / offline historical workspaces**: previously used remote server paths, local workspaces from before mode switches, or removed external directories.

The top filters by "All / Current environment / Remote/offline" and searches session titles, workspace paths and historical message content across all workspaces by keyword.

## Reading Session Content and Opening

- **Tap any session** for its detail page: full user messages, AI replies, expandable thinking and tool call records (read-only viewing and copying even if that remote workspace is currently offline), with rename, export or delete.
- If the session belongs to a **current-environment available workspace**, tap "Open in chat" to switch straight to that workspace and continue.

## Cross-workspace Moves and Batch Organization

Adjust which workspace sessions belong to:

- **Batch modify**: tap the multi-select button at the top right (or long-press a session and choose "Batch select"), check one or more sessions, then tap "Move" at the bottom to pick a target workspace, or "Batch delete" to clean many at once.
- **Single actions**: long-press any session for the action menu — "Move to workspace", pin, rename, export or delete; the session detail page can also move its workspace directly.

::: tip Notes
- Running sessions or those with queued unsent messages must stop before moving or deleting.
- Moving the currently viewed session to a current-environment workspace auto-follows the switch to the target workspace.
- Cross-environment moves (e.g. local session to an offline remote path) prompt for confirmation first; only the local record's workspace ownership changes, disk files do not move.
:::

## Moving Sessions Wholesale (Session Packages)

To move sessions to another device or container, use session packages under "Settings → Backup & restore": exports contain only chat sessions, messages and todos, imported into the target device's current workspace; re-importing a package exported from the same container auto-skips already-imported sessions. See [Backup and Restore](/en/guide/backup#sessions-only-export-session-packages).

## Deleting Sessions and Bound Artifacts

Files, scripts and the dedicated bound Git repository each session produced belong to that session. Deleting a session, the second-confirmation dialog lists the session name, bound repository path and repository file count/size, with "Also delete bound files and repository" checked by default:

- **Delete with it checked**: session, files/scripts newly registered by that session, and its dedicated repository delete together, irreversibly; pre-existing external or shared repositories are never deleted.
- **Uncheck**: only the session record deletes; files and repository remain on disk.
- "Cancel" deletes nothing. Deletion residue logs; clean manually via the paths the dialog indicates.
- Deleting a running session stops it first, then deletes (including subagents and deeper spawned sessions), never resurrecting from background writes after deletion; deletion via session management, workspace deletion or subagent tools behaves the same. Subagent session artifacts clean up with the parent likewise. Artifact paths get ownership validation; workspace roots and shared files are never mistakenly deleted; incompletely deleted artifacts keep their registration with residue logged, never falsely reporting success.
