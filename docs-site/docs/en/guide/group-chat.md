# AI Group Chat

AI group chat lets multiple agents collaborate in one group on complex tasks. Entry: the "Groups" tab in the bottom bar (Home / Chat / Groups / Files / Settings; tapping it opens the group list; the sidebar "AI Group Chat" entry remains); group records live in the app's private directory. The main bottom bar shows on the group list with "Groups" highlighted, and hides inside a group detail (same rule as chat detail), returning on the list.

## Groups and Members

- After creating a group you can set its name, avatar, color scheme, members and commander.
- Multiple default agents are built in; custom agents can be created with their own duties, system prompt, skills, vendor and model.
- The three-line menu at the group chat's top right slides in a full-height group info page from the right (a right-side drawer, no longer a bottom sheet), centralizing group management: group settings, group announcement, group files, choose commander, add members, remove from group. Tap the scrim, drag, press Back, or tap the close button to dismiss it; the drawer material follows the appearance theme's navigation bar style (Default / MIUI / iOS Liquid Glass).
- When adding members, agents already in the group are grayed out marked "Already in group"; removing opens the member list to choose who to remove.

## Commander Supervision

The commander coordinates the group:

- `@all` (including `@everyone` and the Chinese `@全体` / `@所有人`) is answered by the commander first by default: the commander replies first with its assessment and plan, other members do not jump in, and they only speak after the commander explicitly dispatches them; simple questions can be answered directly without dispatching everyone. This applies in both commander-coordinated and free-speaking reply modes; only in "@-only replies" mode does `@all` still have every member reply in turn.
- For ordinary messages or `@member` only, mentioned members reply directly; dispatched members' completion, failure or interruption results all return to the commander.
- The commander decides from member results whether to keep dispatching `@member`, retry, reassign, or answer the user directly.
- Each collaboration round hands member results to the commander for review; max rounds are adjustable in settings (1–20, default 12) to avoid infinite loops.
- Member failures, errors or interruptions are written to the group record and handed to the commander.

## Continuing in the Background

- After sending a message or updating the group announcement, the current task keeps executing in the background even if you leave the group UI; group turns auto-keep-alive like regular sessions (foreground notice + CPU wake lock), so backgrounding or screen-off does not interrupt the turn.
- Returning to the group UI auto-attaches to in-progress reply progress; messages and system notices generated meanwhile show in the group record.
- If a member reply fails or times out midway, the partial content already written is kept in the group record before the failure notice; when collaboration rounds run out, the commander summarizes the last round's member results.

## Group Announcements

- Open the three-line menu at the group chat's top right and choose "Group announcement".
- Saving an edited announcement writes it to the group record and has all members read and reply-confirm in turn.
- Clearing the announcement only writes a system record without triggering member replies.
- When agents execute group tasks, the system prompt auto-includes the current announcement so members know the group rules.

## Group Files

- Open the three-line menu at the top right and choose "Group files" for the file list.
- Multiple files upload at once, 100 MB per file; open to view or delete.
- Group files live under `hulicode/group_chat_files/` in the app's private directory (one subdirectory per group); group agents access them via read-only paths; only files inside that directory can be opened/deleted.
- Attachments received by a message bridge bound to the group auto-join group files.
- If group data files corrupt, the app recovers groups and members item by item as far as possible and restores history messages that cannot reattach as a "Recovered group chat"; when fully unrecoverable it does not overwrite the original data file, avoiding history being flushed by default data.

## Choosing the Commander

Open the three-line menu at the top right, choose "Choose commander", and tap a member to switch this group's commander immediately.

## With Message Bridge

In the [message bridge](/en/guide/im-bridge) you can pin a bot account to a group chat target; messages go to the group commander for dispatch, member replies and system results return item by item; group announcements and files apply to agents likewise.

## Group Settings and Default Model

Manage centrally under "Settings → AI Group Chat":

- **Group default model**: all agents share one model; an agent's individually set model overrides the default, unset agents follow the group default; with no group default either, they follow the global default model.
- **Reply mode**: commander-coordinated dispatch; free speaking (@-mentioned members answer first, proactive members supplement, commander only summarizes without dispatching — but `@all` still goes to the commander first for dispatch); @-only replies (unmentioned members stay silent, and `@all` has everyone reply in turn).
- **Max collaboration rounds** and message avatar/nickname display.
- **Agent list**: toggle each agent's enabled state; open to change avatar, nickname, personality (role setting), proactive speaking, speaking frequency and individual model.

## QQ Group-style Interface

- The group top is a member avatar row; status dots show online / busy / disabled; the group announcement displays above the message area.
- Typing `@` pops up member selection; tapping inserts `@nickname`; shortcut tags above the input box also @all or a member.
- While the group runs, the send key stays send — keep @-ing members or @all; new messages queue in order (queue count shows above the input box); stop is a separate small button above the input box, stopping the current round and clearing the queue.
- The top-right menu slides in the full-height group info page from the right: group avatar, name, member list and status, group rules, announcement, files and member management.
- Group rules are edited in group settings; all members follow them when speaking.
- Multiple groups can run simultaneously without cross-talk; stop affects only the current group. Announcement updates queue while busy.
- Input drafts are kept per group; scrolling up through history, new messages do not yank the list to the bottom.

## Timeouts and Queue Caps

- A member with no increments for a long time (about 4 minutes) is judged hung and fails fast; but tool execution (e.g. web lookup, search) does not count as idle, so long tools are not killed by mistake, with an overall round cap as backstop. Failures show as system messages; other members and the commander continue.
- Queued group announcements keep only the latest; a full queue never drops it. Stop only stops the member-reply round; queued announcements still save and take effect.
- Queued sends while running cap at 20 per group; beyond that you are prompted to wait for the current round.
- Each group keeps the latest 1000 messages with per-message length caps, avoiding unbounded history slowing opening.

Entry: tap "Groups" in the bottom bar to open the group list, then tap a group; you can also open AI Group Chat from the sidebar.
