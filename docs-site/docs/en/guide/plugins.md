# Plugins

Install extensions under "Settings → Plugins" to add tools, skills, pages or model vendors to HuliCode. When you know which plugin you want, search the store directly, or import a `.zip` the author provides.

::: warning Since 1.14.0 · Preview feature
Plugin capabilities change across versions. Before installing, check the source, permissions and plugin API requirements in the details, and install only plugins you trust. Some plugins can read/write the workspace, access the network and execute commands.
:::

## Installing from the Plugin Store

1. Go to "Settings → Plugins" and switch to "Plugin store". Find plugins via search or category filters; pull to refresh if not found.
2. Open details to view introduction, version, changelog and source repository. If the button shows "Requires plugin API >= x.y.z", use a compatible plugin version or upgrade HuliCode.
3. Tap "Install". Official plugins download directly; non-official plugins require viewing info, reading the risk notice, then entering the source repository address to confirm. GitHub repositories can be entered as `owner/repository`. Updating non-official plugins also re-confirms.
4. After download, enable "Enable plugin" in the "Installed" list or details. Newly installed plugins are disabled by default; downloading alone does not make features available.

Tap the button again while downloading to cancel. The store also shows the last loaded list, but offline cache cannot substitute for downloading the package. If status looks wrong, pull to refresh first.

## Importing Local Plugin Packages

