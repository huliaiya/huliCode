# File Browsing and Code Editing

Since 1.11.0, you can open the file tree in the chat sidebar and edit project files directly. Both local and remote SSH workspaces work.

## Browsing Files

1. Tap the top left to open the sidebar and switch to "Files". The current session's workspace is expanded by default; to find files outside the project, expand the container or server directories below.
2. Tap a directory to expand it, tap a text file to open the editor. Images open full-screen preview; APK, APKS and XAPK go to the system installer.
3. Locally expanded directories refresh as files change. If remote files or lists do not update promptly, tap the refresh button on the right of the workspace row.

You can also tap a `file-path:line` link in chat to open that file at that line. Files in the project, container and AI configuration all support this.

::: details Colors and long paths in the file tree
For very long file names, swipe the file tree horizontally to see them in full. Hidden files starting with `.` are lighter; files matched by the workspace root `.gitignore` are orange. Each workspace remembers its last expanded directories separately.

In local mode, reading/writing a symlink accesses its target; deleting, moving or renaming the link itself does not affect the target file.
:::

## Create, Rename, Delete

- Long-press the target directory, choose "New file" or "New folder", and enter a name. Enter only the entry's own name, no path; existing entries with the same name are not overwritten.
- Long-press a file or subdirectory to "Rename" or "Delete". To move to another directory, "Cut" first, then long-press the target directory and choose "Paste here". Choose "Copy" to keep the source.

::: danger Deletion and overwrite cannot be undone
Deletion in the file tree does not go to a trash bin and is not protected by checkpoints; deleting a folder deletes its contents too. When pasting over a same-named entry, verify the target before confirming overwrite.
:::

## Code Editor Page

1. Open a text file and edit. Switch file tabs at the top; tabs with a dot have unsaved changes. The bottom shortcut bar inserts common symbols, moves the cursor, or indents; groups, keys and order are adjustable in editor settings, and swiping the bar up expands all groups.
2. Tap Save and wait for "Saved" before closing. "Back to session" only hides the editor; return via "Editor" in the chat title-bar menu. Save drafts before exiting the app.

When editing Markdown, switch between source and preview in the top-right menu without losing unsaved content. Preview shows embedded HTML and relative-path images; network images need connectivity, links do not navigate, and LaTeX formulas should be viewed in source.

::: tip Entry point in the 1.14.0 release
In that version tapping a file opens a standalone full-screen editor. Save at the top right, back at the top left; the Markdown preview button is left of undo. Multi-file tabs and local language services were added after that version.
:::

### Code Completion and Language Services

Typing a name in code pops up completion candidates. Tap a candidate or press Enter to insert; tap elsewhere in the editor to dismiss.

::: details Language server installation and completion
Language servers are provided by plugins. In a local PRoot workspace, opening a file type declared by an enabled plugin lets the selected server provide completion, diagnostics and go-to-definition. When a plugin declares an install command, both plugin details and the editor status bar offer an "Install" button; tapping runs the install in the local container and retries automatically when done. Installing from plugin details runs as the plugin's own terminal task in the background; such tabs are hidden in the terminal by default and you can leave the page while waiting. Language-server candidates share the same completion popup as the built-in word list: semantic candidates come first and duplicates are removed; on server timeout, failure or no candidates it falls back to the word list. Trigger characters request immediately, ordinary identifier input is briefly throttled, and you can also request manually via "Trigger code completion" in the top-right menu.
:::

Once a language server is ready, the top-right menu shows "View symbol info" or "Go to definition" per its capabilities. After jumping across files, tap "Back to source" to return. If the bar below the tabs reports failure or pause, tap the status bar to retry.

::: warning Language servers come from plugins
Language servers can only be registered by plugins. First use pops up a chooser explaining: the server process can read the current workspace and receives the full text of the current file (including unsaved content); enable only if you trust the source. The choice is remembered per workspace/language; plugin upgrade, disable or uninstall requires re-confirmation.
:::

These language servers start only when editing files inside the current workspace on the local PRoot backend. Remote SSH workspaces do not start local language servers.

### Editor Settings

Tap the settings button at the top right to adjust font size, color scheme and code hints; changes apply immediately. Enable "Word wrap" to avoid horizontal scrolling of long lines. To disable only local language servers, turn off "Language service (LSP)" and keep ordinary completion.

