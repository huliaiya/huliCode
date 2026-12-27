package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.gemini.InteractionContent
import com.hulicode.feature.agent.data.remote.gemini.InteractionDelta
import com.hulicode.feature.agent.data.remote.gemini.InteractionEvent
import com.hulicode.feature.agent.data.remote.gemini.InteractionStep
import com.hulicode.feature.agent.data.remote.gemini.TERMINAL_STATUSES
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.provider.StreamBudget
import com.hulicode.feature.agent.domain.provider.errorCodeText
import com.hulicode.feature.agent.domain.provider.errorMessageText
import com.hulicode.feature.agent.domain.provider.errorTypeText
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/**
 * 服务端未给工具调用 ID 时本地生成的占位 ID 前缀。
 *
 * 本地 ID 只用于客户端内部区分同名并行调用、配对工具结果；它不是服务端签发的 ID，
 * 回传 generateContent 时必须剥离（见 GeminiAdapter），快照里也不写入。
 * 前缀需要足够独特，避免把服务端真实 ID 误判成本地 ID。
 */
internal const val GEMINI_LOCAL_TOOL_CALL_ID_PREFIX = "hulicode-local-gemini-call-"

internal fun newGeminiLocalToolCallId(): String =
    GEMINI_LOCAL_TOOL_CALL_ID_PREFIX + UUID.randomUUID().toString()

internal fun String.isGeminiLocalToolCallId(): Boolean =
    startsWith(GEMINI_LOCAL_TOOL_CALL_ID_PREFIX)

/** Interactions `steps` 数组的解析结果。 */
internal data class InteractionsOutput(
    val text: String = "",
    val reasoning: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    /** 模型产出的图片（Nano Banana 图像模型），每个元素带 base64 数据；非图像模型恒为空。 */
    val images: List<AgentImage> = emptyList(),
    /** 模型产出 step 的原样快照，下一轮无状态回放时原样回传；无需快照时为 null。 */
    val stepsSnapshotJson: String? = null
)

/** Interactions 的 token 用量。 */
internal data class InteractionsUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0
)

/**
 * usage 字段相比 generateContent 全部改名，且 `total_output_tokens` **不含**思考 token
 * （官方示例里 `total_tokens = input + output + thought`）。思考按输出价计费，故两者相加
 * 才是真实输出量。
 */
internal fun parseInteractionsUsage(usage: JsonObject?): InteractionsUsage {
    if (usage == null) return InteractionsUsage()
    return InteractionsUsage(
        inputTokens = usage.int("total_input_tokens").takeIf { it > 0 } ?: usage.int("input_tokens"),
        outputTokens = (usage.int("total_output_tokens").takeIf { it > 0 } ?: usage.int("output_tokens")) +
            usage.int("total_thought_tokens"),
        cachedInputTokens = usage.int("total_cached_tokens").takeIf { it > 0 } ?: usage.int("cached_tokens")
    )
}

/**
 * 解析 Interactions 的 `steps` 数组：非流式响应与流式终止事件的兜底共用。
 *
 * 与 generateContent 的关键差别：正文、思考、工具调用不再是同一个 `parts` 数组里的兄弟元素，
 * 而是时间线上各自独立的 step —— 工具调用是 `function_call` step（自带 `id` / `name` /
 * `arguments` 对象），按旧写法去 content 里找永远解析不到。
 */
