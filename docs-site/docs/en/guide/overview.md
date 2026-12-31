# Feature Overview

First time with HuliCode? Follow [Quick Start](/en/guide/quick-start) for your first conversation, or watch the [Video Tutorials](/en/guide/video-tutorials). Already set up — find tutorials below by what you want to do.

When you cannot find an entry, check your app version under [About and Updates](/en/guide/about). "Since 1.12.0" means the feature arrived in 1.12.0.

::: tip Where do I turn on the Super Island / fox floating window?
Under "**Settings → General → Super Island**" in the app (in the General group). The switch and permission guides for Xiaomi focus notifications, vivo/iQOO Atomic Island and OPPO/OnePlus Fluid Cloud, plus every fox floating window option, are all on that page — see [Super Island & Fox Floating Window](/en/guide/super-island). For any other switch you cannot find, see the [Settings Overview](/en/guide/settings).
:::

::: details Common features by version
- **1.11.0**: [file tree and editor](/en/guide/files), [Git page](/en/guide/git), [large-screen layout](/en/guide/tablet), [terminal font settings](/en/guide/terminal#appearance-settings), [multi-key](/en/guide/providers), [subagents](/en/guide/subagent) and [network proxy](/en/guide/proxy).
- **1.12.0**: [onboarding](/en/guide/quick-start), [built-in browser](/en/guide/browser), [Git clone and stash](/en/guide/git), [Shizuku tool](/en/guide/shizuku), [storage management](/en/guide/storage), plus [new prompt fragments](/en/guide/custom-prompts) and adjustable [AI file-send size cap](/en/guide/general).
- **1.13.0**: [session goals](/en/guide/goal), [GitHub quick login](/en/guide/git#credentials-and-identity), [task folding in chat](/en/guide/chat#viewing-execution-and-changes).
- **1.14.0**: [plugins](/en/guide/plugins) (preview) and the [chat right-side message navigator](/en/guide/chat#right-side-message-navigator).
- **1.21.2 - 1.21.8**: [AI group chat](/en/guide/group-chat) and bridge group chat, group announcements/files and commander supervision, [app-control skill](/en/guide/skills#built-in-app-control-skill), [message push](/en/guide/push-notifications), and GitHub auto speed-test mirrors in [network proxy](/en/guide/proxy#github-download-acceleration-mirrors).
- **1.22.3 pre-releases**: [free model + SVIP dual channel](/en/guide/free-providers), [accessibility auto-recovery and wireless-debug self-connect](/en/guide/app-permissions), [remote SSH credential auto-inject and LAN MCP direct connect](/en/guide/remote-ssh), long-history scroll loading and fixed drawer menu under keyboard (see [Chat](/en/guide/chat)), liquid-glass/MIUI line and show-through fixes (see [Appearance](/en/guide/appearance)), sign-in card removed from Settings home, [screenshot/recording block on by default](/en/guide/background-run), free-proxy anti-abuse rate limiting (see [Free Vendors](/en/guide/free-providers)), Gitee/GitLab one-tap authorization alternating proxy and direct routes (see [Credentials](/en/guide/credentials)), Connections & Sync cards following global liquid glass/MIUI (see [Appearance](/en/guide/appearance)), InstaBox keepalive with fluctuating CPU+memory load (see [Remote SSH](/en/guide/remote-ssh)), custom wallpaper showing through chat and drawers with Back closing drawers first (see [Appearance](/en/guide/appearance) and [Chat](/en/guide/chat)), multiple repositories per conversation with per-action confirmation for AI repo creation/binding/upload (see [Git](/en/guide/git)), no per-run iteration cap (see [General](/en/guide/general)), clickable changed-files cards (see [Chat](/en/guide/chat)), one-tap export of all four log types (see [Logs](/en/guide/logs)), and update checks falling back to direct connection when all mirrors fail (see [Proxy](/en/guide/proxy)). Docs follow the main-branch code; features are subject to the actual release build.
- **1.22.2**: [deep-thinking settings and auxiliary judging](/en/guide/general#deep-thinking-settings-and-anti-loop) (detection off by default), [goal Pro mode](/en/guide/goal#pro-mode), [tool management](/en/guide/permissions), [skill tag injection](/en/guide/skills#skill-tag-injection), [per-session Git repository binding and multi-platform credentials](/en/guide/git), queue-by-default sending while running, [credentials entry and one-tap authorization](/en/guide/credentials), [backup credential opt-in](/en/guide/backup), [super island entry and fox floating window](/en/guide/super-island), [project-level MCP trust](/en/guide/mcp).
:::

## Using AI in Projects

- [Chat, switch workspaces and view changes](/en/guide/chat): from sending a task to reading tool results.
- [Choose a run mode](/en/guide/modes): see the plan first, or let the AI act. [Session goals](/en/guide/goal) suit long tasks with clear acceptance criteria (since 1.13.0).
- [Browse and edit files](/en/guide/files) or [stage, commit and switch branches with Git](/en/guide/git) (both since 1.11.0). To redo a round, see [Checkpoints and Undo](/en/guide/checkpoint).
- [Run terminal commands](/en/guide/terminal) or [preview web pages in the built-in browser](/en/guide/browser) (browser since 1.12.0). On tablets, [view chat and tools side by side](/en/guide/tablet) (since 1.11.0).
- See the [tool catalog](/en/guide/tools) for every built-in tool.

## Connecting Models and Viewing Usage

- [Set default and dedicated models](/en/guide/default-models) for vision, compaction, titles and image generation separately; the chat default is remembered when you switch models in an empty session.
- [View token usage and cost](/en/guide/token-stats). To adjust model reasoning effort, check [which tiers models support](/en/advanced/reasoning-modes).

## Where Code Runs

- Locally on the phone: start with [Containers and Images](/en/guide/container).
- On your own server: configure [Remote SSH](/en/guide/remote-ssh); for transferring projects see [Workspace Sync](/en/guide/sync).
- When requests need a proxy, configure [Network Proxy](/en/guide/proxy) (since 1.11.0).

## Extending What AI Can Do

- [Install plugins](/en/guide/plugins) (since 1.14.0, preview) or [connect MCP servers](/en/guide/mcp) to add external tools.
- [Configure the message bridge](/en/guide/im-bridge) to drive HuliCode sessions and transfer files from QQ, WeChat, Feishu, DingTalk, Telegram and more.
- [Use AI group chat](/en/guide/group-chat) for multiple agents collaborating under commander supervision with shared announcements and files.
- [Reuse workflows with skills](/en/guide/skills), or [parallelize with subagents](/en/guide/subagent) (since 1.11.0).
- [Save memory and project rules](/en/guide/memory). To adjust the AI's system instructions, use [Custom Prompts](/en/guide/custom-prompts) (new fragments supported since 1.12.0).
- For debug commands on the Android host, configure the [Shizuku tool](/en/guide/shizuku) (since 1.12.0); phone UI control is under [App Permissions](/en/guide/app-permissions#accessibility-service).

## Adjusting Settings and Permissions

- Start with the [Settings Overview](/en/guide/settings): one table mapping every entry in the six Settings-home groups to its documentation.
- [Super Island & Fox Floating Window](/en/guide/super-island): entry under "Settings → General → Super Island", covering permission guides and whitelist notes for Xiaomi focus notifications, vivo Atomic Island and OPPO/OnePlus Fluid Cloud, plus every fox floating window option.
- [Adjust conversation preferences](/en/guide/general), including the AI file-send size cap since 1.12.0. Also change [appearance and language](/en/guide/appearance) or [terminal appearance](/en/guide/terminal#appearance-settings).
- [Manage AI tool switches and authorization](/en/guide/permissions), [credentials](/en/guide/credentials) and [the app's Android permissions](/en/guide/app-permissions).
- [Set background running and notifications](/en/guide/background-run) for long tasks away from chat; or configure [external message push](/en/guide/push-notifications) to WeCom, Webhooks or email.

## Organizing Data and Troubleshooting

- [Organize chat sessions](/en/guide/session-management), [clean storage](/en/guide/storage) (since 1.12.0) or [back up and restore](/en/guide/backup).
- On errors, check [Common Error Messages](/en/guide/error-codes) first; to report, [copy logs or crash reports](/en/guide/logs).
- [View version and updates](/en/guide/about), [sponsor the project](/en/guide/sponsor), or read the [User Agreement](/en/terms) and [Privacy Policy](/en/privacy).

## Advanced Tutorials

- Compiling apps: [Android](/en/advanced/build-android-app), [Flutter debug](/en/advanced/build-flutter-app), [Flutter release](/en/advanced/build-flutter-release).
- Debugging devices and web pages: [adb wireless debugging](/en/advanced/adb-wireless-debug) and [Playwright browser automation](/en/advanced/playwright-mcp).
- Developing extensions yourself: [custom dashboard cards](/en/advanced/dashboard-cards) and [plugin development](/en/advanced/plugin/).

