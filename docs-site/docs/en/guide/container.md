# Containers and Images

By default the AI runs commands, reads/writes the workspace and opens terminals in a Linux container on your phone. Entry: "Settings → Runtime → Containers & images". The list is single-select; the selected container is where AI commands, file access and the terminal live; the current container's name shows in the theme color.

This page covers local containers; for remote execution see [Remote SSH Mode](/en/guide/remote-ssh). Backends are local container or remote SSH, one of the two.

## First Use: Built-in Alpine

Most users need no image installation. The app ships Alpine, added and selected automatically on first launch, with the shell path preconfigured.

Local container environment setup triggers on first entering the **terminal page**. Enter the terminal first to initialize; afterwards AI command execution, Git management and local MCP work normally.

1. Go to "Settings → Runtime → Containers & images" and confirm "Built-in Alpine" is selected.
2. Return home and enter the terminal. First entry extracts the rootfs, then shows the initialization menu.
3. Choose "1. Auto-install dependencies (recommended)", pick a software source as prompted, and enter `y` to start.
4. When you see "Basic dependencies installed, start using it!" and enter the shell, return to chat and let the AI run commands.

The four initialization menu options:

- **1. Auto-install dependencies (recommended)**: installs bash, curl, ripgrep, git and other basics, plus Node.js and Python 3.
- **2. Environment install**: installs Python, Node.js, Go, etc. by scenario; see "Installing Development Environments" below.
- **3. Manual install (don't prompt again)**: skips installation and never shows the menu again; reset the container to restore the menu.
- **4. Exit**: skip this time; prompted again next terminal entry.

Installation failure does not block entering the shell; re-enter the terminal to retry.

### Choosing a Software Source

Before installing you are asked for a source:

- `1` Auto-detect: tests each in turn, skipping unreachable ones; recommended.
- `2` and up are specific mirrors: Huawei Cloud, Tsinghua tuna, USTC, Tencent Cloud, Alibaba Cloud.
- `0` Keep the default source.

The original config is backed up before switching and restored automatically on failure. Built-in Alpine keeps the official source; switch here when you need a China mirror.

## Installing Development Environments

The initialization menu appears only once. To install Java, Go, Rust, etc. afterwards, run in the terminal:

```bash
hulicode
```

The menu installs by scenario; pick a scenario and confirm the list. You can also choose "Custom install" to tick versions item by item, "Change software source only", or "View installed runtimes".

::: details What each scenario installs
- General development: basic tools + Node.js + Python 3; basics only: bash, curl, ripgrep, git.
- Python: basics + Python 3 + pip; Node.js / frontend: basics + Node.js + npm.
- Kotlin / Android: basics + JDK 17 + Android SDK; Flutter: basics + JDK + Android SDK + Flutter SDK.
- Java: basics + JDK; Go: basics + Go; Rust: basics + rustc + cargo; PHP: basics + PHP + Composer.

Scenarios install the repository's latest major version by default; choose "Custom install" for specific versions.
:::

Basic tools (bash, curl, ripgrep, git) install in every scenario. Kotlin/Android and Flutter are heavy scenarios: they download JDK, Android SDK (including build-tools, platform-tools) and Flutter SDK from China mirrors, taking long and much space; a Debian/Ubuntu container is recommended (built-in Alpine uses musl libc and needs extra handling). ARM64 devices automatically substitute executable native binaries such as aapt2; ARM64 containers can build Flutter debug APKs directly, while release packages need extra translation tools — see [Building a Flutter Release APK in the Container](/en/advanced/build-flutter-release).

After installation, new terminals automatically carry `JAVA_HOME` and `ANDROID_HOME`; for build steps see [Compiling Android Apps in the Container](/en/advanced/build-android-app) and [Compiling Flutter Apps in the Container](/en/advanced/build-flutter-app).

The settings icon at the terminal's top right adjusts color theme, font size, font and cursor style; see [Terminal](/en/guide/terminal).

## Switching, Editing and Deleting

Tap another row in the list to switch execution environment:

1. Tap the target container.
2. Confirm in the "Switch execution backend" dialog.
3. After confirming, running AI sessions stop and terminal tabs close; the container name turning theme-colored means it took effect.

Managing a single container:

Each row shows a source tag after the name (built-in / custom / SSH); the current container's name is theme-colored.

- **Edit**: pencil icon at the row end. Change name, shell, mounts, proot args, environment variables and the tawcroot switch.
- **Reorder**: long-press the name area and drag; kept after restart; newly added containers go to the top.
- **Reset**: refresh icon at the top right of the edit dialog. Deletes that container's rootfs (including installed tools and config) after a second confirmation; running AI sessions stop and all terminal tabs close. Next terminal entry re-extracts and initializes. Cleaning large containers can take tens of seconds, showing "Cleaning container data" and items cleaned, without blocking the UI.
- **Delete**: swipe a row left for the red delete button. Deleting a custom local image also cleans its rootfs to free space with progress shown; deleting built-in Alpine cleans directly; deleting a remote SSH config does not touch server files.

Deleting the container in use switches the execution environment; running AI tasks stop and terminal tabs close.

Once a container runs, the app auto-detects the system type and shows the matching icon at the list's left (Alpine, Ubuntu, Debian, CentOS supported; default icon otherwise).

::: tip App upgrades do not replace your container
New versions may ship a newer Alpine, but upgrading does not touch the existing rootfs; your installed tools and source config are kept. Use "Reset" to move to the new baseline.

Reset clears only the container environment; **workspace files, skills, MCP and other AI configuration live outside the container and are unaffected**. Fresh installs initialize directly with the latest built-in image.
:::

Built-in Alpine can also be deleted. After deleting everything the page shows an empty state; tap "Restore built-in Alpine" to get it back.

## Switching Distribution: Downloading Images

For Debian or Ubuntu, prefer the built-in download:

1. On the "Containers & images" page tap the download icon at the top right.
2. Tap the top right to switch download source: official, Huawei Cloud, Alibaba Cloud, Tencent Cloud. China networks should use Huawei/Alibaba; Tencent Cloud currently offers only Alpine.
3. Tap a row for details (Alpine, Ubuntu, Debian, etc.): exact version, support status and end dates.
4. Tap "Download", then "Import" when done.

Imported containers appear in the list; tap to use. First terminal entry extracts and initializes.

::: details Versions, support status and downloaded files
- Version info refreshes with upstream without waiting for app updates; offline it uses the built-in list. Details show exact versions; distributions named by major version only, like Debian, show the actual patch number (e.g. `12.15`), matching what downloads.
- Badges come in three tiers: "Support ending soon", "In extended support", "Support ended". "Ending soon" means a support period ends within 30 days; "extended" means regular support ended but upstream ESM/LTS still provides security updates; "ended" means extended support is over too. All three can download; details show both periods' exact dates — prefer versions within regular support.
- Downloaded files can be imported repeatedly; swipe left to delete, or use multi-select at the top right for batch cleanup. Multi-select offers "Select all / Deselect all" and delete; only "downloaded and file present" entries are checkable, undownloaded ones are gray. After deleting a download file, already-imported containers cannot re-extract from it on reset; already-extracted containers are unaffected.
- If upstream releases a new patch for a downloaded image, it shows "New version available"; re-download and import, and swipe-delete the old file. Images downloaded before an upgrade are also recognized, with the version taken from the file name — no re-download needed to learn of updates.
- Alpine, Ubuntu and Debian downloads all verify SHA-256 (Debian checksums are computed and pinned by the catalog sync); failure deletes the partial file and prompts retry; but the Debian checksum pins the rolling build downloaded when the catalog was synced — if upstream rolls a new build after that sync, you will download the newer file, verification will keep failing, and retrying will not help until the next catalog sync updates the checksum (Alpine/Ubuntu checksums are published by the same source as the files with no signature verification, so integrity is bounded by the mirror itself). Only when falling back to the built-in catalog may Debian lack a checksum, in which case downloading asks for explicit risk confirmation.
:::

## Manually Importing Images

For specific versions or distributions not in the built-in download, prepare a rootfs yourself.

::: warning Architecture must match
ARM64 devices need aarch64 images, x86_64 devices x86_64 images. Mismatched architecture cannot start.
:::

Image requirements:

- Compressed as `.tar.gz`, `.tgz`, `.tar.xz` or `.txz`.
- A complete Linux rootfs containing at least `/bin/sh` or another shell.

::: details Image sources and Docker export
- Alpine (small, fast): `https://alpine.linuxhub.cn/alpine/edge/releases/` — in the aarch64 directory pick `alpine-minirootfs-*-aarch64.tar.gz`.
- Ubuntu: `https://cdimage.ubuntu.com/ubuntu-base/releases/` — pick `ubuntu-base-*-base-arm64.tar.gz`.
- Debian: export from the official Docker Hub image (e.g. `arm64v8/debian`).

With Docker available, export a rootfs from any image:

```bash
docker pull debian:bookworm
docker create --name temp-rootfs debian:bookworm
docker export temp-rootfs | gzip > debian-rootfs.tar.gz
docker rm temp-rootfs
```

Or build one in an existing Linux environment with `debootstrap` (Debian/Ubuntu) or `alpine-make-rootfs` (Alpine).
:::

Import steps:

1. Tap + at the top right and choose "Local image".
2. Fill **name**, **shell** (e.g. `/bin/sh`, `/bin/bash`) and pick the **image file**.
3. Add **mounts**, **proot args**, **environment variables** as needed, or enable tawcroot.
4. Save, then select the container in the list.

Saving copies the image file into the app's private directory; future resets extract from that copy, independent of the original file. Deleting the container cleans the manually imported copy too.

On first use of a custom image, the app extracts the rootfs to its private directory; duration depends on image size. Custom images get no China software source by default; switch in the initialization menu on first terminal entry.

## Mounting Phone Directories for the AI

By default the AI sees only the workspace. To let it read other phone directories, mount them into the container.

1. Confirm storage permission is granted. First use prompts; if previously denied, enable it in system Settings → Apps → HuliCode → Permissions → Storage.
2. Edit the current container and add a "Mount": **local directory** is the phone path (e.g. `/sdcard/Download`), **container directory** the in-container path (e.g. `/mnt/Download`).
3. Save and re-enter the terminal; the AI can then access it via the container path.

::: warning Mount only needed subdirectories
Do not mount all of `/sdcard`; that exposes every file on the phone to the AI. Mount only directories the current task needs.
:::

For example, to let the AI view app logs, mount `/storage/emulated/0/Android/data/com.hulicode/` to `/mnt/hulicode`, then read `/mnt/hulicode/files/logs/`. Under `Android/data/` only HuliCode's own directory is accessible; other apps' directories are restricted by scoped storage.

For a single file, copying it into the workspace is simpler; the AI can access it by default.

## Experimental Runtime: tawcroot

When editing a local container you can enable "Use tawcroot runtime (experimental)". It targets command-execution-speed-sensitive scenarios and is still experimental.

::: details Conditions, differences from PRoot, and fallback
- Only Android 10+ 64-bit devices; the switch does not appear otherwise.
- Local containers only; remote SSH has no such switch.
- If a container previously enabled it, the switch still shows even if the device no longer qualifies, so you can turn it off.
- When on, that container's "proot args" no longer apply; workspace, AI config directory and mounts work as usual, and environment variables, shell and terminal usage are unchanged.
- If the device does not qualify or components are missing, it falls back to PRoot automatically; on anomalies, turn the switch off, save and re-enter the terminal to switch back — installed content is unaffected.
- The switch takes effect for the current container immediately after saving; already-open terminals need re-entry.
:::

## FAQ

**Terminal says "Container not initialized"**: enter the terminal to finish first extraction and initialization before letting the AI run commands.

**Installing packages reports hard link errors**: edit the container, add `--link2symlink` to "proot args", save and re-enter the terminal. Images imported via "Local image" without custom proot args already include it by default; if you added your own args, defaults are not merged in — add it manually.

**Arrow keys show as `^[[A`**: the current shell is `sh`. Change Shell to `/bin/bash` for arrow keys, history and completion.

**Commands misbehave under tawcroot**: turn the tawcroot switch off, save, and re-enter the terminal to return to PRoot; installed content is not lost.

## After Deleting Everything

Even with all containers deleted, the app still works: AI command execution falls back to built-in Alpine. Reopen "Containers & images" to restore built-in Alpine in one tap, or add a new image.

## InstaBox

Remote SSH containers under "Containers & images" can bind an InstaBox cloud machine: in "Connections & Sync", paste the `ssh -p 2222 ibssh_...@ssh.instabox.sh` command generated by the InstaBox Dashboard to create a connection using `none` token authentication, then select that connection in the remote SSH container. See [Remote SSH Mode](/en/guide/remote-ssh).

Environment variable values in custom container profiles are encrypted at rest with the system Keystore (legacy plaintext is re-encrypted at startup); backups without secrets strip env values.

> When the container is not ready (rootfs not initialized), commands fail with a hint to initialize from the terminal page instead of falling back to the Android native shell. Remote image-catalog updates are accepted only with download-source prefixes identical to the built-in catalog, known entries and path templates (patch-version rolls only), SHA-256 checksums for both architectures on every entry (including Debian), and versions no lower than the built-in baseline; version-probe redirects are validated hop by hop and may not land on private/loopback addresses. Prompts, skills, subagent definitions, `bin` tools, and the git credential helper live in the host-private directory; the container sees mirror copies synced at start.

New containers default to proot flags --link2symlink and --kill-on-exit.
