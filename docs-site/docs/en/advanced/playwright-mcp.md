# Installing Playwright Browser Automation

After installing Chromium in the container and registering the Playwright MCP server, the AI can open pages, click elements, fill forms, scrape content and screenshot.

::: tip Requires a Debian / Ubuntu container
Chrome for Testing binaries depend on glibc; the built-in Alpine image uses musl libc and cannot run them. Import a custom Debian or Ubuntu image first per [Containers and Images](/en/guide/container).
:::

## Environment Baseline

| Item | Value |
| --- | --- |
| System | Debian / Ubuntu, root by default in container |
| Architecture | aarch64 (arm64) or x86_64 |
| Browser | Chrome for Testing 153.0.8010.12, installed to `/opt/chrome` |
| MCP service | `@playwright/mcp`, pulled on demand by `npx` |

## 1. Install Dependencies

```bash
apt-get update -qq && apt-get install -y -qq unzip fonts-noto-cjk
```

Without Chinese fonts, Chinese text in screenshots shows as boxes.

## 2. Download and Extract Chromium

arm64 example; for x86_64 replace `linux-arm64` in the URL with `linux64` and the extracted directory name with `chrome-linux64`.

```bash
mkdir -p /opt/chrome
curl -L -o /tmp/chrome.zip \
  https://cdn.npmmirror.com/binaries/chrome-for-testing/153.0.8010.12/linux-arm64/chrome-linux-arm64.zip
unzip -q /tmp/chrome.zip -d /opt/chrome
rm /tmp/chrome.zip

/opt/chrome/chrome-linux-arm64/chrome --version
# Prints Google Chrome for Testing 153.0.8010.12
```

Above uses the npmmirror mirror; the official source also works. If that version is delisted, replace the version in the URL:

```
https://storage.googleapis.com/chrome-for-testing-public/153.0.8010.12/linux-arm64/chrome-linux-arm64.zip
```

## 3. Register the MCP Server

Go to "Settings → MCP servers → +", choose local stdio transport, fill per the table and save; the app connects automatically.

| Field | Value |
| --- | --- |
| Name | `playwright` |
| Launch command | `npx` |
| Arguments | `-y`, `@playwright/mcp@latest`, `--headless`, `--no-sandbox`, `--executable-path`, `/opt/chrome/chrome-linux-arm64/chrome` (add item by item) |
| Scope | Global (all projects) or Project (current workspace only) |

Or edit the config file directly — global `~/.hulicode/mcp.json`, project-level `<workspace>/.hulicode/mcp.json` — effective within seconds of saving:

```json
{
    "mcpServers": {
        "playwright": {
            "command": "npx",
            "args": [
                "-y",
                "@playwright/mcp@latest",
                "--headless",
                "--no-sandbox",
                "--executable-path",
                "/opt/chrome/chrome-linux-arm64/chrome"
            ],
            "enabled": true
        }
    }
}
```

`--no-sandbox` is mandatory in containers or the browser crashes on launch; `--executable-path` points to the installed Chromium, avoiding Playwright re-downloading.

The default headless User-Agent carries a `HeadlessChrome` marker some sites block on; append `--user-agent` to override (add as two argument items in the UI):

```
--user-agent
Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/153.0.0.0 Safari/537.36
```

Screenshots and other outputs default to `.playwright-mcp/` under the run directory — the current workspace root — leaving untracked files in the repository. Append `--output-dir` to move them out:

```
--output-dir
/root/playwright-output
```

Exception: screenshots with a specified file name resolve relative paths against the workspace, bypassing `--output-dir`; use absolute paths.

## 4. Verify

In "Settings → MCP servers", the `playwright` row should show connected with a tool count; on connection failure tap the log button at the top right.

Then start a new session (tool lists fix at session start) and have the AI open a page and screenshot; a returned image means the chain works. First connection waits for `npx` to download `@playwright/mcp`, measured 3–4 minutes.

## FAQ

