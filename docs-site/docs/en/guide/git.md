# Git Version Management

Tap the Git icon at the top of chat to view project changes, commit, and switch branches (since 1.11.0). First time, try committing one file, then decide whether to push to a remote.

## Opening a Repository

Each session can bind multiple repositories: one primary repository (the AI's project root and the Git page default) plus extra bound repositories. Bindings are saved in session data and survive app restarts and session restore. The Git page shows the current session's bound repositories and can switch between them; switching sessions switches branch, status and commit history to the new session's repository and refreshes, never mixing in the previous session's uncommitted changes or staging state.

When the current session has no bound repository, the page shows an empty state with options:

- **Initialize a new repository**: creates a repository in the current session's dedicated directory with default branch `main`, then binds it to the session automatically; an empty repository with identity configured automatically writes a README and makes an initial commit.
- **Clone a remote repository** (since 1.12.0): enter any Git address (HTTPS / SSH), cloned by default into the current session's working directory and bound automatically. Private repositories need [credentials configured](#credentials-and-identity) first.
- **Choose an existing repository**: scans the workspace for existing Git repositories. When a primary repository already exists, tap Bind to add it as an extra bound repository (bind several in a row), or make a bound repository primary (the previous primary stays bound as an extra); tap a repository itself to view it. With no primary yet, selecting binds it as primary.

After the AI clones a repository with the Bash / terminal tools (into the session workspace, `/tmp`, or the home directory; `gh repo clone` counts too) or runs `git init`, HuliCode scans those locations for new `.git` directories and binds them to that session automatically (a subagent's clone binds to the main session; a long terminal clone binds when its output is next read or the tab is closed); opening the Git page also auto-binds when unbound and exactly one repository exists under the session directory, with a brief "Bound repository …" note in the conversation; manual init/clone also binds automatically and the Git page shows the repository immediately. If the conversation already has a primary repository it is not overwritten silently: repositories the AI creates or clones are added as extra bindings with a note of how many repositories the chat now has bound; manual init/clone switching the primary keeps the old primary as an extra binding. Before binding, the target is validated as a real Git work tree; failures explain why and never fake-bind; if nothing is detected, nothing is bound randomly — choose manually.

Tap the repository name below the title to open the repository menu: see and switch between all repositories bound to this chat, add a bound repository, change repository, manage remotes, or unbind the repository being viewed (unbinding the primary promotes the first extra repository). **Unbinding only removes the relationship, not repository files.** At runtime the system prompt lists every repository bound to the chat, so the AI can read, write and run commands across them. If two sessions bind the same repository path, the page shows "Shared repository" and UI states do not interfere. Deleting a session by default also deletes files, scripts and the dedicated repository created by that session (the second confirmation lists the session, repository path and file count/size); you can turn that switch off in the confirmation to delete only the session. Pre-existing external/shared repositories are never deleted.

Remote SSH sessions work the same: the repository path is on the remote server, bindings are per session, and local and SSH sessions' repositories never show in each other.

## More Hosting Platforms and Remotes

Preset support for GitHub, Gitee, GitLab, GitCode, Bitbucket, Coding, and self-hosted Gitea / Forgejo; any other Git remote address (HTTPS and SSH) can also be cloned directly, shown as "Generic Git repository" when the platform is unrecognized, without errors or refusal.

Cloning or adding a remote auto-parses the domain and path to identify platform, owner and repository name, showing the platform icon and name. Supported address formats: `https://gitee.com/owner/repo.git`, `git@gitee.com:owner/repo.git`, self-hosted addresses with ports (e.g. `http://192.168.1.10:3000/owner/repo.git`), and addresses without a trailing `.git`.

For a bound repository, tap the link icon at the top right of the Git page to manage remotes: view, edit addresses, add a second remote (e.g. push to both GitHub and Gitee as mirrors); with multiple remotes, pushing asks which one. When adding a remote you can pick a platform and fill owner/repository, or paste a full URL for auto-detection.

Platform differences are handled by an adapter layer: default branch names, web links to repository / branch / commit, and merge-request links (GitHub Pull Request, Gitee / GitLab Merge Request) are generated per platform URL rules; when a platform cannot produce an entry, the button is hidden rather than building a broken link.

## Credentials and Identity

Tap the key icon at the top right of the Git page to open "Credentials & Identity".

- **Credentials**: tap "+" to add grouped by platform — GitHub, Gitee, GitLab, GitCode, Bitbucket, Coding, self-hosted Gitea/Forgejo, and generic (any domain). Each platform has an icon, description and token-creation steps; GitHub and GitLab offer one-tap device-code authorization, Gitee offers one-tap authorization-code flow, other platforms get an official "Create token" page button with illustrated steps; manual tokens remain available. The domain is prefilled in the form (self-hosted platforms can change domain and port), the token field can show/hide, and you can generate a new SSH key pair or import an existing private key. Tapping "Test connection" before saving validates token validity, permissions and network, clearly distinguishing token errors, insufficient permissions, and network failures.
- The credential list shows platform icon, domain, username, auth method (token / SSH / quick authorization) and last verification status, with edit, delete and re-verify. Multiple accounts per platform can be saved; cloning/pushing matches the repository remote address to the corresponding platform and account, asks you to choose when several match, and never mixes tokens across platforms. Tokens show only a trailing mask, are stored encrypted, and never enter logs, screenshots or plaintext export.
- **Identity**: shows the `user.name`, `user.email` and `remote.origin.url` actually in effect for the current session's bound repository (read from git config). Supports "current repository" and "global" identity levels, repository first; unconfigured states are called out explicitly, and username/email can be filled in one tap from a saved platform account. Switching sessions switches the identity page to that session's repository config. The remote address can be edited and saved directly.

For GitHub quick login, tap "Copy and go authorize", paste the device code on GitHub and authorize (the app shown should be hulicode-app), then return to HuliCode. If you see "Install", choose on GitHub which repositories HuliCode may access; if the app is already installed (including All repositories) no prompt is shown, and after installing the prompt disappears automatically without re-authorizing. Clone/pull/push from any container directory (including repositories cloned under `/tmp`) can use saved credentials matched by domain. Device codes are valid for 15 minutes; restart login after expiry. If GitHub / GitLab / Gitee one-tap authorization overwrites a manually saved personal access token (PAT) for the same account, the success page explicitly notes the old token is no longer kept. Credentials live in the app's private directory, not the container filesystem; Git inside the container requests a single credential from the app by domain, and a matching saved credential needs your approval in a prompt (after approval, the same domain auto-passes for 1 minute).

GitLab / Gitee one-tap authorization:

- **GitLab**: ships with its own OAuth app hulicode's Application ID as the default (the authorization page should show hulicode; change it to your own app in settings). Tap GitLab "One-tap authorize" in HuliCode and authorize via device code in the browser (no client_secret needed). Expired tokens refresh automatically before Git operations (and on re-verify). Only three minimal scopes are requested — `read_user`, `read_repository`, `write_repository` — no longer the full `api`. To use your own GitLab app, register it under GitLab Preferences → Applications with Redirect URI `urn:ietf:wg:oauth:2.0:oob`, check those three scopes, and enter its Application ID.
- **Gitee**: exchanging a token requires a Client Secret. The app ships its own hulicode Client ID. The app ships with a built-in proxy Worker URL (`https://hulicode-gitee-oauth.huli-1ec.workers.dev`, repo `cloudflare/gitee-oauth-proxy`, Secret only in Worker environment variables), so one-tap authorization needs no Secret — the code is exchanged via the Worker, falling back to the on-device Secret if the proxy is unavailable. With your own proxy or without a proxy, tap Gitee "One-tap authorize" and enter that app's Client Secret (or use your own registered app with its Client ID and Secret, callback exactly `http://127.0.0.1:53682/oauth/gitee/callback`). The Secret is stored encrypted only on-device, never in code. After tapping "One-tap authorize", the app first listens for the callback locally, then automatically opens the browser authorization page (Custom Tab preferred, other browsers available); when authorization completes it returns to the app and saves the credential with no link copying. Proxy and token-exchange requests retry with backoff on transient failures such as connection resets. Only if automatic return fails do you need the fallback entry: paste the full callback URL from the browser address bar (must include the state parameter) back into the app; a bare authorization code is rejected. Cancelling while waiting lets you restart immediately.

- **Generic credentials**: the "⋮" menu at the top right of chat has a "Credentials" entry showing only the credentials page (no identity); entering via the Git page key icon keeps the Identity/Credentials tabs. The top of the credentials page is the generic credentials area, where you can manually add server logins, API keys, etc.: name, server address, username (optional), password/key, note and type. Generic credentials are stored encrypted on-device and listed masked only; they travel with an encrypted backup only if you check "Include credentials" and set a passphrase — unchecked, they never enter backups, and never in plaintext. When the AI needs a new credential it first asks about purpose, server address, whether a username is needed, and type; then it pops up a form prefilled with known items for you to fill only the secret (the AI never sees plaintext). Before use it asks your approval, then injects the secret into container environment variables for commands to reference. If you later edit or rename the credential, injection refreshes to the latest value automatically — commands just re-`source` the env file. The approved env file auto-expires and is deleted after 2 hours; re-approval is needed after expiry. The AI can also revoke injection early when done.

In remote SSH mode an "Auto-inject credentials" switch remains: it syncs only the current repository's platform credential to the current workspace on the remote server, never all platform tokens at once; injected files are readable only by the current user (0600), and unbinding the repository or turning the switch off cleans up injected credentials.

## Status: View, Stage and Commit

1. Open the "Status" tab at the bottom. Tap a file name under "Modified" or "Untracked" to see what changed first.
2. To commit only that file, tap the "+" on its right. The "Staged" group is what this commit will include; use "−" to unstage mistakes without losing file content.
3. Tap "Commit changes" and write a commit message. Or tap "AI generate" for a draft, review it, then commit.
4. Switch to the "Commits" tab to confirm the new record. To share, return to "Status" and tap "Push". Pull and push both need a remote configured.

::: details Handling multiple files at once
On the "Status" page you can "Stage all". Untracked directories expand to view or stage files individually. To unstage everything, tap "Unstage all" in the "Staged" group; it does not delete file content.

The top status card shows the current branch and commits ahead/behind upstream. With uncommitted changes, pulling warns about possible conflicts first.
:::

### Commit Dialog (enhanced since 1.12.0)

Let the AI draft a commit message, or tap type buttons like `feat` / `fix` to add a prefix. "Amend last commit" rewrites the previous commit instead of creating a new record. If that commit was already pushed, check whether collaborators depend on it first.

First push of a branch without upstream sets up tracking automatically. Since 1.12.0, if the branch is named `master`, first push can also rename it to `main` or keep the name.

### Merge Conflicts

The Git page offers merge-conflict handling since 1.12.0.

1. Find conflicted files on the "Status" page and resolve them in the editor.
2. Save, then stage each file. "Merge pending commit" means conflicts are resolved but the merge is not finished.
3. Verify the changes to keep, then tap "Commit changes". To abandon the merge, "Abort merge" restores the pre-merge state, discarding conflict-resolution changes too.

## Branches: Switch or Merge

In the "Branches" tab at the bottom, select the target branch and tap "Switch" in its menu. Selecting a remote branch creates a local tracking branch. To branch from the current branch, tap the "+" next to "Local branches", enter a name, and keep "Create and switch" on.

To merge (since 1.12.0), first switch to the branch **receiving** changes, then tap the other branch and choose "Merge branch". Check "Create merge commit" to keep a separate merge record. If local changes block switching or merging, commit or [stash](#stash) first.

::: details Rename/delete branches and tags
Tap a local branch to rename or delete it. The current branch, or a local branch with unmerged commits, cannot be deleted; deleting a remote branch changes the remote directly and cannot be undone.

Tap "+" in the "Tags" group to tag the current commit, or delete a local tag from a tag's action menu. Switching to a tag enters detached HEAD; new commits belong to no branch — create or switch back to a branch to keep developing.
:::

## Stash

Since 1.12.0, temporarily shelve changes not ready to commit. On "Status" tap "Stash → Stash changes". Check "Include untracked files" to shelve new files too.

Later, select the record in the stash box: "Pop" restores changes and removes the record, "Apply" restores and keeps it. "Drop" or "Clear all" deletes stashes irreversibly.

## Revert and Delete

Since 1.11.0, long-press a file on the "Status" page and choose based on what to recover or discard. The long-press menu can also copy the file path.

- **Restore file**: recover a deleted file from the last commit.
- **Revert changes**: discard the selected file's changes. In the "Modified" group it discards only unstaged changes; in the "Staged" group the file returns to the last commit, losing both staged and unstaged changes.
- **Revert all**: next to the "Modified" group header; discards all unstaged changes, keeping staged content.
- **Add to .gitignore** (since 1.12.0): ignore that file or files of the same type; whole untracked directories can be ignored too.

::: danger Deleting untracked files or directories
Git has no history for these files; once deleted, Git cannot recover them. Before "Revert all", also confirm no unstaged changes need keeping.
:::

## Commit History and Diffs

Tap "Commits" at the bottom to see authors, messages and the branch graph. Since 1.12.0, search by message, author or short hash. Tap a record for full details, copy the hash, and view its file list. Tap a file in the list to see its diff; tap "Open in editor" to modify. Files over 2 MB and binary files show no diff.

::: details Branch, tag or reset from history (since 1.12.0)
In commit details you can branch or tag from that commit, or reset the current branch to it. Reset moves the branch pointer; `Soft` keeps worktree and index, `Mixed` keeps the worktree but clears the index. Just viewing old changes needs no reset.
:::

## FAQ

- **Commit button disabled**: check identity is filled, files are staged, and merge conflicts are resolved.
- **Push rejected**: check whether the remote has updates; pull first and resolve local conflicts. For permission or protected-branch errors, check repository authorization and branch rules.
- **Remote auth failed**: check the repository address and access credential. With a remote SSH workspace, also see [whether credentials are synced](/en/guide/remote-ssh).
- **Repository busy**: wait for the other Git operation to finish. If output is too large, narrow the scope and view again.
- **Repository changed after switching sessions**: this is expected per-session binding; if the current session has no bound repository, the Git page shows the empty state — select or initialize manually.

## One-tap authorization scope

- GitHub/GitLab/Gitee one-tap authorization and token refresh work only on official hosts; self-hosted GitLab needs your own app client ID.
- Gitee scopes: projects pull_requests user_info.
- Tokens from all three one-tap flows auto-refresh (refresh tokens stored encrypted).
