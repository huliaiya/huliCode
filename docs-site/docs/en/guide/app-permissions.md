# App Permissions

"Settings → Permissions & background → App permissions" centrally manages system-level permissions the app needs. Permission status auto-refreshes when the page resumes (including returning from system settings); tapping already-granted items does nothing.

Background keepalive, screen-on, block screenshots & recording (on by default), AI completion notifications, live notifications and authorization-approval notification switches are on the [Background Running](/en/guide/background-run) page.

## Install Unknown Apps

Shows whether currently allowed. When not allowed, tapping the row jumps to this app's "Install unknown apps" switch page in system settings; enabling it allows APK installation.

## Storage Access

Shows whether currently granted. When not granted, tapping pops the system permission request, used for reading/writing workspace files and container images.

If permission was permanently denied (the system no longer prompts), a dialog appears; tap "Go to settings" to enable manually.

## Ignore Battery Optimization

Shows whether currently exempt. When not allowed, tapping jumps to the system's battery optimization request page to exempt this app from power-saving policies, reducing background process kills.

## Autostart Management

Tapping jumps to your device vendor's (Xiaomi, Huawei, OPPO, vivo, Meizu, etc.) autostart management settings, allowing the app to auto-launch on boot or after system termination. If the vendor settings page cannot open or no vendor matches, it falls back to this app's details page.

Combined with "Background keepalive" and "Ignore battery optimization", this further reduces background termination — China ROM background limits are aggressive; if long tasks keep getting interrupted, enable all three.

## Display Over Other Apps

Shows whether this app may create system overlays. When not allowed, tapping jumps to this app's "Display over other apps" switch page in system settings.

This is an app-level permission that plugin overlays depend on; after enabling, plugins still need separate overlay authorization in plugin details. The fox floating window uses the same permission; its switch and options are under "Settings → General → Super Island" — see [Super Island & Fox Floating Window](/en/guide/super-island#fox-floating-window-all-options).

## Shizuku Authorization

Shizuku lets this app execute system commands and is the prerequisite for the AI's `Shizuku` tool. The row shows current status:

- **Not installed / Service not running**: tap to open the Shizuku app and follow its guidance to install or start the service.
- **Not authorized**: tap to request authorization; choose "Allow" in Shizuku's prompt.
- **Ready**: authorization complete; the AI can call the `Shizuku` tool.

Status auto-refreshes when returning to this page from Shizuku. See [Shizuku Tool](/en/guide/shizuku) for usage and safety notes.

## Wireless Debugging Self-Connect

Android 11 and above: complete the one-time grant (mainly for accessibility auto-restore) with the phone alone, no computer and no Shizuku required.

- Tap "Wireless debugging self-connect" to start pairing: connect to Wi-Fi, enable Developer options → Wireless debugging and allow the current network, tap "Pair device with pairing code" and keep the dialog open, then pull down notifications and enter the 6-digit code in the hulicode notification (the pairing port is discovered via mDNS, nothing to copy). If the notification has no input box, choose "Manual entry" in the dialog and enter the port shown in the pairing dialog plus the code.
- After pairing, the app connects locally and attempts the grant automatically; if this was only for the grant, you can then turn wireless debugging off — the granted permission and accessibility auto-restore keep working.
- Pair once: toggling wireless debugging, or reopening it after a reboot, needs no pairing code again; tap "Wireless debugging self-connect" here to reconnect and grant (wireless debugging must be on first).
- Allowlisted commands only (verify shell identity, verify this is the local device, grant itself); no arbitrary shell. Connections always use loopback, never another device on the LAN.
- If pairing fails, check: pairing dialog still open, code not expired, Wi-Fi connected, VPN/proxy temporarily off. Reset pairing is in the manual-entry dialog; after resetting you must pair again, and removing hulicode from the system's paired devices is recommended.
- Android 10 and below has no wireless pairing; keep using Shizuku/root/computer ADB.

## Accessibility Service

The "HuliCode Phone Control" accessibility service lets the AI read the current screen's UI structure via the `PhoneControl` tool and perform taps, long-presses, swipes, text input and system actions (back, home, recents, etc.).

- When showing "Not allowed", tapping the row jumps to system accessibility settings; find "HuliCode Phone Control" under "Downloaded services" and enable it.
- After enabling, returning to this page auto-refreshes status to "Allowed", following the system switch in real time.
- Three status tiers: "Allowed" = connected and usable; "Reconnecting" = switch on, system reconnecting the service (common after process kills or fresh boot) — wait for auto-recovery, no re-authorization needed; "Disconnected" = previously enabled but turned off by the system (some models disable it after updates/reboots) — tap the row to re-enable. Disconnection also sends one notification reminder tapping straight to system accessibility settings, without repeated reminders.
- Preventing disconnects: keep this page's "Ignore battery optimization" and autostart on, so system background cleanup is less likely to turn it off.
- Auto-restore accessibility (on by default): after you have enabled accessibility once and completed the one-time grant, it auto-restores if vendor cleanup/updates remove it from the system list or it stays unbound (merged write-back / remove-and-re-add with backoff; other accessibility services are untouched). When not granted, tap the row for one-tap grant in the order Shizuku → paired wireless self-connect → root, or run `adb shell pm grant <package> android.permission.WRITE_SECURE_SETTINGS` once from a computer. Note: turning accessibility off in system settings will be reverted while this is on; turn off the in-app "Auto-restore accessibility" switch to stop, after which it never auto-restores. It also never enables accessibility if you never turned it on.
- In BUILD/AUTO modes every AI `PhoneControl` call pops an authorization confirmation and cannot be saved as "Always allow" (device-class high-risk tools do not silently pass under AUTO).

## Root Permission

On rooted devices, this app can execute system commands via root, the prerequisite for the AI's `Root` tool.

- Tap "Root permission" to trigger detection; on first call the root manager (Magisk / KernelSU / APatch, etc.) pops an authorization prompt — choose allow.
- Statuses: not checked, unavailable (no usable su environment detected), not authorized, authorized.
- The `Root` tool is high-risk: every call in BUILD/AUTO prompts for confirmation and cannot be remembered (device-class high-risk tools do not silently pass under AUTO).

## Screen-capture blocking boundary

With "block screenshots/screen recording" on, the main window and overlay windows carry `FLAG_SECURE`, and recents thumbnails are disabled in sync. It only prevents screenshot/recording/casting capture of app windows; it does **not** prevent accessibility screen reading, notification previews, clipboard contents, or photographing the screen. The app still targets SDK 28 (external-workspace storage, foreground-service types, and vendor super-island gating must be verified item by item before raising it), so it cannot be listed on Google Play and some newer permission models are unavailable.
