# Message Bridge

HuliCode natively connects various chat bots to sessions: send a message in chat to drive the current workspace's HuliCode session, model replies return to the chat verbatim, and images and files transfer both ways (channel permitting). Entry: "Settings → AI configuration → Message bridge". No plugin needed and no public callback address — every channel connects outbound from the app (long connection or long polling).

::: tip Bridge vs phone UI operation are different things
The bridge lets external QQ official bots / WeChat iLink bots drive HuliCode sessions. Ordinary "open phone QQ / WeChat and message a contact" is phone UI operation; the AI calls `PhoneControl` accessibility directly (with `Shizuku` to launch apps if needed) and does not configure or check the message bridge.
:::

## Supported Channels (11)

| Channel | Access method | Direction | Account cap |
| --- | --- | --- | --- |
| QQ official bot | QR-code binding, or manual AppID + AppSecret | Two-way | 5 per channel |
| WeChat | Phone WeChat QR authorization (iLink bot) | Two-way | 5 per channel |
| WeCom smart bot | Create by QR scan, or fill BotID + Secret manually (WebSocket long connection) | Two-way | 5 per channel |
| Feishu app | Create by QR scan, or fill AppID + AppSecret manually (long connection) | Two-way | 5 per channel |
| DingTalk Stream bot | ClientID + ClientSecret (Stream long connection) | Two-way | 5 per channel |
| Telegram Bot | Bot Token (long polling) | Two-way | 5 per channel |
| Discord Bot | Bot Token (Gateway long connection) | Two-way | 5 per channel |
| Slack app | App Token + Bot Token (Socket Mode) | Two-way | 5 per channel |
| Matrix | homeserver + username + password (or access_token, long polling) | Two-way | 5 per channel |
| WeCom (self-built app / group bot Webhook) | CorpID + Secret + AgentID, or Webhook URL | Outbound push only | 5 per channel |
| WhatsApp Cloud API | Phone Number ID + Access Token (template messages configurable) | Outbound push only | 5 per channel |

Multiple accounts can be online simultaneously with independent start/stop; tap "Add bot account" and choose a channel type to create one; each account can be renamed, connected/disconnected individually, logged out and deleted. Credentials live in host encrypted storage.

### Per-channel Setup

