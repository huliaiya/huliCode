<p align="center">
  <img src="docs/icon.webp" width="112" alt="HuliCode" />
  <h1 align="center">HuliCode</h1>
  <p align="center">
    Universal AI Coding Agent for Android · Linux dev environment · Local & remote SSH
    <br />
    <a href="README.md">中文</a> · <a href="README.en.md">English</a>
  </p>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="License GPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Platform-Android-green.svg" alt="Android Platform" />
  <a href="https://github.com/huliaiya/huliCode/releases"><img src="https://img.shields.io/github/v/release/huliaiya/huliCode?display_name=tag&include_prereleases" alt="Latest Release" /></a>
</p>

> I've been a bit busy lately, so replies may be slow. If you run into any problems, please open an [Issue](https://github.com/huliaiya/huliCode/issues) — I'll handle them all together once things settle down. Thanks for your patience and support.

<p align="center">
  <a href="https://trendshift.io/repositories/193355?utm_source=repository-badge&amp;utm_medium=badge&amp;utm_campaign=badge-repository-193355" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/repositories/193355" alt="huliaiya%2FHuliCode | Trendshift" width="250" height="55"/></a>
</p>

<p align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/screenshots/home.png" alt="HuliCode home - AI chat interface with code generation and Markdown rendering" width="270"/></td>
      <td align="center"><img src="docs/screenshots/git.png" alt="HuliCode Git integration - visual commit history and branch management" width="270"/></td>
    </tr>
    <tr>
      <td align="center">Home · AI Chat</td>
      <td align="center">Git · Commit History</td>
    </tr>
    <tr>
      <td align="center"><img src="docs/screenshots/container.png" alt="HuliCode container settings - container image management" width="270"/></td>
      <td align="center"><img src="docs/screenshots/models.png" alt="HuliCode model list - multi-provider model management" width="270"/></td>
    </tr>
    <tr>
      <td align="center">Container · Image Manager</td>
      <td align="center">Models · Provider List</td>
    </tr>
  </table>
</p>

---

## Overview

HuliCode is a universal AI coding agent that runs on Android, packing a full Linux development environment into your phone: it bundles an Alpine Linux container and terminal, and the AI agent can read and write files, run shell commands and run build tools, so writing, debugging and building all happen on-device. A remote SSH server can also serve as the execution backend, turning your phone into a mobile workstation for remote projects.

There is nothing to set up beforehand: install the app, configure a model under Settings → AI Config → AI Vendors, and you can start coding — no computer, no environment to build yourself. HuliCode ships no models and locks you into no vendor: it supports the OpenAI / Anthropic / Gemini protocols plus custom providers. Sign in to a Huli Public Site account with GitHub or email to skip API keys entirely (500 requests / 5M tokens per day, resetting at Beijing midnight), or configure your own models, keys and endpoints.

## Features

### AI Agent

