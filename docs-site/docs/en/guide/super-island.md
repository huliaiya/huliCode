# Super Island & Fox Floating Window

::: tip Where is the entry?
Open "**Settings → General → Super Island**" in the app (its own entry in the General group). You can also search "super island", "fluid cloud" or "fox" in the search box at the top of the Settings home and tap the result. Every switch on this page lives there: "System island / Fluid Cloud" on top, "Fox floating window" below.
:::

The super island shows the AI's running state on your phone's built-in system island, so you can see at a glance what it is doing — and whether it needs you — after leaving the app. HuliCode only calls the system island; it **no longer draws its own floating island**. On phones without a system island, enable the [fox floating window](#fox-floating-window-all-options) on the same page instead.

## What the island shows

The "Super Island" switch is **on by default**. While a conversation runs, the island follows its progress and retracts automatically when the task ends or you turn the switch off:

- Thinking
- Reading / writing / editing files (with file name)
- Searching (with keywords)
- Running commands
- Subagents running
- Calling MCP and plugin tools (with source and tool name)
- Compacting context
- Waiting for approval (you need to return to the app)
- Retrying, stopping

Parallel tool calls show an extra count. The lock screen shows only redacted hints; session names and status details never leak.

## Per-brand channels and whitelist limits

Only the three brands below are specifically adapted; other brands get no special adaptation (see the note after the table).

| Brand | Channel | What you must enable first | Limits |
| --- | --- | --- | --- |
| Xiaomi / Redmi / POCO | HyperOS focus notifications / super island | Allow focus notifications / super island for this app in system settings, and enable notification permission | Without permission, only an ordinary live notification shows |
| OPPO / OnePlus / realme | ColorOS Fluid Cloud | Enable notification permission and allow this app in system Fluid Cloud settings; on ColorOS 16 (Android 16) also allow live-update notifications (see below) | ColorOS 16+ goes to the island via Android 16 Live Updates; Fluid Cloud on older systems needs vendor whitelisting and may show only ordinary live notifications |
| vivo / iQOO | OriginOS Atomic Island | Enable atomic notifications in system "Settings → Notifications & status bar → Atomic Island", and allow notifications for this app | Atomic Island scenes are governed by vivo's whitelist; unapproved cases degrade to ordinary live notifications. Status updates merge every 10 seconds per vivo rules; key states like waiting-for-approval are never dropped |

Foreground vs background: for the three brands above, with Super Island on the island notification is posted **in both foreground and background** (the system island depends on it). Other brands have no system-island effect and get an ordinary live notification only in the background, with **no resident notification in the foreground**. With only [live notifications](/en/guide/background-run#live-notifications) on and Super Island off, likewise only the background ordinary notification shows. For a floating status indicator, enable the [fox floating window](#fox-floating-window-all-options).

Whitelists are vendor-side admission lists; HuliCode cannot apply for or bypass them. If every permission is on yet you only see an ordinary notification, your device most likely is not on that vendor's whitelist yet — the fox floating window is the working alternative.

## Switch and permission guides

All of these are on the "Settings → General → Super Island" page; rows appear according to your phone:

- **Super Island** (on by default): turning it off also closes the brand island channels, keeping only ordinary live notifications (if enabled under [Background Running](/en/guide/background-run#live-notifications)).
- **Notifications are off**: the island rides on notifications. With Super Island on but notification permission off, this guide row appears on the page — tap it to enable (the row is hidden while Super Island is off). Turning the Super Island switch on also requests the permission once if it is missing.
- **Fluid Cloud / Live Updates permission**: this row appears on all Android 16 devices (not just OPPO, and even while the Super Island switch is off). If OPPO Fluid Cloud does not show, tap it to allow live-update notifications for this app in system settings; once allowed, the row subtitle says so and reminds you to check notification permission and the system Fluid Cloud settings. Older systems have no such row and rely on vendor whitelisting or ordinary live notifications.
- **vivo Atomic Island**: only on vivo / iQOO (regardless of the Super Island switch); tap it to open this app's notification settings. Atomic notifications themselves must also be enabled in system "Settings → Notifications & status bar → Atomic Island".
- **Xiaomi focus notifications**: only on Xiaomi / Redmi / POCO (regardless of the Super Island switch); tap it to open this app's notification settings and allow focus notifications / super island there.

## Fox floating window (all options)

On older phones or brands without a system island, use the chibi matrix fox floating window instead: **on by default, edge-docked, shown in foreground and background** (hidden until overlay permission is granted — see below). During a running conversation the full fox docks to the edge; **tap the fox to expand and open the info panel** (context breakdown system/skills/conversation, SSH connection status, remote load/memory/CPU, updated live; each line has its own switch below, all on by default — with all off, tapping the fox jumps back to the session), tap again to close it; tapping the fox in the background also expands the info panel. Drag to move (position is remembered); releasing at the left/right edge docks automatically; rotating or split-screen migrates it proportionally so it never ends up off-screen.

Enable "Fox floating window" at the bottom of "Settings → General → Super Island". If overlay permission is missing, the app jumps straight to system settings so you can allow "display over other apps"; afterwards the "Floating window permission" row on the same page shows the state and re-opens that settings page (the row only appears once the floating window is on). This is the same app-level permission as on the [App Permissions](/en/guide/app-permissions#display-over-other-apps) page; plugin overlays depend on it too, but plugins still need their own authorization.

Once enabled, these options appear (defaults in parentheses):

| Option | Description |
| --- | --- |
| Floating window permission | Shows whether it is granted; if not, tap to allow displaying over other apps in system settings |
| Floating window size (56 dp) | Fox icon size, 44–80 |
| Floating window opacity (95%) | 40–100; lower is more transparent |
| Only in background (off) | Show only after leaving the app; hides automatically when you return. Turn off to also show in the foreground |
| Edge dock (on) | When on: dragging all the way to the left/right screen edge and releasing docks immediately; releasing mid-screen auto-collapses to the nearest edge after a few seconds. Docked, the fox shows in full (never half-clipped); long-pressing/dragging the docked fox does not expand it — it drags as the small fox and docks or stays mid-screen on release; only a tap pops it expanded (still hugging the edge), tapping again jumps to the session |
| Show text (on) | Show status and session name; when off, only the fox icon is shown |
| Show status dot (on) | Colored dot for thinking / tool call / waiting approval / compacting / done / error |
| Info panel · Context breakdown (on) | Show system/skills/conversation share in the fox panel; off hides the line |
| Info panel · SSH connection (on) | Show SSH connection status in the panel; off hides the line |
| Info panel · Remote load (on) | Show load/memory/CPU in the panel; off hides the line |

## Let the AI change the configuration

Just ask in chat, e.g. "turn the super island off" or "turn the super island on". The AI reads and writes settings through the built-in [app-control skill](/en/guide/skills#built-in-app-control-skill) (the `appControl` tool):

- **The AI can change all Super Island and fox options**: `superIsland.enabled` (legacy `general.superIslandEnabled` alias) and `floatingWindow.*` (switch, size, opacity, background-only, edge dock, text, status dot, the three info-panel lines `floatingWindow.showContextInfo`/`showSshInfo`/`showRemoteStatsInfo`, position) are readable and writable; enabling either asks for strong confirmation. Permission states and device manufacturer are read-only so the AI checks first and guides you to grant them.
- **The AI cannot grant system permissions for you**: notification permission, Fluid Cloud / Live Updates permission, overlay permission, and the system focus-notification / atomic-island switches must be enabled by you in system settings; the AI can only tell you which page to open.

## Troubleshooting, in order

1. Is the "Super Island" switch on under "Settings → General → Super Island"? Is a conversation actually running (the island does not show while idle)?
2. Is notification permission on? If the "Notifications are off" guide row appears on the page, tap it to enable.
3. Check the brand's system switch: Xiaomi — allow focus notifications / super island; vivo — enable atomic notifications under system "Notifications & status bar → Atomic Island"; OPPO — allow this app in system Fluid Cloud settings, and on ColorOS 16 also allow live-update notifications via the "Fluid Cloud / Live Updates permission" row on the page.
4. Everything is on but only an ordinary notification shows: most likely the vendor whitelist has not approved the app yet (common on older Fluid Cloud and vivo Atomic Island), or your brand is not adapted. Enable the [fox floating window](#fox-floating-window-all-options) instead of toggling permissions repeatedly.
5. The fox does not show: confirm "Fox floating window" is on (default), "Floating window permission" is granted, and a conversation is running; if you turned "Only in background" on, it appears only after backgrounding. Tapping does not open info: make sure context/load data exists and the three info lines are not all off (with all off, tapping jumps back to the session).
The fox info panel shows every enabled item (context breakdown, SSH connection, remote load); tapping the fox in the background also expands it (the edge arrow widget stays foreground-only).
