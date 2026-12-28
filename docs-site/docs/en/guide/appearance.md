# Appearance and Language

Tap "Appearance theme" on the "Settings" home to enter the standalone appearance settings page. "Background image" and "Language" remain adjustable in the bottom sheet on the settings home.

## Appearance Theme

The appearance page groups by "Light/dark mode", "Color scheme" and "Personalization". Light/dark, dynamic color and built-in schemes apply and save immediately on selection; stay on the page to compare continuously. "Personalization" opens the "Theme packs" page.

### Light/Dark Mode

One of three: follow system, always dark, always light.

### Color Schemes

Four presets, each tuned for light and dark:

- **Default blue**: cool gray page background and white cards in light mode; blue mainly for selected states and primary actions.
- **Coffee**: warm terracotta + off-white paper feel.
- **Graphite**: neutral cool gray, minimal color interference.
- **Forest**: low-saturation green.

The swatch outer ring is the theme's page background, the inner ring its primary color; previews follow the current light/dark mode.

Git lane colors, log-level colors and diff add/remove red/green are functional markers that do not change with theme, keeping meanings consistent across themes. Editor syntax highlighting and terminal colors are separate settings: editor schemes are chosen in editor settings, and theme packs can provide them too.

### Monet Color

When enabled, extracts colors from the system wallpaper, replacing the currently selected app scheme; built-in schemes become unselectable. Off by default.

Requires Android 12+; on older devices the switch is unavailable with an explanatory description. Wallpaper palettes are system-generated and vary greatly by vendor; turn it off if the result disappoints.

### Navigation Bar Style

The bottom navigation bar has four tabs: Home / Chat / Files / Settings. The app opens on Home (Huli Public Site account, today's free quota, container/SSH status, and recent sessions); tap Chat for the conversation page and Files to manage the current workspace. A dot on the Chat icon means a conversation is running; switching tabs does not interrupt it. Re-selecting the current tab scrolls Home to top, opens the Chat sidebar, refreshes Files, or returns Settings to its menu root. The bottom bar is hidden during first-run onboarding, so Home/Files are unreachable then. The provider editor has its own "Config / Models" sub-navigation bar and the "Connections & Sync" page has a "Connections / Mounts / Built-in FTP" sub-navigation bar; on narrow screens the main bottom navigation hides while either is open so the two bars never overlap, and returns when you leave the page/settings. On large-screen dual-pane layouts the main navigation stays visible.

Under "Settings → Appearance theme → Navigation bar style" you can switch between three styles, applied and saved immediately: Default floating capsule (a centered, narrowed frosted-white capsule hovering over page content with a soft shadow; the selected tab sits in a full-cell grey oval pill with its icon and label in the theme color, unselected tabs use dark icons; Home, Files and Chat reserve bottom clearance equal to the bar height plus its vertical margins and the system navigation bar, so scrolling to the end fully reveals the last item and the input box; the Settings menu list instead extends to the very bottom of the screen so options slide out from the bottom edge, behind the capsule, with end-of-list padding that lets About scroll fully above the capsule, while Settings detail pages keep the bottom clearance; no such clearance is reserved while the keyboard is up or the bottom bar is hidden), iOS Liquid Glass (the same centered narrow capsule, using the open-source Kyant0/AndroidLiquidGlass Backdrop library to truly sample the background with blur and lens refraction; the selected slider has chromatic-aberration refraction, highlight and inner shadow, can be pressed and dragged, and springs to the nearest tab on release; refraction needs Android 13+, blur needs Android 12+, older versions degrade to a translucent capsule), and MIUI style (the same floating capsule, with a light theme-tinted selected pill, bold label, and no dark tap overlay). In-page sub-navigation bars (provider editor Config / Models, Connections & Sync, Git, Backup, Credentials & Signing, Plugins, Logs, SSH host keys, etc.) follow the same style setting, and all three styles are the same floating centered capsule as the main bar (narrowed to the item count, with content showing through on both sides and below): Default uses a grey pill, MIUI a light theme-tinted pill with a bold label, and Liquid Glass a translucent frosted-white surface with a grey slider (same material parameters as the main bar; true refraction is main-bar only).

The app does not hide the status bar full-screen: Home, Files and other pages keep content clear of the status bar so it never overlaps the clock, signal or battery icons; after leaving a full-screen state such as anti-mistouch mode, the status bar is shown again automatically.

## Theme Packs

Install and enable a theme pack under "Settings → Plugins", then open "Settings → Appearance theme → Theme packs". Enabling does not auto-change appearance. Theme resources live on the phone; no network, SSH connection or container initialization needed.

- **Change the whole set**: tap the first row's dropdown and pick a theme pack. Items it provides apply immediately; unprovided items stay as-is. When all five items use one theme, the first row shows the plugin name; mixed use shows "Custom".
- **Change single items**: tap the dropdown for "App colors", "Icons", "Terminal colors", "Editor colors" or "Background image" and pick a supported built-in scheme or theme pack for that item. Switching app colors alone does not change icons; if icons still come from a theme pack, their shape/color overrides keep applying. To restore, choose "Built-in icons" on the "Icons" row; for editor colors choose "Built-in (editor settings)". Missing icons still use built-ins; brand and warning icons stay original. Disabling or uninstalling affects only items using that pack.
- **Restore defaults**: tap the reset button at the top right; confirming restores default blue, built-in icons, terminal following the app, editor following editor settings, no background image, and turns dynamic color off. Light/dark mode, installed theme packs and saved personal backgrounds are not deleted. Re-select a personal background from the background dropdown when needed.

"Current appearance preview" at the page bottom shows the active app palette, common home icons, terminal palette and editor palette (when a theme pack provides them). A visible background image also shows a thumbnail for checking mixes.

With a theme-pack background, opacity is also adjustable under "Background image" on the settings home; this does not change the chat bottom bar's translucency.

## Custom Background Image

Set one global background image:

- **Choose image**: pick from the system gallery as the app-wide background, overlaid on all page content (watermark effect, no touch interception). The terminal page stays pure black without background.
- **Opacity**: the slider shows 0%–100%, mapped to an effective 0%–20% (100% on the slider equals 20% opacity) so text stays readable. Default 15%, live while dragging.
- **Remove background**: restores the default solid background.

The background file lives in the app's private directory and is **not exported with backups**; switching devices requires re-setting it.

## Language

Follow the system language, or specify a supported language directly.

## Terminal Appearance

Terminal color theme, font, size and cursor style are a separate settings set; see [Terminal](/en/guide/terminal#appearance-settings).

## Font Settings

Settings → Appearance → Fonts:

- **Follow system** (default): system default font.
- **Built-in fonts**: sans-serif, serif, monospace.
- **Custom font**: import a ttf / otf / ttc font file (max 30 MB), stored in the app's private directory, effective globally (chat, settings, etc.). Deleting the custom font restores follow-system.
- **Font size / line height**: sliders adjust global font size (85%–130%) and line height (90%–150%) with live preview.

Backups save font mode, size and line-height settings; the custom font file itself does not enter backups and needs re-import after restore.

## Sections and language notes

- Appearance order: Light/Dark, Color scheme, Navigation bar style, Fonts, Personalization (theme packs).
- UI languages: Chinese and English only.
- Home shows today's free model quota, container/SSH status (CPU / memory / load), and the 3 most recent sessions (tap to open).
