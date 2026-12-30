# Logs and Troubleshooting

When the app misbehaves, logs are the most direct clue. View them in-app under "Settings → Data & diagnostics → Logs".

## Viewing Logs In-app

It opens at today's log by default; the page offers:

- **Log level**: the top settings row shows the current level; tap to choose from the bottom panel (Verbose / Debug / Info / Warn / Error / None). Set `Debug` when hitting bugs, keep `Info` daily. Release builds default to `Info`, filtering debug noise.
- **Four log kinds**: switch at the bottom between App Logs / AI Requests / Crash Traces / Jank Logs. AI request summaries (time, provider, model, URL, success/failure) are **always recorded at every level** (including None); full request/response bodies and raw SSE are only recorded at Debug/Verbose, summary-only at Info and above. Jank logs automatically capture frames over 120ms (burst-sampled so monitoring itself does not steal frames) and main-thread blocks over 1.5s (with the main-thread stack at capture time), regardless of log level; sustained jank is throttled and merged with a suppressed count.
- **Export all**: the "Export All" button beside the filters packs app, AI request, crash, and jank logs into a redacted zip to share (chunked redaction; 20 MB total cap, 5 MB tail per file, jank/crash and newest files first, with an export note inside the zip); packing runs in the background, the button shows "Exporting…" and is disabled meanwhile, repeat taps say an export is in progress, and failures show the specific reason; the top-bar share menu can also share the current file.
- **Let the AI read logs**: ask the AI to use appControl `list_logs` to read tails of all four kinds (`source` = app/ai/crash/jank, `lines`, `file`, `query` keyword), redacted and bounded — handy for having the AI analyze crashes and jank directly.
- **Switch file**: tap the "Log file" row for a date list from the bottom, today selected by default.
- **Search and copy**: keyword filtering (applies ~250ms after you stop typing, so typing stays smooth); one-tap copy of current filtered results at the top right (very long results are truncated with a note; use Export All for the full logs).
- **Color levels**: Verbose gray, Debug blue, Info green, Warn orange, Error red.
- **Single-line copy**: tap any line to copy that full log entry (time, level, source); long-press for a menu to choose copy scope — this entry, this entry plus stack, or message content only.
- **Live scrolling**: on by default, auto-refreshing every 5 seconds following the latest; turning it off stops refresh and keeps your manual browsing position. "Load earlier" shows at most 5000 lines (200 AI requests) so scrolling stays smooth.

To avoid large-log jank, in-app shows only the last portion of the current file under filters; view the full file in the filesystem.

## Where Log Files Live

```
/storage/emulated/0/Android/data/com.hulicode/files/logs/        app logs and crash traces (crash-traces/)
/storage/emulated/0/Android/data/com.hulicode/files/ai-logs/     AI request logs (per session)
/storage/emulated/0/Android/data/com.hulicode/files/jank-logs/   jank logs (per day)
```

No root needed; open with the phone's built-in file manager.

Workspace project files and AI configuration live in the app's private directory, invisible to ordinary file managers; see [File Browsing and Code Editing](/en/guide/files#where-workspace-files-live-on-the-phone) for access.

## Filtering by MCP Name

For MCP connection problems, go to "Settings → MCP servers", edit a server and tap the log button at the top right; it jumps to the logs page auto-filtered by that server's name (filter badge at the page top, one-tap clear). The list page's top-right log button shows all logs.

## Crash Handling

On uncaught exceptions the app **does not crash-exit directly**; it shows a full-screen crash error page:

- The page shows version, device, time and full stack at crash.
- "Copy error info" copies the complete crash report (stack and log file path) to paste to developers, no need to inspect logs yourself.
- Choose "Restart app" back to the main UI, or "Exit app" to quit fully.

Crash logs also land in the `logs/` directory above.

If the app crashes while in the **background**, it will not pull you back to the error page: the report is saved and shown next time you open the app yourself.

Beyond uncaught exceptions, exits that never reach the error page — native crashes, ANR (not responding), system OOM kills, signal kills — are likewise auto-recorded to `logs/` on next app open, for diagnosing "crashed without an error page".

## Long Tasks Interrupted in Background

If long AI tasks (builds, deep code review) or time-consuming terminal commands get killed when backgrounded, enable **background keepalive** under "Settings → Permissions & background → Background running", plus **ignore battery optimization** and **autostart management** under "Settings → Permissions & background → App permissions"; see [Background Running](/en/guide/background-run) and [App Permissions](/en/guide/app-permissions).

If only the chat UI was recycled by the system while the process lives, AI tasks do not interrupt; reopening returns to the original session and reattaches to in-progress output.

## Log redaction and sharing

App logs and AI session logs are redacted before writing (Authorization, token/password/api-key pairs, URL credentials, cookies, common token prefixes, private-key blocks and oversized base64 media); the logcat mirror is redacted too. Sharing a single file or a zip from the log viewer redacts again in chunks (including older logs); native crash dumps are shared only as redacted parsed text, never as the raw binary.
