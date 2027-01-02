package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolSchemaCache
import com.hulicode.feature.agent.domain.tool.modelToolResultText
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// 大上下文网关错误（502/504）恢复策略。
//
// 模型测试是极短请求能过、别人小上下文能用，唯独本会话几十万 token 时 504：
// 网关在首字节前等上游处理完整大请求超时。原样重发同一大包只会反复撞同一
// 窗口，必须逐级「瘦身」再发，且体量越大越不能先原样试：
// - 首发前：仅当预测量接近输入预算（占比 >=85%）才强制压缩并落库，
//   目标 <=60k、复估验收、不达标复压；大窗口下 150k 只占一成多，
//   不再因绝对量没满就压缩（504 发生后仍走下方瘦身恢复）；
// - 504 先按瞬时故障处理：小包（占比未接近预算且历史量不大）只按
//   用户次数原样退避重试，不裁剪、不降思考、不压缩；大包首阶段
//   原样退避重试 2 次（手动重发常能过，一次 504 不证明大包过不了
//   网关），连续失败才逐级换更小的包（裁工具输出 -> 激进裁剪 ->
//   强制压缩落库 -> 深压缩 -> 全量最小包），思考档强制 low 落到请求；
// - 每级发送前复估：仍 >60k 且削减不足两成时不发送、直接跳下一级；
//   一旦进入恢复，瘦身后跌破阈值也继续升级，不回落到原样重发。
//
// 瘦身重发不计入用户设置的重试总次数（默认 6 次曾被原样重发+瘦身吃光、
// 轮到压缩时零余量）：压缩级数始终预留；用户自定义次数仍管普通/原样
// 重试，填 0 表示不自动重发、瘦身也不例外。
internal object GatewayTimeoutRecovery {

    // 历史量（预测输入扣固定开销）达到此量级且占比接近预算才算大包。
    // 旧口径拿含系统提示词+工具定义的预测总量比 40k：固定开销本身
    // 就远超 40k，空会话/小上下文也必进瘦身路径，504 后裁剪降思考
    // 压缩全上，用户看到上下文根本没满却被激进裁剪。
    const val LARGE_CONTEXT_TOKENS = 40_000

    // 大包占比门槛：预测占输入预算达到此比例（且历史量达标）才瘦身；
    // 历史量达到 HUGE_CONTEXT_TOKENS 时不看占比（绝对大包）。
    const val LARGE_RATIO = 0.75

    // 达到此量级且占比接近预算时首发前强制压缩落库；单看绝对量不触发，
    // 1M 窗口下 150k 仅约 15%，没满就压会丢上下文。
    const val HUGE_CONTEXT_TOKENS = 150_000

    // 首发前强制压缩/预瘦身的占比门槛：接近预算才动手，与构成显示一致。
    const val PRE_COMPACT_RATIO = 0.85

    // 强制压缩的验收目标：压后复估须 <= 此值，不达标换更紧的 hint 复压。
    // 旧口径按预测三成半给 hint，295k 压到约 103k 仍吃紧且从不验收。
    const val COMPACT_TARGET_TOKENS = 60_000

    // 复压时逐轮收紧的 contextLimitHint（有效预算还会再扣输出预留）。
    val COMPACT_HINTS = listOf(COMPACT_TARGET_TOKENS, 42_000, 30_000)

    // 瘦身恢复最多五级（裁剪、激进裁剪、压缩、深压缩、全量最小包）；
    // 用完后以最小包继续用用户总次数的剩余次数重试。
    const val MAX_RECOVERIES = 5

    // 首阶段原样重试次数：504 多为瞬时网关拥堵，手动重发同一包常能过。
    // 此前零原样重发、第一次 504 就激进裁剪/降思考/压缩，用户手动发
    // 又好了——误判大包。先退避原样重试这么多次（计入用户重试次数，
    // 填 0 不重试），连续失败才认定大包过不了窗口、开始瘦身。
    const val TRANSIENT_IDENTICAL_RETRIES = 2

    // 本阶段原样重试预算：首阶段给瞬时重试；已瘦身后仍 504 说明是
    // 持续性大包问题，不再原样撞、直接升下一级。
    fun stageIdenticalRetries(recoveriesUsed: Int): Int =
        if (recoveriesUsed <= 0) TRANSIENT_IDENTICAL_RETRIES else 0

