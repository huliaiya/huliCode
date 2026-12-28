# 工具清单

AI 通过工具读写文件、执行命令和操作设备。本页列出全部内置工具；授权规则见[工具授权](/guide/permissions)，逐个开关见该页「工具管理」（默认全部打开）。插件与 MCP 工具另见[插件](/guide/plugins)、[MCP 服务器](/guide/mcp)。

## 文件与代码

| 工具 | 用途 |
| --- | --- |
| `readFile` | 读取文件内容（也用于读取被截断的工具输出） |
| `writeFile` | 新建或整文件写入 |
| `editFile` | 按原文局部替换修改文件 |
| `list` | 列目录、查看文件树 |
| `search` | 按关键词/正则搜索代码（ripgrep） |
| `sendFile` | 把工作区文件发到聊天（单文件默认上限 100 MB，可调） |
| `viewImage` | 识图：分析图片（一次最多 5 张，见[默认模型](/guide/default-models)） |
| `generateImage` | 用生图模型生成图片 |

只读工具指向工作区外或敏感路径（如 `~/.ssh`、`.env`）时逐次确认、不可记忆。

## 执行与终端

| 工具 | 用途 |
| --- | --- |
| `Bash` | 短时一次性命令，执行完返回结果 |
| `terminal` | 耗时/常驻/交互任务，多标签，可开完成通知（见[终端](/guide/terminal)） |
| `remoteConnection` | 管理远程 SSH 连接 |
| `androidCli` | Google Android CLI：Compose Preview 渲染 PNG 自查界面、官方技能管理、APK 分析、官方文档检索（见[构建 Android 应用](/advanced/build-android-app#用-android-cli-渲染-compose-预览)） |

## 联网与浏览器

| 工具 | 用途 |
| --- | --- |
| `websearch` | 联网搜索 |
| `webfetch` | 抓取网页正文 |
| `browser` | 内置浏览器：打开、点击、填表、截图、执行脚本（见[内置浏览器](/guide/browser)）。只读动作直接放行，写动作需确认 |

## 任务编排

| 工具 | 用途 |
| --- | --- |
| `todo` | 维护任务清单 |
| `askUserQuestion` | 向你提问并等待选择/填写 |
| `planMode` | 请求进入/退出 PLAN 计划模式 |
| `goalStatus` | 汇报[会话目标](/guide/goal)达成/受阻状态 |
| `task` | 派发、追加消息给[子代理](/guide/subagent) |
| `messageParent` | 子代理向主会话汇报 |
| `loadSkill` | 按需加载[技能](/guide/skills) |
| `memory` | 读写[自动记忆](/guide/memory) |

## 配置与桥接

| 工具 | 用途 |
| --- | --- |
| `manageMcp` | 代为配置 MCP 服务器（写操作逐次确认，见[MCP](/guide/mcp)） |
| `manageCredentials` | 请求/管理[凭证](/guide/credentials)（逐次确认，AI 不见明文） |
| `appControl` | 软件控制：读写 HuliCode 设置、开关工具/技能、插件与供应商启停（见[内置软件控制技能](/guide/skills#内置软件控制技能)） |
| `ImBridgeStatus` / `ImBridgeSend` | 查询[消息桥接](/guide/im-bridge)状态、向已绑定对端推送 |

## 设备控制（高危，逐次确认）

| 工具 | 用途 |
| --- | --- |
| `PhoneControl` | 无障碍手机控制：读界面结构、点击/滑动/输入（见[软件权限](/guide/app-permissions#无障碍服务)） |
| `Shizuku` | 经 Shizuku 执行系统命令（见[Shizuku 工具](/guide/shizuku)） |
| `Root` | 以 root 权限执行宿主命令（需设备已 Root） |

三者任何模式（含 AUTO）都逐次弹窗、不可「始终允许」。

## 斜杠命令（非工具）

输入框 `/` 菜单另有 `/init`、`/compress`、`/usage`、`/goal` 与已启用技能，见[聊天界面导览](/guide/chat#斜杠命令)。
