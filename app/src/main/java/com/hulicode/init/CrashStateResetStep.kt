package com.hulicode.init

import com.hulicode.AIEditorApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 主进程健康启动 10 秒后清零连续崩溃计数与错误页显示标志。 */
class CrashStateResetStep(private val appScope: CoroutineScope) : AppInitStep {
    override fun execute(app: AIEditorApp) {
        appScope.launch {
            kotlinx.coroutines.delay(10_000)
            // 纯 housekeeping：堆贴顶时 edit() 分配失败也不能升级为全应用崩溃
            // （rc.29 OPPO 256MB 机型正是崩在这里并被错误页拉回前台）。
            runCatching { AIEditorApp.resetCrashState(app) }
        }
    }
}
