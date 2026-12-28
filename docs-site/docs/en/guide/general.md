# Preferences

Open "Settings → General → Preferences". Changes save automatically, no restart needed. Find the switch for the problem you hit.

## Continue the Last Conversation on App Open

Find "Session on startup" and change the default "New session" to "Open most recent session". Afterwards, opening the app or switching workspace enters that workspace's most recently updated session — not necessarily the pinned one.

Removing an external workspace keeps chat history by default. To clean it up too, enable "Delete external workspace chat history". This switch does not affect internal or remote workspaces; deleting those deletes both directory and sessions.

## Which Mode New Sessions Use

New sessions start in BUILD by default. To always discuss in PLAN first, or run straight through in AUTO after confirming scope, fix it under "Default mode for new sessions"; new sessions then start in that mode. "Remember last choice" follows the BUILD or AUTO you last switched to manually below the input box; PLAN applies only to that session and does not carry to the next. See [Run Modes](/en/guide/modes) for the differences.

This affects only sessions you create yourself: existing sessions keep their mode, and plugin-created sessions still start in BUILD.

## Adjusting Input and Replies

- **Super Island & fox floating window**: the entry is "Settings → General → Super Island" (its own entry in the General group, not on this page). The super island is on by default and only calls the phone's built-in system island to show thinking, file reads/writes/edits, search, commands, subagents, MCP and plugin tools, compaction, approval and more; only Xiaomi focus notifications, vivo/iQOO Atomic Island and OPPO/OnePlus Fluid Cloud are adapted, other brands can use the fox floating window. Per-brand permission guides, whitelist limits, every fox option and what the AI can change: see [Super Island & Fox Floating Window](/en/guide/super-island).
- **Send on Enter**: enable "Enter key sends message". If you often type multi-line content, keep the default off so Enter stays newline.
- **Expand only while thinking**: enable both "Auto-expand thinking" and "Auto-collapse when thinking done". Thinking cards collapse when body output starts; for tool-only messages they collapse at message finalization, without waiting for the whole round. Manually expanded/collapsed cards keep your choice.
- **Easier reply browsing**: turn off "Auto-expand thinking" and tap thinking rows when you want to see them. Copying a reply copies body only; to copy thinking, expand and long-press to select.
- **Settings search**: the settings home top search box searches section names and common options (e.g. "send while running", "push", "proxy", "container", "InstaBox"); tapping a result jumps to that settings page. See also "Settings Search" below.

## Adjusting Model Lists and Context

- **Keep manually added models**: turn off "Auto-remove invalid models after fetching". On by default, after a successful non-empty fetch, models absent from the results are removed, including manually added ones. Failed fetches or empty lists never clear existing models.
- **Adjust auto-compaction timing**: "Auto-compact threshold" defaults to 85%, integer 1–100. Lower compacts earlier; higher later. Even at 100% it cannot exceed the model's input limit.
- **View compaction progress**: when context compaction starts, a status bar appears in chat showing the current stage (preparing / chunk summarizing / merging / local fallback / done) and overall percentage (chunk summarizing max 95%, merging 97%, 100% only at done), processed chunks and tokens, live elapsed and estimated remaining time, and current/average speed. Before the first chunk summary returns there is no real percentage; the bar scrolls indeterminately with the timer running, never frozen at 0%. Tap the bar to expand per-chunk status, token counts and durations, current model and vendor; "Cancel compaction" on the bar keeps the original context unchanged. After compaction the bar collapses to a one-line summary (e.g. "Context compacted: 128k -> 32k tokens, 45s"); tap to expand details. If no actual compaction happened this round, the bar withdraws automatically.
- **Limit per-round iterations**: "Max iterations per round" caps model calls in one conversation (including auto-continuation), default 300, adjustable 10–2000. At the cap it first wraps up produced content, then prompts you to keep messaging or compact context and retry.
- **Sidebar default expanded groups**: set Pinned, Today, Yesterday, Last 7 days, Last 30 days and earlier (by month) default expansion individually. Only "Pinned" and "Today" expand by default; tapping group titles still expands/collapses temporarily.

## Replies Taking Too Long or Disconnecting Midway

In the "Network" group, adjust timeouts by where it sticks. Both in seconds, both default 300; `0` means no limit.

- **Reply never starts**: consider raising "First-token timeout". It bounds waiting for the first valid content of a request, suiting slow-starting or long-thinking models.
- **Reply started, then stalls long**: consider raising "Chunk interval timeout". It bounds waiting between streamed output segments.
- **Too many retries after failure**: lower "Retry count", default 6 excluding the first request; `0` means no retry, and any value you enter is the actual maximum (including 502/504 gateway errors — no separate cap; with large context the app slim-retries in stages first, then continues with the remaining count, see [Common Error Messages](/en/guide/error-codes)). Except cancellation, context over-limit, thinking signature errors, local request/response size protection, safety interceptions, interruptions after output has started, and deterministic errors such as 401/404/wrong parameters (multi-key switches first, single key fails fast), in-conversation error codes auto-retry per this count and backoff; balance/quota, 429 rate limits and plain 403s (multi-key switches first; once keys are exhausted or with a single key, backoff like a 429) back off the same way, and key-switch resends also back off and count toward the total. Key switching is managed by the vendor's [multi-key settings](/en/guide/providers).
- **Poor network, retries too dense, risking rate limits or bans**: raise "Retry base delay" and "Retry max delay". Each retry wait doubles from the base delay, capped at the max; defaults 1s and 10s, i.e. 1 → 2 → 4 → 8 → 10 → 10 seconds. Both in seconds; `0` means no wait. When the vendor explicitly requires a wait (`Retry-After`), that is honored up to the larger of "max delay" and 60 seconds.