internal fun parseInteractionSteps(steps: JsonArray?): InteractionsOutput {
    if (steps == null) return InteractionsOutput()
    val text = StringBuilder()
    val reasoning = StringBuilder()
    val toolCalls = mutableListOf<ToolCall>()
    val images = mutableListOf<AgentImage>()
    steps.forEach { element ->
        // 单个 step 解析失败不应废掉整个响应
        runCatching {
            val step = element.asJsonObject
            when (step.str("type")) {
                InteractionStep.MODEL_OUTPUT -> step.arr("content")?.forEach { block ->
                    val content = block.asJsonObject
                    when (content.str("type")) {
                        InteractionContent.TEXT -> text.append(content.str("text").orEmpty())
                        InteractionContent.IMAGE -> content.toAgentImage()?.let { images.add(it) }
                    }
                }

                InteractionStep.THOUGHT -> step.arr("summary")?.forEach { block ->
                    val content = block.asJsonObject
                    if (content.str("type") == InteractionContent.TEXT) {
                        reasoning.append(content.str("text").orEmpty())
                    }
                }

                InteractionStep.FUNCTION_CALL -> {
                    val name = step.str("name").orEmpty()
                    toolCalls.add(
                        ToolCall(
                            // 并行调用靠 id 配对；服务端缺 id 时生成本地唯一 id，
                            // 不能退回函数名，否则同名并行调用会撞 id、结果互相覆盖。
                            id = step.str("id")?.takeIf { it.isNotBlank() }
                                ?: newGeminiLocalToolCallId(),
                            name = name,
                            arguments = parseToolArguments(step.obj("arguments")?.toString().orEmpty())
                        )
                    )
                }
            }
        }
    }
    val snapshot = snapshotInteractionSteps(steps)
    StreamBudget().also { b ->
        b.add(text.toString()); b.add(reasoning.toString())
        toolCalls.forEach { b.add(it.arguments.toString()) }
        // 只计签名本身：快照可能含图片 base64/正文，已在各自预算内，不双计误杀。
        steps?.forEach { element ->
            val step = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            b.addSignature(step.str("signature"))
        }
        images.forEach { b.addImage(it.base64Data.length) }
    }
    return InteractionsOutput(
        text = text.toString(),
        reasoning = reasoning.toString(),
        toolCalls = sanitizeToolCalls(toolCalls),
        images = images,
        stepsSnapshotJson = snapshot
    )
}

/**
 * Interactions 的 `status` → 统一 stopReason。
 *
 * `incomplete`（撞 `max_output_tokens`）必须映射成 `length`：与 Chat Completions 的取值对齐后
 * [AIResponse.isTruncated] 才成立、Agent 循环才会自动续写，否则表现为回答被无声截断。
 * 反过来不能把 `incomplete` 直接收进 [AIResponse.TRUNCATION_STOP_REASONS]——Responses API 的
 * 同名状态还涵盖 content_filter 等非截断原因，共用一个词会把那些也误判成截断。
 *
 * 其余状态原样透出：`requires_action` 表示有工具待执行，`failed` / `budget_exceeded` 命中
 * [AIResponse.ABORT_STOP_REASONS]，由上层向用户解释而非静默完成。
 */
internal fun interactionStopReason(status: String?): String? =
    if (status == "incomplete") "length" else status

/** 流式事件产生的增量文本，供上层推送给 UI。 */
internal sealed class InteractionsDelta {
    data class Text(val text: String) : InteractionsDelta()
    data class Reasoning(val text: String) : InteractionsDelta()

    /** 刚开始产出某次 function_call、工具名已知（参数还在流式传输中），供 UI 提前说清「在调什么」。 */
    data class ToolCallDeclared(val name: String) : InteractionsDelta()
}

/**
 * Interactions 流式事件累积器。
 *
 * 事件判别字段是 **`event_type`**（迁移指南的示例写 `type`，与参考文档矛盾，这里两个都认）。
 * step 事件按 `index` 归组：`step.start` 给出 step 类型与 function_call 的 id/name，
 * `step.delta` 逐片送来正文 / 思考摘要 / 思考签名 / 工具入参，`step.stop` 收尾。
 *
 * 流**不发 `[DONE]`**，且**有工具待执行时服务端停在 `requires_action`、不会再发 `completed`**，
 * 所以结束判定看 interaction 的 status 是否已到终态（[TERMINAL_STATUSES]）；只等 completed
 * 会一路读到流尾被误判成断流。
 */
internal class GeminiInteractionsStreamAccumulator {
    var receivedContent: Boolean = false
        private set

    private class StepAcc {
        var type: String? = null
        var id = ""

        /** 服务端未给 id 时的本地唯一 id；只生成一次，保证重复 toResponse() 结果稳定。 */
        private var localId: String? = null

        fun resolvedId(): String =
            id.ifEmpty { localId ?: newGeminiLocalToolCallId().also { localId = it } }

        var name = ""
        var signature: String? = null
        val text = StringBuilder()
        val summary = StringBuilder()

        /** `arguments_delta` 逐字累积的入参片段。 */
        val argsDelta = StringBuilder()

        /** `step.start` 直接给出的完整入参（部分实现不走 delta）。 */
        var argsComplete: String? = null

        /** `step.start` 的原始 step 对象：服务端工具等我们不解析的 step 原样留着回放。 */
        var raw: JsonObject? = null

        /** 已计入预算的参数长度（完整值与 delta 取大者，只计增量防双计）。 */
        var countedArgsLength = 0
        var argsDeltaLength = 0
        var countedSignatureLength = 0
        var countedImageCount = 0
        var countedImageChars = 0

