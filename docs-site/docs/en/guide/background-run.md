# Background Running

"Settings → Permissions & background → Background running" centrally manages the app's background behavior and reminders.

## Background Keepalive

When on, a foreground notification shows, preventing the process being terminated when the app backgrounds. Even with no terminal sessions and the AI idle, the process stays alive; after system recycling and rebuild it auto-restores this resident state. Tap the notification to return to the app home.

Enable before long tasks like builds.

On Android 14+ the keepalive foreground service uses the specialUse type, so it is not subject to the dataSync cumulative 6-hour timeout that used to drop protection mid-run on long background tasks. If starting the foreground service from the background is rejected (for example a bot-triggered task, or re-registering after an OEM kill), an exact alarm retries the start one minute later under the system exemption. Swiping the app away or one-tap cleaning while a task is running no longer locks keepalive into the suppressed state; the running task's registration restores it.

::: tip Auto-keepalive while the AI executes
Even with this switch off, when the AI starts executing it auto-lights the same resident notification and keeps the CPU awake (avoiding reply interruption and stuck tools after screen-off), retracting automatically when all sessions' tasks end; keepalive stays up across queued follow-ups, notification-triggered turns, commands/compaction, and goal Pro retry backoff, and relaunches itself if the system reclaims it mid-run. Manually enabling means "resident even when idle": keep it on if background commands you run yourself in the terminal must not be interrupted. AI-run keepalive registers the foreground service under its own independent owner and neither impersonates nor changes the manual resident switch: when tasks end it releases only its own share — with the manual switch on the service stays resident, with it off it retracts when tasks finish.
:::

## Keep Screen On

When on, the screen does not auto-sleep while the app stays foreground, suiting continuous observation of AI tasks or terminal output. Switching to another app or home auto-disables it, without affecting system auto-lock settings or needing extra authorization.

Long use drains more battery; better plugged in.

## Block Screenshots & Recording

On by default. While on, screenshots and screen recording cannot capture the app (main window, bottom sheets, confirmation dialogs, menus and other separate-window overlays — including credential approval dialogs — plugin overlays and the fox floating window alike; captures come out black or are refused by the system), keeping conversations, credentials and other sensitive content from being captured. To take a screenshot yourself for feedback, turn it off on this page; it takes effect immediately without restarting the app. Turning it back on afterwards is recommended.

## Agent Completion Notifications

On by default. With the app in background, AI completing a round or interrupting abnormally (errors, loop-judging interrupts, retry exhaustion, being interrupted by the system or network while backgrounded, etc.) pops a system notification naming the session and result; tap to go straight to that session. Multiple sessions each get their own notification, never overwriting. Cancelling on purpose yourself (tapping stop, deleting the session) does not post an interruption notification.

No pop while viewing that session in foreground; viewing another session still reminds. Needs system notification permission; without it, enabling the switch under "Settings → Permissions & background → Background running" guides authorization.

## Live Notifications

When on, while the AI works in the background a live progress notification shows what it is doing ("Thinking", "Searching the web", "Running a command", etc.). Multiple simultaneous sessions merge into one, listing each session's status line by line. Returning to foreground or all tasks ending retracts it automatically.

This page's live notification shows only while the app is backgrounded; the conversation you are viewing is never disturbed. The exception is Super Island: adapted brands (Xiaomi / vivo / OPPO) post the island notification in the foreground too while Super Island is on; other brands get no resident foreground notification. See [Super Island & Fox Floating Window](/en/guide/super-island#per-brand-channels-and-whitelist-limits).

Whether the system promotes it to the status bar / lock screen (top "island" on some models) depends on system version: **Android 16 and above** (e.g. ColorOS 16) displays it as a live notification; lower versions show an ordinary notification.

To put the status on the system super island (Xiaomi focus notifications / vivo Atomic Island / OPPO Fluid Cloud), the switch and permission guides are under "Settings → General → Super Island" — a separate switch from the live notification here: turning the super island off keeps only this ordinary live notification. See [Super Island & Fox Floating Window](/en/guide/super-island).

