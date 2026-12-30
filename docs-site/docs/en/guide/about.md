# About and Updates

"Settings → About" shows app information and is the update-check entry.

## Version and Checking for Updates

The top card shows the app icon, name and a one-line intro; the "Version" row below shows the current version number.

**Tap the version row to check manually**: it queries the GitHub release list for higher versions (filtered by your update channel). With a new version, a dialog shows "New version found" listing **all changelogs from your current version to the latest**; "Download and install" downloads the package matching your device architecture in-app (via acceleration mirrors by default), and after verification preferentially installs silently via Root or Shizuku (Root first when authorized), falling back to the system installer when unavailable or failed — first fallback needs you to allow the app to "Install unknown apps"; after granting, return and tap "Install" again; the package is already downloaded, no re-download.

A downloaded update package that was not installed (cancelled or failed install) is kept locally; the next manual update check verifies it and installs it directly without re-downloading, and a newer local package can be installed even while offline. Delete it anytime under Settings → Storage → Update packages. Closing the dialog during download does not interrupt it; tap the "Version" row again to return to progress. Download failures explain why in the dialog; tap "Retry", or use "Browser download" to get the package from the Release page yourself.

Already latest prompts "Already the latest version"; network failure prompts "Check failed" with error info.

If it reports **package signature differs from the current app**, that package is not signed by the current app (e.g. installed from another channel); handle manually via "Browser download" — in-app update will not overwrite-install.

## Automatic Update Checks

On by default. Opening the app to the home page checks asynchronously in the background, **at most once per 12 hours** (no repeat within 12 hours of the last check, failures count too). Automatic checks only prompt — they never download or install on their own: a new version only pops the update dialog, and an already-downloaded valid local package only prompts as ready; installation happens when you tap "Download and install" / "Install". Automatic checks follow the current update channel: if the current channel has no new version, a local package left over from another channel (e.g. an RC package after switching back to Stable) is not force-installed; the package is kept and can still be reused after switching back to its channel or while offline. A local package is reused only if it verifies — package name, signature, and in-package version matching the file-name version and newer than the installed one (same-version packages must also match size and sha256); a corrupt or failing package is skipped, never installed, and the normal download path is used instead. Invalid packages are not auto-deleted; clean them up yourself in Storage. While offline, automatic checks fail silently with no error dialog; but if a valid local package newer than the current version exists, it still prompts as ready and manually tapping the version row installs it directly — with no local package, no new version is prompted.

Turning it off stops auto-checks, but manually tapping the version row still checks.

## Update Channels

Default "Stable":

- **Stable**: formal releases only, RC previews filtered out.
- **Latest**: includes RC previews, versions like `1.22.2-rc.114`.

Switch to Latest to try new features; stay on Stable for stability.

Either channel downloads that dialog version's own package: detecting an RC preview on the Latest channel gets that RC's package, never falling back to an old stable; "Browser download" also goes straight to that version's tag Release page.

## Download Mirror Sources

Update packages download via acceleration mirrors by default, configured centrally on the [Network Proxy](/en/guide/proxy#github-download-acceleration-mirrors) page: auto speed-test of free nodes at each launch by default, or custom mirrors / direct GitHub; the plugin store and repository data share this config. Update checks and package downloads use a dedicated proxy route: in Auto mode the app first speed-tests the free nodes and tries only reachable mirrors, fastest first, rotating to the next when one fails (e.g. new assets not yet synced returning 404); when no mirror works it automatically switches to direct GitHub (via the global proxy first, then truly direct bypassing it), and only total failure pops an explanation. If a saved GitHub token has expired and the update check returns 401, the app automatically retries without the token instead of failing. Before installing, the app verifies the package name, signature, and that the package version matches the target release; a mirror returning an older or different version is refused. When a release has no sha256 digest, mirrors are skipped and the package downloads directly from GitHub.

## Other Entries

- **GitHub repository**: opens the source repository in the system browser.
- **Support HuliCode**: manually opens the GitHub Star support dialog (preview it any time or go star again).
- **Open-source license**: this project uses GPL-3.0; tap to open the full LICENSE file.
- **User Agreement**: opens the [User Agreement](/en/terms) in the system browser — usage rules, AI and operation risks, third-party costs and open-source rights.
- **Privacy Policy**: opens the [Privacy Policy](/en/privacy) in the system browser — data storage, network transmission, logs and backup handling.

## First-launch Confirmation

On first launch, an agreement confirmation dialog overlays the main UI with blue "User Agreement" and "Privacy Policy" links. Tapping either opens the full text in the system browser; read, return, then decide. The main UI stays visible while confirmation state loads; first-run onboarding and auto update checks start after agreement.

- **Disagree**: exits the app.
- **Agree**: continue using; confirmation is remembered and never re-prompted on later launches.

To re-read, enter "Settings → About" any time and tap "User Agreement" or "Privacy Policy".

## GitHub Star Support Reminder

After 3 cumulative hours of foreground use, the app pops an open-source support prompt once, while the AI is idle and you are on the chat main UI:

- **Go star on GitHub**: opens the project repository home in the system browser; never auto-pops again.
- **Next time for sure**: postpones the reminder, delay cycle **3 days → 7 days → 14 days** (then every 14 days).
- **Never remind**: permanently disables the prompt; visit the project home any time via "Settings → About → GitHub repository".

## Update fallback notes

- If the GitHub API is unavailable or rate-limited, updates fall back to the Releases Atom feed; Atom entries have no size/sha256, so downloads go direct and rely on package name, signature and version checks.
- During the dual-architecture publishing window, a version is not offered until your architecture APK is present.
- Atom feeds fetched through a mirror never show mirror-supplied release notes, and rollback results below the highest version already seen are discarded; only exactly named release assets are selected, never debug/test variants. Switching update channel invalidates an in-flight check from the old channel.