| Symptom | Cause | Fix |
| --- | --- | --- |
| `Target closed` or crash on launch | Missing `--no-sandbox` | Add the argument and reconnect |
| Running chrome directly in terminal reports `/dev/shm` FATAL | Container has no `/dev/shm` and `/dev` is unwritable | Add `--disable-dev-shm-usage`; Playwright-launched instances are unaffected |
| `chrome: not found` or binary won't execute | Alpine (musl) container, or package/architecture mismatch | Switch to a Debian/Ubuntu image; verify arm64 vs x64 package |
| Chinese shows as boxes in screenshots | Missing Chinese fonts | Run `apt-get install -y fonts-noto-cjk` |
| Screenshot blank or fully transparent | Occasional render failure without GPU | Retry once; if still blank, use JPEG format |
| First call waits minutes | `npx` downloading `@playwright/mcp` | Wait for completion; local cache afterwards. Or switch npm registry to `https://registry.npmmirror.com` |
| No `playwright` in MCP list | Config ineffective or JSON syntax error | Confirm `mcp.json` parses, then tap "Reconnect" at the top right |

## Appendix: One-click Install Script

This script does steps 1–3 plus automatic download-source switching, archive verification, skipping download when installed, and backing up `mcp.json` before writing. Save as `/tmp/install-playwright.sh` and run `bash /tmp/install-playwright.sh`:

```bash
#!/usr/bin/env bash
set -euo pipefail

VERSION="${CHROME_VERSION:-153.0.8010.12}"
DIR=/opt/chrome
ZIP=/tmp/chrome-$VERSION.zip

case "$(uname -m)" in
  aarch64|arm64) SUB=linux-arm64; NAME=chrome-linux-arm64 ;;
  x86_64)        SUB=linux64;     NAME=chrome-linux64 ;;
  *) echo "Unsupported architecture: $(uname -m)"; exit 1 ;;
esac
BIN="$DIR/$NAME/chrome"

[ "$(id -u)" = 0 ] || { echo "Run as root"; exit 1; }
command -v python3 >/dev/null || { echo "Missing python3"; exit 1; }
command -v npx >/dev/null || echo "[Warning] npx not found; MCP service cannot start"

need=()
command -v unzip >/dev/null || need+=(unzip)
fc-list :lang=zh 2>/dev/null | grep -q . || need+=(fonts-noto-cjk)
if [ ${#need[@]} -gt 0 ]; then
  echo "Installing dependencies: ${need[*]}"
  apt-get update -qq && apt-get install -y -qq "${need[@]}"
fi

if [ -x "$BIN" ]; then
  echo "Already installed, skipping download: $BIN"
else
  for url in \
    "https://cdn.npmmirror.com/binaries/chrome-for-testing/$VERSION/$SUB/$NAME.zip" \
    "https://storage.googleapis.com/chrome-for-testing-public/$VERSION/$SUB/$NAME.zip"
  do
    echo "Downloading: $url"
    curl -fL --retry 3 --retry-delay 2 -o "$ZIP" "$url" && break
    echo "[Warning] Source unavailable, switching to next"
  done
  [ -s "$ZIP" ] || { echo "All download sources failed"; exit 1; }

  mkdir -p "$DIR"
  unzip -tq "$ZIP" && unzip -q "$ZIP" -d "$DIR"
  rm -f "$ZIP"
fi

"$BIN" --version

BIN="$BIN" python3 - <<'PY'
import json, os, shutil
p = os.path.expanduser("~/.hulicode/mcp.json")
os.makedirs(os.path.dirname(p), exist_ok=True)
data = {}
if os.path.exists(p):
    shutil.copy(p, p + ".bak")
    with open(p, encoding="utf-8") as f:
        data = json.load(f)   # Syntax errors exit with an error, without overwriting
data.setdefault("mcpServers", {})["playwright"] = {
    "command": "npx",
    "args": ["-y", "@playwright/mcp@latest", "--headless", "--no-sandbox",
             "--executable-path", os.environ["BIN"]],
    "enabled": True,
}
with open(p, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=4, ensure_ascii=False)
print("Wrote playwright config")
PY

echo "Install complete: $BIN"
```

`CHROME_VERSION` specifies other versions. After installing, return to step 4 to verify.