## Authorization Approval Notifications

On by default. When the AI blocks waiting for your confirmation, a high-priority heads-up notification pops in both foreground and background, covering tool authorization requests (e.g. running commands, rewriting files), questions to you, exiting plan mode awaiting plan approval, container Git credential requests (approve or fill in), and AI requests to add/use a generic credential. Each approval gets its own notification with the session name and a request summary, so simultaneous approvals never overwrite each other; tapping goes straight to that session with the approval dialog, and handling it retracts that notification. Each request alerts only once.

Notifications carry buttons directly: tool authorization short enough to read in full while collapsed shows "Deny" / "Allow" ("Allow" passes this once only, no remembered rule), and ordinary plan approval shows "Approve" / "Deny"; strong confirmations (high-risk/credential tools, plans that restore AUTO on approval, etc.) or approvals whose text is too long to read while collapsed carry no "Allow"/"Approve" button (only "Deny", with an explicit note) — tap into the app to read the full details and confirm there, preventing blind approval without expanding. Saved Git credential approval and generic credential use show "Deny" / "Allow", and single-question single-choice options (up to 3, including option descriptions, when short enough to read while collapsed) become answer buttons — one tap completes it without returning to the app. Adding/filling a new credential needs secret input, so its notification only carries "Deny"; allow requires tapping into the app. Multi-choice/multi-question prompts are handled in-app via the tap. Buttons target only the notification's corresponding approval request; once cancelled or handled, old buttons never approve later requests.

No pop while viewing that session in foreground, avoiding disturbing the conversation you watch; viewing another session still reminds. Credential approvals already show a global dialog while you are focused on the app, so no duplicate notification is posted; it appears when you switch to background — or while the app is unfocused in split-screen/freeform — and retracts on return. Credential notification text puts the host/account (or server/account/name) first and the session name last, so the collapsed notification still shows who you would be approving. Ordinary approval notifications show only a redacted public version on the lock screen, without session names or approval details; tapping Allow/Approve or a question option while locked is intercepted and approves nothing (Deny/adjust still works), the notification is kept, and it can be handled directly after unlocking. Credential notifications are stricter: hidden entirely on the lock screen (neither content nor Allow/Deny buttons), and only become visible and actionable after unlocking; some models may still show an app icon/notification count on the lock screen, and raising the channel's lock-screen visibility in system settings overrides the hiding — even then, tapping Allow while locked never approves.

Note the system settings also have an "Authorization approval" notification channel layer: if the channel is separately disabled or silenced, approval notifications will not pop. Then a guide row "Approval notification channel off or silent" appears below the approval switch on the "Background running" page; tap to open/un-silence the channel in system settings, and pending approvals re-pop.

::: tip Android 13 and above
First enabling switches needing notification permission (background keepalive, agent completion, live, authorization approval) first requests the "Notifications" permission. If the system cannot pop the prompt (permission previously turned off or denied), a dialog appears; tap "Go to settings" to enable manually. Switches do not take effect before permission is granted.
:::

## Battery Optimization

Wake locks are only held while work is actually running: with resident keepalive on but no AI / terminal / SSH task active, only the foreground notification remains to protect the process, and the CPU and Wi-Fi are no longer kept awake, so the CPU can suspend with the screen off. Locks are taken automatically when a task starts and released when all tasks end. A finished background command no longer holds keepalive just because its shell tab remains (sending another command in that tab re-registers it).

Idle polling is throttled across the board: remote SSH system stats pause in the background and sample immediately on return to foreground; sync mount probes stretch from 15s to 90s when idle; remote file watching backs off from 2s to 20s while nothing changes and snaps back on change; the local file-watch fallback scan goes from 10s to 30s; IM long polling (Matrix / WeChat / Telegram) uses exponential failure backoff capped at 60s with a 1s minimum round interval; offline waiting is event-driven instead of polling every 500ms. The IM streaming-progress interval now respects its configuration (1000-10000ms, default 2500).

## External Message Push

