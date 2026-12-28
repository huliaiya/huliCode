<p align="center">
  <img src="docs/icon.webp" width="112" alt="HuliCode" />
  <h1 align="center">HuliCode</h1>
  <p align="center">
    Android 上的通用 AI Coding Agent · Linux 开发环境 · 支持本地与远程 SSH
    <br />
    <a href="README.md">中文</a> · <a href="README.en.md">English</a>
  </p>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="License GPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Platform-Android-green.svg" alt="Android Platform" />
  <a href="https://github.com/huliaiya/huliCode/releases"><img src="https://img.shields.io/github/v/release/huliaiya/huliCode?display_name=tag&include_prereleases" alt="Latest Release" /></a>
</p>

---

> 最近有点忙，回复可能不够及时。有问题请提交 [Issue](https://github.com/huliaiya/huliCode/issues)，过段时间我会统一处理，感谢理解与支持。

---

<p align="center">
  <a href="https://trendshift.io/repositories/193355?utm_source=repository-badge&amp;utm_medium=badge&amp;utm_campaign=badge-repository-193355" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/repositories/193355" alt="huliaiya%2FHuliCode | Trendshift" width="250" height="55"/></a>
</p>

<p align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/screenshots/home.png" alt="HuliCode 主页 - AI 对话界面，支持代码生成与 Markdown 渲染" width="270"/></td>
      <td align="center"><img src="docs/screenshots/git.png" alt="HuliCode Git 集成 - 可视化提交记录与分支管理" width="270"/></td>
    </tr>
    <tr>
      <td align="center">主页 · AI 对话</td>
      <td align="center">Git · 提交历史</td>
    </tr>
    <tr>
      <td align="center"><img src="docs/screenshots/container.png" alt="HuliCode 容器设置 - 容器镜像管理" width="270"/></td>
      <td align="center"><img src="docs/screenshots/models.png" alt="HuliCode 模型列表 - 多供应商模型管理" width="270"/></td>
    </tr>
    <tr>
      <td align="center">容器 · 镜像管理</td>
      <td align="center">模型 · 列表配置</td>
    </tr>
  </table>
</p>

---

## 简介

HuliCode 是运行在 Android 上的通用 AI Coding Agent，把一套完整的 Linux 开发环境装进手机：内置 Alpine Linux 容器与终端，AI Agent 能读写文件、执行 Shell 命令、运行构建工具，写代码、调试到构建都在手机本地完成；也可改用远程 SSH 服务器作为执行后端，把手机变成远程项目的移动工作站。

上手无需任何准备：装上 App、在「设置 → AI 配置 → AI 供应商」配好模型即可直接开发，不用电脑，也不用自己搭建环境。HuliCode 不内置模型、不绑定供应商，支持 OpenAI / Anthropic / Gemini 三类协议与自定义供应商；可用 GitHub / 邮箱登录 Huli公益站账号免填 Key（每日 500 次 / 500 万 token，北京时间午夜重置），也可自行配置模型、密钥与端点。

## 功能特性

### AI Agent

- **AI Agent** — 内置文件读写与编辑、Shell 执行、后台终端、代码与网页搜索、图片识别、待办清单等工具；流式输出并实时渲染 Markdown，长对话自动压缩上下文
- **内置浏览器** — 内置多标签 WebView 浏览器，AI 可导航、点击、填表与截图，直接在网页上完成操作；支持夜间模式与本地文件预览
- **子代理并行** — 主会话可派生独立上下文的子代理在后台并行调研、审查或对比方案，不阻塞当前对话；内置只读的 Explore 子代理，也可自定义模型、工具集与提示词
- **AI 群聊** — 多个智能体在群聊里协作，指挥官监督成员完成、失败或被中断的结果并决定下一步；支持群公告、群文件与 QQ / 微信桥接绑定（详见 [AI 群聊](https://huliaiya.github.io/huliCode/guide/group-chat)）
- **三种运行模式** — BUILD 正常开发、PLAN 只读规划（工具层拦截写操作）、AUTO 最高权限（命令不做启发式拦截，仅删系统目录、格式化、关机等真正高危操作弹一次确认；显式 deny 与设备/凭证类高危工具仍逐次确认）
- **检查点与撤销** — Agent 改代码前自动记录文件快照，对话中可一键回滚代码、对话或两者
- **技能与自动记忆** — 支持全局/项目级技能（Skills）与长期记忆，AI 可跨会话复用经验与项目约定；内置 `hulicode-control` 软件控制技能，可通过 AI 管理应用设置与插件
- **MCP 协议** — 支持连接本地（stdio）与远程 HTTP（Streamable HTTP / SSE）MCP 服务器，粘贴整段配置自动识别远程/本地；项目级 MCP 默认未信任，审阅后点「信任并连接」才生效，避免打开不可信仓库就执行命令
- **插件系统（预览）** — 从本地 `.zip` 或内置插件商店安装插件，一次带来技能、子代理、AI 工具、MCP 服务器、OpenAI 兼容供应商、设置页与侧栏页面、运行 hooks 等能力，统一启停与卸载；插件逻辑在容器子进程中运行，不进入 App 主进程。提供 TypeScript SDK 与模板，可自行开发（详见[插件文档](https://huliaiya.github.io/huliCode/guide/plugins)）
- **消息桥接** — QQ 官方机器人、微信、企业微信、飞书、钉钉、Telegram、Discord、Slack、Matrix 等 11 通道，在聊天里驱动会话、收发文件并推送审批；全通道默认拒绝、仅所有者白名单可控制
- **工具授权与自定义提示词** — 逐工具配置授权规则，系统提示词支持用户覆盖且 App 升级不丢失

### 模型与供应商

- **模型无关** — 不内置模型、不绑定供应商；公益站账号登录免 Key，或自行配置模型、密钥与端点
- **协议兼容** — 兼容 OpenAI / Anthropic / Gemini 三类协议，内置 Huli公益站预设（GitHub / 邮箱登录账号免填 Key，每日 500 次 / 500 万 token，可绑定合并两个登录方式；也可加入 QQ 群 992913382 获取 Key 手动添加，详见[免费供应商](https://huliaiya.github.io/huliCode/guide/free-providers)），也支持自定义供应商，模型列表与单价可自定义
- **多 Key 轮换** — 同一供应商可配多个 Key，按顺序或轮询自动轮换，思考强度可调

### 开发环境

- **内置终端与容器** — 基于 Termux 与 PRoot 的本地 Linux 容器，内置 Alpine 镜像，支持导入自定义 rootfs、挂载宿主目录；终端多标签、可后台常驻
- **远程 SSH 模式** — 把远程服务器作为执行后端，命令、文件与终端都作用于远端项目；连接与同步支持直接添加 SSH 通道，无需先建 SFTP 挂载
- **Shizuku 执行后端** — 借助 Shizuku，AI 可在宿主 Android 系统上执行 shell 与 adb 命令，用于调试或操作其他设备（需逐次授权确认）
- **文件树与代码编辑器** — 缩进式文件树点开即进全屏编辑器，支持主流语言语法高亮与 Markdown 预览；AI 回复里的 `文件:行号` 链接可直接跳转到对应行，本地与远程 SSH 工作区都支持
- **Git 集成** — 每会话独立绑定仓库，创建/克隆自动绑定；支持 GitHub / Gitee / GitLab / GitCode / Bitbucket / Coding / 自建 Gitea 与任意远程，多远程镜像、单仓库署名；GitHub/GitLab/Gitee 一键授权（自有 OAuth 应用），其他平台手动令牌
- **防循环思考** — 流式重复检测、无进展看门狗、思考时长 / token 双上限与循环打断后一键重试，避免模型在思考区无限复读
- **上下文压缩进度** — 压缩状态条展示真实阶段 / 分块进度、实时速度与预计剩余时间，可展开查看明细、随时取消并保留完成摘要
- **工作区同步** — 支持 SSH / SFTP / FTP 连接与同步，内置 FTP 服务端方便电脑端管理文件

### 使用体验

- **平板与大屏适配** — 按窗口宽度自适应：宽屏常驻侧边栏，聊天旁并排显示代码或终端；变窄时退回单栏
- **Token 统计** — 按渠道与模型统计用量、估算费用，可下钻查看调用明细
- **外观与语言** — 主题明暗、预设配色、莫奈取色、自定义背景图，中英双语界面
- **网络代理** — 支持全局代理、供应商级代理与 GitHub 下载加速镜像；镜像默认启动自动测速免费节点，也可自定义或直连
- **消息推送** — 任务完成、失败或等待审批时推送到企业微信、钉钉、飞书、通用 Webhook 或邮箱 SMTP，详见[消息推送](https://huliaiya.github.io/huliCode/guide/push-notifications)
- **凭证** — 聊天页右上角「凭证」入口只进凭证页；通用凭证（服务器/用户名可选/密码密钥）加密保存，AI 先提问问清再弹窗让你填密钥（AI 不接触明文），批准后注入容器、修改自动刷新
- **超级岛与小狐狸悬浮窗** — 设置 → 通用设置 → 超级岛单独入口；只适配小米焦点通知、vivo/iQOO 原子岛、OPPO/一加流体云，其他品牌普通通知；不支持超级岛可用 Q 版矩阵小狐狸悬浮窗，大小/透明度可调、拖到边缘自动贴边完整显示、点击弹出跳回会话（详见[超级岛文档](https://huliaiya.github.io/huliCode/guide/super-island)）
- **备份与还原** — 自描述加密备份，可勾选「包含凭证」（默认不勾、必须设口令、绝不明文）带走通用/Git 凭证方便导入；高危类别默认不勾、二次确认，还原 MCP 默认禁用

## 快速开始

| 项目 | 说明 |
|------|------|
| 系统要求 | Android 8.0+（API 26），arm64-v8a 或 x86_64 |
| 下载地址 | [GitHub Releases](https://github.com/huliaiya/huliCode/releases)：每个 Release 只挂 arm64 与 x86_64 两个 APK（无压缩包），手机选 arm64、x86_64 模拟器/平板选 x86_64；正式版纯版本号（如 v1.22.2），预发布带 `-rc.N` 并标 Pre-release |
| 快速上手 | 「设置 → AI 配置 → AI 供应商」配模型 →「设置 → 运行环境 → 容器与镜像」选本地或 SSH → 新建会话开始对话 |
| 更新记录 | [Releases](https://github.com/huliaiya/huliCode/releases)（历史版本与更新说明） |
| 使用指南 | [在线文档](https://huliaiya.github.io/huliCode)：快速上手、使用手册与进阶教程（与 App 内置文档同源） |

## 支持

如果 HuliCode 对你有帮助，欢迎 [Star](https://github.com/huliaiya/huliCode) 支持，让更多开发者看到这个项目。

## Star History

<a href="https://www.star-history.com/?repos=huliaiya%2FhuliCode&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=huliaiya/huliCode&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=huliaiya/huliCode&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=huliaiya/huliCode&type=date&legend=top-left" />
 </picture>
</a>

## 反馈与贡献

- **交流群**：加入 [HuliCode QQ 交流群](https://qun.qq.com/universal-share/share?ac=1&authKey=M5HjDjdEAbqly5Ky3sY%2Ft0kQStMjiuniYVWM723bcEOOK%2F1ySBTK7Hd2ITlNm9l5&busi_data=eyJncm91cENvZGUiOiI5OTI5MTMzODIiLCJ0b2tlbiI6IlF0WlU4Q25VVHR0MHFqckVabk9rbzZNRUFGUlE1SWl3TjQrR242ZFczQlBuNFk0YWNEcjl4S0o4U2daZXBhUDEiLCJ1aW4iOiIyMjA5MTc2NjY2In0%3D&data=6l_qgnYScnyy8G7QvfyFpn_tR3r5fhUJuJCTNL75dIMhJMZNn_N3UcLsGK66WNtMGemG4AAhfPkQb5YNub017g&svctype=4&tempid=h5_group_info)（群号：992913382），交流使用心得、反馈问题
- **Bug 反馈**：到 [Issues](https://github.com/huliaiya/huliCode/issues) 提交，附上复现步骤、设备型号与系统版本，便于定位
- **功能建议**：想加新功能或改进，欢迎先在 [Issues](https://github.com/huliaiya/huliCode/issues) 讨论
- **贡献代码**：欢迎提交 [Pull Request](https://github.com/huliaiya/huliCode/pulls)

## 从源码构建 / CI 自动构建

需要 JDK 17 与 Android SDK（compileSdk 36）。克隆后在仓库根目录执行 `./gradlew :app:assembleDebug` 构建调试包，`./gradlew :app:testDebugUnitTest` 跑单元测试；正式发版由 GitHub Actions 双架构工作流（arm64 / x86_64 各一个）构建签名 APK 并发布 Release，签名密钥配置见 [.github/workflows/README.md](.github/workflows/README.md)。注意：发版工作流按既定策略跳过单元测试只打包，提交前请本地跑通测试与 `scripts/` 下的 check 脚本。

## 公益站网关 / Gitee 代换（Cloudflare）

公益站网关与 Gitee OAuth 代换 Worker 在 `cloudflare/huli-gateway`、`cloudflare/gitee-oauth-proxy`，部署说明见各自 README 与文档站「部署」页。后台密码哈希、会话密钥、上游/邮件/GitHub/Gitee 密钥一律用 `wrangler secret put` 设置、绝不进仓库；模型自动同步只保留已批准∩上游（新增待审），Gitee 代换默认要求 D1 限流且关闭 legacy 无意图代换。

## Known Limitations

- 每个 Release 只挂 arm64 与 x86_64 两个 APK，没有 universal 通用包；下错架构无法安装。
- Huli公益站为免费服务，额度、模型白名单与可用性可调整，不保证长期可用；账号暂无自助注销/解绑。
- 插件系统为预览功能，启用插件即授予其声明式/运行时能力（含页面宿主桥的文件与配置操作），只安装可信插件。

## 致谢

- [OpenCode](https://github.com/anomalyco/opencode) — 终端 AI 编码工具，本项目的核心灵感来源
- [Termux](https://github.com/termux/termux-app) — Android 终端模拟器，提供了终端组件与 PRoot 方案
- [Kelivo](https://github.com/Chevey339/kelivo) — 跨平台 LLM 聊天客户端，AI 对话界面设计参考

## 免责声明

HuliCode 按「现状」提供，仅供学习、研究与合法的软件开发用途。严禁将本软件用于任何违法或侵权用途，包括但不限于未经授权入侵、破解、逆向工程他人软件或系统，绕过技术保护措施，窃取或泄露他人数据，传播恶意代码等侵害他人合法权益的行为。

使用者应自行承担使用本软件的全部风险与责任；对于使用者因使用或无法使用本软件而产生的任何损失，以及其利用本软件实施的任何行为及后果，作者与贡献者均不承担任何责任。

若不同意上述声明，请立即停止使用并卸载本软件。

## 开源协议

本项目基于 [GPL-3.0](LICENSE) 协议开源。