    // 裁剪时保留最近多少条工具结果原文（当前工作现场不能动）。
    const val KEEP_RECENT_TOOL_RESULTS = 3

    // 旧工具结果裁剪后保留的字符数（头尾各半，中间标注省略）。
    const val TRIMMED_TOOL_RESULT_CHARS = 800

    /**
     * 是否大包：历史量（扣固定开销）>=150k 的绝对大包，或历史量
     * >=40k 且预测占输入预算 >=75%。小包 504 多为瞬时拥堵，只原样
     * 重试，不裁剪/降思考/压缩。固定开销未知（0）时历史量按总量计，
     * 但仍须占比达标，不再单看绝对量误判小上下文。
     */
    fun isLargeGatewayContext(
        predictedInputTokens: Int,
        inputBudget: Int,
        fixedOverheadTokens: Int = 0
    ): Boolean {
        val historyTokens = (predictedInputTokens - fixedOverheadTokens).coerceAtLeast(0)
        if (historyTokens >= HUGE_CONTEXT_TOKENS) return true
        if (historyTokens < LARGE_CONTEXT_TOKENS || inputBudget <= 0) return false
        return predictedInputTokens.toDouble() / inputBudget >= LARGE_RATIO
    }

    // [originalPredictedInputTokens] 是本轮进入恢复前的原始体量：一旦大包
    // 触发恢复，后续即使瘦身跌破阈值也继续升级。recoveriesUsed>0
    // 同样视为已锁定恢复（只有大包才会进入）。
    fun shouldRecover(
        predictedInputTokens: Int,
        recoveriesUsed: Int,
        originalPredictedInputTokens: Int = predictedInputTokens,
        inputBudget: Int = 0,
        fixedOverheadTokens: Int = 0
    ): Boolean =
        recoveriesUsed < MAX_RECOVERIES &&
            (isLargeGatewayContext(
                maxOf(predictedInputTokens, originalPredictedInputTokens),
                inputBudget,
                fixedOverheadTokens
            ) || recoveriesUsed > 0)

    // 大包 504 首阶段先原样重试（瞬时故障），小包按用户次数原样重试。
    fun identicalStageRetries(
        predictedInputTokens: Int,
        defaultStageRetries: Int,
        inputBudget: Int = 0,
        fixedOverheadTokens: Int = 0
    ): Int = when {
        isLargeGatewayContext(predictedInputTokens, inputBudget, fixedOverheadTokens) ->
            TRANSIENT_IDENTICAL_RETRIES
        else -> defaultStageRetries
    }

    // 本级瘦身是否削减不足、应跳级不发送：复估仍高于压缩目标且削减
    // 不到两成时，发送大概率再撞一次 504，直接进下一级。
    fun needsEscalation(beforeTokens: Int, afterTokens: Int): Boolean =
        afterTokens > COMPACT_TARGET_TOKENS &&
            (beforeTokens - afterTokens).coerceAtLeast(0) * 5 < beforeTokens

    // 首发前预瘦身级别：0 不动，1 裁旧工具输出，2 激进裁剪 + 降思考，
    // 3 在 2 的基础上先强制压缩。只看预算占比、不看绝对量：此前 >=40k
    // 就裁工具输出、>=150k 就强制压缩，1M 窗口用到一成多就开始压，
    // 用户看到上下文没满却压缩。占比接近预算才动手；504 真发生后
    // shouldRecover 按占比/历史量分级，小包不瘦身。
    fun preSlimLevel(predictedInputTokens: Int, inputBudget: Int): Int {
        val ratio = if (inputBudget > 0) predictedInputTokens.toDouble() / inputBudget else 0.0
        return when {
            predictedInputTokens >= HUGE_CONTEXT_TOKENS && ratio >= PRE_COMPACT_RATIO -> 3
            ratio >= PRE_COMPACT_RATIO -> 2
            ratio >= 0.75 -> 1
            else -> 0
        }
    }

    /** 首发前强制压缩门槛：绝对量与占比同时达标才压，没满不压。 */
    fun shouldPreCompact(predictedInputTokens: Int, inputBudget: Int): Boolean =
        predictedInputTokens >= HUGE_CONTEXT_TOKENS &&
            inputBudget > 0 &&
            predictedInputTokens.toDouble() / inputBudget >= PRE_COMPACT_RATIO

