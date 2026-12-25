package com.hulicode.feature.agent.domain.subagent

import com.hulicode.feature.agent.domain.session.AgentRunLiveSnapshot
import com.hulicode.feature.agent.domain.session.AgentRunSnapshot

/** 子代理对外的运行状态；task 工具的状态字段与主对话卡片共用同一套取值。 */
enum class SubAgentRunState(val wireValue: String) {
    RUNNING("running"),
    COMPLETED("completed"),
    FAILED("failed"),
    STOPPED("stopped")
}

/**
 * 只读推导子代理当前状态。
 *
 * 事件总线的活跃集合覆盖「已派发、尚未真正开跑」的窗口；[AgentRunStateStore] 的运行快照覆盖
 * 运行中、send 唤醒续跑与用户手动停止等场景，事件总线的终态记录补充没有运行快照时的失败/停止；
 * 进程重启后没有快照的历史子会话维持既有口径，视为已完成。
 */
object SubAgentRunStateResolver {
    fun resolve(
        active: Boolean,
        snapshot: AgentRunSnapshot?,
        terminalEventState: SubAgentRunState? = null
    ): SubAgentRunState = when {
        active -> SubAgentRunState.RUNNING
        snapshot == null -> terminalEventState?.takeIf { it != SubAgentRunState.RUNNING }
            ?: SubAgentRunState.COMPLETED
        snapshot.running -> SubAgentRunState.RUNNING
        snapshot.status == "error" -> SubAgentRunState.FAILED
        snapshot.status == "cancelled" -> SubAgentRunState.STOPPED
        // 运行快照可能还停在上一轮的 success；事件总线的终态更新时，以失败/停止为准
        terminalEventState == SubAgentRunState.FAILED || terminalEventState == SubAgentRunState.STOPPED ->
            terminalEventState
        else -> SubAgentRunState.COMPLETED
    }
}

/** 子代理输出的片段截取：卡片与 task 工具只展示最新一段，避免整段输出刷屏或撑爆上下文。 */
object SubAgentOutputPreview {
    const val DEFAULT_MAX_CHARS = 300
    const val LIVE_OUTPUT_MAX_CHARS = 1200

    /** 取文本末尾 [maxChars] 个字符（最新进度在尾部），发生截断时以省略号开头；空文本返回 null。 */
    fun tail(text: String?, maxChars: Int = DEFAULT_MAX_CHARS): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty() || maxChars <= 0) return null
        if (trimmed.length <= maxChars) return trimmed
        return "…" + trimmed.takeLast(maxChars).trimStart()
    }

    /** 运行中正在准备或执行的工具名；没有则 null。 */
    fun activeTool(live: AgentRunLiveSnapshot?): String? {
        if (live == null) return null
        live.preparingTool?.takeIf { it.isNotBlank() }?.let { return it }
        return live.runningTools.lastOrNull()?.toolName?.takeIf { it.isNotBlank() }
    }
}
