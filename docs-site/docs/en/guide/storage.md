# Storage Space

"Settings → Storage" shows HuliCode's space usage on this device by category, with entry points to clean temporary data.

If you install an older version whose supported database version is lower than your existing database, the app shows a friendly blocking page and keeps the original database untouched — nothing is deleted or rebuilt; reinstalling a newer version restores access to your data. The same blocking applies if the pre-upgrade backup or snapshot fails: data stays untouched and you can retry after fixing the cause.

## Overview

The page top shows total app usage, a composition bar, and device free space. The bar's full width represents total app usage; colors match the dots beside categories below. A fixed "Clean selected" button with the selected data size sits at the page bottom, operable while scrolling the list.

Statistics walk directories file by file; containers and workspaces are usually slowest. So the page is not empty meanwhile, each category shows as soon as computed, uncomputed ones show "—", with a "Calculating…" hint at the top. Tap the refresh icon at the top right to recalculate.

## Usage Breakdown

| Category | Contents |
| --- | --- |
| Chat history | Database files: sessions, messages, tool results, call records, checkpoint index |
| Containers | Each container's root filesystem. Expand to see every container and the largest directories in the biggest container |
| Container image packages | Downloaded or imported image archives. Not required once the container is set up, but deleting prevents that container re-extracting |
| Workspaces | Project files in app-internal workspaces (including `.git`). Expand per project; subtitles mark chat attachments within |
| AI config & artifacts | Skills, memory, subagents, MCP config, prompts, docs, plus tool output archives and vision session cache |
| Checkpoints | Snapshots taken before AI file edits, for undo |
| Logs | App runtime logs and AI request logs |
| Cache | System cache directory, cleanable any time |
| Other data | Settings, background image, terminal fonts, SSH private keys, etc. |
| Update packages | Update APKs downloaded in-app. Expand to see each package's version, size and download time; delete individually or check to clean; old packages auto-clean after updates install |
| App package | The APK itself, not cleanable |

Categories with arrows beside the name expand on tap. "AI config & artifacts" expands only the cleanable tool output archives and vision session cache; non-cleanable skills, memory, prompts, etc. are not itemized but still count toward the category total. So expanded cleanable sub-items may sum to less than the category total.

::: tip What is not counted
External workspaces added via "Add external workspace" live in your device's shared storage, not app usage, and are not counted. Server files in remote SSH mode likewise.
:::

Chat history expansion lists the largest sessions. It estimates bytes from message bodies, smaller than the database file itself — the database also has index and page-alignment overhead. To shrink it, delete unneeded sessions from the session list; to clear only call records, reset at the top right of the "Token statistics" page.

Containers and workspaces cannot be deleted here; reset/delete containers on the "Containers & images" page and delete workspaces in the workspace switcher panel, avoiding accidental deletion of in-use environments. Deleting a workspace also deletes its chat history; whether external local workspaces delete chat history follows the Preferences switch.

## Releasable Space

Cleanup entries sit with the usage breakdown, not a separate group. The five cleanable items contain no chat history, code or config, but some cleaning affects reviewing or following up on history:

- **Cache files**: check the "Cache" category. Temporary files rebuild automatically afterwards (excluding update packages).
- **Update packages**: check the "Update packages" category to clear all at once, or expand and tap a package's delete icon for just one. Only update APKs in the app download directory are deleted, never your other files; re-download when needed.
- **Runtime logs**: check the "Logs" category. Includes app logs and AI request logs; new logs record normally after clearing; tapping the category still expands both log types' usage.
- **Tool output archives**: expand "AI config & artifacts" and check the item. Overlong AI tool output lands a full copy on disk. After clearing, output paths mentioned in history messages are no longer readable.
- **Vision session cache**: expand "AI config & artifacts" and check the item. This is follow-up history for vision; after clearing, old images cannot be followed up on. These two items show only when they occupy space.

Logs and cache are selected by default; tool output and vision cache are not. Checking updates the bottom button's selected total; collapsing categories does not deselect. Zero-usage items cannot be checked; with nothing cleanable selected the button is disabled.

Tapping "Clean selected" shows a confirmation listing targets, total size and each impact. Confirming cleans only those items; afterwards the page auto-recalculates and shows how much space was freed.

Cleanup scope is local app cache, logs and global-directory data; tool output and vision cache may come from multiple workspaces, not just the current one. Workspaces' own files, attachments, build caches and remote server data are never cleaned.

::: warning Cleaning cannot be undone
Deleted files cannot be recovered. Although these items contain no chat history, code or config, old tool output copies and vision session history cannot be restored by re-use.
:::

## When Usage Is Large

- **Containers several GB**: package manager caches in the container are usually the bulk (Gradle, npm, pip cache directories). Expand the containers category to see the largest directory, then clean in the terminal, e.g. `rm -rf ~/.gradle/caches`. Unused containers can be deleted on the "Containers & images" page.
- **Workspace large**: build artifacts like `node_modules`, `build`, `.gradle` dominate; deleting and rebuilding restores them.
- **Chat history large**: tool output in long sessions takes the most space; delete early unneeded sessions.
- **Image packages still around**: once the container is set up, delete the corresponding download files under "Containers & images → Download images".
