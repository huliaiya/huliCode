# Backup and Restore

"Settings → Backup & restore" exports app configuration, chat history, credentials and workspace files as an encrypted archive, and restores from backups. Export and import show progress bars with percentages; export advances through metadata, workspace files, chat/todos, plugins and encryption stages, import through preview/decrypt, session messages, workspace files and metadata restore.

## Export

Check the export scope at the page top: AI vendors, connections & sync, chat history, MCP servers, authorization rules, app settings, workspace files, skills, memory, prompts, plugins, AI group chat, appearance assets (background image/custom font), network backup targets, SSH host keys & login keys, IM bridge config, session attachment files (off by default), auto-backup settings, include secrets, include credentials. Secrets of backup targets/SSH keys/IM channels/auto-backup password enter the backup only with "Include secrets" plus passphrase encryption; otherwise only structure travels and local secrets are kept on restore. Restored IM bridge accounts are disabled by default (avoid fighting the old device for login) and must be re-enabled manually; restored auto-backup settings stay off until you reselect a folder (folder grants do not migrate). App settings also cover nav-bar style, interjection mode, Goal Pro, Super Island/floating fox, etc. Check states are remembered for next time. "Memory" is checked by default and includes global memory plus remote/private project memory (symlinks are not followed); local project memory lives in the workspace `.hulicode/memory/` and travels with workspace files when those are checked. Session-only packages never include memory.


If plugins declaring backup data are installed (e.g. "Backup Assistant"), a plugin-data switch appears at the scope's end. When on, plugins write extra data — memory, skills, MCP config, subagents, etc. — into the backup package on export, restored from the same package on import. The plugin-data switch requires "Backup & restore events" authorization in plugin details first; unauthorized it cannot turn on. The switch affects export only; import restores per plugin sections actually present in the package.

**Workspace files are off by default**; enable manually when needed. It packages the current environment's workspace files: internal workspaces in local mode, and remote server workspaces over SFTP in SSH mode (export fails loudly if SSH is disconnected instead of silently exporting empty workspaces), including `.git` directories, so repository history and unpushed commits restore fully. **Cross-environment restore**: a backup exported in SSH mode restores onto a new phone with only the local container (files land in same-named local workspaces and sessions reattach instead of going offline), and a local-container backup restores into an SSH environment (files upload over SFTP to same-named server workspaces); same-server phone switches reattach sessions by workspace name. Restoring into SSH requires SSH to be connected at import time. External workspaces added via "Add external workspace" are original directories on your device and are not packaged. Exclusions are each workspace's own `.gitignore` plus sync's default ignore list (`node_modules`, `build`, `dist`, etc.); symlinks are not backed up (export opens files without following links at any level, so links planted from inside the container cannot carry app-private files into a backup), and hardlinked files are likewise skipped and listed in the export warnings (detected by link count locally and on the server for remote workspaces, with a warning when detection is unavailable); a `.git/config` over 1 MiB is skipped with a warning instead of being silently dropped. Workspace files regain their executable bit on restore, so scripts run directly after restoring. `.git/hooks`, `.git-credentials` and `.netrc` are never backed up; on plaintext export/auto-backup, secret files such as `.npmrc`, `.aws/credentials`, `.ssh/`, `.kube/`, `id_ecdsa` private keys, `.p12/.pfx` and kubeconfig are blocked by name/path (large and binary files are also stream-scanned in full; if a workspace contains `.git` history objects (objects/pack — history may hold secrets from deleted files and cannot be content-scanned to prove otherwise), plaintext export is refused outright, set a passphrase to encrypt), plaintext backups containing them are rejected on import, and encrypted backups may include them. and `.git/config` is included only in sanitized form (remote URLs stripped of account tokens, command-executing config keys removed), so restored remotes re-authenticate through the credential system; import blocks these entries too, even if a malicious backup contains them. Container profiles in a backup are sanitized on restore: mounts pointing at app-private directories and root-switching launch arguments are stripped, so a backup cannot bind the credentials directory into the container.

::: tip Prefer Git for code backup
Git repositories already preserve code and history fully; this export suits an extra fallback rather than primary code backup.
:::

Tapping "Export backup" pops a passphrase dialog (entered twice to confirm against typos; show/hide toggle available):

- **With passphrase**: AES-GCM encryption with 600,000 PBKDF2 iterations for new backups; the backup file header self-describes format version, KDF parameters (salt and iterations), nonce and plaintext checksum. Passphrase at least 12 characters (importing old backups, including 210,000-iteration headers, v2 and earlier formats, is exempt).
- **Empty**: outputs a plaintext tar.gz; but with "Include secrets", "Include credentials" or plugin data checked, empty is disallowed (plugin data is plugin-defined and may contain secrets that cannot be stripped item-wise) — the dialog blocks directly without creating an empty file first.

