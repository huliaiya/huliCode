# GitHub 一键授权配置

hulicode 的 GitHub 一键授权是自有 GitHub App（`hulicode-app`）的设备码流：用户在「凭证」页点一键授权，浏览器打开时设备码已预填，确认后拿到 user access token；令牌权限 = App 细粒度权限 ∩ 安装时选中的仓库。授权后软件会立刻体检安装状态（装没装、仓库范围、写权限齐不齐），有短板当场在弹层里引导补齐，不必等 AI 建仓/push 时才报 403。

这一页讲维护者怎么把这个 App 配到最顺：普通用户不用看，点一键授权、安装时选 **All repositories** 即可。

## App 设置清单

在 GitHub 的 Developer settings → GitHub Apps → `hulicode-app` 里确认：

| 设置 | 建议值 | 说明 |
| --- | --- | --- |
| App 类型 | Public | 任何用户都能安装；私有 App 只有所有者能装 |
| Device Flow | 启用（Enable Device Flow） | 一键授权走设备码流，没开会直接报错 |
| Expiring user access tokens | 启用 | 令牌短期有效 + refresh token 自动轮换，软件已支持自动刷新 |
| Webhook | 不需要可关 | 软件不接收 webhook，关掉少一个暴露面 |

## 权限（最小够用）

Repository permissions：

| 权限 | 级别 | 用途 |
| --- | --- | --- |
| Contents | Read and write | `git push` / 拉取代码 |
| Workflows | Read and write | 推送 `.github/workflows/` 文件（没有它改工作流会被拒） |
| Repository creation | Read and write | AI 用内置 `githubRepo` 工具建仓；这是最小权限，优先于旧的 Administration（后者还能删仓/转移仓库） |
| Installation repositories | Read and write | 把新建仓库自动加入安装范围（用户只选了部分仓库时） |
| Metadata | Read | GitHub 强制项，自动带上 |

不需要 Administration、Secrets、Actions 等更大权限；确有需要再加。注意：

- 改完 App 权限后，已安装用户要在安装设置里**接受新权限**才生效；软件体检会把缺的权限列出来并给出直达链接。
- 权限越小，用户安装时越敢选 All repositories，建仓后也不用再逐个勾仓库。

## 用户侧流程（软件已自动引导）

1. 「凭证」页点 github.com 一键授权 → 浏览器打开预填好设备码的页面 → 确认授权。
2. 没装 App 时弹层给出安装入口，建议选 **All repositories**；装好回来提示自动消失，不用重新授权。
3. 只选了部分仓库或缺写权限时，弹层会说明短板并给出安装设置直达链接；补齐后提示自动更新。
4. 之后 AI 建仓走内置 `githubRepo` 工具（令牌只在宿主侧用、不进容器），`git push` 凭据自动注入。

## 自建自己的 App（fork 维护者）

想换成自己的 GitHub App：按上表在 GitHub 注册一个 Public App、启用 Device Flow 与 expiring tokens，然后把代码里的 client_id 与 slug 换成自己的：

- `GitHubDeviceFlowClient.GITHUB_APP_CLIENT_ID`（client_id 是公开标识，设备码流不需要 client_secret，不要把 secret 写进 App）
- `GitOAuthPorts.GITHUB_APP_SLUG`（安装页 URL 由它拼出）

换完重新构建即可，用户授权与安装都会走你的 App。
