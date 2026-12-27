# Message Push

"Settings → Permissions & background → Message push" pushes HuliCode task events to WeCom, DingTalk, Feishu, generic Webhooks or email, suiting reminders while away from the app or waiting on long tasks.

## Enabling Push

1. Turn on the "Enable message push" master switch.
2. Enable "Task completed", "Task failed" and "Waiting for approval" events as needed.
3. Enable and configure at least one push channel below.
4. Tap "Send test push" to confirm the configuration works.

Sending happens only when the master switch, the corresponding event switch and the channel switch are all on. External push is independent of in-app system notifications: once enabled it can send to external channels even with the app foreground; subagent sessions do not duplicate completion/failure pushes.

## Webhook Channels

Supported types:

| Type | Request content | Typical address |
| --- | --- | --- |
| WeCom | `msgtype=text` text message | Group bot Webhook URL |
| DingTalk | `msgtype=text` text message | Group bot Webhook URL |
| Feishu | `msg_type=text` text message | Group bot Webhook URL |
| Generic Webhook | JSON: `title`, `content`, `text`, `timestamp` | Self-hosted service URL |

After filling the bot's full Webhook URL, tap "Webhook type" to switch types. Non-zero platform error codes count as send failure, shown in the test result. Webhook requests follow [Network Proxy](/en/guide/proxy) settings.

## Email SMTP

After enabling "Enable email push", fill:

- **SMTP server**: e.g. `smtp.qq.com`, `smtp.163.com`, `smtp.gmail.com`.
- **Port**: SSL usually `465`, STARTTLS usually `587`.
- **Username / password**: QQ, 163, etc. usually need an authorization code rather than the login password; passwords are stored encrypted with Android Keystore.
- **Sender / recipients**: recipients can be multiple addresses separated by commas or semicolons.
- **Encryption**: SSL/TLS, STARTTLS, and none supported.

Email push connects via SMTP directly, bypassing HTTP proxies. SSL/STARTTLS verify both the certificate and the server hostname; with encryption set to none and a password filled in, only local relays at literal localhost/LAN addresses are allowed — public servers must use SSL or STARTTLS so the password is never sent in plaintext. Send failures show in the test result; the test email subject is "HuliCode test push".

## Push Content

- Task completed: session name, user request summary.
- Task failed: session name, user request summary, error info.
- Waiting for approval: session name, pending type (tool authorization, question, or plan approval).

Overlong text is truncated to stay within platform message length limits.

## Troubleshooting

- **Test push not received**: confirm master switch, channel switch and test button were all operated; check Webhook URL or SMTP config correctness.
- **WeCom / DingTalk / Feishu errors**: check the bot is enabled, the URL is complete, and platform rate limiting.
- **Email auth failure**: confirm port, SSL/STARTTLS and username/authorization code match; some mailboxes need SMTP service enabled in web settings first.
- **No automatic push**: confirm the corresponding event switch is on and the task is not a subagent session.

The push webhook URL and SMTP password are encrypted at rest with the system Keystore (legacy plaintext is re-encrypted at startup) and are not carried by backups without secrets.
