package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// 大上下文网关错误（502/504）恢复策略。
//
// 模型测试是极短请求能过、别人小上下文能用，唯独本会话几十万 token 时 504：
// 网关在首字节前等上游处理完整大请求超时。原样重发同一大包只会反复撞同一
// 窗口，必须逐级「瘦身」再发，且体量越大越不能先原样试：
// - 首发前预瘦身：预测达到大体量就先裁旧工具输出，极端体量先强制压缩，
//   不等第一次 504 才动手（901k 对话首发即撞网关窗口的教训）；
// - 504 后三级：裁旧工具输出 -> 激进裁剪（图片/思考/旧正文/工具入参）
//   -> 强制压缩上下文，每级同时降思考档。
//
// 瘦身只决定「何时换更小的请求」，不覆盖用户设置的重试总次数：阶段预算
// 只决定原样重发几次后换更小的包，总次数累计与剩余计算在 LlmRequestPipeline，
// 瘦身重发本身也计入总次数。
internal object GatewayTimeoutRecovery {

    // 预测输入达到此量级才走瘦身恢复；小请求网关错误多为瞬时拥堵，退避重试即可。
    // 80k 仍太晚：真机 504 时模型测试（极短请求）正常、新开小会话能调，
    // 唯独大包过不了，说明网关窗口远小于 80k 量级对工具输出的实际字节数
    // （预测 token 还低估 JSON/代码密度）。提前到 40k。
    const val LARGE_CONTEXT_TOKENS = 40_000

    // 达到此量级首发前就激进预瘦身，且 504 后不再原样重发同一大包。
    const val HUGE_CONTEXT_TOKENS = 150_000

    // 达到此量级首发前预压缩（配合预算占比判定，见 preSlimLevel）。
    const val EXTREME_CONTEXT_TOKENS = 300_000

    // 瘦身恢复最多五级（裁剪、激进裁剪、压缩、深压缩、全量最小包）；
    // 用完后以最小包继续用用户总次数的剩余次数重试。
    const val MAX_RECOVERIES = 5

    // 裁剪时保留最近多少条工具结果原文（当前工作现场不能动）。
    const val KEEP_RECENT_TOOL_RESULTS = 3

    // 旧工具结果裁剪后保留的字符数（头尾各半，中间标注省略）。
    const val TRIMMED_TOOL_RESULT_CHARS = 800

    fun shouldRecover(predictedInputTokens: Int, recoveriesUsed: Int): Boolean =
        predictedInputTokens >= LARGE_CONTEXT_TOKENS && recoveriesUsed < MAX_RECOVERIES

    // 本阶段允许原样重发的次数：体量越大越少，300k+ 直接 0 次，
    // 第一次 504 就换更小的包，不拿用户重试次数去撞同一网关窗口。
    // 这只是阶段预算，总次数口径不变。
    fun identicalStageRetries(predictedInputTokens: Int, defaultStageRetries: Int): Int = when {
        predictedInputTokens >= HUGE_CONTEXT_TOKENS -> 0
        predictedInputTokens >= LARGE_CONTEXT_TOKENS -> minOf(1, defaultStageRetries)
        else -> defaultStageRetries
    }

    // 首发前预瘦身级别：0 不动，1 裁旧工具输出，2 激进裁剪 + 降思考，
    // 3 在 2 的基础上先强制压缩。绝对量与预算占比任一命中即升级，
    // 小窗口模型在 80k 时占比已经很高，同样吃网关窗口。
    fun preSlimLevel(predictedInputTokens: Int, inputBudget: Int): Int {
        val ratio = if (inputBudget > 0) predictedInputTokens.toDouble() / inputBudget else 0.0
        return when {
            predictedInputTokens >= EXTREME_CONTEXT_TOKENS && ratio >= 0.60 -> 3
            predictedInputTokens >= HUGE_CONTEXT_TOKENS || ratio >= 0.75 -> 2
            predictedInputTokens >= LARGE_CONTEXT_TOKENS || ratio >= 0.50 -> 1
            else -> 0
        }
    }

    // 思考档降 [steps] 档，下限 low；未知/为空保持原样，不擅自给模型加参数。
    // 已在 low 及以下（minimal/none）保持原样：下限钳制绝不能把 none 升成 low，
    // 那会让瘦身重试反而比原请求更重。
    // [forceLowWhenUnknown] 用于激进瘦身：档位未知时服务端默认可能是高档，
    // 显式压到 low（不支持的模型由 ReasoningResolver 再钳制）。
    fun lowerEffort(effort: String?, steps: Int = 2, forceLowWhenUnknown: Boolean = false): String? {
        val current = ReasoningEffort.fromApiValue(effort)
            ?: return if (forceLowWhenUnknown) ReasoningEffort.LOW.apiValue else effort
        if (current.ordinal <= ReasoningEffort.LOW.ordinal) return effort
        val lowered = ReasoningEffort.entries
            .getOrNull((current.ordinal - steps).coerceAtLeast(ReasoningEffort.LOW.ordinal))
        return lowered?.apiValue ?: effort
    }

