# Appearance and Language

Tap "Appearance theme" on the "Settings" home to enter the standalone appearance settings page. "Background image" and "Language" remain adjustable in the bottom sheet on the settings home.

## Appearance Theme

The appearance page groups by "Light/dark mode", "Color scheme" and "Personalization". Light/dark, dynamic color and built-in schemes apply and save immediately on selection; stay on the page to compare continuously. "Personalization" opens the "Theme packs" page.

### Light/Dark Mode

One of three: follow system, always dark, always light.

### Color Schemes

Four presets plus a custom scheme, each tuned for light and dark:

- **Default blue**: cool gray page background and white cards in light mode; blue mainly for selected states and primary actions.
- **Coffee**: warm terracotta + off-white paper feel.
- **Graphite**: neutral cool gray, minimal color interference.
- **Forest**: low-saturation green.
- **Custom**: pick primary, accent, tertiary and background colors to generate the whole scheme. Tap a swatch or enter a hex value; `#RGB` / `#RGBA` / `#RRGGBB` / `#AARRGGBB` are all accepted (e.g. `#fff`, `#ffff`, `#2563EB`), with any alpha channel ignored. Input previews live and is saved; invalid values show a clear error and do not apply. Light and dark schemes are derived automatically from the four colors.

The swatch outer ring is the theme's page background, the inner ring its primary color; previews follow the current light/dark mode.

Git lane colors, log-level colors and diff add/remove red/green are functional markers that do not change with theme, keeping meanings consistent across themes. Editor syntax highlighting and terminal colors are separate settings: editor schemes are chosen in editor settings, and theme packs can provide them too.

### Monet Color

When enabled, extracts colors from the system wallpaper, replacing the currently selected app scheme; built-in schemes become unselectable. Off by default.

Requires Android 12+; on older devices the switch is unavailable with an explanatory description. Wallpaper palettes are system-generated and vary greatly by vendor; turn it off if the result disappoints.

### Navigation Bar Style


Under "Settings → Appearance theme → Navigation bar style" you can switch between three styles, applied and saved immediately: Default floating capsule (a centered, narrowed frosted-white capsule hovering over page content with a soft shadow; the selected tab sits in a full-cell grey oval pill with its icon and label in the theme color, unselected tabs use dark icons; the lists on Home, Files, the chat picker and every Settings section (menu, AI group chat, Appearance theme, etc.) extend to the very bottom of the screen so options slide out from the bottom edge, behind the capsule, with end-of-list padding equal to the bar height plus its vertical margins and the system navigation bar so the last item can scroll fully above the capsule; no such clearance is reserved while the keyboard is up or the bottom bar is hidden), iOS Liquid Glass (the same centered narrow capsule, using the open-source Kyant0/AndroidLiquidGlass Backdrop library to truly sample the background with blur and lens refraction; the selected slider has chromatic-aberration refraction, highlight and inner shadow, can be pressed and dragged, and springs to the nearest tab on release; refraction needs Android 13+, blur needs Android 12+, older versions degrade to a translucent capsule), and MIUI style (the same floating capsule, following the open-source compose-miuix-ui/miuix HyperOS recipe: solid container surface, neutral grey selected pill, bold dark selected label, unselected icons/labels at 40% opacity, no dark tap overlay). Every navigation control follows the same style setting globally: the main capsule, in-page sub-navigation bars (provider editor Config / Models, Connections & Sync, Git, Backup, Credentials & Signing, Plugins, Logs, SSH host keys, etc.), all segmented controls (the drawer's Chats / Files switch, the MCP editor, and more), the floating selection bar, the browser top and bottom bars, the editor shortcut bar and its group tabs, editor file tabs and terminal tabs, and the backup target-type and remote protocol/auth segmented controls; Settings sections with their own sub-navigation bar (Plugins, Backup, Logs, Connections & Sync, provider editor) hide the main bar while open at any window width, leaving only the sub-bar instead of stacking both; skill/sub-agent/prompt editors, plugin WebView pages and the AI group-chat list likewise reserve bottom padding for the capsule/system navigation bar, sub-bar lists keep enough clearance at large font sizes, and list viewports shrink with the keyboard instead of being covered by it, and all three styles are the same floating centered capsule as the main bar (narrowed to the item count, with content showing through on both sides and below): Default uses a neutral grey pill, MIUI a solid surface with a neutral grey pill and bold label (segmented controls follow the miuix TabRow: 42dp tall, 12dp corners, track and selected face one shade apart), and Liquid Glass a translucent frosted-white surface with a gradient highlight border and a droplet slider (the main bar additionally has true Backdrop sampling refraction, so list items scrolling behind the capsule show through blurred inside the bar; in-page sub-bars and segmented controls live inside the content layer and use the same frosted highlight material, with capsule-shaped sliders and no shadow-bleed grey block). Sub-navigation bars and segmented controls support the same long-press-and-drag slider switching as the main bar (Git, Plugins, Backup, Logs, Connections & Sync, Settings sub-bars, the drawer's Chats / Files switch, the MCP editor segmented controls, and all others alike, in the Liquid Glass style and with global Liquid Glass on, and long-press dragging also works in the Default/MIUI styles): the slider follows your finger while dragging and springs to the nearest item on release, while plain tapping still switches as before.