- **QQ official bot**: create a bot on the [QQ Open Platform](https://q.qq.com) first. Tap "Scan to bind QQ bot" and scan with phone QQ; afterwards you must still check the platform, bot ID and creator open_id (masked) in the on-device confirmation dialog and tap "Save and enable" before credentials are saved, the creator is allowlisted, and the account is enabled. Cancelling discards the new credentials and leaves the current setup unchanged. You can also fill AppID / AppSecret manually (manual entry is the owner confirming, so no extra dialog). In sandbox stage, configure test users or a sandbox group on the platform.
- **WeChat**: tap "Generate WeChat login QR code" and scan with phone WeChat; afterwards you must still check the on-device confirmation dialog and tap "Save and enable" before credentials are saved, the scanner becomes this account's owner, and the account is enabled. Cancelling discards the new credentials and leaves the current setup unchanged. When the server deems credentials invalid they are cleared automatically with a re-scan prompt.
- **WeCom smart bot**: tap "Create WeCom bot by QR scan" on the account and scan with the WeCom mobile app to create the bot, then check the on-device confirmation dialog and tap "Save and enable" before BotID / Secret are saved and the account is enabled; cancelling discards the new credentials and leaves the current setup unchanged (the QR code is valid for 5 minutes; do not screenshot or forward it, anyone who scans it can retrieve the Secret). You can also create a smart bot in the WeCom admin console and fill BotID / Secret manually. Official WebSocket long connection, no public callback needed. A scan-created bot is personal-use by default; switch it to multi-user in WeCom to share it with colleagues.
  A bot can hold only one long connection at a time: do not connect the same bot from another client or service at the same time, or the connections will kick each other offline. After a drop the app reconnects with backoff (at most about once a minute); the account counts as connected only once the status shows Connected. Deleting or disabling the account disconnects it immediately, no app restart needed.
- **Feishu app**: tap "Create Feishu bot by QR scan" on the account and scan with the Feishu mobile app to create the agent app, then check the platform, app ID and creator open_id (masked) in the on-device confirmation dialog and tap "Save and enable" before AppID / AppSecret are saved, the creator is allowlisted as owner, and the account is enabled. Cancelling discards the new credentials and leaves the current setup unchanged. You can also create a self-built app on the Feishu open platform, enable the bot and long-connection event subscription (`im.message.receive_v1`), and fill AppID / AppSecret manually.
- **DingTalk Stream bot**: create a bot app on the DingTalk open platform with Stream mode enabled, fill ClientID / ClientSecret.

The Feishu long connection keeps a single connection per app; do not connect the same app from another service at the same time or the connections will kick each other offline. After a drop the app reconnects automatically with backoff (at most about once a minute); the status shows "Connected" only once the connection is up. Deleting or disabling the account disconnects immediately, with no app restart needed. DingTalk Stream keeps a single long connection per bot; do not connect the same bot from another client or service at the same time or the connections will kick each other offline. After a drop the app re-registers and reconnects automatically with backoff (at most about once a minute); the status shows "Connected" only once the connection is up. Deleting or disabling the account disconnects immediately, with no app restart needed.
- **Telegram Bot**: create a bot via @BotFather for a Bot Token and fill it in; private and group text supported, images/videos/files transferable.
- **Discord Bot**: create an app and Bot in the Discord Developer Portal, enable Message Content Intent, fill the Bot Token and invite the Bot to your server.
- **Slack app**: create a Slack App, enable Socket Mode and event subscriptions, fill App Token (`xapp-`) and Bot Token (`xoxb-`).
- **Matrix**: fill homeserver address, username, password; an existing access_token can be entered directly (optional). After login it long-polls room messages.
- **WeCom (outbound only)**: two modes — self-built app with CorpID, app Secret, AgentID and send target (member userid, department, or `@all`); or a group bot Webhook URL pushing straight to the group. Inbound needs a public callback, unsupported here, so WeCom cannot send commands to drive sessions, only receive progress/result/approval pushes.
- **WhatsApp (outbound only)**: enable WhatsApp Cloud API in the Meta developer console, fill Phone Number ID and Access Token; free text within the 24-hour customer service window, approved template messages (template name and language) outside it. Inbound needs a public Webhook, unsupported here; push only likewise.

## How Sessions Are Split

Each bot account has binding options:

- **Per-contact sessions** (default): each person under this account has their own session set.
- **Fixed session**: choose a session in the current workspace on the account's "Fixed session" row; thereafter all messages to this account go there.
- **Fixed group chat**: the fixed-target list also lists AI group chats (shown as "Group: name"). Once selected, messages to this account go to the group commander for dispatch, and member replies, failure/interruption results and system notices return item by item.

A session or group chat can be occupied by only one account or person at a time. You can also send `/list` in chat to view workspace sessions, group chats and occupancy, then adjust with `/use` or `/bind`.

## Sender Allowlist (Owners)

**All channels deny by default**: only owners can drive the Agent through the bridge. Enter the QQ owner openid under "Sender allowlist (owners)"; other channels use one `kind:id` per line (e.g. `telegram:123456`, `discord:789`). Scanning to bind QQ/WeChat/Feishu never takes effect silently: after the scan returns credentials, the owner must confirm in the on-device dialog before the scanner becomes an owner (QQ/Feishu are added to the allowlist; WeChat becomes that account's owner; WeCom scan-to-create returns no creator, so fill in `wecombot:userId` in the allowlist or allow all sources). If the account already has credentials, the dialog states clearly that confirming overwrites them; unconfirmed credentials expire and are discarded after 5 minutes. Logging out or deleting a bot also removes the allowlist entry that bot's scan added; an ID that was added manually before the scan, or is still shared by another bot's scan, is kept. You can also enable "Allow chats from all sources", but management commands — approval (`/allow`), file retrieval (`/send`, `/file`), binding, mode switching (including unknown slash commands like `/auto`) — **always recognize owners only**; allowing all sources grants no management rights. Messages sent by the bot itself (bot echo) are dropped outright.

## Chat Commands

| Command | Effect |
| --- | --- |
| Send text directly | Executed by the currently bound session; auto-creates a session if none bound |
| `/new [title]` | Create and bind a new session; the previous session is kept, switch back with `/list` + `/use` (also `/新对话`). Bot session titles keep the account and time and are not renamed by the first message |
| `/list` | List current workspace sessions and occupants (also `/列表`) |
| `/use <index>` | Bind to an existing session (also `/用`) |
| `/bind [index]` / `/bind off` | Pin the account to a session / unpin (also `/绑定`) |
| `/unbind` | Remove current binding (also `/解绑`) |
| `/stop` | Stop the current session's running round (also `/中断`) |
| `/status` | View run status, tools called, recent output and pending items (also `/状态`) |
| `/allow [index]` / `/deny [index]` | Handle tool approval (also `/允许` / `/拒绝`) |
| `/answer <index[:content]>` | Answer the AI's question (also `/回答`, `/answer1:content`; commas in custom content are kept whole; in-app input also answers directly without entering the send queue) |
| `/approve` / `/refine` | Approve the execution plan / have the AI keep refining it |
| `/mode [complete\|stream\|summary]` | View or switch the current channel's reply style |
| `/send <path>` | Send a workspace file back to chat |
| `/announce [content\|clear]` | View, publish or clear the group announcement; after update all members read and reply (also `/公告`, `/群公告`; group bindings only) |
| `/files` | View group file list (also `/文件`, `/群文件`; group bindings only) |
| `/file <index>` | Send the specified group file back to chat (also `/取文件`, `/下载文件`) |
| `/rmfile <index>` | Delete the specified group file (also `/删文件`, `/删除文件`) |
| `/plan` / `/build` | Switch execution mode (regular sessions only) |
| `/compress` | Compress current session context (regular sessions only) |
| `/help` | Show all commands (also `/帮助`) |

Other `/`-prefixed commands (e.g. `/usage`, `/goal`, skill names) forward to the current session for execution; like the management commands above, they recognize owners only.

## Reply Styles

Configured per channel, switchable in settings or in chat with `/mode`:

- **Complete `complete`** (default except WeChat): waits for the round to end, assembles the reply and sends it back, splitting overlong text by paragraph.
- **Streaming `stream`** (WeChat default): pushes incrementally at paragraph boundaries during the round, without spamming.
- **Summary only `summary`**: sends only the round's last assistant text.

QQ official bots allow at most 4 passive replies to the same message within 60 minutes, so complete return is the default, reserving the last slot for the final conclusion.

## Adjustable Items

Under "Settings → AI configuration → Message bridge":

- **Account start/stop and connection**: connect/disconnect, rename, log out, delete per account; status shows connected/connecting/error/disconnected.
- **Fixed session / group chat**: pin each account to a session or AI group chat, or unpin back to per-contact sessions.
- **Sender allowlist (owners)**: all channels deny by default; QQ takes openid, others `kind:id`; or enable "Allow chats from all sources" (management commands still owner-only).
- **Per-channel reply style**: one row per channel in the reply-style panel; tap to cycle complete/streaming/summary; `/mode` in chat also switches the current channel.
- **"Processing…" notice**: toggle in general settings; when on, an in-progress notice replies first on receiving a message.
- **Credential updates**: each channel's credential rows can be refilled (empty keeps saved secrets); saving reconnects to apply.

## Attachments, Approvals and Questions

- Images or files users send download to the workspace `.hulicode/inbox/` in regular sessions and join the instruction as `@relative-path`; WeChat CDN media is decrypted before landing on disk. QQ, WeChat and Telegram support images, files and video (WeChat video received as `.mp4` files; voice not yet supported); Discord and Slack support attachment download; other two-way channels are text-focused. Outbound-only WeCom and WhatsApp receive no attachments.
- With a group chat bound, received attachments auto-join that group's file list for agents to read directly; group announcement and file management use the group commands in the table above.
- Bridge session replies include the round's "deep thinking" and "tool call" summaries; images, videos and files/documents the AI produces via `sendFile` / `generateImage` auto-return through the original QQ/WeChat channel after the round. Regular in-app sessions never auto-send to QQ/WeChat.
- When AI tool calls need confirmation, approval content pushes to the corresponding chat; reply `/allow` or `/deny`. Unprocessed after 4 minutes, it returns to the in-app confirmation dialog.
- AI questions and PLAN plan approvals likewise push to chat; reply per the commands.
- Native AI tools `ImBridgeStatus` queries bridge status and `ImBridgeSend` proactively pushes messages to bound bridge peers; they serve the bridge only — ordinary phone QQ/WeChat UI operation never calls them, using `PhoneControl` / `Shizuku` directly. In AUTO mode both auto-pass; other modes follow tool authorization rules.

## Troubleshooting

- **QQ won't connect / auth fails**: check AppID and AppSecret, and that the bot has usable message scenarios configured on the QQ Open Platform; sandbox stage needs test users or a sandbox group.
- **No response to messages**: confirm the allowlist contains your ID (openid for QQ, `kind:id` elsewhere), or enable "Allow chats from all sources"; management commands not responding usually means the sender is not an owner.
- **WeChat says already bound to another channel**: unbind on the phone first, then regenerate the QR code.
- **WeChat says login credentials expired**: tap "Generate WeChat login QR code" and scan again.
- **Messages not received or not executed**: confirm the account status is "Connected" and the app's main process is still running (the chat page must stay able to receive).
- **Telegram / Discord won't connect**: check the Bot Token and whether the network reaches the service directly (enable proxy if needed); for Discord also confirm Message Content Intent is on and the Bot is invited to the server.
- **Feishu / DingTalk / WeCom bot unresponsive**: confirm the app has bot capability and long-connection/Stream event subscription enabled, AppID/Secret (ClientID/Secret, BotID/Secret) are correct, and the bot is in the group or reachable by DM.
- **Slack unresponsive**: confirm Socket Mode is enabled, App Token and Bot Token are not swapped, and event subscriptions include message events.
- **Matrix login fails**: check the homeserver address (with `https://`), username and password; if an access_token is filled, confirm it has not expired.
- **WeCom / WhatsApp cannot send commands**: both are outbound-only channels and inherently cannot drive sessions inbound; for push failures check CorpID/Secret/AgentID and send target, or WhatsApp Phone Number ID, Access Token and template config (templates required outside the window).

Bridge owners are judged by full sender ID (Matrix: full `@user:server`; other users on the same server are never mistaken for owners). Bridge auto-approval applies only to ordinary read-only calls; Shizuku/Root/credential/high-risk strong confirmations and forced confirmation for reading outside the workspace/sensitive paths can never be blindly approved via bridge or notification — approve in the app (bridge/notification may reject). Plan approval notifications carry the full plan text; overlong plans or plans restoring AUTO likewise require in-app confirmation. Note: with "allow chats from all sources" on, any non-owner can chat and have the AI read and summarize current workspace files back to them — do not enable it in workspaces with sensitive code or secrets. Files returned via bridge are limited to inside the workspace and the group file directory. With "allow chats from all sources" enabled, non-owners still cannot borrow the owner's AUTO permission: when the fixed session is in AUTO, will return to AUTO after plan exit, or has an active goal, non-owner messages are refused. `/use` and `/bind` indices refer to the most recent `/list` output.

## Attachment and command notes

- Max 10 attachments per message; 50 MiB per inbound attachment/group file; 100 MiB per message; 500 MiB workspace inbox total.
- Chinese command aliases are supported for new/stop/approve/adjust/mode/get-file.
- Bridge auto-approval hard-capped tools: readFile, list, search, glob only.

## Scan-to-create security note

The WeCom/Feishu scan-to-create QR code **is itself a credential voucher**: whoever scans and confirms, the bot/app credential is returned to the polling device. Do not share screenshots of the QR code; only confirm on your own phone. For QQ/WeChat/WeCom/Feishu alike, scanned credentials never take effect silently: the owner must check the platform, bot ID and creator in the on-device confirmation dialog (protected by screenshot blocking) and tap confirm before anything is saved, overwritten, allowlisted or enabled; if you did not scan it yourself, tap Cancel and the new credentials are discarded. WeCom scan-to-create uses an unpublished endpoint and may break when the platform changes it, in which case enter BotID/Secret manually. Platform responses on bot channels are size-capped; abnormally large responses are rejected.
