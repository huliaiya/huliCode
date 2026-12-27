# Tablets and Large Screens

::: tip Version note
The large-screen layout described here is available since 1.11.0.
:::

On large screens HuliCode automatically switches to a two-pane layout: the sidebar can stay resident, and the editor or terminal can open beside chat; on narrow screens chat and editor take turns in the main content area.

## When It Switches

The deciding factor is the **current window width**, not screen size:

| Window width | Layout |
| --- | --- |
| Narrow (most phones in portrait) | Single pane; chat and editor both open the sidebar from the top-left menu |
| Medium (tablet portrait, phone landscape) | Single pane, slightly wider sidebar |
| Wide (tablet landscape, unfolded foldable, desktop window) | Resident sidebar (collapsible); chat can open a right pane |

Because it is based on window width, dragging HuliCode to half or a third of a tablet screen automatically falls back to single pane instead of squeezing.

## Resident Sidebar

On wide screens the session list and file tree are fixed on the left of the chat page; no need to swipe them out each time.

The sidebar can also collapse: tap the hamburger at the top left of the title bar and it slides out, giving the whole screen to the conversation; tap again to restore. The collapsed state is remembered across app restarts, rotation, and returning to chat from other pages. With the sidebar expanded on wide screens, pressing Back once collapses it first instead of exiting.

Tapping a file in the tree or selecting another session does not collapse the sidebar, so you can browse continuously.

The editor opens in the workbench on the right of the home page and does not hide the sidebar while editing. Entering the standalone settings page collapses the sidebar.

## Side-by-side Workbench

On wide screens a panel can sit to the right of chat:

- Tap the **terminal** icon in the title bar → terminal opens in the right pane; tap again to collapse
- Tap the **Git** icon → Git panel opens in the right pane; tap again to collapse
- Tap a file in the tree, or a file-path link in an AI reply → code editor opens in the right pane (images in the tree open full-screen preview instead, APKs open the system installer)

The title-bar icon for whichever panel is open is highlighted.

Watch the AI change code while checking file contents or running commands on the right, without switching pages.

**Adjust width**: drag the vertical divider to set any ratio between 30/70 and 70/30; the ratio is remembered.

**Switching files in the workbench**: the right-pane editor shares the same file tabs as on phones. Tapping "Back to session" or switching the right pane to terminal/Git only hides the editor; file tabs remain. Closing a tab with unsaved changes asks whether to save.

## Two-pane Settings

On wide screens, settings show the item list on the left (always visible) and the selected item's content on the right. Switching items changes only the right half instead of navigating pages. The back arrow at the top left leaves settings and returns to chat.

## Rotation and Split Screen Do Not Interrupt

Rotating or resizing split screen reflows the UI without reloading:

- Commands running in the terminal keep executing, output intact
- Unsaved editor changes remain
- The chat list stays at its position

## Reading Width

On wide screens chat content does not stretch full-width; it is limited to a readable width and centered — overly long lines increase reading burden. When the right pane opens and the left half narrows, content narrows with it.

## Mouse and Trackpad

With a mouse connected, hovering the divider shows a drag cursor; hold and drag left/right to adjust pane widths.
