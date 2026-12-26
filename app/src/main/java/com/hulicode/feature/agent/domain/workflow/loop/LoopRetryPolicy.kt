package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.LoopGuardRunOptions
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty

/**
 * 循环打断后的恢复策略（供主代理接线重试 UI 使用，领域层与工具循环共用）。
 *
 * 规则：
 * - 同一用户轮次内第一次触发可重试（`canRetry=true`，`attempt=1`）；
 * - 第二次触发后 `canRetry=false`，应停止并让用户换模型或调整需求；
 * - 重试时通过 [retryContext] 生成新的 [AgentContext]：追加防循环指令、思考档位自动降一档、
 *   重复惩罚提升到重试档位，全部通过 [AgentContext.loopGuard] 传入运行上下文。
 */
object LoopRetryPolicy {
    /** 同一轮次最多触发次数：达到 2 次后不再允许重试。 */
    const val MAX_TRIGGERS_PER_TURN = 2

    /** 重试时追加到系统提示词的防循环指令。 */
    const val ANTI_LOOP_INSTRUCTION =
        "【防循环指令】上一轮输出检测到重复循环。请直接执行下一步工具调用或给出最终结论，" +
            "禁止重复已经说过的句子、段落或思考内容；想清楚后立即行动，不要反复自我确认。"

    /** 触发次数是否仍允许重试（第 1 次触发为 true，第 2 次为 false）。 */
    fun canRetry(triggerCount: Int): Boolean = triggerCount < MAX_TRIGGERS_PER_TURN

    /** 本次检测对应第几次触发（`previousTriggers` 来自运行上下文，`localTriggerCount` 为本轮已触发次数）。 */
    fun attemptNumber(previousTriggers: Int, localTriggerCount: Int = 1): Int =
        previousTriggers + localTriggerCount

    /** 思考档位降一档（max→xhigh→high→medium→low→minimal→none）；未知档位原样返回。 */
    fun downgradeEffort(effort: String?): String? {
        val parsed = ReasoningEffort.fromApiValue(effort) ?: return effort
        val lower = ReasoningEffort.entries.getOrNull((parsed.ordinal - 1).coerceAtLeast(0)) ?: parsed
        return lower.apiValue
    }

    /** 本次请求实际使用的思考档位：重试覆盖值优先，否则在重试运行中自动降一档。 */
    fun effectiveReasoningEffort(base: String?, options: LoopGuardRunOptions): String? {
        options.reasoningEffortOverride?.let { return it }
        return if (options.antiLoopRetry) downgradeEffort(base) else base
    }

    /** 本次请求实际使用的系统提示词：重试运行追加防循环指令（已包含时不重复追加）。 */
    fun effectiveSystemPrompt(base: String, options: LoopGuardRunOptions): String {
        val instruction = options.antiLoopInstruction?.takeIf { it.isNotBlank() }
            ?: (if (options.antiLoopRetry) ANTI_LOOP_INSTRUCTION else null)
        if (instruction == null) return base
        if (base.contains(instruction)) return base
        return if (base.isBlank()) instruction else "$base\n\n$instruction"
    }

    /**
     * 生成重试用的新上下文：递增触发次数、标记防循环重试、追加防循环指令、思考档位降一档、
     * 重复惩罚提升到重试档位（已有覆盖则保留）。主代理应在 `ReasoningLoopDetected.canRetry=true`
     * 时调用并把返回的上下文用于新一轮运行。
     */
    fun retryContext(context: AgentContext, localTriggerCount: Int = 1): AgentContext {
        val current = context.loopGuard
        val nextCount = current.triggerCount + localTriggerCount.coerceAtLeast(1)
        val options = current.copy(
            triggerCount = nextCount,
            retryAttempt = current.retryAttempt + 1,
            antiLoopRetry = true,
            antiLoopInstruction = current.antiLoopInstruction ?: ANTI_LOOP_INSTRUCTION,
            reasoningEffortOverride = current.reasoningEffortOverride ?: downgradeEffort(context.reasoningEffort),
            frequencyPenalty = current.frequencyPenalty ?: RepetitionPenalty.RETRY_FREQUENCY_PENALTY,
            presencePenalty = current.presencePenalty ?: RepetitionPenalty.RETRY_PRESENCE_PENALTY
        )
        return context.copy(loopGuard = options)
    }
}
