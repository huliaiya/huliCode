# Workspace Sync

Sync a local workspace on your phone to a remote server. Entry: "Settings → Runtime → Connections & sync". Three tabs at the bottom: Connection profiles, Mounts, Built-in FTP; sync settings and SSH keys are at the top right of the "Connection profiles" page.

::: tip Syncing files is not remote execution
This page handles connection channels and file sync only; the AI still executes in the container on your phone. To have the AI execute commands, edit files and open terminals directly on the server, see [Remote SSH Mode](/en/guide/remote-ssh) — it reuses the SSH or SFTP channels created here.
:::

## First Sync

### Create a Connection Channel First

1. On the "Connection profiles" tab, tap + at the top right.
2. Choose protocol `SSH`, `SFTP` (default port 22) or `FTP` (default port 21), and fill connection name, host, port and username. For remote SSH execution only, `SSH` suffices; no mount needed.
3. Choose auth: **password** entered directly; **key** pasted as private key content and passphrase in the form (no need to add it on the keys page first), or a saved key (FTP supports password only). Saving a non-FTP connection auto-tests and syncs the host fingerprint.
4. Tap "Test connectivity", then save once it passes.

Long-press the connection list to drag-reorder; the "linked remote channel" for new mounts and the "SSH connection channel" when editing a remote SSH container both default to the first list entry.

### Password or Key

- **Password**: entered in the connection form; suits temporary servers or machines with password login enabled.
- **Key**: tap the key icon at the top right of "Connection profiles", add a private key under "SSH host keys", then select it in the connection form. Encrypted keys' passphrases are entered on the key edit page and carried automatically when the key is selected; the connection form does not ask again.

First connection asks you to confirm the server host fingerprint; if the fingerprint changes, verify whether the server was reinstalled or re-keyed before continuing.

::: details Adding private keys, passphrases and host fingerprints
Tap + to "Import from file" or "Paste key" content; an empty name auto-names. Saved private key content is read-only and hidden by default; tap the eye on the right to view; keys needing a passphrase are marked "Passphrase required". Swipe left to delete a key.

First connecting to a server, "Test connectivity" pops up the host fingerprint (starting with `SHA256:`). Verify and tap "Trust and connect"; the same host passes directly afterwards.

If the server fingerprint changes, confirmation is requested again — anti-man-in-the-middle protection; verify reinstall/re-key before confirming. Swipe-delete the record on the "Fingerprints" tab and the next connection re-confirms.
:::

### Then Create a Mount

A channel only solves "can it connect"; you also tell the app which local workspace maps to which server directory.

1. Switch to the "Mounts" tab and tap + at the top right.
2. Select the **linked remote channel**.
3. Fill the **remote target directory** (tap the folder icon on the right to browse level by level), then choose the **local workspace to map**. If there is no local workspace, create one in the sidebar first.
4. Confirm the "Auto-connect on app start" switch and save.

"Auto-connect on app start" is on by default. When on it follows the current workspace: on app start or workspace switch, it auto-connects the mount mapped to the current workspace and watches local changes, while disconnecting other workspaces' mounts. Connection failures retry with backoff; switching workspace or manually disconnecting stops that mount's retries, and unfinished old connections never enable sync. With auto-connect off, the card shows a "Connect and sync" button to tap manually.

If an identical "channel + remote directory + local workspace" combination already exists, saving warns the mount exists and blocks.

On success, the mount card shows "local workspace → remote directory" and status "Connected", with Disconnect, Upload changes, Download all below, and a "More" menu on the right. Swipe a list row left to delete the mount config; remote files are not deleted.

## Sync Is One-way

::: danger Check the direction before use
Auto-sync only pushes **local additions, modifications and deletions to the remote**. Remote additions, modifications and deletions do **not** come back automatically.

Connecting also does not upload existing files first. After first connecting, tap "Upload changes" to push the current workspace contents up.

To pull remote files locally, tap "Download all". This is a **full overwrite** pull: it overwrites same-named local files but does not delete extra local files; unsaved local modifications may be overwritten.
:::

Card actions:

- **Upload changes**: transfers only unsynced or changed files; when unsure it re-transfers rather than missing anything.
- **Download all**: overwrites same-named local files with remote content.
- **More → Force full upload**: ignores sync records and re-transfers everything. Suits remote directories emptied or changed externally that need forced overwrite.
- **More → Clear sync records**: deletes this mount's sync records; next upload treats all files as new. Similar effect to a full upload.
- After disconnecting, the card becomes "Connect and sync"; while disconnected it shows "Reconnecting" and resumes sync after recovery.

## Which Files Sync

- Only changed files are processed; sync records live in the app's private directory and survive restarts.
- Common build and cache directories are always ignored, e.g. `node_modules`, `.git`, `build`, `dist`.
- Enabling "Follow .gitignore rules" in "Sync settings" reads the project root `.gitignore` and skips its contents.
- For actually changed files, SFTP/FTP can only re-transfer whole files, not diffs within a file.

## Sync Settings

Sync settings are behind the gear at the top right of the "Connection profiles" tab; tap "Save settings" after changing.

::: details What the two options mean
- **Follow .gitignore rules**: on by default; reads the project root `.gitignore` and skips its contents.
- **Per-sync queue cap**: when many files change at once, operations beyond the count queue in batches to avoid breaking the connection.
:::

Connection timeout is 15 seconds, so unreachable hosts error fairly quickly; connected mounts probe liveness periodically, show "Reconnecting" when dropped, and resume sync after recovery.

## Built-in FTP Server

::: warning Security note
Allowing anonymous access means any device on the same network can read/write your project files. Do not enable anonymous access on public Wi-Fi, and turn the service off after use.
:::

::: details Starting the service, address and parameters
Run an FTP service on the phone to manage projects from a computer.

1. Connect phone and computer to the same Wi-Fi.
2. Switch to the "Built-in FTP" tab and turn the service switch on.
3. The UI shows the FTP address (e.g. `ftp://192.168.1.100:2121`); tap to copy. Access it from the computer's file manager or FileZilla to manage all projects under `projects/`.

Configurable: listen port, login username, login password, anonymous access, start on boot; tap "Save config" at the bottom after changing. Saving while running restarts the service and drops existing connections; afterwards only the currently configured account can log in; disabling anonymous access also invalidates anonymous logins. `anonymous` is the reserved name for anonymous login; use another username for regular accounts.
:::

## FAQ

**Mount never connects**: return to "Connection profiles" and "Test connectivity". Unconfirmed host keys need fingerprint confirmation first; wrong password, port or protocol also error there. Mount connections themselves do not pop fingerprint confirmation.

**Remote files unchanged after connecting**: auto-sync only pushes local changes and does not upload existing files first. Tap "Upload changes" once; pull remote changes down with "Download all".

**Deleted remotely, still present locally**: expected one-way behavior. Remote deletions do not sync back automatically.

**Remote files overwritten after upload**: check whether "Download all" or "Force full upload" was used. The former overwrites same-named local files, the latter overwrites remote with local content; confirm which side is newest before operating.

**FTP won't connect**: confirm phone and computer share Wi-Fi, the port is free, and username/password are right; with anonymous access off, `anonymous` cannot log in.
