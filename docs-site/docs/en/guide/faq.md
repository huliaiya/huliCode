---
title: FAQ
description: Answers to common questions about installation, providers, skills, mid-run messages, InstaBox keepalive and backup/restore.
---

# Frequently Asked Questions

## Do I need an API Key for local models?

No. Choose the **Ollama (Local)** or **LM Studio (Local)** preset and leave the Key empty. All other presets require a Key; HuliCode will not send an empty-authorization request.

## Model test succeeds, but an old session returns HTTP 400?

The model test sends only a single `hi` and does not validate tool-call pairing, reasoning replay or cross-protocol snapshots in older histories. A new session works normally. Compacting the old session's context may help.

## Are skill instructions shown in the chat bubble?

No. The UI shows only a capsule tag and your raw input. Skill instructions are injected as a `<skill name="...">` system section, once per session. Typing the same skill again only shows "already enabled"; the tag has a removal action.

## Does sending a message while the agent is working restart the run?

No when **Interject** mode is selected. The message appears as a plain user bubble and is injected in order before the next model request in the same turn, without interrupting tool calls or cancelling the run; even if you interject while the final reply is streaming, the turn continues once more to read and answer it instead of dropping it. **Queue** mode stays unchanged.

## Why did my InstaBox sandbox still pause?

On the free plan, idle pause after 30 minutes is fixed; activity leases and wakes prevent idle pause but do not count as "use" and cannot extend the run. HuliCode now uses two channels: an activity lease renewed every 20 minutes (ttl 3600s) and a lightweight `uptime` exec every 10 minutes to create real activity. During `machine_cooldown` (409), HuliCode waits for `retryAfterSeconds`/`cooldownUntil` instead of retrying rapidly. The settings page shows keepalive status and the last result.

## Are API Keys included in backups?

Not by default. Only when you check **Include secrets** and set a backup password are secrets encrypted with PBKDF2-HMAC-SHA256 (210,000 iterations) + chunked AES-256-GCM. The password is never stored; a wrong password fails clearly without a partial restore.

## Are custom model parameters preserved after restoring on a new device?

Yes. Backups include each model's context window, input/output windows, four cost fields, capability switches, reasoning levels and sampling parameters. Restore offers a preview, category selection, conflict policy (overwrite or merge) and an automatic rollback snapshot.

## Docs site or downloads slow?

Enable GitHub acceleration mirrors under "Network proxy"; the app auto speed-tests at launch and picks the fastest node, or use a custom mirror / direct connection.

## Sending while the AI runs: queue or insert by default?

**Queue** by default: sent in order after the current round ends. Change to "Insert into conversation" under "Settings → General → Preferences → Input → Send while running"; inserts directly interrupt the current generation and re-query the model with your message; inserting during a tool run does not interrupt the tool — your message is included in the model request right after the batch finishes. Reinstalling also restores queue-by-default.

## Is repetition-thinking detection on or off by default? How to pick an auxiliary model?

**Off** by default. Enable detection in the "Deep thinking" group under "Settings → General → Preferences"; three methods: local rules only / local suspicion + auxiliary model confirmation (default) / auxiliary model only. The auxiliary judging model is picked from all vendors' added models — cheap and fast recommended; unpicked falls back to local judging. The process is viewable in the "Judging log"; confirmed loops auto-retry the round without clearing context.

## Why no background completion notification? Are repeated tool calls interrupted?

Completion and authorization-approval notifications are on by default: with the app backgrounded, conversation completion, abnormal interruption and approval-waiting pop system notifications tapping straight to the session, one per session without overwriting; no pop while viewing that session in foreground. If none arrive, first confirm system notification permission is granted ("Settings → Permissions & background → Background running"). Repeated tool calls are never interrupted; calling the same tool many times is neither detected nor blocked.

## What is Goal Pro mode?

A switch in goal settings, off by default. When on, a running goal retries automatically with backoff on any error (network, rate limits, stream breaks, tool failures, loop interrupts, insufficient balance/quota, etc.), keeping context, until the task completes; a 403 carrying balance evidence such as `INSUFFICIENT_BALANCE` also retries with backoff and continues once balance recovers or quota refreshes. It stops only on manual stop, max continuation rounds/token budget, or problems retrying cannot fix — invalid key or login authorization needed; a plain 403 with no balance evidence first retries with backoff per the retry count (multi-key switches first) and only stops if it is still 403 after retries are exhausted.

## Where is tool management? What does disabling a tool do?

"Settings → Tool authorization → Tool management"; built-in tools toggle individually, **all on by default**. Disabled tools are no longer offered to the AI; calling one prompts that it is disabled in tool management. The AI can also view and modify app settings via the app-control skill (secrets write-only, never echoed).

## How do I add a vendor? How to choose free APIs?

Tap + under "Settings → AI configuration → AI vendors"; presets group by domestic/international/aggregator/local with search; selecting auto-fills Base URL and recommended models — just add the key. Local Ollama/LM Studio need no key. For free quotas see [Free Vendors](/en/guide/free-providers); note free tiers often have daily limits and may use data to improve products — configure several vendors to switch for important tasks.

## What is the message bridge? Is it the same as messaging contacts?

The message bridge connects QQ, WeChat, WeCom smart bot, Feishu, DingTalk, Telegram, Discord, Slack, Matrix and other bots to HuliCode (WeCom self-built app and WhatsApp are outbound-push only) to drive sessions and transfer files from chat; entry "Settings → AI configuration → Message bridge". Ordinary opening phone QQ/WeChat to message contacts is UI operation and needs no bridge. See [Message Bridge](/en/guide/im-bridge).

## Backup import says corrupted or wrong passphrase?

A wrong passphrase explicitly reports "Incorrect passphrase", not file corruption; only truncated/modified files report corruption. Export asks the passphrase twice to confirm, and test-decrypts locally after export. Before restore you can preview, check categories, choose overwrite or merge, with an automatic rollback snapshot.

## Does update detection update directly?

The update dialog shows current → new version with release notes, downloadable and installable; versions without notes say so explicitly. Preview (rc) and formal releases are separate; in-app update auto-selects the package by architecture. For manual downloads, phones take arm64, x86_64 emulators/tablets take x86_64; the wrong choice reports incompatibility — just switch APKs. See [Quick Start](/en/guide/quick-start#system-requirements).

## Where do I turn on the Super Island / fox floating window? Why is nothing on the island?

The entry is "Settings → General → Super Island" (in the General group); you can also search "super island / fluid cloud / fox" on the Settings home. The super island is on by default and only adapts Xiaomi focus notifications, vivo/iQOO Atomic Island and OPPO/OnePlus Fluid Cloud. If nothing reaches the island, first check notification permission and your brand's system switch; if both are on yet only an ordinary notification shows, the vendor whitelist most likely has not approved the app, or your brand is not adapted — enable the fox floating window on the same page as a fallback. Full details: [Super Island & Fox Floating Window](/en/guide/super-island).