        /** step.start 缺失时按已收到的增量反推类型。 */
        fun effectiveType(): String? = type ?: when {
            text.isNotEmpty() -> InteractionStep.MODEL_OUTPUT
            summary.isNotEmpty() || signature != null -> InteractionStep.THOUGHT
            name.isNotEmpty() -> InteractionStep.FUNCTION_CALL
            else -> null
        }

        /** 优先用 delta 累积值；它缺失或拼坏了才退回 step.start 给的完整入参。 */
        fun arguments(): kotlinx.serialization.json.JsonObject =
            parseArgsOrNull(argsDelta.toString())
                ?: parseArgsOrNull(argsComplete.orEmpty())
                ?: kotlinx.serialization.json.JsonObject(emptyMap())
    }

    private val steps = LinkedHashMap<Int, StepAcc>()
    private val budget = StreamBudget()
    private var status: String? = null
    private var statusDetail: String? = null
    private var usage = InteractionsUsage()

    /** 终止事件里兜底解析出的产出（流中 delta 缺失时的补齐来源）。 */
    private var finalOutput: InteractionsOutput? = null

    /** 是否已读到终态。未到终态就断流说明流被截断，调用方应按异常处理。 */
    var terminated = false
        private set

    /** 处理一个 SSE data 行解析出的事件对象，返回本次事件带来的增量文本（无则 null）。 */
    fun accept(event: JsonObject): InteractionsDelta? {
        // usage 可能挂在任意事件的 metadata 上，先无条件吸一次。
        event.obj("metadata")?.obj("total_usage")?.let { usage = parseInteractionsUsage(it) }

        val eventType = event.str("event_type") ?: event.str("type")
        when {
            eventType == InteractionEvent.STEP_START -> {
                val step = event.obj("step") ?: return null
                val acc = steps.getOrPut(event.int("index")) { StepAcc() }
                acc.type = step.str("type")
                acc.raw = step
                step.str("id")?.takeIf { it.isNotBlank() }?.let { acc.id = it }
                // 函数调用 step 的工具名先于参数到达：让 UI 提前把「正在思考」换成具体场景。
                // 名字只记不返回——step.start 还可能带完整 arguments / 正文兜底，
                // 在这里提前 return 会把它们丢掉，本分支跑完再统一返回。
                var declaredName: String? = null
                step.str("name")?.takeIf { it.isNotBlank() }?.let { name ->
                    if (acc.name.isBlank()) declaredName = name
                    acc.name = name
                    receivedContent = true
                }
                step.str("signature")?.let {
                    budget.addSignatureGrowth(acc.countedSignatureLength, it.length)
                    acc.countedSignatureLength = maxOf(acc.countedSignatureLength, it.length)
                    acc.signature = it
                    receivedContent = true
                }
                step.obj("arguments")?.let {
                    val complete = it.toString()
                    budget.addGrowth(acc.countedArgsLength, complete.length)
                    acc.countedArgsLength = maxOf(acc.countedArgsLength, complete.length)
                    acc.argsComplete = complete
                    receivedContent = true
                }
                // 兜底：部分实现直接在 step.start 的 content 里带完整正文（随后没有 delta），
                // 此时文本增量拿不到正文。仅在尚未累积到时提取，避免与 delta 双写。
                if (acc.text.isEmpty()) {
                    step.arr("content")?.forEach { block ->
                        val content = block.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                        if (content.str("type") == InteractionContent.TEXT) {
                            val text = content.str("text").orEmpty()
                            budget.add(text)
                            acc.text.append(text)
                            if (text.isNotEmpty()) receivedContent = true
                        }
                    }
                }
                val startImages = step.arr("content")?.mapNotNull { block ->
                    val content = block.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    if (content.str("type") == InteractionContent.IMAGE) content.toAgentImage() else null
                }.orEmpty()
                if (startImages.isNotEmpty()) {
                    receivedContent = true
                    // step.start 重复到达时同一批图片不重复计张数/字符，只计新增部分。
                    val totalChars = startImages.sumOf { it.base64Data.length }
                    repeat((startImages.size - acc.countedImageCount).coerceAtLeast(0)) {
                        budget.addImage(0)
                    }
                    budget.addImageGrowth(acc.countedImageChars, totalChars)
                    acc.countedImageCount = maxOf(acc.countedImageCount, startImages.size)
                    acc.countedImageChars = maxOf(acc.countedImageChars, totalChars)
                }
                declaredName?.let { return InteractionsDelta.ToolCallDeclared(it) }
            }

            eventType == InteractionEvent.STEP_DELTA -> {
                val delta = event.obj("delta") ?: return null
                val acc = steps.getOrPut(event.int("index")) { StepAcc() }
                when (delta.str("type")) {
                    InteractionDelta.TEXT -> {
                        val text = delta.str("text").orEmpty()
                        if (text.isEmpty()) return null
                        receivedContent = true
                        budget.add(text)
                        acc.text.append(text)
                        return InteractionsDelta.Text(text)
                    }

                    // 思考摘要文本在 `content.text`（Content 对象）；部分实现直接铺 `text`。
                    InteractionDelta.THOUGHT_SUMMARY, InteractionDelta.THOUGHT -> {
                        val text = delta.obj("content")?.str("text") ?: delta.str("text").orEmpty()
                        if (text.isEmpty()) return null
                        receivedContent = true
                        budget.add(text)
                        acc.summary.append(text)
                        return InteractionsDelta.Reasoning(text)
                    }

                    InteractionDelta.THOUGHT_SIGNATURE ->
                        delta.str("signature")?.let {
                            budget.addSignatureGrowth(acc.countedSignatureLength, it.length)
                            acc.countedSignatureLength = maxOf(acc.countedSignatureLength, it.length)
                            acc.signature = it
                            receivedContent = true
                        }

                    InteractionDelta.ARGUMENTS, InteractionDelta.ARGUMENTS_LEGACY -> {
                        val argsObject = delta.obj("arguments")
                        if (argsObject != null) {
                            val complete = argsObject.toString()
                            budget.addGrowth(acc.countedArgsLength, complete.length)
                            acc.countedArgsLength = maxOf(acc.countedArgsLength, complete.length)
                            acc.argsComplete = complete
                            receivedContent = true
                            return null
                        }
                        val args = delta.str("arguments") ?: delta.str("partial_arguments").orEmpty()
                        if (args.isNotEmpty()) receivedContent = true
                        acc.argsDelta.append(args)
                        acc.argsDeltaLength += args.length
                        // step.start 已给完整入参时 delta 是同一份内容的逐片版：
                        // 已计长度取两者大者，只补超出部分，不双计。
                        budget.addGrowth(acc.countedArgsLength, acc.argsDeltaLength)
                        acc.countedArgsLength = maxOf(acc.countedArgsLength, acc.argsDeltaLength)
                    }
                }
            }

            eventType == InteractionEvent.STEP_STOP -> {
                event.obj("usage")?.let { usage = parseInteractionsUsage(it) }
                // step.stop 可能带完整 step 载荷：delta 丢帧时靠它补齐，
                // 只补缺失字段，不覆盖已累积的增量。
                event.obj("step")?.let { step ->
                    val acc = steps.getOrPut(event.int("index")) { StepAcc() }
                    if (acc.type == null) acc.type = step.str("type")
                    if (acc.raw == null) acc.raw = step
                    step.str("id")?.takeIf { it.isNotBlank() && acc.id.isEmpty() }?.let { acc.id = it }
                    step.str("name")?.takeIf { it.isNotBlank() && acc.name.isEmpty() }?.let {
                        acc.name = it
                        receivedContent = true
                    }
                    step.str("signature")?.takeIf { acc.signature == null }?.let {
                        budget.addSignatureGrowth(acc.countedSignatureLength, it.length)
                        acc.countedSignatureLength = maxOf(acc.countedSignatureLength, it.length)
                        acc.signature = it
                        receivedContent = true
                    }
                    step.obj("arguments")?.takeIf { acc.argsComplete == null }?.let {
                        val complete = it.toString()
                        budget.addGrowth(acc.countedArgsLength, complete.length)
                        acc.countedArgsLength = maxOf(acc.countedArgsLength, complete.length)
                        acc.argsComplete = complete
                        receivedContent = true
                    }
                    if (acc.text.isEmpty()) {
                        step.arr("content")?.forEach { block ->
                            val content = block.takeIf { it.isJsonObject }?.asJsonObject
                                ?: return@forEach
                            if (content.str("type") == InteractionContent.TEXT) {
                                val text = content.str("text").orEmpty()
                                budget.add(text)
                                acc.text.append(text)
                                if (text.isNotEmpty()) receivedContent = true
                            }
                        }
                    }
                    if (acc.summary.isEmpty()) {
                        step.arr("summary")?.forEach { block ->
                            val content = block.takeIf { it.isJsonObject }?.asJsonObject
                                ?: return@forEach
                            if (content.str("type") == InteractionContent.TEXT) {
                                val text = content.str("text").orEmpty()
                                budget.add(text)
                                acc.summary.append(text)
                                if (text.isNotEmpty()) receivedContent = true
                            }
                        }
                    }
                }
            }

            // 传输层 / 平台错误：先置终止位，避免调用方继续读流尾误报断流。
            eventType == InteractionEvent.ERROR -> {
                terminated = true
                val error = event.obj("error")
                throw StreamApiException(
                    code = error?.errorCodeText() ?: error?.errorTypeText(),
                    message = error?.errorMessageText() ?: "Interactions 流返回 error 事件"
                )
            }

            eventType != null && eventType.startsWith(InteractionEvent.LIFECYCLE_PREFIX) ->
                absorbLifecycle(eventType, event)
        }
        return null
    }

