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

No when **Interject** mode is selected. The message appears as a plain user bubble and is injected in order before the next model request in the same turn, without interrupting tool calls or cancelling the run. **Queue** mode stays unchanged.

## Why did my InstaBox sandbox still pause?

On the free plan, idle pause after 30 minutes is fixed; activity leases and wakes prevent idle pause but do not count as "use" and cannot extend the run. HuliCode now uses two channels: an activity lease renewed every 20 minutes (ttl 3600s) and a lightweight `uptime` exec every 10 minutes to create real activity. During `machine_cooldown` (409), HuliCode waits for `retryAfterSeconds`/`cooldownUntil` instead of retrying rapidly. The settings page shows keepalive status and the last result.

## Are API Keys included in backups?

Not by default. Only when you check **Include secrets** and set a backup password are secrets encrypted with PBKDF2-HMAC-SHA256 (210,000 iterations) + chunked AES-256-GCM. The password is never stored; a wrong password fails clearly without a partial restore.

## Are custom model parameters preserved after restoring on a new device?

Yes. Backups include each model's context window, input/output windows, four cost fields, capability switches, reasoning levels and sampling parameters. Restore offers a preview, category selection, conflict policy (overwrite or merge) and an automatic rollback snapshot.