Exported packages contain credentials like API keys, saved via the system file picker to your chosen location. After writing, the backup is immediately test-decrypted locally; failed verification errors and rewrites on the spot, never exporting a file it cannot open itself. Repository bindings also enter the backup with chat sessions.

"Include secrets" is off by default: off, the backup excludes API keys, SSH passwords and proxy passwords, and strips MCP environment variable/header values, launch arguments (`--key`, `--header "Authorization: …"`, etc.) and tokens in addresses (including account/password and query/fragment tokens in vendor API addresses), plus container config environment variable values (keys kept for refilling). Checked, a backup passphrase of at least 12 characters is required, and those secrets encrypt with the passphrase alongside the backup content.

"Include credentials" is unchecked by default: checked, a passphrase of at least 12 characters is required, and generic credentials (server logins, API keys, etc.) plus Git credentials (tokens and SSH private keys) encrypt with the passphrase into the backup, never in plaintext; unchecked, credentials stay out. Import preview shows credential counts (generic / Git separately); "Include credentials" is separately checkable among restore categories, with overwrite-or-merge-keep conflict handling. Git credentials exported by old versions via "Include secrets" still import normally.

::: danger Remember the encryption passphrase
Encrypted backups cannot be decrypted or recovered if the passphrase is lost; there is no backdoor or recovery path.
:::

## Import

Restoring from a backup file **merges by default**, without clearing existing data; some categories offer an overwrite policy, and checked workspace files overwrite same-named workspaces directly (see the warning below). Enter the corresponding passphrase; unencrypted backups leave it empty. Import auto-detects plaintext vs encrypted from the file header: entering a passphrase for a plaintext backup still imports fine, and leaving it empty for an encrypted backup prompts for the export passphrase. Encrypted (AICODEBK header) and plaintext backups exported by upstream AiCode also import directly with the passphrase set at upstream export. Merge only adds what is missing and never overwrites existing data: MCP servers, authorization rules, chats, remote mounts, model parameters and skill/prompt files only append entries missing locally, plugin enable states and the disabled-skills list are not toggled, and app settings are not applied at all under merge (choose overwrite to apply backup settings). Before restoring credentials, approved container environment injections of generic credentials are revoked; after restore, re-approval is needed before re-injection, so new secrets never enter the container unapproved.

App settings are judged by the backup's actual content (not just in-package self-reported markers): when it actually carries theme, default/title/image models, language, push, proxy, container, execution mode, etc., preview lists an "App settings" category, restored only when checked; with proxy, push webhooks, container config, execution mode, active backend or AUTO permission mode it is a high-risk category unchecked by default and requiring second confirmation; the active backend is accepted only if registered on this device. A container profile inherits local environment secrets only when it is identical to the local same-id profile except for env; changed bindings/args/rootfs do not inherit. Backups without app settings (including standalone chat-history exports) keep current app settings on import, never overwritten by defaults. Restoring app settings from a secrets-excluded backup keeps local values for stripped secrets — proxy passwords, SMTP passwords, webhook URLs, container environment variables — when targets match.

Encrypted backups fully decrypt and verify per header parameters before preview; confirming restore reuses the verification without re-decrypting. On "Incorrect passphrase", re-enter it in the dialog and retry without re-selecting the file; the preview shows whether secrets are included (without secrets, provider API Keys are empty after restore and must be re-entered), and a write failure in one restore category reports that category and rolls back instead of claiming the file is invalid; errors distinguish **wrong passphrase**, **corrupted file (checksum mismatch)**, **version too new** and **not a HuliCode backup file**, with next steps. Decryption failure produces no half-restored state; existing config is unaffected. Larger backups need enough internal app storage for the temporary archive; temp files clean up on completion, cancellation or failure.

If the backup contains workspace files, a "Restore workspaces" picker pops first listing each backup workspace (name and file count) to check which to restore; then restore-category preview checks data categories to restore.

