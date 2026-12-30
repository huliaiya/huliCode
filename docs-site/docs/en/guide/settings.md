# Settings Overview

Can't find a switch? Start here: the Settings home is arranged in six groups, and the tables below map every entry to its documentation. The top of Settings home is the **search box** directly (the "Sign-in account / Not yet available" card is gone, and searching for it no longer shows a placeholder); use it to search section names and individual options (e.g. "super island", "fluid cloud", "send while running", "push", "proxy", "container") — tapping a result jumps to that page and highlights the row; settings pages contributed by plugins appear in search too.

## General

| Entry | What it controls | Docs |
| --- | --- | --- |
| Preferences | Session on startup, default mode for new sessions, input and replies, context compaction, network timeouts and retries, deep-thinking anti-loop, send-while-running behavior | [Preferences](/en/guide/general) |
| Memory Management | Global memory and per-workspace session (project) memory: search, add, edit, delete, drafts, orphan-store cleanup | [Memory & Project Rules](/en/guide/memory#managing-manually) |
| Super Island | System island / Fluid Cloud switch and permission guides, all fox floating window options | [Super Island & Fox Floating Window](/en/guide/super-island) |
| Appearance | Light/dark mode, color schemes, Monet dynamic color, theme packs, fonts | [Appearance & Language](/en/guide/appearance) |
| Terminal settings (sheet) | Terminal color theme, font, font size, cursor style | [Terminal](/en/guide/terminal#appearance-settings) |
| Background image (sheet) | Global background image and opacity | [Appearance & Language](/en/guide/appearance#custom-background-image) |
| Language (sheet) | Follow the system or pick an interface language | [Appearance & Language](/en/guide/appearance#language) |

## AI Configuration

| Entry | What it controls | Docs |
| --- | --- | --- |
| AI Vendors | Add vendors and models, multi-key, reasoning effort | [AI Vendors & Models](/en/guide/providers) |
| Default Models | Which model vision / compaction / titles / image generation use (the chat default is remembered when you switch models in an empty session; subagent tiers live in Subagent Settings) | [Default & Dedicated Models](/en/guide/default-models) |
| MCP Servers | Add local stdio and remote HTTP MCP servers, project-level trust | [MCP Servers](/en/guide/mcp) |
| Credentials | General credentials, Git credentials and one-tap authorization (GitHub/GitLab/Gitee, etc.) | [Credentials](/en/guide/credentials) |
| Message Bridge | QQ, WeChat, Feishu, DingTalk, Telegram and other channels, sender allowlist | [Message Bridge](/en/guide/im-bridge) |
| AI Group Chat | Group-chat default model, commander supervision, announcements and group files | [AI Group Chat](/en/guide/group-chat) |
| Skills | Add, edit, enable/disable skills, skill tag injection | [Skills](/en/guide/skills) |
| Subagents | Create and edit custom subagents | [Subagents](/en/guide/subagent) |
| Subagent Settings | Runtime parameters such as parallelism limits and model tiers | [Subagents](/en/guide/subagent#managing-in-settings) |
| Plugins | Store installs, local imports, enable/disable and per-item authorization (including theme packs) | [Plugins](/en/guide/plugins) |
| Custom Prompts | Edit system prompt fragments, disable built-in prompts | [Custom Prompts](/en/guide/custom-prompts) |

## Runtime Environment

| Entry | What it controls | Docs |
| --- | --- | --- |
| Containers & Images | Local Linux container, download / import images, mount phone folders, InstaBox | [Containers & Images](/en/guide/container) |
| Network Proxy | Proxy switch and type, GitHub download acceleration mirrors, per-vendor proxy | [Network Proxy](/en/guide/proxy) |
| Connections & Sync | SSH / SFTP / FTP servers and remote workspaces | [Remote SSH Mode](/en/guide/remote-ssh), [Workspace Sync](/en/guide/sync) |

## Permissions & Background

| Entry | What it controls | Docs |
| --- | --- | --- |
| Tool Authorization | Authorization rules, disabling safety interception, per-tool switches (tool management) | [Tool Authorization](/en/guide/permissions), [Tool Catalog](/en/guide/tools) |
| App Permissions | Install unknown apps, storage, battery optimization, autostart, overlay, Shizuku, accessibility (with auto-recovery), wireless-debug self-connect, Root | [App Permissions](/en/guide/app-permissions) |
| Background Running | Keepalive, keep screen on, block screenshots & recording (on by default), completion / live / approval notifications | [Background Running](/en/guide/background-run) |
| Push Notifications | WeCom, DingTalk, Feishu, Webhook and SMTP email push | [Push Notifications](/en/guide/push-notifications) |

## Data & Diagnostics

| Entry | What it controls | Docs |
| --- | --- | --- |
| Session Management | View, move, batch-organize and delete sessions, session-package migration | [Session Management](/en/guide/session-management) |
| Token Statistics | Usage and cost, trends, request logs | [Token Statistics & Cost](/en/guide/token-stats) |
| Storage | Usage breakdown and reclaimable space | [Storage](/en/guide/storage) |
| Backup & Restore | Export / import, session packages, automatic backup, network backup, optional credentials | [Backup & Restore](/en/guide/backup) |
| Logs | In-app logs, crash reports and troubleshooting | [Logs & Troubleshooting](/en/guide/logs) |

## Help & About

| Entry | What it controls | Docs |
| --- | --- | --- |
| User Guide | Opens this documentation site | [Feature Overview](/en/guide/overview) |
| Re-run Onboarding | Walk through the first-launch spotlight guide again | [Quick Start](/en/guide/quick-start) |
| Sponsor | Sponsorship methods and monthly leaderboard | [Sponsor](/en/guide/sponsor) |
| About & Updates | Version, update checks, update channel, download mirrors, user agreement and privacy policy | [About & Updates](/en/guide/about) |

## Entries not on the Settings home

- **Credentials**: the main entry is Settings → AI Configuration → Credentials; "Credentials" in the chat page's top-right "⋮" menu and the key icon "Credentials & Identity" at the top-right of the Git page also lead there; see [Credentials](/en/guide/credentials).
- **Theme packs**: install and enable them under "Settings → AI Configuration → Plugins" first, then pick one under "Settings → General → Appearance → Theme Packs"; see [Appearance & Language](/en/guide/appearance#theme-packs).
- **Download images**: reached from inside the "Containers & Images" page, not a separate row on the Settings home; see [Containers & Images](/en/guide/container#switching-distribution-downloading-images).
- **Plugin settings pages**: plugins can add their own pages to the settings groups; the position is up to the plugin, and searching the plugin name finds it in settings search. To build one, see [Plugin Development](/en/advanced/plugin/).

## Let the AI change settings for you

All configurable options can be read and written by the AI through the built-in [app-control skill](/en/guide/skills#built-in-app-control-skill) (the `appControl` tool), including Super Island / fox floating window, deep-thinking detection, goal Pro mode, tool/skill toggles, execution mode, built-in FTP server parameters, browser UA, theme-pack slots, prompt fragments, group-chat agents, providers/models (multi-key write-only), switching/unbinding the current session's repository, renaming/pinning/deleting sessions, the current session's model, mode (BUILD/PLAN) and goal, IM bridge accounts (list/create/update/delete/enable, credentials write-only), remote connection profiles (SSH/SFTP/FTP CRUD and login test), container profiles (create remote-SSH/update/delete, rootfs files kept), network backup targets (WebDAV/S3 CRUD), memories (summary list/read/create/update/delete), skill and subagent definitions, and group chats (create/members/commander/delete), plus storage and token usage queries, log viewing and regenerable-cache cleanup; MCP servers are added, removed, enabled/disabled, updated and per-tool disabled via `manageMcp`. Secret-type settings are write-only and never echoed. Writes pop a confirmation every time and cannot be "Always allowed"; sensitive items (proxy/push/FTP/execution mode/theme packs, etc.) require in-app strong confirmation. System permissions, plugin grants, IM QR-code sign-in, host-key confirmation, container image import/download, backup export/restore execution and passphrases, and permission ALLOW rules cannot be done by the AI and still need manual action; see [Super Island & Fox Floating Window](/en/guide/super-island#let-the-ai-change-the-configuration).

## Overview notes

- The free model needs no sign-up or sign-in and there is no account quota; Settings home has no sign-in card, and entering a paid (e.g. SVIP) key on the same gateway uses the paid channel with more models (see [Free Vendors](/en/guide/free-providers)).
- Appearance includes navigation bar style (Default / iOS Liquid Glass / MIUI); Preferences include Goal Pro, run/token budgets, SFTP channel limit, InstaBox keepalive, sidebar defaults, sendFile limit, auto-remove invalid models, etc.
- Settings search covers all sections, groups and in-page options (including provider/model names, backup export categories such as appearance assets/model parameters, and sheet items such as terminal cursor style and background opacity), supports multi-word and full-width input plus pinyin/initials for Chinese section names (e.g. chaojidao or cjd for Super Island) and option values (e.g. socks5, beta), ranks results by relevance without truncating the list; editor settings are still opened from inside the code editor.