    /**
     * 上下文超限恢复的压缩目标（contextLimitHint）。
     *
     * 已知上游上限（如 prompt 只收 100000）时也不能按上限原值压：
     * 本地估算与上游真实 token 数有偏差（工具 schema/代码密度），
     * 压到估算 91k 仍可能实测超 100k；且每一轮恢复必须比上一轮
     * 更紧，否则第二轮按同一目标复压无收益、直接把 400 抛给用户。
     * 故按 0.85 -> 0.65 -> 0.45 逐轮收紧。
     *
     * 上限未知时以「配置窗口与本次预测量的较小者」为基数打折：
     * 此前只按配置窗口打折，元数据 1M 时首轮 hint 700k，当前
     * 136k 压完仍远超上游 100k 上限，恢复形同虚设。
     */
    fun overflowRecoveryHint(
        knownLimit: Int?,
        recoveries: Int,
        predictedInputTokens: Int,
        configuredContextTokens: Int
    ): Int {
        val round = recoveries.coerceIn(1, 3)
        val hint = if (knownLimit != null && knownLimit > 0) {
            val factor = when (round) {
                1 -> 0.85
                2 -> 0.65
                else -> 0.45
            }
            (knownLimit * factor).toInt()
        } else {
            val base = minOf(
                configuredContextTokens,
                predictedInputTokens.takeIf { it > 0 } ?: configuredContextTokens
            )
            (base * Math.pow(0.7, round.toDouble())).toInt()
        }
        return hint.coerceAtLeast(1_024)
    }

