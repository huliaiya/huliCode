package com.hulicode.core.db

/**
 * 数据库被主动阻断打开（降级安装、升级前备份/快照失败等）：原库完好、
 * 一字未动，只是本版不能安全打开。崩溃处理器识别本类型后展示友好
 * 阻断页（说明原因与下一步、只给退出），而不是通用崩溃页的「重启」
 * 按钮——重启只会再次撞上同一阻断、形成崩溃页循环。绝不靠删库或
 * destructive 重建换能打开。
 */
class DatabaseBlockedException(message: String) : IllegalStateException(message)
