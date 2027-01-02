# Chat Interface Tour

Start from sending a task: pick the right workspace and model first, then watch what the AI does. While a task runs you can also add requirements or look at other sessions.

## Starting a Conversation

1. Tap the menu at the top left to open the sidebar and switch to your project under "Sessions". Tap the "+" next to a workspace to start a new session. For older versions see [Workspace management](#workspace-management).
2. Choose the model and [run mode](/en/guide/modes) below the input box. The title bar shows the current session name and model. To discuss a plan without changing code, switch to PLAN.
3. Type your task and send. If you are not sure how to start, try "Read the project README and tell me where to start it and run tests".

The title bar can create a new session and open [Git](/en/guide/git) or the [terminal](/en/guide/terminal); the menu also returns to open editors. To temporarily lock the screen against accidental touches, enable "Touch guard" in the menu; long-press the center button for 3 seconds to exit.

::: details Choosing a model and viewing connection status
The model panel expands, collapses and searches by vendor; the current model is highlighted. When choosing a model, use the `Image` and `Tools` tags to confirm image and tool-call support.

In remote SSH mode, connection status and the session's cumulative usage appear below the chat title bar, `↑` for input and `↓` for output. The "Browser" entry at the bottom of the sidebar is available since 1.12.0.
:::

### Referencing Files or Adding Attachments

- **Show the AI a project file**: type `@` in the input box and search by file name or path. Selecting inserts `@relative-path`; the AI reads it as needed.
- **Upload files or images**: tap the file or image button below the input box. The gallery supports multi-select; after upload a preview card appears, and before sending you can tap the thumbnail to check or remove the attachment. Sending images requires a model with image input; originals are capped at 40 MB, a downscaled copy goes to the model, and the original stays in the workspace.

If `@` cannot find a file, check that it is in the current workspace and not ignored by `.gitignore`. Local mode needs the container initialized first; remote mode needs `rg` installed on the server.

## Viewing Execution and Changes

- **Review the round** (since 1.13.0): tap the "Running" or "Completed" fold bar. After a task ends usually only the final answer remains; plain-text replies with no tools or thinking have no fold bar.
- **Inspect an operation**: tap "N tool calls", then an item to see the command and result. File changes show a line-numbered diff, which you can copy. When a background task or subagent finishes/fails, the tool card shows the result and the AI continues; subagent failures are handled by the main conversation, which decides whether to retry.
- **View thinking**: tap the thinking row. You can turn off "Auto-expand thinking" in [Preferences](/en/guide/general). Long content scrolls in its own area; long-press to select and copy. Code blocks in thinking, replies and compaction summaries are syntax-highlighted; dangerous commands such as `rm -rf`, `sudo`, `mkfs`, `dd`, `chmod 777`, `git reset --hard` are marked red, as are commands in tool instructions and authorization prompts.

If the AI asks a question above the input box, pick an option or fill in "Other", then tap "Confirm"; to explain further in chat, tap "Add details". With many questions, scroll inside the panel or tap the title to collapse it.

::: details Copying messages, rollback and long replies
Next to messages you sent you can copy, roll back, or open more actions. If you dislike a change, go back via [Checkpoints and Undo](/en/guide/checkpoint). AI reply actions only appear under the last reply of the latest normally-finished round.

Tool and thinking cards can be expanded or collapsed any time; manual choices are kept. When thinking or a reply gets very long, streaming refresh automatically slows its cadence to keep the input box and keyboard smooth; nothing is lost and the full text shows when it finishes.

**Browsing history**: a long conversation opens with the latest 100 messages; keep scrolling up and reaching the top automatically loads earlier records (up to 900 messages loaded at once; for even longer sessions, combine with the right-edge message navigator). Already-loaded ranges are not reset when you send a new message, and load-more requests queue and retry instead of getting stuck at the top. If reading history transiently fails, the messages already on screen stay visible and scrolling up retries instead of blanking the whole history. After focus jitter such as an SSH reconnect or container restart, returning to the same workspace restores the session you were in instead of landing in a new empty one; editing SSH connection parameters or container profiles no longer makes old sessions vanish from the list (they are migrated to the current environment automatically); if an update ever leaves only a new session in the list, older SSH sessions are recovered automatically by their original profile and workspace path when you enter the workspace. If collapsed content does not fill a screen, pages auto-load until it scrolls. Scrolling up during streaming never yanks you back to the bottom; follow resumes only once you return to the very bottom (same in group chat). In the left session drawer, opening the keyboard for search no longer lifts the bottom "AI Group Chat / Browser / Settings" menu — it stays fixed at the screen bottom and the list height is unchanged.
:::

### Usage and Duration Under Replies

`↑` and `↓` are the round's total input and output tokens. The clock shows how long from sending to the end of the round, including waiting for authorization and tool execution.

**Cache hit rate and round duration are recorded since 1.11.0**; old messages may lack them. Cache hit rate is the share of input reusing the server-side cache; it is hidden when there is no hit or the vendor returns no data. Output rate (t/s) is the app's estimate of model output speed, hidden when timing is incomplete. For cumulative usage or cost, open [Token Statistics](/en/guide/token-stats).

## Message Queue

While the AI is running, type a new message and tap send. The default is **queue**: the message enters the queue and sends in order when the current round ends; the queue above the input box can be drag-reordered, edited, or removed. If you switch "Send while running" to **insert into conversation** in [Preferences](/en/guide/general#sending-text-while-running), sent messages are **inserted directly** into the current round as plain user bubbles: during model generation the ongoing generation is interrupted immediately (output produced so far is kept) and the model is re-queried right away with your message, taking a fast path that reuses the previous request's context accounting and skips repeated prompt refresh and compaction checks; during the tool phase (permission prompts and tool execution, including MCP, file writes, commands and subagents) **tool calls are not interrupted** — the batch runs to completion with real results, and your message enters the context at the very next model request so the AI adjusts its next steps; the round is not restarted and the message is never dropped. Inserting after a reply has finished generating (while it is being saved or tools are about to run) never wipes the finished reply or its tool calls; the message enters the context at the next model request. A generation-phase re-query still waits for the model's first byte, which on very large contexts depends on upstream prompt-cache hits. If the request fails after an inserted message was injected, that batch is put back and resent once when the round ends, instead of leaving an unanswered bubble. Queued messages are capped per session, and exceeding the cap is reported explicitly rather than silently dropped.

- To add a requirement urgently, tap the lightning button next to the message, "Insert to AI now". If the AI is calling tools, the message enters the context at the current round's next step; even if it is already streaming the final reply, the turn continues once more to read and answer it.
- To skip the current reply, clear the input box and tap "Stop". Queued messages still send next. Tapping Stop while a run is active (including pausing a goal or cancelling compaction) only cancels the current round and settles what was generated; repeated taps or a concurrent plugin stop neither double-settle nor crash, and queued messages still continue afterwards. Stopping mid-tool-call or mid-stream likewise only cancels the current round without crashing.

If an inserted message is flushed right as a run ends while the workspace/backend context is temporarily unavailable, it is kept and retried on the next send or run end instead of retrying in a tight loop that could freeze or crash the app. After pausing/stopping a round you can immediately tap the input box to bring up the keyboard and keep drafting without crashing; bottom-pinning calibration pauses briefly during the keyboard animation and resumes once the keyboard settles. The queue does not survive switching execution environment or the app process being killed. Unsent drafts are saved per session; long drafts can be edited via the expand button at the top right of the input box.

## Workspace Management

The workspace decides where the AI reads/writes files and runs commands. In the sidebar "Sessions" tab, tap the "+" next to the search box and choose by project location:

- **Project directory already on the phone**: tap "Add external workspace" and pick from internal storage or SD card. The AI modifies the real files in that directory directly.
- **New project on the phone**: tap "New internal workspace"; the app creates an independent directory in its own space.
- **Develop on a remote server**: after connecting [remote SSH](/en/guide/remote-ssh), create the project directory on the server via "New workspace".

Opening any session in the target workspace switches to it; merely expanding a group does not switch. The sidebar "Files" then shows that workspace. Switching workspaces within the same container or SSH connection does not interrupt AI tasks or terminals already running in other projects. Each session runs commands in its own bound workspace/repository, not in whichever workspace is in the foreground; Bash, code search, and Android CLI only run inside the session's bound workspace, and a session without a bound workspace gets an error instead of falling back to another foreground repository, and background terminal tabs are visible only to the session that created them. Two sessions running concurrently in the same repository still share the same files and Git state, so uncommitted changes are visible to both; avoid having two sessions edit the same files at once.

Long-press a workspace name to drag-reorder groups. Tap "⋯" on a group header to rename or delete the workspace; renaming only changes the display name, not the directory.

::: tip Entry point in 1.12.0–1.14.0 release builds
Tap the button below the chat input showing the current workspace name to switch or manage workspaces in the popup panel. In those versions switching workspace may stop running sessions and terminals; read the confirmation prompt first.
:::

::: warning Read the confirmation before deleting a workspace
Deleting an internal or remote workspace also deletes its project directory. Removing an external workspace only unlinks it, keeping the directory; whether chat history is deleted too is decided in [Preferences](/en/guide/general).
:::

### Finding Previous Conversations

Type keywords from the body in the sidebar search box and tap a result to jump to that message; search excludes tool output. Swipe a session left to pin/unpin or delete it (deletion still asks for confirmation); the chat picker list under the bottom "Chat" tab supports the same swipe-to-pin/unpin and swipe-to-delete, sharing pin state with the sidebar; long-press a session to rename, export, or enter batch selection (select all and batch delete). If a session row shows a subagent count, tap the arrow to expand (since 1.11.0). For organizing sessions across workspaces, see [Session Management](/en/guide/session-management).

Sidebar sessions are grouped by Pinned, Today, Yesterday, Last 7 days, Last 30 days and earlier (by month); only Pinned and Today expand by default. Adjust the default expanded groups in [Preferences](/en/guide/general) under "Sidebar default expanded groups"; tapping a group title still expands/collapses temporarily.

While either the left session drawer or the right-side project tools drawer is open, pressing Back closes the drawer first and stays in the conversation; press Back again to leave. Leaving the chat page also closes drawers automatically, so they never stay overlaid on the conversation list or other pages.

### Right-side Message Navigator

Since 1.14.0, after sending at least three messages you can jump with the bars at the right edge of chat: short-tap to jump to that user message; long-press and slide to preview earlier or later messages, release to jump — no need to scroll through full history.

## Slash Commands

Type `/` in the input box, pick a command and send. Enabled [skills](/en/guide/skills) also appear in the menu.

After sending a selected skill, a capsule tag for it shows on the message; the skill body no longer appears in full in the bubble but is injected as the skill part of this round's context. Tap the capsule to view the skill description (skills without a description say so); tap the "×" on the capsule to remove it so later conversation no longer carries it. Re-selecting an enabled skill is only a reminder and does not inject twice.

- `/init`: generate or update [project rules](/en/guide/memory) from the current project. You can add a focus, e.g. `/init focus on testing and release flow`.
- `/compress`: manually compress the current conversation context.
- `/usage`: view global usage and estimated cost.
- `/goal`: set or manage the [session goal](/en/guide/goal).

## Context Usage and Compaction

The ring around the send button shows how much of the model's input space the current conversation occupies, not cumulative usage. Context composition (System / Skills / Conversation token counts and shares) and remote load live in an edge arrow widget: collapsed by default so it takes no chat space, tap the arrow to expand, drag it anywhere and it snaps to the nearest edge and remembers its position, and it does not show while the app is in the background. When space runs low, earlier conversation is condensed into a summary and recent messages are kept; the auto-compaction threshold can be changed in [Preferences](/en/guide/general).

Switching to a model with a smaller context window auto-compacts before sending; no manual cleanup needed. Summaries keep, in a fixed structure, the current goal, verified results, key decisions, file paths and errors, unfinished items and next steps. If the compaction model call fails, history is very long, or the current model's window is tiny, it falls back to a local extractive summary (marked "local fallback summary" at the start; details may be less complete than a model summary). The local summary prioritizes recent requirements and todos so the conversation can continue. The progress bar shows no percentage before the first chunk finishes or during local fallback, only the in-progress state, material token count and fallback reason, so it never sits at 0%. A local fallback summary is not written into history: the original messages stay intact, and the summary states how many early messages it covers (user/assistant/tool counts), prioritizing the earliest goal, recent requirements, unfinished items and key files so it can be checked against the searchable originals. Repeated summary failures back off per session: the previous uncommitted summary plus the retained tail is reused (not only during cooldown; it updates only when the retained tail grows to the trigger line) (estimated as summary plus tail, without re-running the local fallback or showing compaction progress every turn); it retries the model summary automatically after cooldown or when history has grown substantially, and manual `/compress` is never limited by backoff, a model summary that succeeds but cannot be committed to history (or has no persistence anchor) also counts as a failure for backoff, so the next turn does not re-summarize the same history and bill again; a compaction failure never makes SSH or local session history disappear. When fixed overhead such as the system prompt and tool definitions already fills the window and there is little conversation to compress, auto-compaction skips the no-benefit summary instead of repeatedly reporting "compaction failed" — disable some tools/MCP servers or switch to a larger-window model in that case. Manual `/compress` uses the same accounting as auto-compaction, counting the system prompt and tool definitions as fixed overhead (subagent sessions use their own definition and tool set); messages inserted while a summary is being generated no longer waste it — the summary still commits and the new messages stay after the retained tail. Summary material keeps image placeholders, reasoning excerpts and fuller tool results, and tool arguments in local fallback summaries are redacted first. When a long history needs chunked summarization, chunk size scales with the model window instead of using fixed small chunks; chunks are summarized in parallel with bounded concurrency and then merged into one handoff summary, rather than serially rewriting the full summary per chunk, and summary requests disable deep thinking. Model summaries have an overall deadline and fall back locally instead of blocking for a long time. If a compaction result is not shorter, the summary and retained tail are shrunk further instead of failing as no-benefit. The retained recent tail is one eighth of the window capped at 32k tokens and the summary is capped at about 8k tokens (the previous-summary carry-in cap is raised likewise, and an over-budget chunk merge trims partials and retries instead of discarding all chunk work), a coverage check appends any key paths from the material that the summary missed as verbatim anchors, and the summary structure also keeps verbatim user-requirement anchors and superseded decisions, so on a large-window model (such as 1M) the compacted total is roughly fixed overhead plus 40k instead of retaining well over 100k tokens of recent originals. Already-compacted originals also remain searchable and reachable from the right-hand navigation anchors.

Requests also have a byte-size cap: historical image base64 and thinking-signature snapshots are not counted in token estimates, so the body can still exceed the cap after compaction has brought tokens down. Before sending, the app re-estimates the body size in bytes and automatically slims the outgoing copy (oldest images first, keeping the newest, then old tool outputs; with very many messages it tightens per-message caps further and omits the oldest messages) without changing session history; gateway-recovery resends are re-checked for vision stripping and body bytes too. If the local guard still rejects it, it retries with progressively tighter slimming instead of failing with "request exceeds 16 MiB"; if the system prompt and tool definitions alone irreducibly exceed the cap, it fails directly instead of burning retries. If context overflow hits after partial output, the partial reply is kept and the run resumes from the break point after compaction.

A relay deployment's per-request cap can be smaller than the model metadata window (for example, only 100k prompt tokens accepted): once an upstream error states the limit, it is remembered per channel and model (in-process, not persisted), later pre-send budgets and manual `/compress` are capped by the real limit, and over-limit recovery tightens the compaction target each round and resends automatically instead of showing a 400 right after compaction completes. An upstream 400 such as "input exceeds the context window of this model" also triggers tiered slimming/compaction resends automatically (counted against your retry setting; 0 disables auto-resend), inferring and learning the limit from the failed input size when the error states no number. Learned limits expire, and a successful request measured above the learned limit revokes it immediately, so a mislearned small limit never pins the budget down permanently. If it still reports over-limit after compaction, the system prompt and tool definitions themselves probably exceed that model's window: switch to a model with a larger window, or disable unused tools and MCP servers to free space; also verify the context window in the [model configuration](/en/guide/providers#model-management); relay model names with a short channel prefix are stripped automatically to match the real window — if it is still wrong, set the window manually.

## Viewing Images and Files

Tap an image or attachment thumbnail in chat for full-screen view. Pinch to zoom, or double-tap to toggle between original and enlarged; GIFs preview only the first frame. Tapping other file names opens them with the corresponding app; opening an APK may require granting install permission first.

Files the AI sends appear separately at the step that sent them and stay visible after tools fold. If a file was moved or deleted, ask the AI to resend from the new location.

When a turn finishes, the final reply also lists **files changed this turn** automatically (files the AI created or edited successfully with file tools, deduplicated, one per row, and kept in history). Tap a row to open it in the app: code/text in the built-in editor, images full-screen, binaries in another app; the row-end buttons open it in another app or share it. Long lists fold to the first 8 with a "show more" row. Files written via shell commands are not in the automatic list; the AI lists those as clickable links in its summary or sends the file directly.

::: details Send count and size limits
At most 10 files at once, each 100 MB by default. If any file is missing or over the limit, the whole batch is not sent. Since 1.12.0, adjust the per-file size limit in "Preferences → Tools".

When you do not need to resend a file already in the project, open it via the [file tree or code links](/en/guide/files).
:::

## Per-session Repositories

In newer versions, each new local session gets its own repository directory under `.hulicode-session-repos/<session ID>` in its workspace; AI file tools, command execution and the Git page all follow that session repository. Deleting a session also deletes its dedicated repository; deletion requires a second confirmation and explicitly warns that repository files will be deleted too. Old sessions keep using the shared workspace root and are not split automatically.

## Attachments and reasoning effort

- The attachment sheet offers Files, Photos, Video and Camera.
- The lightning button in chat adjusts reasoning effort (see Providers).
- Entry: tap Chat in the bottom bar first; the sidebar opens inside the chat page.

- When the retained tail is slimmed, compaction commits by marking only the head originals while the retained tail stays intact, instead of re-summarizing every turn; with no new material or a local fallback it stays in memory and originals are not marked away. 504 recovery summarizes the unslimmed history, and the inserted-message fast-path size anchor is also computed from the unslimmed history, so it never skips compaction and resends the full body into another 504; switching workspaces restores the previous session.

Tap the fox floating window to expand every enabled info line (context breakdown, SSH connection, remote load); it also expands in the background (the edge arrow widget stays foreground-only). Overflow-400 recovery and outer compaction retries share one retry budget (0 disables auto-resend); learned context limits expire and are revoked on successful over-limit calls.

## Context and model parameter tuning

- Repetition penalties (frequency/presence) are no longer sent by default, so repeated identifiers and paths in code are not suppressed; they are only applied temporarily on loop retries. Existing default values are migrated off, manual values are kept.
- New sessions default to high reasoning effort; the medium thinking budget for budget-based models is raised to 8192.
- Per-request output is capped at 32768 tokens (256 for titles, 1024 for commit messages) instead of sending the model's full output capacity.
- Inline tool results are capped at 12k characters with the full text saved to disk for on-demand reading; auto-compaction defaults to 85%, and pre-send slimming/forced compaction is ratio-based only, so it does not compact before the context is near full, previous summaries are kept in full, and the first user goal is preserved verbatim.

## Rewind and stop

- After sending you can rewind and restore code, conversation, or both; a single file that fails to restore is skipped and reported without aborting the whole rollback.
- Stopping manually cancels agents and tools one by one; cancellation never enters gateway recovery resend, and queued messages continue afterwards.

When compaction fails over to the local fallback or emergency path, plan anchors (unfinished items and next steps, including the previous summary's plan sections, checklists and numbered steps) are extracted deterministically, placed first in the summary with priority budget, and any plan lines a model summary dropped are restored by the coverage check; that summary is likewise saved into memory management, so the AI does not have to guess progress from disk state alone after compaction. After every successful compaction the structured summary is automatically saved into memory management (on by default; toggle "Save compaction summary to memory" in Preferences): isolated per session (`compaction-<session>`), identical content is not rewritten, and the latest cumulative summary replaces the old one. It appears in the memory list from the next turn and the AI can read details back with the memory tool, reducing post-compaction amnesia; the compaction summary also ends with a memory list and read-back guidance, so if the AI forgets what it was doing mid-task it can list/read memories itself, and save/edit memories itself when plans or progress change. Memory file reading does not depend on hidden APIs: existing memories (global and per-session) that some devices misreported as unreadable can be read and edited directly after upgrading, with no need to delete and recreate them.