Preview follows the package's actual content (not just self-reported markers). MCP servers, authorization rules, credentials, plugins, remote connections, workspace files, skills, memory and prompts are **high-risk categories unchecked by default** (restored memory enters the prompt summary, a persistent instruction surface) (may execute commands, loosen permissions or overwrite files); manually checking then tapping restore first pops a warning requiring second confirmation. Restored MCP servers are all disabled by default; enable manually in settings before they run. Plaintext (unencrypted) backups actually containing credentials or secrets are rejected outright on import; exports without "Include secrets" strip MCP environment/header values, launch arguments and address tokens, and container environment values. Vendors with custom API addresses are likewise high-risk unchecked by default; on restore, if the API address is a different origin from local, locally kept API keys are cleared rather than sent to the new address. Symlinks in skill/prompt directories are not followed into backups, and restore never follows links to overwrite other files.

::: warning Restoring workspaces overwrites directly
Checked workspaces overwrite files in same-named workspaces of the current environment (local container or SSH server) irreversibly. With no same-named workspace, one is auto-created then written, so device switches, reinstalls and cross-environment (SSH↔local container) restores lose no data.
:::

Preview also reports how many files export skipped (single oversized, binary or unreadable files are skipped and recorded instead of failing the whole export; exceeding total item limits cancels export explicitly instead of silently truncating). Restore side effects of plugins, credentials, MCP, app settings and workspace files (plugin finish callbacks, MCP OAuth bindings, credential-injection revocation, newly created workspaces) cannot be fully rolled back; preview lists them and requires second confirmation. After import, a summary lists counts actually written: vendors, credentials, remote connections, remote mounts, chat sessions, chat messages, todos, MCP servers, global authorization rules, skills, memory files, workspace files. Memory restore accepts only the global and private-project path shapes; under the merge policy existing same-named files are skipped, only overwrite replaces them, and the memory list refreshes on the next turn after restore.

Chat sessions return to their backup-time workspaces: same-named local workspaces restore directly there; without one, an empty workspace is auto-created and sessions attached (same logic as "Restore workspaces" auto-creation), so sessions from different workspaces never pile into one place after device switches or reinstalls.

## Sessions-only Export (Session Packages)

The export page also offers "Export all sessions": only chat sessions, messages and todos, without settings, credentials, plugins or workspace files, optionally passphrase-encrypted. Suits migrating conversation records to another device or container without other data.

"Import session package" imports the package's sessions into the **current workspace**:

- A confirmation dialog before import lists the target and package data volume; group chats and plugin external sessions do not migrate.
- Import is idempotent: re-importing a session package exported from the same container skips already-imported sessions as a group (first import wins), creating no duplicates.
- Without an available workspace or initialized execution environment, import is impossible; switching workspace or execution instance during import aborts it, requiring restart.
- Sessions' AUTO (auto-approve) permission mode downgrades to normal mode after import; re-enable in-session when needed.

## Network Backup

Beyond local file export, upload backups straight to the cloud or pull them back to restore. The backup page bottom has "Local backup / Network backup" tabs: local manages export scope and export/import, network manages backup targets. On "Network backup", tap "+" at the top right to add **backup targets**, two kinds:

- **WebDAV**: server address (with path, e.g. `https://dav.jianguoyun.com/dav`), remote directory, username and password. Addresses must use `https` (loopback excepted), avoiding plaintext password and backup transmission.
- **Object storage (S3)**: service address, region, bucket, Access Key / Secret Key, optional Session Token and object prefix, path-style addressing toggleable. Compatible with AWS S3, Cloudflare R2, Alibaba OSS, Tencent COS, MinIO and other S3-compatible services. Public addresses must use `https`; `http` only for LAN/loopback addresses (e.g. LAN MinIO).

Each target can "Test connection" to verify config. Once configured:

- **Upload to cloud**: exports the currently checked backup and uploads to the selected target; a passphrase of at least 12 characters must encrypt it first — plaintext upload unsupported.
- **Restore from cloud**: lists backups on the selected target (newest first); pick one to download and restore, same flow as local file import (passphrase verification and workspace selection included).

Each target card bottom has "Upload" and "Restore" buttons; tap the card to edit, swipe left to delete.

Remote file names look like `hulicode-backup-<timestamp>.tar.gz`. Passwords, Access Keys, Secret Keys and Session Tokens in backup targets are encrypted by the system keystore (Android Keystore; legacy plaintext Access Keys migrate on next save), independent of the backup's own encryption passphrase. Decryption failure is reported explicitly and never overwrites the stored ciphertext; leaving a secret blank while editing does not clear the saved secret. WebDAV/S3 lists show only entries belonging to the selected target directory/prefix, and download/delete use the target snapshot from when the list was loaded — reload the list after editing a target.

::: warning Cloud backups also contain credentials
Upload forces passphrase encryption; but a lost passphrase is equally unrecoverable — keep it safe. Plaintext backups uploaded by old versions containing credentials or secrets are rejected on restore.
:::

