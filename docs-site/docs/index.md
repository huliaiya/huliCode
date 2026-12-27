---
layout: home
title: HuliCode - 手机端 AI 编程工具与内置 Linux 终端
titleTemplate: false
description: HuliCode 是一款开源的 Android 端 AI 编程工具，无需电脑，在手机上即可完成完整开发流程。内置 Linux 容器与终端，AI Agent 可直接读写代码并执行构建；支持 Git 版本控制、MCP 协议与远程 SSH 开发。
head:
  - - meta
    - name: keywords
      content: HuliCode, Android AI 编程, 手机编程, 移动端开发, Linux 终端, PRoot, Termux, AI Agent, MCP 协议, 手机代码编辑器, Git 客户端, 移动工作站, 手机跑终端, 远程 SSH 开发

hero:
  name: HuliCode
  text: 手机上的 AI 编程工具与移动工作站
  tagline: 无需电脑，在手机上即可完成从写代码、调试到提交的完整开发流程。内置 Linux 容器与终端，AI Agent 可自主读写文件、执行 Shell 命令与运行构建，还支持 Git、MCP、远程 SSH 与完整模型生态。
  image:
    src: /logo.png
    alt: HuliCode
  actions:
    - theme: brand
      text: 快速上手
      link: /guide/quick-start
    - theme: alt
      text: 下载 APK
      link: https://github.com/huliaiya/huliCode/releases/latest
    - theme: alt
      text: GitHub
      link: https://github.com/huliaiya/huliCode

features:
  - title: AI Agent
    details: 协议层支持 OpenAI Chat Completions / Responses、Anthropic Messages、Gemini generateContent，配合 GLM、DeepSeek、豆包、通义千问、Kimi、MiniMax、xAI、Mistral 等厂商适配与共 24 项分组可搜索预设（23 家厂商加 Huli公益站）；多供应商随时切换；内置文件读写、Shell 执行、后台终端、搜索与图片识别等工具，流式输出，长对话自动压缩上下文。
  - title: 内置终端与 Linux 容器
    details: 基于 Termux 组件与 PRoot 的本地容器，内置 Alpine 镜像，可导入自定义 rootfs、挂载宿主目录，终端支持后台常驻。
  - title: 远程 SSH 与 InstaBox 保活
    details: 以远程服务器作为执行后端，命令走 exec channel、文件走 SFTP、终端走 shell channel；InstaBox 沙箱采用活动租约 + 真实轻量 exec 双通道保活，区分闲置暂停、跑满时长与冷却状态，并显示保活状态与最近结果。
  - title: 技能标签与运行中发送
    details: 输入 /技能名 在界面只显示胶囊标签，技能正文以 system 段注入模型且同会话只注入一次；运行中发消息默认排队、当前轮结束后按序发送，也可改成插入对话进入当前轮下一步，不打断工具调用、不重开一轮。
  - title: 备份与还原（含模型设置参数）
    details: 备份覆盖供应商与模型全部参数（上下文窗口、价格、能力开关、思考档位）、应用设置、技能、MCP、SSH、提示词、插件、InstaBox 与可选会话；密钥默认不进备份，勾选包含密钥时必须用密码加密；还原前可预览、选类别与冲突策略，并自动生成回滚快照。
  - title: 目标 Pro 模式与工具管理
    details: 目标可开启 Pro 模式（默认关），遇错自动重试保留上下文直到完成；设置里可逐个开关自带工具（默认全开），AI 也能查询修改全部配置项。
  - title: 深度思考设置
    details: 重复思考检测默认关闭，可选检测方式与辅助判定模型，确认循环自动重试不结束对话，并有判定日志可查。
  - title: 检查点与撤销
    details: AI 改代码前自动记录文件快照，对话中可一键回滚，支持只恢复代码、只恢复对话，或两者同时恢复。
  - title: MCP、技能与记忆
    details: 可连接本地 stdio 与远程 HTTP 的 MCP 服务器动态扩展工具；支持全局与项目级技能和长期记忆，让 AI 跨会话复用经验。
  - title: Git 与工作区同步
    details: 内置状态、分支、提交、差异与标签管理；支持 SFTP / FTP 同步，并自带 FTP 服务端方便电脑侧管理文件。
  - title: AI 群聊与桥接
    details: 多个智能体在群聊中协作，指挥官监督成员执行、处理失败与中断；支持群公告、群文件和消息桥接绑定。
  - title: 消息推送
    details: 任务完成、失败或等待审批时，可推送到企业微信、钉钉、飞书、通用 Webhook 或 SMTP 邮箱。
  - title: 凭证与一键授权
    details: 聊天页凭证入口只进凭证页，通用凭证加密保存、AI 先问后弹窗填密钥；GitHub/GitLab/Gitee 一键授权，备份可勾选包含凭证（口令加密）。
  - title: 超级岛与小狐狸悬浮窗
    details: 入口在设置 → 通用设置 → 超级岛，只适配小米焦点通知、vivo/iQOO 原子岛、OPPO/一加流体云；不支持的手机可用可贴边的小狐狸悬浮窗。配置说明见使用手册「超级岛与小狐狸悬浮窗」。
  - title: GitHub 自动测速镜像
    details: 网络代理页内置 GitHub 下载加速镜像，启动时自动测速免费节点并选择最快者，也可自定义镜像或直连。
---
