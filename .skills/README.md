# Android 官方技能（仓库内）

这里 vendoring 了与 hulicode 最相关的 Google Android 官方技能，供 Merlin / Claude Code /
Codex 等 AI 编程助手在仓库内直接读取，不依赖每台机器先全局安装。

来源：

- Android skills 仓库：https://github.com/android/skills
- Android CLI：https://developer.android.com/tools/agents/android-cli
- 许可证：Apache-2.0，见 `LICENSE.txt`

已接入技能：

| 技能 | 用途 |
| --- | --- |
| `android-cli` | Android CLI 命令、Compose Preview 渲染、SDK / 设备 / APK 分析 |
| `jetpack-compose-performance` | Compose 性能审计（重组、布局、动画、状态） |
| `android-permissions-security` | 权限安全审计与修复 |
| `android-jni-security` | JNI / 原生 C/C++ 安全审计与修复 |
| `anr-audit-and-fix` | ANR 审计与修复 |
| `adaptive` | 手机 / 折叠屏 / 平板自适应布局 |

更新方式（有 Android CLI 时）：

```bash
android skills update --all
# 或逐个：
android skills add android-cli jetpack-compose-performance
```

注意：`android skills add` 默认装到各 agent 的全局目录；本仓库的 `.skills/`
是为可复现协作保留的副本，更新后请把对应目录同步回来并检查 diff。
App 内置副本在 `app/src/main/assets/skills/`（`android-cli` 为 HuliCode 适配版，
其余与此处一致），更新官方技能时两处同步。
