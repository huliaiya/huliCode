package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.ReasoningEffort

/**
 * 大上下文网关错误（502/504）恢复策略。
 *
 * 模型测试是极短请求能过、别人小上下文能用，唯独本会话几十万 token 时 504：
 * 网关在首字节前等上游处理完整大请求超时。原样重发同一大包只会反复撞同一
 * 窗口，必须逐级「瘦身」再发：
 * 第 1 级裁剪旧工具输出 + 降思考档；第 2 级强制压缩上下文 + 再降一档。
 *
 * 瘦身只决定「何时换更小的请求」，不覆盖用户设置的重试总次数：每阶段先原样
 * 重发 GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE 次触发下一级，两级用完后以
 * 瘦身后的请求继续用剩余次数重试（用户填 1000 就是总共 1000 次，瘦身重发
 * 本身也计入）。总次数的累计与剩余计算在 LlmRequestPipeline。
 */
internal object GatewayTimeoutRecovery {

    // 预测输入达到此量级才走瘦身恢复；小请求网关错误多为瞬时拥堵，退避重试即可。
    const val LARGE_CONTEXT_TOKENS = 150_000

    /** 瘦身恢复最多两级（裁剪、压缩）；两级后不再瘦身，按用户剩余次数继续重试。 */
    const val MAX_RECOVERIES = 2

    /** 裁剪时保留最近多少条工具结果原文（当前工作现场不能动）。 */
    const val KEEP_RECENT_TOOL_RESULTS = 6

    /** 旧工具结果裁剪后保留的字符数（头尾各半，中间标注省略）。 */
    const val TRIMMED_TOOL_RESULT_CHARS = 2_000

    fun shouldRecover(predictedInputTokens: Int, recoveriesUsed: Int): Boolean =
        predictedInputTokens >= LARGE_CONTEXT_TOKENS && recoveriesUsed < MAX_RECOVERIES

    // 思考档降 [steps] 档，下限 low；未知/为空保持原样，不擅自给模型加参数。
    // 已在 low 及以下（minimal/none）保持原样：下限钳制绝不能把 none 升成 low，
    // 那会让瘦身重试反而比原请求更重。
    fun lowerEffort(effort: String?, steps: Int = 2): String? {
        val current = ReasoningEffort.fromApiValue(effort) ?: return effort
        if (current.ordinal <= ReasoningEffort.LOW.ordinal) return effort
        val lowered = ReasoningEffort.entries
            .getOrNull((current.ordinal - steps).coerceAtLeast(ReasoningEffort.LOW.ordinal))
        return lowered?.apiValue ?: effort
    }

    /**
     * 裁剪旧工具输出：只动 [KEEP_RECENT_TOOL_RESULTS] 条之前的工具结果，
     * 超长部分头尾保留、中间省略并标注。只改喂模型的文本，不落库、不动会话历史。
     * 返回裁剪后的消息与实际裁掉的字符数；无可裁时原样返回、字符数为 0。
     */
    fun trimOldToolOutputs(messages: List<AgentMessage>): Pair<List<AgentMessage>, Int> {
        val toolIndexes = messages.indices.filter { messages[it] is AgentMessage.ToolResultMessage }
        val trimmable = toolIndexes.dropLast(KEEP_RECENT_TOOL_RESULTS).toSet()
        if (trimmable.isEmpty()) return messages to 0
        var trimmedChars = 0
        val result = messages.mapIndexed { index, message ->
            if (index !in trimmable || message !is AgentMessage.ToolResultMessage) {
                message
            } else {
                val source = message.modelResult ?: message.result
                if (source.length <= TRIMMED_TOOL_RESULT_CHARS) {
                    message
                } else {
                    val half = TRIMMED_TOOL_RESULT_CHARS / 2
                    val omitted = source.length - TRIMMED_TOOL_RESULT_CHARS
                    trimmedChars += omitted
                    message.copy(
                        modelResult = source.take(half) +
                            "\n…[网关瘦身重试：旧工具输出省略 $omitted 字符]…\n" +
                            source.takeLast(half)
                    )
                }
            }
        }
        return result to trimmedChars
    }
}