Chat detail and group chat detail pages do not show the bottom navigation bar; it returns on the chat picker and group list pages respectively (with "Groups" highlighted on the group list; bottom bar order is Home / Chat / Groups / Files / Settings).

### Personalization

Under "Settings → Appearance theme → Personalization" (sliders show percentages/values, preview live while dragging, and are saved; search Settings for "card transparency" etc. to jump straight there):

- **Card transparency**: 0%–70%, default 0% (fully opaque). Applies to semantic card surfaces across the app (settings groups, list cards, etc.).
- **Navigation bar transparency**: 0%–60%, default 0%. Applies to the main bottom capsule and sub-navigation/segmented containers.
- **Background image blur**: 0–24dp, default 0. Applies to the global custom background image (no effect below Android 12, where the system does not support it).
- **Card corner radius**: 0–28dp, default 14dp. Applies to card containers such as settings groups, with a live preview card.
- **Global liquid glass**: a switch, off by default. The background image sits in a background layer behind the content; when on, page backgrounds turn transparent so gaps between cards show the background image directly, and settings group cards, Connections & Sync connection cards (no longer fixed white), home/chat-list cards, AI group-chat list cards, message bubbles, member cards and the group drawer, primary page buttons (such as New chat on the chat picker), the left chat drawer (low-alpha tint refracting the sampled background so the background image shows through without letting underlying chat text show through; pinned session cards use the same material), plus navigation controls, refract that static background layer as liquid glass; bottom sheets across the app (in-chat model switching, terminal settings, and others), living in their own windows, uses the same high-opacity frosted surface with a highlight border as glass popup menus, with model cards, the search field, and terminal-settings theme/font chips in the same material (Kyant0/AndroidLiquidGlass Backdrop: vibrancy + blur + lens, with only a low-alpha tint). Only the static background layer is recorded, never page content, avoiding the jank/crashes of re-recording the whole screen during streaming; glass controls inside sheets use a translucent fallback of the same material, and the terminal, editor code area, images/video, and plugin WebView content are not covered. The background opacity slider percentage is the effective opacity (100% shows the background image fully, 0% is fully transparent). Low-memory devices (the 256MB memoryClass tier) still get true liquid-glass sampling refraction with the background image showing through; only per-card blur and refraction strength are reduced for smoothness, never a solid white card. Only on extremely low memory (128MB or below) or under heavy heap pressure do weak-tier cards temporarily fall back to translucent frosted surfaces, with the background image still showing through, and refraction resumes automatically once the pressure clears.
- **Global MIUI**: a switch, off by default, next to global liquid glass and mutually exclusive with it (turning one on turns the other off; MIUI wins if a theme pack enables both). When on, cards (including Connections & Sync connection cards, AI group-chat list cards, message bubbles, member cards and the group drawer), main and sub navigation, drawers, segmented controls, switches and primary page buttons (such as New chat on the chat picker, a miuix primary solid face with 16dp corners), the in-chat model-switching sheet and the left chat drawer (its material extends into the status-bar area instead of a solid white band on top) use MIUI material globally, following the open-source compose-miuix-ui/miuix (HyperOS design guidelines) recipe: light mode is a #F7F7F7 grey page with white cards, dark mode a black page with #242424 cards, 16dp solid cards with no border, neutral grey selected nav pill with bold dark label and 40% unselected opacity, 42dp segmented controls with 12dp corners, and 49x28dp switches with a white thumb. Global MIUI does not cover up a custom background image: the page background stays transparent so the image shows through the gaps between cards, and card faces stay near-solid and readable (opacity clamped to 82%-94%, so the image also faintly shows through the cards and the card-opacity slider works in this mode too; the grey/black page with solid cards remains when no background image is set). Searchable in settings, editable by AI via `appearance.miuiGlobal`, and packable in a theme pack personalization slot as `miuiGlobal`.
- **Lines and show-through fixes**: iOS liquid glass, global liquid glass and MIUI now share tightened border/opacity rules — bottom-sheet and dropdown containers are fully opaque (no underlying text showing through, no stray line across search fields or credential sheets), nested glass-in-glass controls use reduced highlights to avoid double frames, and card surfaces have an opacity floor so text never bleeds through as lines; MIUI forces solid surfaces with no borders or card shadows instead of inheriting glass borders; the chat message area uses a thicker frosted layer for readability and the input box follows the global material. Glass refraction pauses briefly while the keyboard animates, then resumes.
- **Popup menu material**: Default / Glass, with Glass selected by default. Every tap-to-open dropdown menu (theme pack slots, chat header, editor, Git branches, remote connections, token-stats filters, and more) shares one material: Glass is a translucent frosted surface with a gradient highlight edge and large corners, opaque enough that menu text stays readable and does not blur into the text below (menus live in a separate window and cannot sample the main window background for true refraction, so a frosted surface is used); Default restores the stock Material menu surface.