Beyond system notifications, configure WeCom, DingTalk, Feishu, generic Webhook or email push under "Settings → Permissions & background → Message push", supporting task completion, failure and approval-waiting events; see [Message Push](/en/guide/push-notifications).

System permissions (install unknown apps, storage, battery optimization, autostart, Shizuku) are in [App Permissions](/en/guide/app-permissions).

## AI Keeps Executing After Backgrounding

Backgrounding the app, even if the system recycles the chat UI under memory pressure, does not interrupt running AI tasks; reopening auto-returns to the original session and reattaches to in-progress replies and tool progress.

Swiping the app away in recents while a task is running no longer drops keepalive — the task keeps running in the background; with nothing running, swiping stops persistent keepalive. If the whole process is still killed by OEM power management, tasks do interrupt and do not auto-resume; follow the next section to reduce the odds.

If backgrounding gets the link reclaimed by the system or a network switch breaks a streaming reply midway, the round no longer just dies: the app clears the partial text/thinking and resends the whole request per the retry count in Preferences (this may bill once more; set retries to 0 to disable). Structured server errors and certificate/local-policy rejections are still not resent, and tools that never ran are not re-executed. While offline it keeps waiting for the network to return before continuing retries (longer waits in the background), sending nothing and burning no retry budget meanwhile; the post-content resend limit is also wider in the background than in the foreground.

## Network Drops After Backgrounding

After backgrounding for a while, AI conversation may interrupt with "Network connection lost". This is Android's normal power-saving restriction on background apps: when not foreground, the system **freezes** the process; while frozen it can neither receive nor send data, and established connections are cut. This is unrelated to screen on/off.

**Note**: changing the system power policy to "Unrestricted" usually does not fix this — it only lifts "low power / app standby" limits, not process freezing; and with the screen on the system never enters low power anyway, so changing it shows no effect.

Set up in this order; most cases improve markedly:

1. **Enable "Background keepalive" above**, keeping the resident notification (do not dismiss it).
2. **Lock this app in the recents screen** (per-model steps below); do not swipe it away — swiping often equals force-stop.
3. **Set this app to "Unrestricted / Not optimized" in system settings, and allow autostart**.

### Common Brand Settings Paths

Background and power-saving entries differ by brand; search system settings top for "autostart", "background", "power saving" if not found.

| Brand | Key path |
| --- | --- |
| Huawei / Honor | App launch management → turn off auto-manage → in "Manual management" enable "Allow autostart", "Allow secondary launch", "Allow background activity"; pull down the recents card to lock |
| Xiaomi / Redmi | Power & battery → settings top right → App smart power saving → select this app → Unrestricted; App settings → Authorization management → Autostart; long-press recents card to lock |
| OPPO / OnePlus / realme | Apps → App management → this app → Battery usage → Allow background activity; Apps → Autostart; Battery → More settings → Optimize battery use → Don't optimize; lock recents card |
| vivo / iQOO | Apps & permissions → Permission management → All permissions → Autostart; Battery → Background power management → Allow high background power; lock recents card |
| Samsung | Battery and device care → Battery → Background usage limits → add this app to "Never sleeping"; Apps → this app → Battery → Unrestricted |
| Stock Android etc. | Battery → Battery optimization → this app → Don't optimize; if it also drops with screen off, Wi-Fi → Advanced → Keep Wi-Fi on during sleep → Always |

Brand paths change across system versions; your phone's actual UI wins.

### A Few More Possible Causes

- Some systems **separately restrict background networking** beyond power policies; confirm this app is not banned from background network.
- Two or three days after boot, background management tightens; rebooting the phone often improves things markedly.
- **Long AI replies interrupting in background is expected**: when the model outputs nothing for long, intermediate gateways may cut idle connections, which the app cannot fully prevent; returning to foreground auto-retries.
- Swiping the app away from Recents while a task runs keeps keepalive and the task continues; with nothing running, keepalive stops and is not revived by watchdogs or periodic work until you open the app again. A dismissed approval notification silently returns to the shade after about 90 seconds while approval is still pending.