## Automatic Backup

The local backup page has an "Automatic backup" group below (off by default): turn on "Enable automatic backup" and choose a backup directory, and the app writes backups there on a schedule without manual export each time.

- **Frequency**: daily or weekly; tap to switch.
- **Keep count**: 7 by default; tap to step up (cycles 1–30). Older automatic backups in the directory are pruned beyond the keep count.
- **Backup directory**: picked via the system directory picker; enabling without a directory prompts you to choose one first.
- **Back up now**: write one immediately instead of waiting for the schedule.

Automatic backups always cover vendors, connections & sync, chat history, MCP servers, permission rules, app settings, skills, prompts, **memory, model parameters**, the plugin list, AI group chat, appearance assets, backup-target/SSH-key/IM-bridge structure (without their secrets) and auto-backup settings (not plugin-provided backup data sections), **exclude workspace files and session attachments**, and always strip secrets and credentials (file names look like `hulicode-backup-<timestamp>.tar.gz`).

- **Set an auto-backup password** (recommended): at least 12 characters, stored encrypted with the system keystore; auto backups are written encrypted and restore with the same password. A forgotten password cannot be recovered.
- **Confirm plaintext auto backup**: without a password, auto backup runs only after you explicitly confirm the plaintext risk.
- **Upgrade migration**: if auto backup was enabled in an old version, it pauses after upgrading (existing backup files are untouched) until you set a password or confirm plaintext in the auto-backup group.

::: warning Pick a trusted directory for automatic backups
Plaintext auto backups strip secrets and credentials, but chat history, settings and **plaintext memory** remain (memory enters the prompt summary, a persistent instruction surface). Do not point the directory at a public or shared location; prefer setting a password.
:::

## Additional Notes

The backup passphrase applies only to the exported backup file itself. Passphrases use identical UTF-8 encoding and Unicode normalization on export and import ends; Chinese, symbol-bearing or long passphrases round-trip normally. Old encrypted backups (including the earlier salt + IV single GCM format) still import, with compatibility paths when parameters are missing, explained in error messages.

Sensitive config stored internally — API keys, connection passwords, SSH private keys — is separately encrypted by the system keystore (Android Keystore), independent of the backup passphrase; migrate via backup import when switching devices — directly copying the app data directory fails decryption from key mismatch.

On plaintext export or auto-backup, attachment local paths and external selection tokens are cleared, and tokens embedded in session paths, workflow state, provider script paths/proxy hosts, mount paths, container bindings, plugin sources, generic credential notes, backup-target incidental fields, credentials embedded in IM bridge config/bindings (such as the key in a webhook URL), and memory/skill/prompt/subagent file bodies are masked before writing (encrypted backups keep the original text); the remaining content is still scanned, and provider proxy passwords, custom headers, or InstaBox tokens cause plaintext export to be refused — set a password to encrypt instead; plaintext import is scanned and refused the same way. Restoring a backup without secrets keeps your existing provider proxy password and custom headers (when the endpoint origin matches) instead of clearing them. Plaintext/decrypted backup temp files are overwritten before deletion, and temp packages or restore journals left behind by a killed process are cleaned up when opening the backup page and before the next import/export; import, export, auto-backup and session-package operations are globally serialized and never interleave.

> Plaintext exports, auto backups, and single-session exports redact chat history: tokens embedded in message/thinking/todo text and sensitive tool-argument keys (such as credential secrets) are masked, and provider thinking snapshots are omitted; encrypted backups keep the original text. After restoring a plaintext backup, masked credential arguments in history are expected — the credentials themselves remain in the credential store, referenced by name/id.

## Model parameters and auto-backup notes

- Backup categories include Model Parameters (custom windows, pricing, capabilities, reasoning tiers; on by default), counted in the import summary.
- Auto-cleanup identifies files by the hulicode-backup- prefix and .tar.gz suffix; do not mix manual/network backups with that prefix in the same folder.

## Where the auto-backup password is stored

The auto-backup password is stored on-device encrypted with Android Keystore and decrypted by the app when an auto backup runs. It protects the scenario where the backup file alone is taken away; anyone who can unlock the device and run the app can have the app decrypt it, so it is not equivalent to a password only you know against someone with the unlocked device. A manually entered export password that is not saved is stronger.

Restore checks: MERGE restores validate sensitive items the same way; duplicate entries and metadata position do not bypass checks, and malformed backups are rejected instead of partially overwriting data.