The bottom shortcut bar supports multiple groups: in settings tap "Shortcut bar", switch with the group tabs at the top, and use the gear to create, rename or delete groups. The + at the top right adds a key to the current group, with title, shortcut action, inserted text and long-press action; drag the handle on a key's right to reorder, tap the key itself to edit or delete. Collapsed, the bar shows only the current group's first row; swipe up to expand group tabs and all keys, swipe the tab row down to collapse.

::: details Color schemes, syntax highlighting and reading aids
- The default scheme follows the app's light/dark mode; One Dark, Dracula, Monokai, etc. are also available. If the active theme pack ships an editor scheme, it takes precedence.
- Languages with syntax highlighting include Kotlin, Java, Python, JavaScript/JSX, TypeScript/TSX, JSON/JSONC, YAML, Shell, Go, Rust, C/C++, CSS, XML, HTML, Markdown, PHP and Lua. Other types can still be edited as plain text.
- Indent guides, wrap arrows and whitespace symbols can be toggled in settings. While editing, cursor line/column and file encoding show beside the tab bar.
:::

### Saving and Concurrency

In versions supporting save-conflict prompts, if a file was modified by the AI, terminal or another program after opening, saving pops up a diff dialog. Review the diff, then choose "Overwrite disk", "Discard my changes" or "Cancel".

The 1.14.0 release does not detect such conflicts on save. When you and the AI edit the same file, let one side finish and save, then open the latest content to continue.

To just re-read disk content, first decide how to handle unsaved changes, then close the tab and reopen. Tapping the same file in the tree only switches back to the current tab; it does not refresh the draft. Manually switching workspace also checks unsaved files.

The editor does not open files over 2 MB, nor edit binary files. Images, video, audio, and PDF open in a read-only preview inside the editor: images support pinch zoom and double-tap zoom (portrait photos follow EXIF orientation; GIF and animated WebP play as animation), video and audio play with scrubbing (audio focus is requested and playback pauses when interrupted), and PDF pages can be turned, zoomed, and retried after a render failure. Missing or wrong extensions are detected from the file header, and external open/share also uses the real content type. Media over 256 MB is not previewed; in remote SSH mode the file is downloaded to local cache first. Large GIFs and animated WebP are downsampled before playback (same pixel cap as still images) and fall back to a static first frame if decoding runs out of memory, instead of crashing the app. Temporary preview copies from remote/plugin sources are only cleaned up after verifying they belong to the app cache directory, so local originals are never deleted even inside a same-named folder; cache quota eviction never removes a file that is being previewed or was just shared.

## Where Workspace Files Live on the Phone

Local internal workspaces and AI configuration live in the app's private space. When they do not show in ordinary directory listings, access them via Android's system file picker:

1. Open the system file picker in your file manager. With MT Manager, tap "Add local storage" from the sidebar's top-right menu.
2. In the system picker's sidebar choose "HuliCode". To authorize a directory, enter it and tap "Use this folder".
3. Look in `projects/` for local internal projects, or `hulicode/` for skills, docs and other configuration. `hulicode/` corresponds to `~/.hulicode` in the local terminal.

Directories added via "Add external workspace" stay at their original phone path. Remote SSH workspace files are on the server, not in the phone's `projects/`.

::: details Other access methods
You can also run `cd ~/.hulicode` in the local terminal to view configuration, or ask the AI to open the files. Rooted devices can view `/data/data/com.hulicode/files/` directly (some systems use `/data/user/0/com.hulicode/files/`), where local projects are in `projects/`, configuration in `hulicode/`, and the container system in `rootfs/`. Debug builds use a separate `com.hulicode.debug` directory.
:::

## Entry and file operations

- Entry: the Files tab in the bottom bar, or the file tree in the chat sidebar; both share the same tree.
- Tap the current workspace name at the top right of the Files page to switch workspaces, create an internal workspace, or add an external workspace (local mode); the file tree refreshes to the new workspace after switching.
- Upload files/folders and add local folders are supported; editor tabs support close others/left/right/all, and unsaved drafts are restored.
- A multi-file upload containing duplicate names is rejected as a batch (no silent overwrite), and the tree refreshes after partial uploads; unreadable directories are marked as errors instead of looking empty.