For repeated identical errors, check [Common Error Messages](/en/guide/error-codes) first instead of endlessly lengthening timeouts.

## GitHub Downloads Slow or Timing Out

GitHub acceleration mirrors moved to the [Network Proxy](/en/guide/proxy#github-download-acceleration-mirrors) page: auto speed-test picks the fastest free node by default; custom mirrors or direct GitHub are also available.

## Receiving Larger Files

Since 1.12.0, when AI-sent files exceed the cap, raise the `sendFile` per-file limit in the "Tools" group. Default 100 MB, integer greater than 0. Large files use more phone storage; adjust as needed.

## Sending Text While Running

Under "Settings → General → Preferences → Input", set how text sent while the AI runs is handled:

- **Queue** (default): messages queue and send automatically after the current task ends.
- **Insert into conversation**: immediately interrupts the current generation and supplements the running AI; inserting during a tool run does not interrupt the tool — the AI reads the message right after the batch finishes and adjusts the current task (output so far is kept).

While the AI runs you can still pick image/video/file attachments and adjust model and reasoning effort; the workspace icon in the input toolbar quickly switches workspace, adds an external workspace, or creates an internal one.

## Deep Thinking Settings and Anti-loop

If model thinking falls into a repetition loop, HuliCode handles it in three layers — source prevention, streaming early detection, hard interrupt:

- **Pre-generation prevention**: the system prompt requires concise thinking without repeating what was said; vendors supporting repetition-penalty parameters (OpenAI-compatible Chat Completions and Gemini) carry `frequency_penalty=0.3` / `presence_penalty=0.2` by default (Anthropic and Responses API do not support them and do not send).
- **Streaming early detection**: thinking and body each get incremental repetition detection; default rules: the same long sentence repeated 6 times within a sliding window of the latest 1200 characters; 3 consecutive longer incremental blocks with normalized similarity ≥ 0.96; the same long phrase appearing periodically 8+ times. Naturally repetitive content — code blocks, lists, tables, logs, file paths, identifiers — does not participate in natural-language repetition judgment; upstream cumulative-snapshot thinking resends are first converted to increments so resends are not misjudged as repetition. Thresholds are deliberately relaxed; occasional repeated sentences in normal conversation never interrupt.
- **No-progress watchdog**: thinking keeps outputting but 90 seconds without tool calls, body text or information growth warns; 180 seconds auto-interrupts.
- **Hard-cap backstop**: max thinking duration per round defaults by reasoning tier (lowest tier 2 minutes, highest 10 minutes, adjustable larger in settings, absolute cap 30 minutes); thinking token cap defaults to the smaller of output window and half the context, absolute cap 65536.
- **Auxiliary model judging**: detection method options "Local rules only / Local suspicion + auxiliary model confirmation (default) / Auxiliary model only". With an auxiliary model, local suspicion first sends the recent snippet to the chosen auxiliary model (picked from vendors' added models; cheap and fast recommended) to judge: judged normal, the original conversation continues without losing generated content; only confirmed loops are handled. No auxiliary model selected, judging failure, or timeout (30 seconds) falls back to local rules.
- **Confirmed loops auto-retry without ending the conversation**: only the repeated part is truncated, keeping full session history, tool results and this round's valid content; an anti-loop instruction is appended, reasoning effort drops one tier, retry-tier repetition penalty enables, and it auto-continues; at most 2 auto-retries per round, stopping with a notice beyond that.
- **Repeated tool calls never interrupt**: some tasks inherently call one tool repeatedly; repeated calls to the same tool are not intercepted by detection.
- **Judging log**: suspicion triggers, request summaries sent to the auxiliary model, its raw replies, verdicts and final actions (continue/retry/stop) all log; view directly under "Deep Thinking → Judging log", or search `LoopJudge` on the logs page. Logs never record API keys.

In the "Deep thinking" group under "Settings → General → Preferences" you can toggle repetition-thinking detection (**off by default**; enable when needed; off means no detection or interruption at all), choose detection method and auxiliary judging model, view the judging log, and adjust max thinking duration per round (seconds, 0 = tier default, cap 1800) and thinking token cap per round (0 = model default, cap 65536).

## Settings Search

The settings home top search box searches section names and common options (e.g. "send while running", "push", "proxy", "container", "InstaBox"); tapping a result enters that settings page directly.

## Tool-repeat threshold note

- The Tool repeat threshold in Preferences is a retained setting; the current version does not detect or interrupt repeated tool calls, so changing it has no runtime effect.
- Remote server stats collection can be turned off (general.remoteSystemStatsEnabled, on by default) via AI appControl.