The app does not hide the status bar full-screen: Home, Files and other pages keep content clear of the status bar so it never overlaps the clock, signal or battery icons; after leaving a full-screen state such as anti-mistouch mode, the status bar is shown again automatically.

## Theme Packs

Install and enable a theme pack under "Settings → Plugins", then open "Settings → Appearance theme → Theme packs". Enabling does not auto-change appearance. Theme resources live on the phone; no network, SSH connection or container initialization needed.

- **Change the whole set**: tap the first row's dropdown and pick a theme pack. Items it provides apply immediately; unprovided items stay as-is. When every item the pack provides uses that one theme and nothing is mixed in from another pack, the first row shows the plugin name; mixed use shows "Custom".
- **Change single items**: tap the dropdown for "App colors", "Icons", "Terminal colors", "Editor colors", "Background image" or "Personalization" and pick a supported built-in scheme or theme pack for that item. Switching app colors alone does not change icons; if icons still come from a theme pack, their shape/color overrides keep applying. To restore, choose "Built-in icons" on the "Icons" row; for editor colors choose "Built-in (editor settings)". Missing icons still use built-ins; brand and warning icons stay original. Disabling or uninstalling affects only items using that pack.
- **Personalization slot**: a theme pack can bundle a whole personalization setup (the `personalization` section, `schemaVersion: 2`); applying it writes each provided item and leaves unprovided items at your current values. Packable items: card opacity `cardAlpha` (0.3-1), nav bar opacity `navBarAlpha` (0.4-1), background blur `backgroundBlurDp` (0-24), card corner radius `cardCornerRadiusDp` (0-28), global liquid glass `liquidGlassGlobal`, global MIUI `miuiGlobal` (mutually exclusive with global liquid glass; MIUI wins if a pack enables both), nav bar style `navBarStyle` (`DEFAULT`/`LIQUID_GLASS`/`MIUI`), popup menu material `popupMenuMaterial` (`DEFAULT`/`GLASS`), light/dark mode `themeMode` (`AUTO`/`LIGHT`/`DARK`), color scheme `presetId` (`default`/`coffee`/`graphite`/`forest`/`custom`), dynamic color `dynamicColor`, the four custom colors `customPrimary`/`customSecondary`/`customTertiary`/`customBackground` (`#RRGGBB`), background opacity `backgroundAlpha` (0-1, 1 = fully shown), font source `fontMode` (`SYSTEM`/`SANS_SERIF`/`SERIF`/`MONOSPACE`; custom font files are not packed), font scale `fontScale` (0.85-1.3), and line height scale `lineHeightScale` (0.9-1.5). Precedence: theme-pack app palette > dynamic color > color scheme/custom colors. A pack carrying only the four custom colors (no app palette) switches to the Custom scheme so the colors take effect (missing color slots reset to the default four colors instead of reviving previously stored ones; `presetId: custom` with no colors resets all four); with an app palette, the palette wins, the four colors are stored for later, and the pack's `presetId`/`dynamicColor: true` are not persisted. A pack that gives a scheme/colors without `dynamicColor` turns dynamic color off so the scheme takes effect. `backgroundAlpha` applies only to the personal background and never overrides a pack background's `background.opacity`; adjusting background opacity does not break whole-pack detection. Packs with out-of-range values, unknown enum values, or insufficient contrast (body text <4.5, secondary text/primary <3, terminal/editor foreground <4.5) are rejected on import. Choosing "Default personalization" on the Personalization row resets transparency, blur, corner radius, liquid glass, nav bar style, popup menu material and font scale, together with light/dark mode, color scheme, dynamic color, the four custom colors and background opacity. Older packs (`schemaVersion: 1`) keep working as before; they simply have no personalization section.
- **Restore defaults**: tap the reset button at the top right; confirming restores follow-system light/dark, default blue, built-in icons, terminal following the app, editor following editor settings, no background image, turns dynamic color off, clears the four custom colors, and resets personalization (transparency, blur, corner radius, liquid glass, nav bar style, popup menu material, font scale, background opacity) to defaults. Installed theme packs and saved personal background files are not deleted. Re-select a personal background from the background dropdown when needed.

