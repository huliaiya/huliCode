---
title: Changelog
description: Latest HuliCode release only, synced automatically from GitHub Releases at build time.
---

# Changelog

## 1.22.3-rc.47

Pre-release · Published 2027-01-02

### Download

- [hulicode-v1.22.3-rc.47-arm64.apk](https://github.com/huliaiya/huliCode/releases/download/v1.22.3-rc.47/hulicode-v1.22.3-rc.47-arm64.apk) (24 MB)
- [hulicode-v1.22.3-rc.47-x86_64.apk](https://github.com/huliaiya/huliCode/releases/download/v1.22.3-rc.47/hulicode-v1.22.3-rc.47-x86_64.apk) (23.8 MB)

> Release notes below are provided in Chinese in the original release.

## Recent updates (rc.38-rc.47)

- rc.38: multi-format image, animated and video wallpapers with real muted looping playback (paused in background).
- rc.39: update mirror can follow the current proxy with the choice persisted; liquid-glass nav bar stays blurred while scrolling; SSH auto-connects on launch with tap-to-retry on failure.
- rc.40: long settings groups match short groups in translucency; fox info panel shows all enabled lines and expands in background; multiple crash fixes.
- rc.41: AI tuning - repetition penalties off by default, new sessions default to high reasoning, tool results capped at 12k, compaction keeps the first goal.
- rc.42: backup import compatible with upstream AiCode encrypted/plain backups; wrong passphrase and corrupt file reported separately.
- rc.43: compaction triggers by budget ratio only; compaction/rewind/stop crash fixes; proxy failure auto direct fallback (on by default, can be turned off).
- rc.44: stop-conversation crash fixes; proxy failure auto direct fallback when chat cannot connect; docs updated.
- rc.45: remaining crash items all fixed (registration leaks, settlement generations, callback isolation, runCatching swallowing cancellation, collector backoff re-collection).
- rc.46: anti-amnesia compaction (summary budget raised to 8k, chunk-merge shorten-and-retry, key-path anchors restored) with auto-save to memory (on by default); autofill crash on very long chat drafts fixed.
- rc.47: plan anchors first in the summary, memory list and read-back guidance injected after compaction; the AI can read memories itself when it forgets and update them itself when plans change.
- Unreleased: memory files misreported as unreadable across the whole store fixed; existing memories can be read and edited directly after upgrading, no delete-and-recreate needed.
