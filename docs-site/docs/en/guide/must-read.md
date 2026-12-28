# Must Read

Before using HuliCode for the first time, please take a few minutes to read the important notes below. They affect your data, permissions, costs and code safety.

## 1. Bring your own model

HuliCode does not bundle models or lock you into a vendor. Configure your own API key and model under Settings → AI Config → AI Vendors before use. Model usage fees are billed by your chosen provider; check its pricing, quotas and privacy policy first.

## 2. Data and privacy

- API keys, chat history, workspace files, plugins and backups stay on this device, or in the remote server/sync location you configure.
- Messages, file contents and tool results you send to the AI are sent to your chosen model provider for processing.
- Check where data goes before using push notifications, backups, the message bridge, remote SSH or plugins.
- Logs, crash reports and backups may contain paths, conversations or credentials; inspect and redact them before sharing.

## 3. Permissions and AI execution

- Grant local container, terminal, storage, notification, overlay, accessibility and Shizuku permissions only as needed, and turn them off when not in use.
- BUILD / PLAN / AUTO modes and tool permissions control what the AI can do. Under AUTO, ordinary operations skip per-action confirmation and may run commands and edit files directly; explicit deny rules, destructive operations, and device/credential sensitive tools are still blocked or confirmed per call.
- Back up important projects or use [Checkpoints & Undo](/en/guide/checkpoint) first; AI can make mistakes, so review builds, deletions and releases manually.
- Root, Shizuku and accessibility permissions can control the host device; grant them only for trusted tasks.

## 4. Plugins and remote access

- Plugins run in a container subprocess and may read/write files, access the network or call host capabilities; install only plugins from trusted sources.
- Keep SSH credentials, Root/Shizuku access and bot tokens safe; remote commands, file operations and port forwarding affect your server.
- Do not keep high-privilege credentials on untrusted devices or public networks.

## 5. Acceptable use and responsibility

Follow applicable laws and third-party terms of service. Do not use HuliCode for unauthorized intrusion, cracking, attacks, infringement or malicious purposes. The software is provided “as is” and you use it at your own risk; AI output is not guaranteed to be correct, so verify important results yourself.

## 6. Troubleshooting

Check [Common Errors](/en/guide/error-codes) and [Logs & Troubleshooting](/en/guide/logs) first. When reporting an issue, include redacted error details, the time it occurred and steps to reproduce.