    /**
     * 生命周期事件：status 可能在 `interaction.status`（created / completed）或事件顶层
     * （`interaction.status_update`）；`interaction.requires_action` 这种把状态写在事件名里的
     * 也要认，否则工具轮永远等不到终态。
     *
     * 事件名只作兜底——`interaction.completed` 的载荷里可能写着 `incomplete` / `failed`
     * （完成了但结果不完整），拿事件名去覆盖会把截断与失败都抹成正常完成。
     */
    private fun absorbLifecycle(eventType: String, event: JsonObject) {
        val interaction = event.obj("interaction")
        val payloadStatus = interaction?.str("status") ?: event.str("status")
        val nameStatus = eventType.removePrefix(InteractionEvent.LIFECYCLE_PREFIX)
            .takeIf { it in TERMINAL_STATUSES }
        (payloadStatus ?: nameStatus)?.let { status = it }
        interaction?.obj("usage")?.let { usage = parseInteractionsUsage(it) }
        interaction?.arr("steps")?.takeIf { it.size() > 0 }?.let { finalOutput = parseInteractionSteps(it) }
        // 平台错误详情：status=failed 时正文通常为空，只有这里有可展示的理由。
        interaction?.arr("errors")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?.str("message")?.let { statusDetail = it }
        if (status in TERMINAL_STATUSES) terminated = true
    }

