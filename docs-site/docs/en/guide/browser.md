# Built-in Browser

Since 1.12.0, you can use the built-in browser to preview project pages, or let the AI open web pages, operate them and take screenshots. You do not need to stay on the browser panel; the AI can also operate in the background.

## Opening the Browser

1. Open the sidebar at the top left of chat and tap "Browser" at the bottom.
2. Type a URL or search term in the address bar and press Enter.
3. On a phone, press Back to return to chat; on a tablet, the browser opens to the right of chat and you can drag the divider.

The browser bottom bar offers forward, back, new tab and tab management; refresh is next to the address bar. Search terms are searched with Bing.

Switching to another workspace closes old tabs and cancels in-progress browser operations; after a refresh or reconnect in the same workspace, tabs are kept. Site cookies and browser settings are unaffected.

## Local File Preview

To preview a single HTML file, enter a workspace path in the address bar, e.g. `~/workspace/index.html`; files on the phone can use an address like `file:///storage/emulated/0/Download/index.html`. Local pages may only load relative resources (styles, scripts, images) inside that file's own directory; files outside it are not loaded. Once you navigate from a local page to a remote site, local directory access is revoked, so remote pages cannot read local files. The browser only allows http/https page navigation; web pages cannot directly open `file:`, `intent:` or similar links. Plain http pages are blocked by the system by default (localhost / 127.0.0.1 excepted); for LAN http pages use https, or serve locally and map the port to a localhost address.

If the project needs a dev server, start it in the [terminal](/en/guide/terminal) first, then open the service address in the browser. This works especially well for remote SSH workspaces: opening a remote HTML file directly cannot load its relatively-referenced styles, scripts and images. Map the service port to your phone as described in [remote port forwarding](/en/guide/remote-ssh), then open the mapped address.

## Letting the AI Check a Page

1. Send the AI the page address and what to check, e.g. "Open `index.html` in the workspace and screenshot it; check for horizontal scrolling on mobile."
2. If login is needed, complete it manually in the browser first, then return to chat and let the AI continue.
3. While the browser panel is open, handle any page confirmation or input dialogs in the panel; the AI will not answer them for you.

If you only need to search for information or extract static page text, just ask the AI to search or read the link. Use the built-in browser when clicking, form filling or screenshots are needed, or when the page must run scripts to render.

::: details What web operations can the AI do
- **Browse**: open addresses, switch tabs, go forward/back, refresh, scroll, or wait for content to appear.
- **Interact**: click, fill forms, select dropdown options, hover, press keys. If a page confirmation or input dialog appears during background operation, the AI can handle it; when you have the browser panel open, you confirm in the panel.
- **Inspect**: extract body text, page structure and accessibility information, view the console, run JavaScript, or take screenshots. You can ask the AI to locate elements by button text or page element; no selectors needed.
:::

## Developer Tools

Tap "More settings" at the right of the bottom bar and enable "Developer tools". A floating button appears at the bottom right of the page; tap it to view page elements, console logs and network requests.

The in-page developer tools (floating button) work in release builds; remote debugging via desktop Chrome `chrome://inspect` is only enabled in debug builds, never in release builds.

## Adjusting Page Appearance

- **Page too bright**: adjust "Night mode" in "More settings". It follows the app's light/dark appearance by default, and screenshots also render dark when enabled.
- **Need the site to load as another device**: switch "User-Agent" in the same menu — desktop, Android phone or tablet, iPhone, iPad, or a custom value. The current page refreshes automatically. Choose "System default" to restore.

## When Operations Time Out

Open the browser panel first and check whether the page is displayed or waiting for login or a page dialog. If the page has not loaded, check the network and [proxy](/en/guide/proxy). Once resolved, ask the AI to reopen the page in the current workspace. After switching workspaces you cannot continue operating the original tabs.

Entry: tap Chat in the bottom bar, then open the browser from the chat page.
