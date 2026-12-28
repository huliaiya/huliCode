# Terminal

HuliCode has a full built-in terminal. In local mode it connects to the Linux container on your phone; in remote mode it connects to your SSH server. Either way it is a real shell: you can install packages, compile, and run services.

Open it from "Terminal" in the top title bar of the chat page. Existing tabs open directly without flashing a "preparing container" state; when a wait is needed it stays blank briefly and only after about 0.4s shows "Opening terminal…" or unpacking/installing/connecting progress. Tap the back button at the top left to return to chat; tapping repeatedly while returning will not exit the chat page. Going back does not close terminal tabs.

## How the AI Chooses a Command Tool

The AI picks an execution method based on whether the task is long-running and whether the session needs to persist:

- **Bash**: for short, one-off commands such as checking status; results are returned when it finishes.
- **Terminal**: for time-consuming tasks like builds and dependency installs, long-running processes like dev servers, and interactive operations that need ongoing input. You can watch the output and keep interacting in the terminal tab.

For long tasks that finish on their own, the AI can enable a completion notification and continue with the result when done; for resident services and interactive programs it checks output, sends input, or stops the process as needed.

Terminal tabs keep the full output so you can scroll back any time. Each time the AI reads, it only gets output added since its last read instead of re-reading the same history into the conversation; when it needs the full history, it can explicitly read everything.

## Tab Management

Multiple terminal tabs can run at once; the tab bar at the top scrolls horizontally. In local container or built-in SSH mode, the terminal page shows tabs belonging to the current session's workspace. Opening a session in another workspace keeps the original tabs running; switch back to see them and their output. New terminals start in their workspace directory.

- The dot before a tab name shows status: green is running, gray is finished.
- Tap the × on a tab to close it, and the + at the end of the tab bar to create one. Closing the current tab switches to a neighboring one automatically.
- Terminals the AI opens to run commands also appear here; switch over any time to watch them.
- When the AI enables completion notifications for a background task, both local and remote SSH modes deliver the exit code and tail output back to the originating session when the task ends; if the AI is busy, it receives the notification during processing or after the round ends. Stopping the current AI reply keeps pending completion notifications and delivers them after the round wraps up. Completion notifications arrive through a separate channel and do not enter the user message queue.

## Input and Copying

Tap the terminal area to focus and type directly. Long-press to select and copy output.

## Accessory Key Bar

Phone keyboards lack Esc, Ctrl and arrow keys, so the terminal provides a horizontally scrollable accessory key bar at the bottom:

- **Control keys**: `ESC`, `TAB`, `CTRL`, `ALT`. Ctrl and Alt highlight when pressed; press a letter next to form a combination.
- **Arrow keys**: up/down/left/right; long-press to send repeatedly for fast cursor movement.
- **Common combinations**: `C-c` interrupts the current command, `C-d` sends EOF or exits, `C-z` suspends the process, `C-l` clears the screen.
- **Common symbols**: `|`, `~`, `/`, `-`, `_`, `>`, `:`, `$`, `"`, `'`, etc., so you do not need to switch to the symbol keyboard.

## Appearance Settings

Tap the gear icon at the top right of the terminal page (or go to "Settings → General → Terminal settings") to adjust:

- **Color theme**: defaults to "Follow app" (matching the app theme's light/dark mode and background tone). Also built in: GitHub Light, plus five classic dark schemes — Termius Dark, Dracula, One Dark, Monokai, GitHub Dark. Selection takes effect immediately on all open tabs.
- **Font size**: adjustable from 5 to 22, with a live preview at the top of the panel. You can also pinch in the terminal area to resize; text reflows with the size and stays within the terminal area. It saves automatically when you lift your fingers and shares the same size as the settings panel. Pinching does not trigger scrolling or taps; slide with one finger again after lifting to scroll.
- **Font** (**since 1.11.0**): defaults to JetBrains Mono (no-ligature version), where `0`/`O` and `1`/`l` are clearly distinct. You can switch to the system monospace font, or tap "Import" to pick a `ttf` / `otf` / `ttc` font file from your phone; imported fonts appear in the list, tap the × on a font chip to delete it, and deleting the font in use falls back to system monospace. Chinese characters are always filled in by the system font. The font only affects the terminal, not the AI chat area.
- **Cursor style**: block, underline, or bar.

Appearance settings include Show plugin runs, controlling plugin run tabs in the terminal.

To keep background commands you run yourself in the terminal (builds, resident services) from being reclaimed by the system, enable [Background keepalive](/en/guide/background-run#background-keepalive) — automatic keepalive while the AI runs covers AI tasks only; idle terminal residency relies on that manual switch.