    fun toResponse(): AIResponse {
        val streamed = buildStreamedOutput()
        val final = finalOutput
        // 流式与终止事件完整产出合并而非二选一：delta 丢帧时流式只是前缀，
        // 此前「非空就不补」会丢尾部文本、后续工具调用与图片。
        val toolCalls = if (final == null) {
            streamed.toolCalls
        } else {
            streamed.toolCalls.map { call ->
                val complete = final.toolCalls.firstOrNull { it.id == call.id }
                if (complete != null && call.arguments.isEmpty() && complete.arguments.isNotEmpty()) {
                    call.copy(arguments = complete.arguments)
                } else {
                    call
                }
            } + final.toolCalls.filter { complete ->
                streamed.toolCalls.none { streamedCall ->
                    streamedCall.id == complete.id ||
                        (streamedCall.id.isGeminiLocalToolCallId() &&
                            streamedCall.name == complete.name &&
                            streamedCall.arguments == complete.arguments)
                }
            }
        }
        val images = streamed.images + final?.images.orEmpty().filter { finalImage ->
            streamed.images.none { it.base64Data == finalImage.base64Data }
        }
        return AIResponse(
            content = mergeStreamedWithFinal(streamed.text, final?.text.orEmpty()),
            toolCalls = toolCalls,
            stopReason = interactionStopReason(status),
            stopDetail = statusDetail,
            reasoning = mergeStreamedWithFinal(streamed.reasoning, final?.reasoning.orEmpty())
                .takeIf { it.isNotEmpty() },
            thinkingBlocksJson = streamed.stepsSnapshotJson ?: finalOutput?.stepsSnapshotJson,
            inputTokens = usage.inputTokens,
            outputTokens = usage.outputTokens,
            cachedInputTokens = usage.cachedInputTokens,
            images = images
        )
    }

