---
title: Changelog
description: New features and fixes in recent HuliCode releases.
---

# Changelog

## 1.22.2-rc.95

### Fixes
- Todo list auto-clears when all items are completed.
- Group chat continues running after leaving the screen.
- Automatic backoff and restart when all keys hit HTTP 429, honoring `Retry-After`.
- SSH fast reconnect, read-only command retry, and remote system load/memory/CPU display.
- Reasoning auto-collapse and typography fixes.
- Fixed top-level `isRateLimitError` call and group chat run manager package import.

### Added & Improved
- Searchable, grouped provider presets (9 Domestic, 11 International, 1 Aggregator, 2 Local, plus Huli Public Station) with official Base URLs, Get Key links and tags; upstream formats grouped into Common protocols / Domestic / International with config-driven vendor differences.
- Skill commands render as capsule tags with instructions injected once as a system section; removable without polluting chat history or exports.
- Mid-run interjections enter the current turn as plain user messages without restarting or interrupting tools.
- InstaBox keepalive combines activity leases with lightweight real exec and distinguishes idle suspension, max-run and cooldown reasons.
- Backup & restore now covers all model settings, app settings, skills, MCP, SSH, prompts, plugins, InstaBox config and optional sessions; secrets require password encryption; restore preview, category selection, conflict policy and rollback snapshot; scheduled automatic backups.
- Documentation site updated in Chinese and English with search, mobile layout and SEO metadata.