- **AI Agent** — Built-in tools for file read/write/edit, shell execution, background terminal, code & web search, image recognition, todo lists, and more; streaming output with live Markdown rendering and automatic context compression
- **Built-in browser** — A multi-tab WebView browser the AI can drive to navigate, click, fill forms and take screenshots to complete web tasks; supports night mode and local file previews
- **Parallel subagents** — Spawn subagents with their own isolated context to research, review or compare approaches in the background without blocking the current chat; a read-only **Explore** subagent is built in, and you can define your own with a custom model, tool set and prompt
- **AI group chat** — Multiple agents collaborate in one group chat while the commander supervises completed, failed or interrupted member runs and decides the next step; supports group announcements, group files and QQ / WeChat bridge binding (see [AI group chat](https://huliaiya.github.io/huliCode/en/guide/group-chat))
- **Three run modes** — BUILD, PLAN (read-only), and AUTO (highest privilege: no heuristic command blocking; only truly destructive operations ask once, while explicit deny rules and device/credential tools still confirm per call)
- **Checkpoints & Undo** — Snapshots are recorded before the agent edits code; one-tap rollback of code, chat history, or both
- **Skills & Auto Memory** — Global/project-level skills and long-term memory let the AI reuse experience and project conventions across sessions; the built-in `hulicode-control` skill lets the AI manage app settings and plugins
- **MCP Protocol** — Local (stdio) and remote HTTP MCP servers with paste-to-import auto-detection; project-level MCP is untrusted by default and only connects after you review and tap Trust
- **Plugin system (preview)** — Install plugins from a local `.zip` or the built-in plugin store to add skills, subagents, AI tools, MCP servers, OpenAI-compatible providers, settings/sidebar pages, run hooks and more in one package, with unified enable/disable and uninstall; plugin logic runs in a container subprocess rather than in the app process. A TypeScript SDK and template are provided for building your own (see the [plugin docs](https://huliaiya.github.io/huliCode/en/guide/plugins))
- **Message bridge** — 11 channels (QQ, WeChat, WeCom, Feishu, DingTalk, Telegram, Discord, Slack, Matrix, etc.) to drive sessions from chat; default-deny with an owner allowlist on every channel
- **Tool permissions & custom prompts** — Per-tool authorization rules; system prompts can be overridden by the user and survive app upgrades

### Models & Providers

- **Model-agnostic** — No bundled models and no vendor lock-in: Public Site account sign-in needs no key, or configure your own models, keys and endpoints
- **Protocol support** — Compatible with the OpenAI / Anthropic / Gemini protocols, with the built-in Huli Public Site preset (GitHub/email account sign-in with no key to enter, 500 requests / 5M tokens per day, both sign-in methods linkable into one account; or join QQ group 992913382 for a key to add manually — see [Free Providers](https://huliaiya.github.io/huliCode/en/guide/free-providers)) and support for custom providers; model lists and pricing are customizable
- **Multiple keys** — Configure several keys per provider with sequential or round-robin rotation; reasoning effort is adjustable

### Development Environment

- **Built-in Terminal & Container** — A local Linux container built on Termux and PRoot with a built-in Alpine image; supports custom rootfs images and host directory mounts; multi-tab terminals that can stay alive in the background
- **Remote SSH Mode** — Use a remote SSH server as the execution backend: commands, files and terminal all act on the remote project; Connections & Sync also supports adding a direct SSH channel without creating an SFTP mount first
- **Shizuku backend** — With Shizuku, the AI can run shell and adb commands on the host Android system to debug or operate other devices (requires per-call approval)
- **File tree & code editor** — An indented file tree that opens files in a full-screen editor with syntax highlighting for mainstream languages and Markdown preview; `file:line` links in AI replies jump straight to that line, in both local and remote SSH workspaces
- **Git Integration** — Per-session repository binding with auto-bind on create/clone; GitHub/Gitee/GitLab/GitCode/Bitbucket/Coding/self-hosted Gitea and any remote, multi-remote mirroring and per-repository identity; one-tap OAuth for GitHub/GitLab/Gitee (own OAuth apps), manual tokens elsewhere
- **Anti-loop thinking** — Streaming repetition detection, a no-progress watchdog, thinking duration/token caps and one-tap retry after a loop interrupt, so models do not repeat themselves forever in the thinking area
- **Compaction progress** — The compaction status bar shows real stage/chunk progress, live speed and ETA; expand for details, cancel anytime, and keep the completion summary
- **Workspace Sync** — SSH / SFTP / FTP connections and synchronization with a built-in FTP server for desktop file management

### Experience

- **Tablet & large screen** — Layout adapts to window width: a persistent sidebar on wide screens with code or terminal beside the chat, falling back to a single pane when narrow
- **Token stats** — Usage and cost estimates per provider and model, with a drill-down into individual calls
- **Appearance & language** — Light/dark themes, preset color schemes, Material You colors, custom background images, and a bilingual (Chinese/English) UI
- **Network proxy** — Configure a global proxy, per-provider proxies and a GitHub download mirror; the mirror speed-tests free nodes at startup by default and can be set to custom or direct
- **Message push** — Send task completion, failure and approval events to WeCom, DingTalk, Feishu, a generic webhook or SMTP email; see [Message push](https://huliaiya.github.io/huliCode/en/guide/push-notifications)
- **Credentials** — A dedicated Credentials entry in the chat menu; encrypted generic credentials (server/optional username/secret), AI asks first then pops a form so you enter the secret yourself, approved injection into the container auto-refreshes on edits
- **Super Island & fox overlay** — Dedicated entry under Settings → General → Super Island; Xiaomi focus notifications, vivo/iQOO Atomic Island and OPPO/OnePlus Fluid Cloud only, other brands get plain notifications; a Q-style matrix fox floating window (adjustable size/opacity, edge-dock fully visible, tap to expand back to the session) covers unsupported phones (see the [Super Island docs](https://huliaiya.github.io/huliCode/en/guide/super-island))
- **Backup & Restore** — Encrypted backups with an opt-in Include credentials checkbox (off by default, passphrase required, never plaintext); high-risk categories default unchecked with a second confirmation, restored MCP stays disabled

## Getting Started

| Item | Description |
|------|-------------|
| System requirements | Android 8.0+ (API 26), arm64-v8a or x86_64 |
| Download | [GitHub Releases](https://github.com/huliaiya/huliCode/releases): each release ships only arm64 and x86_64 APKs (no archives) — arm64 for phones, x86_64 for emulators/tablets; stable versions have no suffix, previews carry `-rc.N` and are marked Pre-release |
| Quick start | Settings → AI Config → AI Vendors to add a model → Settings → Runtime → Container & Images to pick local or SSH → new session and chat |
| Changelog | [Releases](https://github.com/huliaiya/huliCode/releases) (all versions & notes) |
| User guide | [Online docs](https://huliaiya.github.io/huliCode/en/): quick start, user manual and advanced guides (same content as the in-app docs) |

## Support

If HuliCode is helpful to you, give it a [Star](https://github.com/huliaiya/huliCode) — it helps more developers discover the project.

## Star History

<a href="https://www.star-history.com/?repos=huliaiya%2FhuliCode&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=huliaiya/huliCode&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=huliaiya/huliCode&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=huliaiya/huliCode&type=date&legend=top-left" />
 </picture>
</a>

## Feedback & Contribution

- **QQ group**: join the [HuliCode QQ group](https://qun.qq.com/universal-share/share?ac=1&authKey=M5HjDjdEAbqly5Ky3sY%2Ft0kQStMjiuniYVWM723bcEOOK%2F1ySBTK7Hd2ITlNm9l5&busi_data=eyJncm91cENvZGUiOiI5OTI5MTMzODIiLCJ0b2tlbiI6IlF0WlU4Q25VVHR0MHFqckVabk9rbzZNRUFGUlE1SWl3TjQrR242ZFczQlBuNFk0YWNEcjl4S0o4U2daZXBhUDEiLCJ1aW4iOiIyMjA5MTc2NjY2In0%3D&data=6l_qgnYScnyy8G7QvfyFpn_tR3r5fhUJuJCTNL75dIMhJMZNn_N3UcLsGK66WNtMGemG4AAhfPkQb5YNub017g&svctype=4&tempid=h5_group_info) (group number: 992913382) to share tips and feedback
- **Bug reports**: open an [Issue](https://github.com/huliaiya/huliCode/issues) with reproduction steps, device model and OS version
- **Feature requests**: discuss your ideas in [Issues](https://github.com/huliaiya/huliCode/issues)
- **Contributing**: submit a [Pull Request](https://github.com/huliaiya/huliCode/pulls)

## Building from Source / CI Builds

Requires JDK 17 and the Android SDK (compileSdk 36). From the repository root, `./gradlew :app:assembleDebug` builds a debug APK and `./gradlew :app:testDebugUnitTest` runs unit tests. Releases are built by two GitHub Actions workflows (one per architecture, arm64 / x86_64) that produce signed APKs; see [.github/workflows/README.md](.github/workflows/README.md) for signing-key setup. Note the release workflows intentionally skip unit tests and only package, so run tests and the `scripts/` check scripts locally before submitting.

## Known Limitations

- Each release ships only arm64 and x86_64 APKs — no universal package; the wrong architecture will not install.
- The Huli Public Site is a free service; quotas, model allowlists and availability may change with no long-term guarantee, and accounts currently have no self-service deletion or unlinking.
- The plugin system is a preview feature; enabling a plugin grants its declarative/runtime capabilities (including page host-bridge file and configuration access), so only install plugins you trust.

## Acknowledgements

- [OpenCode](https://github.com/anomalyco/opencode) — Terminal-based AI coding tool, the core inspiration for this project
- [Termux](https://github.com/termux/termux-app) — Android terminal emulator, provided terminal components and PRoot solution
- [Kelivo](https://github.com/Chevey339/kelivo) — Cross-platform LLM chat client, AI conversation UI design reference

## Disclaimer

HuliCode is provided "as is", for learning, research and lawful software development only. Using it for any illegal or infringing purpose is strictly prohibited, including but not limited to unauthorized access to, cracking or reverse engineering of others' software or systems, circumventing technological protection measures, stealing or leaking others' data, or distributing malicious code.

You bear all risks and responsibility for your use of this software. The authors and contributors shall not be liable for any loss arising from your use of, or inability to use, this software, nor for any act you perform using it or its consequences.

If you do not agree with this disclaimer, please stop using the software and uninstall it immediately.

## License

This project is licensed under [GPL-3.0](LICENSE).
