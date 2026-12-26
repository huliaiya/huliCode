package com.hulicode.feature.agent.domain.model

/**
 * 循环打断后的运行恢复参数：由主代理在重试时写入 [AgentContext.loopGuard]，
 * 领域层只读取，不自行创建（见 [com.hulicode.feature.agent.domain.workflow.loop.LoopRetryPolicy]）。
 *
 * [triggerCount] 是同一用户轮次内此前已触发循环打断的次数；领域层据此计算本次 `attempt` 与 `canRetry`。
 * 连续两次触发后 `canRetry=false`，应停止重试并提示用户换模型或调整需求。
 */
data class LoopGuardRunOptions(
    val triggerCount: Int = 0,
    val retryAttempt: Int = 0,
    /** 是否为循环打断后的重试运行：追加防循环系统指令，并默认把思考档位降一档。 */
    val antiLoopRetry: Boolean = false,
    /** 重试时追加到系统提示词末尾的防循环指令；null 时使用 [LoopRetryPolicy.ANTI_LOOP_INSTRUCTION]。 */
    val antiLoopInstruction: String? = null,
    /** 覆盖本次请求的思考档位；null 时在 [antiLoopRetry] 下自动降一档。 */
    val reasoningEffortOverride: String? = null,
    /** 覆盖重复惩罚；null 表示沿用供应商默认配置，不改变是否发送。 */
    val frequencyPenalty: Float? = null,
    val presencePenalty: Float? = null
) {
    companion object {
        val DEFAULT = LoopGuardRunOptions()
    }
}
