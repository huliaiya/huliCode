# 功能总览

第一次用 HuliCode？跟着[快速上手](/guide/quick-start)完成第一条对话，或先看[视频教程](/guide/video-tutorials)。已经装好，按你要做的事找下面的教程。

找不到某个入口时，先到[关于与更新](/guide/about)查看自己的 App 版本。「1.12.0 起」表示这个功能从 1.12.0 开始提供。

::: tip 超级岛 / 小狐狸悬浮窗在哪开？
在 App 的「**设置 → 通用设置 → 超级岛**」（「通用设置」分组里）。小米焦点通知、vivo/iQOO 原子岛、OPPO/一加流体云的开关与权限引导、小狐狸悬浮窗的全部配置都在这一页，详见[超级岛与小狐狸悬浮窗](/guide/super-island)。其他开关找不到时看[设置总览](/guide/settings)。
:::

::: details 按版本查常用功能
- **1.11.0**：[文件树和编辑器](/guide/files)、[Git 页面](/guide/git)、[大屏布局](/guide/tablet)、[终端字体设置](/guide/terminal#外观设置)、[多 Key](/guide/providers#多-key-模式)、[子代理](/guide/subagent)与[网络代理](/guide/proxy)。
- **1.12.0**：[新手引导](/guide/quick-start)、[内置浏览器](/guide/browser)、[Git 克隆与储藏](/guide/git)、[Shizuku 工具](/guide/shizuku)、[存储管理](/guide/storage)，以及[新增提示词片段](/guide/custom-prompts)和调整 [AI 发文件大小上限](/guide/general)。
- **1.13.0**：[会话目标](/guide/goal)、[GitHub 快速登录](/guide/git#凭据与署名)、[聊天中的任务折叠](/guide/chat#查看执行过程与改动)。
- **1.14.0**：[插件](/guide/plugins)（预览）和[聊天右侧消息导航条](/guide/chat#右侧消息导航条)。
- **1.21.2 - 1.21.8**：[AI 群聊](/guide/group-chat)与消息桥接群聊、群公告/群文件与指挥官监督、[软件控制技能](/guide/skills#内置软件控制技能)、[消息推送](/guide/push-notifications)，以及[网络代理](/guide/proxy#github-下载加速镜像)里的 GitHub 自动测速镜像。
- **1.22.3 预发布**：[免费模型与 SVIP 双通道](/guide/free-providers)、[无障碍自动恢复与无线调试自连](/guide/app-permissions)、[远程 SSH 凭证自动注入与局域网 MCP 直连](/guide/remote-ssh)、长对话历史上滑补载与抽屉键盘固定（见[聊天界面](/guide/chat)）、液态玻璃/MIUI 线条透字修复（见[外观与语言](/guide/appearance)）、设置首页去掉登录卡片、[禁止截屏录屏默认开启](/guide/background-run)、免费代理防刷限流（见[免费供应商](/guide/free-providers)）、Gitee/GitLab 一键授权代理与直连交替重试（见[凭证管理](/guide/credentials)）、连接与同步卡片跟随全局液态玻璃/MIUI（见[外观与语言](/guide/appearance)）、InstaBox 保活 CPU+内存双路起伏（见[远程 SSH](/guide/remote-ssh)）、自定义壁纸在对话页/抽屉透出与左右抽屉返回先关抽屉（见[外观与语言](/guide/appearance)、[聊天界面](/guide/chat)）、一个对话绑多仓库与 AI 建仓/绑定/上传逐次强确认（见[Git 版本管理](/guide/git)）、单轮迭代不设上限（见[通用设置](/guide/general)）、本轮改动文件卡可点击打开（见[聊天界面](/guide/chat)）、四类日志一键导出（见[日志](/guide/logs)）、更新镜像测速全挂自动直连（见[网络代理](/guide/proxy)）。文档按 main 代码口径更新，功能以实际发布版为准。
- **1.22.2**：[深度思考设置与辅助判定](/guide/general#深度思考设置与防循环)（检测默认关闭）、[目标 Pro 模式](/guide/goal#pro-模式)、[工具管理](/guide/permissions)、[技能标签注入](/guide/skills#技能标签注入)、[Git 按会话绑定仓库与多平台凭证](/guide/git)、运行中发送默认排队、[凭证入口与一键授权](/guide/git#凭据与署名)、[备份勾选凭证](/guide/backup)、[超级岛入口与小狐狸悬浮窗](/guide/super-island)、[项目级 MCP 信任](/guide/mcp)。
:::

## 在项目里使用 AI

- [开对话、切工作区和查看改动](/guide/chat)：从发出任务到读懂工具结果。
- [选择运行模式](/guide/modes)：先了解方案，或允许 AI 动手。[会话目标](/guide/goal)适合有明确验收条件的长任务（1.13.0 起）。
- [浏览和编辑文件](/guide/files)或[用 Git 暂存、提交和切换分支](/guide/git)（均为 1.11.0 起）。想重来一轮，见[检查点与撤销](/guide/checkpoint)。
- [运行终端命令](/guide/terminal)或使用[内置浏览器预览网页](/guide/browser)（浏览器从 1.12.0 起提供）。平板上可以[并排查看聊天和工具](/guide/tablet)（1.11.0 起）。

## 接入模型和查看用量

- [设置默认和专用模型](/guide/default-models)，分别选择识图、压缩、标题和生图使用的模型，聊天默认模型在空会话里切换时记住。
- [查看 Token 用量与费用](/guide/token-stats)。如果想调节模型的思考强度，先查[模型支持哪些档位](/advanced/reasoning-modes)。

## 在哪里运行代码

- 手机本地运行：从[容器与镜像](/guide/container)开始。
- 用自己的服务器：配置[远程 SSH](/guide/remote-ssh)，需要传输项目时再看[工作区同步](/guide/sync)。
- 请求需要走代理时，配置[网络代理](/guide/proxy)（1.11.0 起）。

## 扩展 AI 可以做的事

- [安装插件](/guide/plugins)（1.14.0 起，预览）或[连接 MCP 服务器](/guide/mcp)，为 AI 增加外部工具。
- [配置消息桥接](/guide/im-bridge)，在 QQ、微信、飞书、钉钉、Telegram 等聊天里直接驱动 HuliCode 会话并收发文件。
- [使用 AI 群聊](/guide/group-chat)，让多个智能体在指挥官监督下协作、共享群公告和群文件。
- [用技能复用工作流程](/guide/skills)，或[用子代理并行处理任务](/guide/subagent)（1.11.0 起）。
- [保存记忆与项目规则](/guide/memory)。需要调整 AI 的系统指令时，使用[自定义提示词](/guide/custom-prompts)（从 1.12.0 起也支持添加新片段）。
- 需要在 Android 宿主上执行调试命令时，按[Shizuku 工具](/guide/shizuku)配置（1.12.0 起）。

## 调整设置与权限

- 先看[设置总览](/guide/settings)：设置首页六个分组的每个入口对应哪篇文档，一表查清。
- [超级岛与小狐狸悬浮窗](/guide/super-island)：入口在「设置 → 通用设置 → 超级岛」，含小米焦点通知、vivo 原子岛、OPPO/一加流体云的权限引导与白名单说明，以及小狐狸悬浮窗全部配置。
- [调整对话偏好](/guide/general)，包括从 1.12.0 起提供的 AI 发送文件大小上限。也可以更换[外观与语言](/guide/appearance)或[终端外观](/guide/terminal#外观设置)。
- [管理 AI 工具开关与授权](/guide/permissions)、[凭证](/guide/credentials)和[应用的 Android 权限](/guide/app-permissions)；全部内置工具见[工具清单](/guide/tools)。
- [设置后台运行和通知](/guide/background-run)，便于离开聊天后继续长任务；也可以配置[外部消息推送](/guide/push-notifications)发送到企业微信、Webhook 或邮箱。

## 整理数据与排查问题

- [整理聊天会话](/guide/session-management)、[清理存储空间](/guide/storage)（1.12.0 起）或[备份与还原](/guide/backup)。
- 看到报错时，先查[常见错误提示](/guide/error-codes)；需要反馈，再[复制日志或崩溃报告](/guide/logs)。
- [查看版本和更新](/guide/about)、[赞助项目](/guide/sponsor)，或查看[用户协议](/terms)和[隐私政策](/privacy)。

## 进阶教程

- 编译应用：[Android](/advanced/build-android-app)、[Flutter 调试包](/advanced/build-flutter-app)、[Flutter 发布包](/advanced/build-flutter-release)。
- 调试设备与网页：[adb 无线调试](/advanced/adb-wireless-debug)和 [Playwright 浏览器自动化](/advanced/playwright-mcp)。
- 自己开发扩展：[自定义面板](/advanced/dashboard-cards)和[插件开发](/advanced/plugin/)。

