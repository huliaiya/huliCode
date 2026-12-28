---
name: android-cli
description: 用 Google Android CLI 做 Android 开发：Compose Preview 渲染成 PNG 自查界面、安装/更新官方 Android 技能、分析 APK/AAB、检索官方文档。写或改 Jetpack Compose 界面、做 Android 性能/安全/ANR 审计、需要官方技能或文档时使用，不用用户提示、自行选用。
required_tools: [androidCli]
license: Complete terms in LICENSE.txt
metadata:
  author: Google LLC (adapted for HuliCode)
  keywords: [android-cli, compose preview, skills, apk analysis]
---

# Android CLI（HuliCode 内置）

通过内置工具 `androidCli` 调用 Google 官方 `android` 命令行（在当前执行环境：
本地容器或远程 SSH）。不要用 Bash 手拼 `android` 命令，优先本工具；
参数结构化、已做校验与转义。

## 界面自查（最常用）

改完 Compose 界面、标记完成前，用渲染图对照设计检查真实画面，
不只确认代码能编译：

1. `androidCli(action="preview_list", module=":app")` 列出模块里的 `@Preview`。
2. 没有覆盖本次改动的预览时，先补一个静态 `@Preview`（无 ViewModel / 无网络
   依赖，debug 源码集即可），再渲染。
3. `androidCli(action="preview_render", module=":app", fqn=["com.example.HomeKt.HomePreview"])`
   渲染成 PNG 并导出组件树 JSON；渲染图直接附在工具结果里。
4. 直接看图检查：遮挡、间距、选中态、文字截断、底部留距。发现问题改完
   重新渲染，直到画面对了再汇报完成。组件树 JSON 在输出目录
   （默认 `build/android-cli-previews/`），需要边界/语义/源码位置时读它。

前置条件：执行环境有 Android CLI 本体、JDK 17、Android SDK，项目能编译
（渲染走 Gradle 构建目标模块）。不确定时先 `androidCli(action="status")`；
未装 CLI 时 `androidCli(action="install")` 按官方方式安装，不要让用户手动拼命令。

## 官方技能

Google 官方 Android 技能 40+（覆盖 Compose 性能、权限/JNI 安全、ANR、
自适应布局、Play 政策等）。HuliCode 已内置其中最常用的 6 个
（`android-cli`、`jetpack-compose-performance`、`android-permissions-security`、
`android-jni-security`、`anr-audit-and-fix`、`adaptive`），
相关任务先 `loadSkill` 加载对应技能再动手。

需要更多时：

- `androidCli(action="skills_list")` / `skills_find(query="compose")` 查找；
- `androidCli(action="skills_add", skills=["技能ID"])` 安装，工具会自动同步到
  `~/.hulicode/skills/`，之后用 `loadSkill` 按名加载（新会话技能清单也会出现）；
- `androidCli(action="skills_update")` 更新全部已装技能。

## 其他

- `androidCli(action="analyze", path="app/build/outputs/apk/.../app.apk")`：
  分析 APK/AAB 的体积、权限与优化项。
- `androidCli(action="docs_search", query="...")`：检索官方 Android 文档，
  API 用法拿不准时先查，不要凭训练记忆猜新 API。

## 边界

- 设备/模拟器类命令（run/install/screen/input/emulator）不在本工具内：
  装 APK 到手机走 `Shizuku`/`Root` 的 `pm install`，界面操作走 `PhoneControl`。
- 渲染失败先看工具返回的日志与处理提示；环境问题用 `status` 核对，
  不要原样重试、不要宣称已检查画面而实际没看到渲染图。