    /**
     * 把按 index 累积的 step 还原成产出 + 可回放的 step 快照。
     * 快照必须包含 `thought` 的 signature 与完整的 `function_call`：无状态模式下这些原样回传
     * 才能接上推理上下文（[snapshotInteractionSteps] 会剔掉不需要快照的纯文本轮）。
     */
    private fun buildStreamedOutput(): InteractionsOutput {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        val images = mutableListOf<AgentImage>()
        val rebuilt = mutableListOf<JsonObject>()
        steps.toSortedMap().values.forEach { acc ->
            when (acc.effectiveType()) {
                InteractionStep.MODEL_OUTPUT -> {
                    text.append(acc.text)
                    // step.start 的完整载荷里可能直接带 image content（图片不出流式增量，整块到达）。
                    acc.raw?.arr("content")?.forEach { block ->
                        val content = block.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                        if (content.str("type") == InteractionContent.IMAGE) content.toAgentImage()?.let { images.add(it) }
                    }
                    rebuilt.add(modelOutputStep(acc.text.toString()))
                }

                InteractionStep.THOUGHT -> {
                    reasoning.append(acc.summary)
                    rebuilt.add(thoughtStep(acc.signature, acc.summary.toString()))
                }

                InteractionStep.FUNCTION_CALL -> {
                    if (acc.name.isEmpty()) return@forEach
                    // 服务端缺 id 时用本地唯一 id 区分同名并行调用；快照不写伪 id，
                    // 保持与服务端原始 step 一致（无 id）。
                    val callId = acc.resolvedId()
                    val args = acc.arguments()
                    toolCalls.add(ToolCall(id = callId, name = acc.name, arguments = args))
                    rebuilt.add(
                        functionCallStep(
                            id = callId.takeUnless { it.isGeminiLocalToolCallId() },
                            name = acc.name,
                            arguments = args
                        )
                    )
                }

                // 服务端工具（google_search_call 等）我们不解析，但带着 signature，原样留着回放。
                else -> acc.raw?.let { rebuilt.add(it) }
            }
        }
        StreamBudget().also { b -> images.forEach { b.addImage(it.base64Data.length) } }
        return InteractionsOutput(
            text = text.toString(),
            reasoning = reasoning.toString(),
            toolCalls = toolCalls,
            images = images,
            stepsSnapshotJson = snapshotInteractionSteps(rebuilt)
        )
    }

    private fun textBlock(text: String) = JsonObject().apply {
        addProperty("type", InteractionContent.TEXT)
        addProperty("text", text)
    }

    private fun modelOutputStep(text: String) = JsonObject().apply {
        addProperty("type", InteractionStep.MODEL_OUTPUT)
        add("content", JsonArray().apply { add(textBlock(text)) })
    }

    private fun thoughtStep(signature: String?, summary: String) = JsonObject().apply {
        addProperty("type", InteractionStep.THOUGHT)
        signature?.let { addProperty("signature", it) }
        if (summary.isNotEmpty()) add("summary", JsonArray().apply { add(textBlock(summary)) })
    }

    private fun functionCallStep(
        id: String?,
        name: String,
        arguments: kotlinx.serialization.json.JsonObject
    ) = JsonObject().apply {
        addProperty("type", InteractionStep.FUNCTION_CALL)
        // 本地生成的伪 id 不进快照，避免下一轮把它当服务端 id 回传。
        id?.let { addProperty("id", it) }
        addProperty("name", name)
        add("arguments", JsonParser.parseString(arguments.toString()))
    }
}

private fun parseArgsOrNull(raw: String): kotlinx.serialization.json.JsonObject? =
    raw.trim().takeIf { it.isNotEmpty() }?.let {
        runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
    }

private fun JsonObject.str(name: String): String? =
    get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

/** Interactions 的 image content block → [AgentImage]。data 缺失（异常响应）时返回 null。 */
private fun JsonObject.toAgentImage(): AgentImage? {
    val data = str("data").orEmpty()
    if (data.isEmpty()) return null
    return AgentImage(
        mimeType = str("mime_type") ?: str("mimeType") ?: "image/png",
        base64Data = data
    )
}

private fun JsonObject.int(name: String): Int =
    get(name).primitiveIntOrNull() ?: 0

// 下面两个取代 Gson 自带的 getAsJsonArray / getAsJsonObject：它们直接强转，遇到 null
// （如 thought step 缺失的 `summary`）会抛 ClassCastException。
private fun JsonObject.arr(name: String): JsonArray? =
    get(name)?.takeIf { it.isJsonArray }?.asJsonArray

private fun JsonObject.obj(name: String): JsonObject? =
    get(name)?.takeIf { it.isJsonObject }?.asJsonObject