    // 裁剪旧工具输出：只动最近 [keepRecent] 条之前的工具结果，
    // 超长部分头尾保留、中间省略并标注。只改喂模型的文本，不落库、不动会话历史。
    // 返回裁剪后的消息与实际裁掉的字符数；无可裁时原样返回、字符数为 0。
    fun trimOldToolOutputs(
        messages: List<AgentMessage>,
        keepRecent: Int = KEEP_RECENT_TOOL_RESULTS,
        maxChars: Int = TRIMMED_TOOL_RESULT_CHARS
    ): Pair<List<AgentMessage>, Int> {
        val toolIndexes = messages.indices.filter { messages[it] is AgentMessage.ToolResultMessage }
        val trimmable = toolIndexes.dropLast(keepRecent.coerceAtLeast(0)).toSet()
        if (trimmable.isEmpty()) return messages to 0
        var trimmedChars = 0
        val result = messages.mapIndexed { index, message ->
            if (index !in trimmable || message !is AgentMessage.ToolResultMessage) {
                message
            } else {
                val source = message.modelResult ?: message.result
                if (source.length <= maxChars) {
                    message
                } else {
                    val half = maxChars / 2
                    val omitted = source.length - maxChars
                    trimmedChars += omitted
                    message.copy(
                        modelResult = source.take(half) +
                            "\n…[网关瘦身重试：旧工具输出省略 $omitted 字符]…\n" +
                            source.takeLast(half),
                        // 旧工具结果的图片一并剥掉：图片 token 贵且对当前轮次价值低。
                        images = emptyList()
                    )
                }
            }
        }
        return result to trimmedChars
    }

    // 激进裁剪（预瘦身 2 级 / 504 后第 2 级）：在工具输出裁剪之外，
    // 剥旧图片、清旧思考与签名快照、截旧正文与工具入参长字符串。
    // 最近 [keepRecentMessages] 条消息原样保留，当前工作现场不动。
    // 只改本次喂模型的消息副本，不落库。
    fun aggressiveTrim(
        messages: List<AgentMessage>,
        keepRecentMessages: Int = 4
    ): Pair<List<AgentMessage>, Int> {
        val (toolTrimmed, toolChars) = trimOldToolOutputs(messages, keepRecent = 1, maxChars = 400)
        var trimmedChars = toolChars
        val cutoff = (toolTrimmed.size - keepRecentMessages.coerceAtLeast(0)).coerceAtLeast(0)
        val result = toolTrimmed.mapIndexed { index, message ->
            if (index >= cutoff) return@mapIndexed message
            when (message) {
                is AgentMessage.UserMessage -> {
                    val content = trimLongText(message.content, 800).also {
                        trimmedChars += message.content.length - it.length
                    }
                    message.copy(content = content, images = emptyList())
                }
                is AgentMessage.AssistantMessage -> {
                    val content = trimLongText(message.content, 800).also {
                        trimmedChars += message.content.length - it.length
                    }
                    trimmedChars += message.reasoning.length + message.thinkingBlocksJson.length
                    message.copy(
                        content = content,
                        toolCalls = message.toolCalls.map { call ->
                            call.copy(arguments = call.arguments.mapValues { (_, value) ->
                                trimArgumentValue(value).also {
                                    trimmedChars += value.toString().length - it.toString().length
                                }
                            })
                        },
                        reasoning = "",
                        signature = "",
                        thinkingBlocksJson = "",
                        images = emptyList()
                    )
                }
                is AgentMessage.ToolResultMessage -> message.copy(images = emptyList())
            }
        }
        return result to trimmedChars
    }

    private fun trimLongText(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val half = maxChars / 2
        val omitted = text.length - maxChars
        return text.take(half) + "\n…[网关瘦身：旧消息省略 $omitted 字符]…\n" + text.takeLast(half)
    }

    private fun trimArgumentValue(value: JsonElement): JsonElement = when (value) {
        is JsonPrimitive -> {
            val raw = if (value.isString) value.content else return value
            if (raw.length <= 400) value else JsonPrimitive(trimLongText(raw, 400))
        }
        is JsonObject -> JsonObject(value.mapValues { (_, entry) -> trimArgumentValue(entry) })
        else -> value
    }
}