    // 瘦身一律把思考档强制压到 low 并落到请求：已知高档直接降到 low
    // （不再只降两档，max 降两档仍是 high）；未知/为空同样显式 low，
    // 服务端默认可能是高档，不下发等于没降（不支持的模型由
    // ReasoningResolver 再钳制）。已在 low 及以下（minimal/none）保持
    // 原样：绝不能把 none 升成 low，那会让瘦身重试反而更重。
    // [steps]/[forceLowWhenUnknown] 保留参数兼容旧调用，语义已统一强制 low。
    fun lowerEffort(
        effort: String?,
        steps: Int = 99,
        forceLowWhenUnknown: Boolean = true
    ): String? {
        val current = ReasoningEffort.fromApiValue(effort)
            ?: return ReasoningEffort.LOW.apiValue
        return if (current.ordinal <= ReasoningEffort.LOW.ordinal) {
            effort
        } else {
            ReasoningEffort.LOW.apiValue
        }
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
                    // 文本不长也要剥图片：每张按数千 token 计，留着复估不降。
                    if (message.images.isEmpty()) message
                    else message.copy(images = emptyList())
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
    // 最近 [keepRecentMessages] 条只保用户/助手正文：最近的工具结果与
    // 工具入参（含数组入参）同样裁——大包常就堆在最近一轮工具现场，
    // 全保护等于裁不动、复估不降。只改喂模型副本，压缩级才落库。
    fun aggressiveTrim(
        messages: List<AgentMessage>,
        keepRecentMessages: Int = 4
    ): Pair<List<AgentMessage>, Int> {
        val (toolTrimmed, toolChars) = trimOldToolOutputs(messages, keepRecent = 0, maxChars = 400)
        var trimmedChars = toolChars
        val cutoff = (toolTrimmed.size - keepRecentMessages.coerceAtLeast(0)).coerceAtLeast(0)
        val result = toolTrimmed.mapIndexed { index, message ->
            if (index >= cutoff) {
                // 保护区内：正文不动，但工具入参（含数组）与图片照裁。
                return@mapIndexed when (message) {
                    is AgentMessage.AssistantMessage -> message.copy(
                        toolCalls = message.toolCalls.map { call ->
                            call.copy(arguments = call.arguments.mapValues { (_, value) ->
                                trimArgumentValue(value).also {
                                    trimmedChars += value.toString().length - it.toString().length
                                }
                            })
                        },
                        images = emptyList()
                    )
                    is AgentMessage.ToolResultMessage -> message.copy(images = emptyList())
                    is AgentMessage.UserMessage -> message
                }
            }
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

    private fun trimArgumentValue(value: JsonElement, maxChars: Int = 400): JsonElement =
        when (value) {
            is JsonPrimitive -> {
                val raw = if (value.isString) value.content else return value
                if (raw.length <= maxChars) value else JsonPrimitive(trimLongText(raw, maxChars))
            }
            is JsonObject -> JsonObject(
                value.mapValues { (_, entry) -> trimArgumentValue(entry, maxChars) }
            )
            // 数组入参（文件列表/批量编辑等）此前原样放行，是裁不动的大头；
            // 数组本身过长时只留首尾若干项，中间以占位标注省略条数。
            is JsonArray -> {
                val mapped = value.map { trimArgumentValue(it, maxChars) }
                if (mapped.size <= 32) {
                    JsonArray(mapped)
                } else {
                    JsonArray(
                        mapped.take(16) +
                            JsonPrimitive("…[省略 ${mapped.size - 32} 项]…") +
                            mapped.takeLast(16)
                    )
                }
            }
            else -> value
        }

    // 请求体字节上限（Chat Completions 转换器 16 MiB 守卫）的安全线：
    // token 预算不含图片 base64、thinking 签名/快照的字节数，压缩后
    // token 降到几万、请求体仍可超 16 MiB 被本地守卫直接拒绝。发送前
    // 按字节复估并瘦身副本，留 4 MiB 给 JSON 转义与字段开销余量。
    const val SAFE_REQUEST_BODY_BYTES = 12L * 1024 * 1024

    /** 请求体字节估算：文本按 UTF-8 + JSON 转义，图片按 base64 全长，签名/快照全计。 */
    fun estimateRequestBytes(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>
    ): Long {
        var total = jsonBytes(systemPrompt) + 256L
        tools.forEach { tool ->
            total += jsonBytes(tool.name) + jsonBytes(tool.description) +
                jsonBytes(ToolSchemaCache.schemaJson(tool)) + 128L
        }
        messages.forEach { message ->
            total += 128L + when (message) {
                is AgentMessage.UserMessage ->
                    jsonBytes(message.content) + message.images.sumOf { imageBytes(it) }
                is AgentMessage.AssistantMessage ->
                    jsonBytes(message.content) + jsonBytes(message.reasoning) +
                        jsonBytes(message.signature) + jsonBytes(message.thinkingBlocksJson) +
                        message.toolCalls.sumOf { call ->
                            jsonBytes(call.name) + jsonBytes(call.id) +
                                jsonBytes(JsonObject(call.arguments).toString()) + 64L
                        } + message.images.sumOf { imageBytes(it) }
                is AgentMessage.ToolResultMessage ->
                    jsonBytes(message.toolName) + jsonBytes(
                        message.modelResult
                            ?: modelToolResultText(message.toolName, message.result)
                            ?: message.result
                    ) + message.images.sumOf { imageBytes(it) }
            }
        }
        return total
    }

    private fun imageBytes(image: AgentImage): Long =
        image.base64Data.length.toLong() + image.mimeType.length + 96L

    private fun jsonBytes(text: String): Long {
        var bytes = 2L
        for (c in text) {
            bytes += when {
                c.code < 0x80 -> if (c == '"' || c == '\\' || c.code < 0x20) 2L else 1L
                c.code < 0x800 -> 2L
                else -> 3L
            }
        }
        return bytes
    }

    private fun stripImages(message: AgentMessage): AgentMessage = when (message) {
        is AgentMessage.UserMessage ->
            if (message.images.isEmpty()) message else message.copy(images = emptyList())
        is AgentMessage.AssistantMessage ->
            if (message.images.isEmpty()) message else message.copy(images = emptyList())
        is AgentMessage.ToolResultMessage ->
            if (message.images.isEmpty()) message else message.copy(images = emptyList())
    }

    private fun messageImages(message: AgentMessage): List<AgentImage> = when (message) {
        is AgentMessage.UserMessage -> message.images
        is AgentMessage.AssistantMessage -> message.images
        is AgentMessage.ToolResultMessage -> message.images
    }

    /**
     * 把发送副本瘦身到 [budgetBytes] 内：先从最旧消息起剥图片（保留最新
     * 一条带图消息），再裁工具输出/激进裁剪，再剥全部图片、清签名快照、
     * 截正文。只改喂模型副本，不落库、不动会话历史；已在预算内原样返回。
     * 返回瘦身后消息与瘦身前字节估算。
     */
    fun fitRequestBodyBytes(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        budgetBytes: Long = SAFE_REQUEST_BODY_BYTES
    ): Pair<List<AgentMessage>, Long> {
        val before = estimateRequestBytes(systemPrompt, messages, tools)
        if (before <= budgetBytes) return messages to before
        var result = messages
        var current = before
        val newestImageIndex = result.indexOfLast { messageImages(it).isNotEmpty() }
        if (newestImageIndex > 0) {
            result = result.mapIndexed { index, message ->
                if (index >= newestImageIndex || current <= budgetBytes) {
                    message
                } else {
                    current -= messageImages(message).sumOf { imageBytes(it) }
                    stripImages(message)
                }
            }
        }
        if (current > budgetBytes) {
            result = trimOldToolOutputs(result, keepRecent = 1, maxChars = 600).first
            current = estimateRequestBytes(systemPrompt, result, tools)
        }
        if (current > budgetBytes) {
            result = aggressiveTrim(result, keepRecentMessages = 0).first
            current = estimateRequestBytes(systemPrompt, result, tools)
        }
        if (current > budgetBytes) {
            result = result.map { stripImages(it) }
            current = estimateRequestBytes(systemPrompt, result, tools)
        }
        if (current > budgetBytes) {
            result = result.map { message ->
                if (message is AgentMessage.AssistantMessage &&
                    (message.signature.isNotEmpty() || message.thinkingBlocksJson.isNotEmpty())
                ) {
                    message.copy(signature = "", thinkingBlocksJson = "")
                } else {
                    message
                }
            }
            current = estimateRequestBytes(systemPrompt, result, tools)
        }
        if (current > budgetBytes) {
            result = result.map { message ->
                when (message) {
                    is AgentMessage.UserMessage ->
                        message.copy(content = trimLongText(message.content, 4_000))
                    is AgentMessage.AssistantMessage -> message.copy(
                        content = trimLongText(message.content, 4_000),
                        reasoning = trimLongText(message.reasoning, 1_000)
                    )
                    is AgentMessage.ToolResultMessage -> {
                        val trimmed = trimLongText(
                            message.modelResult ?: message.result, 1_000
                        )
                        message.copy(result = trimmed, modelResult = trimmed)
                    }
                }
            }
            current = estimateRequestBytes(systemPrompt, result, tools)
        }
        // 不可约下限：数百条消息时每条截到 4k 仍超预算、工具入参此前
        // 这一档根本不裁，6/3/1 MiB 逐级重发注定发不出的包白耗重试。
        // 继续逐级收紧单条上限（含入参/思考/签名清零），再丢最旧消息。
        for (cap in listOf(1_000, 256, 64)) {
            if (current <= budgetBytes) break
            result = result.map { message ->
                when (message) {
                    is AgentMessage.UserMessage ->
                        message.copy(content = trimLongText(message.content, cap))
                    is AgentMessage.AssistantMessage -> message.copy(
                        content = trimLongText(message.content, cap),
                        reasoning = "",
                        signature = "",
                        thinkingBlocksJson = "",
                        toolCalls = message.toolCalls.map { call ->
                            call.copy(
                                arguments = call.arguments.mapValues { (_, value) ->
                                    trimArgumentValue(value, cap)
                                }
                            )
                        }
                    )
                    is AgentMessage.ToolResultMessage -> {
                        val trimmed = trimLongText(
                            message.modelResult ?: message.result, cap
                        )
                        message.copy(result = trimmed, modelResult = trimmed)
                    }
                }
            }
            current = estimateRequestBytes(systemPrompt, result, tools)
        }
        if (current > budgetBytes && result.size > 1) {
            // 丢最旧消息（只改发送副本）：从头部整段丢弃后，剩余序列
            // 原本配对完整，仅需去掉头部孤儿工具结果；最新一条必留。
            var dropped = 0
            while (result.size > 1 && current > budgetBytes) {
                val dropCount = maxOf(1, result.size / 4)
                    .coerceAtMost(result.size - 1)
                result = result.drop(dropCount)
                dropped += dropCount
                while (result.size > 1 &&
                    result.first() is AgentMessage.ToolResultMessage
                ) {
                    result = result.drop(1)
                    dropped++
                }
                current = estimateRequestBytes(systemPrompt, result, tools)
            }
            if (dropped > 0) {
                val note = AgentMessage.UserMessage(
                    content = "[请求体超限：更早的 $dropped 条消息已从本次发送中省略，" +
                        "原文仍在会话历史中]"
                )
                val withNote = listOf(note) + result
                if (estimateRequestBytes(systemPrompt, withNote, tools) <= budgetBytes) {
                    result = withNote
                }
            }
        }
        return result to before
    }
}