"Current appearance preview" at the page bottom shows the active app palette, common home icons, terminal palette, editor palette (when a theme pack provides them), and current personalization values (card/nav-bar transparency, background blur, card corner radius, global liquid glass, nav bar style). A visible background image also shows a thumbnail for checking mixes.

With a theme-pack background, background opacity is also adjustable in the "Background image" group on the Appearance theme page or under "Background image" on the settings home (slider percentage is the effective opacity, 100% = fully shown); this does not change the chat bottom bar's translucency or break whole-pack detection.

## Custom Background Image

Set one global background image:

- **Choose image**: pick from the system gallery as the app-wide background, sitting in the background layer behind page content (not a watermark overlay, no touch interception); page backgrounds and gaps between cards show it. Opaque areas such as the terminal and editor code area do not show it.
- **Background opacity**: drag the slider under Settings → Appearance theme → Background image, or in the "Background image" sheet on the settings home; searching settings for "background opacity" also jumps there. The slider percentage is the effective opacity: 100% shows the background image fully, 0% is fully transparent. The default is 15% for readability; higher values make the background stronger at the cost of text contrast, live while dragging; the slider has no effect until a background image is set. A theme pack's `backgroundAlpha` (0–1) and appControl's `appearance.backgroundAlpha` are effective opacity values.
- **Remove background**: restores the default solid background.

The background file lives in the app's private directory; it is exported with backups only when "Appearance assets (background image/custom font)" is checked, otherwise switching devices requires re-setting it.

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

Backups save font mode, size and line-height settings; the custom font file is included only when "Appearance assets (background image/custom font)" is checked, otherwise it needs re-import after restore.

## Sections and language notes

- Appearance order: Light/Dark, Color scheme, Navigation bar style, Fonts, Personalization (theme packs).
- UI languages: Chinese and English only.
- Home shows, in order, the free-model daily count card, container/SSH status (the local container shows CPU / memory used by processes inside the container, 0 when it is not running; SSH shows remote load / memory / CPU), and the 3 most recent sessions (tap to open). The free model needs no sign-up, sign-in, or API key; the card shows today's sent/remaining calls (about 1,000 per day as a local soft count, not a hard limit, counted per actual send rather than per token, resetting at midnight Asia/Shanghai, refreshed live after each call and automatically after midnight).
