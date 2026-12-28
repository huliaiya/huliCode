---
title: 更新日志
description: HuliCode 最新版本的更新内容（只显示最新一个版本，构建时自动同步 GitHub Release）。
---

# 更新日志

## 1.22.2-rc.119

预发布版 · 发布于 2026-12-28

### 下载

- [hulicode-v1.22.2-rc.119-arm64.apk](https://github.com/huliaiya/huliCode/releases/download/v1.22.2-rc.119/hulicode-v1.22.2-rc.119-arm64.apk)（18.7 MB）
- [hulicode-v1.22.2-rc.119-x86_64.apk](https://github.com/huliaiya/huliCode/releases/download/v1.22.2-rc.119/hulicode-v1.22.2-rc.119-x86_64.apk)（18.4 MB）

## What's Changed

- fix(settings): 供应商编辑页隐藏主导航避免浮动栏叠挡 (d4133fa7)
- fix(build): Dns 改 object 实现修复 SAM 构造报错 (90b345e5)
- fix(build): 修复 invokeOnCancellation 与受限挂起作用域 coroutineContext (f488c6d5)
- fix(build): 修复 !in 换行语法与 coroutineContext 未导入 (987890c2)
- feat(ui): 首页改显示今日免费配额与容器状态 (2a6fcb98)
- fix(review): 删除改名遗留旧 RunKeepalive (4ad7c70b)
- fix(review): 全面审查问题全修 (0b9ef381)
- fix(terminal): 打开终端不再闪现准备容器环境 (45de3d10)
- fix(account): GitHub授权后换令牌自动重试 (c5cea25f)
- fix(chat): 暂停后点输入框弹键盘不再闪退 (264314e4)
- fix(review): 全面审查修复与文档站同步 (2/2) (6840f11b)
- fix(review): 全面审查修复与文档站同步 (1/2) (7f846e00)
- fix(nav): 液态玻璃导航栏不再挡住页面内容 (7f7b8aea)
- fix(compaction): 中转模型名匹配真实窗口避免提前压缩 (e0a13d2f)
- fix(chat): 运行中插入会话不再石沉大海 (8ec2ac47)
- fix(account): GitHub登录入口与轮询容错修复 (5a1ca29d)
- fix(account): 公益站登录自有域名与多线路兜底 (f0a3382e)

历史版本见 [GitHub Releases](https://github.com/huliaiya/huliCode/releases)
