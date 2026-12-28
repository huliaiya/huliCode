# GitHub One-tap Authorization Setup

hulicode's GitHub one-tap authorization uses its own GitHub App (`hulicode-app`) with the device flow: tap authorize on the Credentials page, the browser opens with the device code pre-filled, and confirming yields a user access token. Token permissions = the app's fine-grained permissions ∩ the repositories selected at install time. Right after authorization the app checks the installation (installed or not, repository scope, write permissions) and guides the user to fix any gap on the spot, instead of failing later when the AI creates a repo or pushes.

This page is for maintainers configuring the app. Regular users only need to tap authorize and choose **All repositories** when installing.

## App settings checklist

Under GitHub Developer settings → GitHub Apps → `hulicode-app`:

| Setting | Recommended | Why |
| --- | --- | --- |
| Visibility | Public | Anyone can install it; a private app only works for its owner |
| Device Flow | Enabled | One-tap authorization uses the device flow |
| Expiring user access tokens | Enabled | Short-lived tokens with rotating refresh tokens; the app refreshes automatically |
| Webhook | Off if unused | The app receives no webhooks |

## Permissions (least privilege)

Repository permissions:

| Permission | Level | Purpose |
| --- | --- | --- |
| Contents | Read and write | `git push` / pull |
| Workflows | Read and write | Pushing `.github/workflows/` files |
| Repository creation | Read and write | AI repo creation via the built-in `githubRepo` tool; least-privilege alternative to Administration (which can also delete/transfer repos) |
| Installation repositories | Read and write | Auto-adding newly created repos to the installation when the user selected only some repositories |
| Metadata | Read | Required by GitHub, added automatically |

No Administration, Secrets, or Actions permissions are needed. Notes:

- After changing app permissions, existing installations must **accept the new permissions** in their installation settings; the in-app check lists what's missing and links straight there.
- Smaller permissions make users comfortable choosing All repositories, so new repos need no manual ticking.

## User flow (guided in-app)

1. Credentials page → github.com one-tap authorization → browser opens with the device code pre-filled → confirm.
2. If the app isn't installed, the sheet links to the install page (All repositories recommended); returning clears the prompt without re-authorizing.
3. Selected-repositories-only or missing write permissions are called out with a direct link to the installation settings; fixing them updates the prompt automatically.
4. The AI then creates repos via the built-in `githubRepo` tool (token stays host-side, never enters the container) and `git push` credentials are injected automatically.

## Using your own app (fork maintainers)

Register a public GitHub App with the settings above, enable Device Flow and expiring tokens, then swap in your identifiers:

- `GitHubDeviceFlowClient.GITHUB_APP_CLIENT_ID` (the client ID is public; the device flow needs no client secret — never ship one in the app)
- `GitOAuthPorts.GITHUB_APP_SLUG` (used to build the install URL)

Rebuild and authorization/installation will run through your app.