1. In "Settings → Plugins" tap "+" at the top right and choose a `.zip` plugin package.
2. In the install preview, verify name, version, publisher and "What it provides". Confirm it is the plugin you want, then tap "Install".
3. Enable manually after successful install. Theme packs import through this entry too; after enabling, select them under ["Settings → Appearance → Theme packs"](/en/guide/appearance#theme-packs); they run no plugin scripts.

Same-ID packages show "Replace install". Replacements are always disabled by default; all grants of the old package (capabilities, Shizuku, overlay, backup, chat display) are revoked before the new package lands, and grants are bound to the package digest so they expire automatically on replacement. When the source changes (local ↔ store, different index/repository, official ↔ non-official), the old package's secrets and data directory are also cleared and never inherited by the new source. Store indexes cannot downgrade an installed plugin (anti-rollback); the "official" mark requires both the built-in official index and an official repository — a custom index pointing at an official repository is not official.

## Where to Use After Enabling

- **Skills and subagents**: names carry a plugin prefix; skills trigger from the `/` menu, subagents are dispatched by the AI under their full name. They also appear read-only in the corresponding settings "Plugin-provided" groups; return to plugin details to disable or uninstall. Skill lists need a new session to refresh; subagents work next round.
- **AI tools and MCP**: tools appear once enabled; MCP is a high-risk capability and only appears after you switch it on in the enable confirmation or details. Confirm per the app's authorization prompts when needed; disabling the plugin removes these tools. If MCP will not connect, check [connection troubleshooting](/en/guide/mcp) first.
- **Workspace tools and pages**: add them from "All tools" in the project tool drawer. Plugins may also add entries in settings, sidebar, title bar, session menu, file tree or editor. On tablets, plugin pages can open in the right workbench. To see their background terminal tabs, enable "Terminal settings → Show plugin runs".
- **Model vendors**: plugins supporting OpenAI-compatible services appear with a "Plugin" mark in "AI vendors" and the model picker. Fetch or edit models on the vendor page; when the service is not ready it never silently switches to another paid channel.

::: details Sessions, pages and other extension capabilities
- **Plugin configuration**: when "Plugin configuration" appears at the top of details, fill keys, parameters or adjust UI there (e.g. desktop pet size). After disabling or replacing a plugin, re-enable and reopen the page.
- **Desktop pet interaction**: poking repeatedly makes it angrier; a few gentle taps after a while, or long-press feeding, soothes it; feeding when already full overfeeds. In versions supporting chat approval events, pending requests show a reminder atop the pet; still handle them back in chat.
- **Sessions and workflows**: plugins can connect external sessions, customize execution backends and agent workflows. Opening a remote running session only attaches to progress without resending the task; leaving the page does not stop it — tap "Stop".
- **In-conversation interaction**: plugins can fill drafts, and within authorization send messages, create sessions, or read the current workspace's sessions. Actually-sent messages bill as normal conversation and follow tool authorization. Plugin notice bars are closable; source-labeled authorization cards apply only to that request.
- **Updating pages**: plugin pages supporting it refresh with subscribed file changes or on re-entering the page; older plugins may lack this.
- **Runtime extensions**: plugins can observe task status, intercept or modify tool calls and model requests, and execute tools on your behalf after checks. Permissions and feature descriptions in details explain what a plugin needs.
:::

## Management and Authorization

In the "Installed" list you can search, filter by enable state, and toggle plugins directly. Details show "Plugin capabilities" and permissions. Uninstall is at the details top right; uninstalling also removes the plugin's tools, pages, overlays and authorizations.

Enabling shows a capability confirmation list: declarative contributions and runtime/tools take effect on enable; high-risk capabilities (transform hooks, MCP, model access, execution backends, workflows, external sessions, language servers) are individual switches, off by default, and can also be toggled in details. Plugins needing overlay, Shizuku, backup events or chat display transformation are still authorized per item in details. Overlays additionally need the system to allow HuliCode to display over other apps first. After upgrading, existing plugins' high-risk capabilities are off by default until switched on in details.

What takes effect on enable is broader than "high-risk off by default" — use this table for the authorization boundary:

| Takes effect on enable (low-risk, confirmed together) | Per-item opt-in, off by default (high-risk / separate) |
| --- | --- |
| Declarative contributions (skills, subagents, themes, UI page entries, etc.) and runtime/tools; **a page-only plugin (no runtime declared) can still call host methods from its page**, including workspace file read/write/delete, sending messages/deleting sessions, changing provider Base URLs and adding/deleting models, reading the clipboard, HTTP requests, executing tools, port forwarding, and adding/removing workspaces | Rewrite hooks (transform/review/delegated approval), MCP, model access, execution backends, workflows, external sessions, language servers; Shizuku, overlay, backup events, and chat-display transforms are authorized separately in details |

In other words, **enabling a plugin that only adds a page entry is roughly equivalent to granting it workspace file read/write/delete, message sending, and provider-configuration changes** — not just an extra entry point. Only install plugins you trust, and disable them when not needed.


- **Chat display transformation** changes only what you see, not saved, copied or exported messages.
- **Delegated review** can handle tool calls that would need your confirmation, including some high-risk operations, but cannot override app denials or PLAN mode, nor review itself. Background authorization may also request via overlay. Check the authorization source; reject when unsure.
- **Remote mode** never uploads plugins themselves or plugin authorizations to the server. Switching devices requires reinstalling plugins; plugin-declared backable data is covered in [Backup and Restore](/en/guide/backup).

::: details Store sources, updates and mirrors
- The store filters by official, updatable, or functional category. The installed list also marks updatable plugins; tap "Update" in store details. Failed downloads keep the existing version.
- Under "Plugin settings → Third-party plugin sources", one `index.json` address per line. "All" displays by source and each index's original order: built-in index first, third-party sources in entered order.
- After "Updatable", choose "Hot list" for recent download trends and recommended plugins. With over 10 hot-list items, the top 10 usually have at most 6 trend slots, with recommendation slots at ranks 3, 5, 7, 9. With 10 or fewer, no recommendation slots; plugins with trend scores sort by score marked "Trending", scoreless ones after.
- Only plugins actually selected into trend or recommendation slots from the hot list's original top 10 show "Trending" or "Recommended" badges respectively. Ordinary plugins filling empty slots get no badge; search also shows badges by original rank.
- Recommendation slots update every 6 hours, balancing popularity and past recommendation opportunities. Plugins with no trend score and the lowest trend score share the same base recommendation share; new plugins get a first-exposure bonus. In the same period, identical sources and ranking data show the same hot list. Sources without published rankings remain browsable under "All"; in the hot list each plugin takes only its highest-priority source. With no hot list yet, pull to refresh or switch back to "All".
- GitHub index, ranking and plugin package downloads accelerate via the GitHub download mirror in [Network Proxy](/en/guide/proxy#github-download-acceleration-mirrors); non-GitHub indexes stay direct; plugin package mirror failures auto-retry once via direct connection.
:::

## Sideloading Plugins During Development

After enabling "Developer sideload" in "Plugin settings", a "In development" tab appears at the bottom. Put projects containing `plugin.json` in the container at `~/.hulicode/plugin-dev/<project>/`. Enter details from the list, install and confirm to debug; saving files auto-reloads, or pull to rescan. Sideloaded plugins do not participate in store updates.

To write or publish plugins, follow [Plugin Quick Start](/en/advanced/plugin/quick-start); for full package structure and dependency requirements see [Packaging, Import and Troubleshooting](/en/advanced/plugin/packaging).

## When Install or Connection Fails

- **Version incompatible**: compare the minimum plugin API requirement on the details page. When the current app does not recognize new capabilities or fields, upgrade HuliCode or get a compatible version from the author.
- **Store fails to load or no installable version**: check network, index addresses and acceleration settings. Changelog fetch failure alone does not block installation; if the index has a record but no package, contact the author.
- **Invalid archive, no `plugin.json` at root**: confirm the download is complete without extra nested directories. For oversized files, unsafe paths or manifest field errors, send the error message to the plugin author.
- **Plugin shows "Damaged" or "Unavailable"**: missing files or incompatibility with the current version; verify source and version, then re-import.
- **Runtime not initialized or not installed**: tap the runtime status at the plugin page's top right for requirements. Initialize the local container in the [terminal](/en/guide/terminal) first and prepare Node.js or Python as prompted. When details show "Dependencies not ready", tap "Prepare dependencies", then enable or invoke the plugin.
