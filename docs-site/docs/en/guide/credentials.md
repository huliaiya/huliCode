# Credential Management

Credentials come in two kinds: Git platform credentials (for clone/push) and generic credentials (server logins, API keys, etc.). Entries: "Settings → AI Configuration → Credential Management", "Credentials" in the chat page top-right "⋮" menu (credentials page only), or the key icon at the Git page top right for "Credentials & Identity" (identity/credentials tabs). Git-side details: [Git Version Management](/en/guide/git#credentials-and-identity).

## Git Platform Credentials

- Add grouped by platform: GitHub, Gitee, GitLab, GitCode, Bitbucket, Coding, self-hosted Gitea/Forgejo, and generic (any domain). GitHub/GitLab one-tap device-code authorization, Gitee one-tap authorization-code flow (the exchange proxy retries across a custom domain and workers.dev, switching entries on network hiccups; if verification then fails due to network, the token is still saved as unverified instead of forcing re-authorization), other platforms get official "Create token" entries with steps; manual tokens remain.
- GitHub one-tap authorization uses the GitHub App (hulicode-app) device flow: token permissions = the app's fine-grained permissions ∩ repositories selected at install time. The browser opens with the device code pre-filled; right after authorizing, the app checks the installation (not installed / selected repositories only / missing write permissions are flagged with a fix-up guide), and installing with **All repositories** is recommended. The app needs Contents, Workflows, and Repository creation (least privilege; legacy Administration also works) read/write, and permission changes must be accepted in the installation settings. Maintainer setup: [Deployment](/en/deploy/github-auth). The AI never sees the token: repository creation runs host-side via the built-in `githubRepo` tool and `git push` credentials are injected automatically. A 403/404 on create/push usually means the app is not installed, the repo is outside the installation, or a permission is missing — ask the AI to check with `githubRepo` status first.
- Generate new SSH key pairs or import existing private keys; "Test connection" before saving validates token validity, permissions and network, distinguishing token errors, insufficient permissions and network failures.
- Multiple accounts per platform; clone/push matches platform and account by remote address, asking you to choose on multiple matches, never mixing tokens across platforms. Tokens show only trailing masks, stored encrypted, never in logs/screenshots/plaintext export.
- Credentials live in the app's private directory, not the container filesystem; Git inside the container requests a single credential from the app by domain, prompting your approval on match (same domain auto-passes for 1 minute after approval). Under remote SSH, "Auto-inject credentials" is on by default (an explicit off from older versions is kept), with the switch fixed at the top of the credentials list (visible from the chat-menu entry too, disabled while no remote is connected). When on, all saved HTTPS Git credentials sync in full (one per host, OAuth refreshed first if expired, locally deleted ones removed remotely) and inject automatically before commands, terminals and workspace activation, so `git push`/`clone` works from any directory without a username prompt. Tokens are written only via SFTP to a private remote file (0600), never into command lines/logs or the server's global Git config; switching off, disconnecting or changing servers cleans the remote file up. General credentials still inject locally only and are not sent to the remote.
- One-tap authorization tokens refresh automatically on expiry; rotated tokens are journaled encrypted before being stored, so a failed write or a killed app never loses them — they recover on next use without re-authorizing. Credentials on custom ports (e.g. `git.example.com:8443`) are stored and matched per port, never mixed with the same account on 443. Remote auto-inject no longer asks on first entry or per server; a failed toggle never writes the switch back to off.

## Generic Credentials

The generic credentials area at the top of the credentials page adds manually: name, server address, username (optional), password/key, note and type. Stored encrypted on-device, listed masked only.

When the AI needs a new credential:

1. It first asks about purpose, server address, whether a username is needed, and type.
2. Then a form pops up prefilled with known items; you fill only the secret — **the AI never sees plaintext**.
3. Before use it asks your approval (the dialog states the purpose; if the AI gave none it says so explicitly and you decide); once approved the secret injects into container environment variables for commands to reference. Concurrent requests queue and prompt one by one; after a rejection a new request prompts again instead of being silently refused. A dialog left untouched for 5 minutes times out, and the AI reports timeout / credential-not-found as such rather than claiming you rejected it.
4. If you edit/rename the credential manually, injection auto-refreshes to the latest value; commands just re-`source` the env file.
5. The approved env file auto-expires and deletes after 2 hours; re-approval is needed after expiry. The AI can revoke injection early when done.

`manageCredentials` writes confirm per call, cannot be remembered, and never silently pass under AUTO; approval prompts show old/new values of sensitive changes (secrets masked).

## Credentials in Backups

Excluded from backups by default. Only with "Include credentials" checked and a passphrase of at least 12 characters do generic credentials and Git credentials (tokens and SSH private keys) travel with the encrypted backup, never in plaintext. Import preview shows credential counts with separate restore selection. See [Backup and Restore](/en/guide/backup).

Git tokens live only in encrypted metadata in the host-private directory; the old base64-obfuscated derived file is merged into the encrypted metadata at startup and deleted, and no second token copy is written again. Approved credential env files are removed by a scheduled expiry cleanup when their TTL lapses (even while the app keeps running), without waiting for the next action or a restart.

> If you already pasted a secret in chat and the AI saves it with `add`, the plaintext exists only in that turn's memory: stored chat history, later history replay, and plaintext backups all mask the argument. The popup form remains preferred, as the AI never sees the plaintext there.
