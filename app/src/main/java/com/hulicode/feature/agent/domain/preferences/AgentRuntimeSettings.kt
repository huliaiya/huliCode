package com.hulicode.feature.agent.domain.preferences

import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.provider.RetryBackoff
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import kotlinx.coroutines.flow.Flow

/** agent 运行时读取的用户参数（超时、重试、预算、子代理上限等）；由 settings 侧实现并绑定，写入只在设置页。 */
interface AgentRuntimeSettings {
    suspend fun startupSessionMode(): StartupSessionMode

    /** 运行中发送文字：排队等待下一轮或插入当前对话。 */
    suspend fun runMessageDeliveryMode(): RunMessageDeliveryMode

    /** 新会话的初始模式：偏好里显式固定的模式优先；「记住上次选择」时沿用用户上次手动切到的 BUILD / AUTO，否则 BUILD。 */
    suspend fun newSessionMode(): AgentMode

    /** 偏好里显式固定的新会话模式；「记住上次选择」时为 null。 */
    suspend fun explicitSessionMode(): AgentMode?
    val autoExpandReasoningFlow: Flow<Boolean>

    /** 思考完成后是否自动收回卡片；默认关闭。 */
    val autoCollapseReasoningDoneFlow: Flow<Boolean>
    suspend fun goalMaxTurns(): Int

    /** 目标 Pro 模式：开启后目标运行遇错自动重试直到完成；默认关闭。 */
    suspend fun goalProMode(): Boolean = false
    suspend fun goalMaxTokens(): Int
    suspend fun subagentMaxRunning(): Int
    suspend fun firstByteTimeoutMs(): Long
    suspend fun streamIdleTimeoutMs(): Long
    suspend fun maxNetworkRetries(): Int
    suspend fun retryBackoff(): RetryBackoff
    val sendFileMaxSizeMbFlow: Flow<Int>
    suspend fun sendFileMaxSizeMb(): Int
    suspend fun compactionThresholdPercent(): Int

    /** 单轮对话最大 LLM 迭代次数（含 truncated 续写）；默认 300，可在设置里调高。 */
    suspend fun maxIterationsPerRun(): Int = DEFAULT_MAX_ITERATIONS_PER_RUN

    companion object {
        const val DEFAULT_MAX_ITERATIONS_PER_RUN = 300
        const val MIN_MAX_ITERATIONS_PER_RUN = 10
        const val ABSOLUTE_MAX_ITERATIONS_PER_RUN = 2000
    }
}
