# Shizuku Tool

Shizuku lets ordinary apps execute system commands. With HuliCode integrated, the AI gains a tool named `Shizuku` to run `pm`, `am`, `cmd`, etc. on the phone system, covering the local container's (PRoot) lack of system permissions.

## Prerequisite: Install and Start Shizuku

1. Install Shizuku from the [Shizuku website](https://shizuku.rikka.app/download/) or an app store.
2. Open Shizuku and start the service per its in-app guidance:
   - Android 11 and above: enable "Wireless debugging" to start directly on the phone;
   - Android 10 and below: connect a computer and start via adb.

## Authorizing in HuliCode

Open "Settings → Permissions & background → App permissions → Shizuku"; the page shows current status:

- **Not installed**: tap to go download and install.
- **Service not running**: tap to open Shizuku and start the service.
- **Not authorized**: tap to request authorization; Shizuku pops up a prompt — choose "Allow".
- **Ready**: authorization complete; the AI can use the `Shizuku` tool.

Returning to HuliCode from the Shizuku app auto-refreshes status.

## Use and Safety

`Shizuku` operates the host Android system directly with high-risk permissions, so tool authorization treats it as a **high-risk tool**:

- **Every call pops an authorization confirmation**: including read-only commands like `ls`; it does not use the built-in safety allowlist and is never auto-passed by existing rules.
- **No "Always allow"**: the prompt's "Always allow" button is unavailable (with reason shown); single-use pass only, no remembered rules.
- **Per-call confirmation in BUILD/AUTO alike**: `Shizuku` is a device-class high-risk tool; it does not silently pass under AUTO — every call prompts and cannot be remembered.
- **PLAN mode** blocks it like other write operations.
- Project permission **deny rules** still apply (matching `deny` rejects outright).

## FAQ

**Commands report "Shizuku not ready"**

Confirm in order per the settings page: installed → service started → authorized. After device reboot the Shizuku service usually needs restarting (Android 11+ can restart via wireless debugging inside Shizuku).

**`Shizuku` tool fails without obvious error**

Some commands need specific system permissions; `Shizuku` does not hold all of them. Compare with `Bash` in the terminal to determine whether it is the command itself or permissions.
