package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.openai.ResponsesEvent
import com.hulicode.feature.agent.data.remote.openai.ResponsesItem
import com.hulicode.feature.agent.data.remote.openai.ResponsesPart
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

/** Responses 响应体 `output` 数组的解析结果。 */
internal data class ResponsesOutput(
    val text: String = "",
    val reasoning: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    /** 模型经服务端 image_generation 工具产出的图片（`result` base64）。 */
    val images: List<AgentImage> = emptyList(),
    /** 官方 Responses 思考项快照（包含 encrypted_content 与 summary），供多轮无状态安全回传。 */
    val thinkingBlocksJson: String? = null
)

/** Responses 的 token 用量。 */
internal data class ResponsesUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    val cacheCreationTokens: Int = 0
)

/**
 * 解析 Responses 的 `output` 数组：非流式响应与流式终止事件共用。
 *
 * 与 Chat Completions 的关键差别：工具调用是 output 里的**顶层 item**（`type: "function_call"`，
 * 自带 `call_id` / `name` / `arguments`），不是 assistant 消息 content 里的一个 part。
 * 按旧写法去 message.content 里找会永远解析不到工具调用。
 */
internal fun parseResponsesOutput(output: JsonArray?): ResponsesOutput {
    if (output == null) return ResponsesOutput()
    val text = StringBuilder()
    val reasoning = StringBuilder()
    val toolCalls = mutableListOf<ToolCall>()
    val images = mutableListOf<AgentImage>()
    val thinkingSnapshots = mutableListOf<JsonObject>()
    var signatureChars = 0
    output.forEach { element ->
        // 上游字段类型偶有出入，单个 item 解析失败不应废掉整个响应
        runCatching {
            val item = element.asJsonObject
            when (item.str("type")) {
                ResponsesItem.MESSAGE -> item.arr("content")?.forEach { partEl ->
                    val part = partEl.asJsonObject
                    when (part.str("type")) {
                        ResponsesPart.OUTPUT_TEXT -> text.append(part.str("text").orEmpty())
                        // 拒答说明在 refusal 字段，不归入则整个回复为空白
                        ResponsesPart.REFUSAL -> text.append(part.str("refusal").orEmpty())
                    }
                }

                ResponsesItem.FUNCTION_CALL -> toolCalls.add(
                    ToolCall(
                        id = item.str("call_id") ?: item.str("id").orEmpty(),
                        name = item.str("name").orEmpty(),
                        arguments = parseToolArguments(item.str("arguments").orEmpty())
                    )
                )

                // 服务端生图：图片整块在 item 的 result（base64）里到达，无流式增量。
                ResponsesItem.IMAGE_GENERATION_CALL -> {
                    item.str("result")?.takeIf { it.isNotEmpty() }?.let { result ->
                        images.add(AgentImage(mimeType = mimeForImageFormat(item.str("output_format")), base64Data = result))
                    }
                }

                // 思考内容可能在 content（reasoning_text）或 summary（summary_text），视服务而定；
                // 两边都可能是 null（如不返回思考明文时）。
                // 同时提取加密思考快照（encrypted_content），供无状态多轮交互安全回传。
                ResponsesItem.REASONING -> {
                    item.arr("content")?.forEach { partEl ->
                        val part = partEl.asJsonObject
                        if (part.str("type") == ResponsesPart.REASONING_TEXT) {
                            reasoning.append(part.str("text").orEmpty())
                        }
                    }
                    item.arr("summary")?.forEach { partEl ->
                        val part = partEl.asJsonObject
                        if (part.str("type") == ResponsesPart.SUMMARY_TEXT) {
                            reasoning.append(part.str("text").orEmpty())
                        }
                    }
                    val encContent = item.str("encrypted_content")?.takeIf { it.isNotEmpty() }
                    if (encContent != null) {
                        signatureChars += encContent.length
                        // 多个 reasoning item 的加密快照都要保留，只留首个会丢后续推理上下文。
                        thinkingSnapshots.add(JsonObject().apply {
                            addProperty("type", ResponsesItem.REASONING)
                            addProperty("encrypted_content", encContent)
                            item.arr("summary")?.let { add("summary", it) } ?: add("summary", JsonArray())
                        })
                    }
                }
            }
        }
    }
    StreamBudget().also { b ->
        images.forEach { b.addImage(it.base64Data.length) }
        b.add(text.toString()); b.add(reasoning.toString())
        // 只计加密签名本身：快照里的 summary 已计入 reasoning，不双计。
        b.addSignature(signatureChars)
        toolCalls.forEach { b.add(it.arguments.toString()) }
    }
    return ResponsesOutput(
        text.toString(), reasoning.toString(), sanitizeToolCalls(toolCalls), images,
        encodeThinkingSnapshots(thinkingSnapshots)
    )
}

/** image_generation_call 的 `output_format` → MIME；缺省为官方默认 png。 */
private fun mimeForImageFormat(format: String?): String = when (format?.lowercase()) {
    "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    else -> "image/png"
}

/** 单个快照保持对象形态（兼容存量数据），多个才编码为数组。 */
internal fun encodeThinkingSnapshots(snapshots: List<JsonObject>): String? = when (snapshots.size) {
    0 -> null
    1 -> snapshots.first().toString()
    else -> JsonArray().apply { snapshots.forEach { add(it) } }.toString()
}

/**
 * 流式累积与终止事件完整文本的合并：delta 丢帧时流式只是完整文本的前缀，
 * 此前「非空就不补」会把尾部永久丢掉。完整文本为前缀关系时取完整者；
 * 两者分叉时以终止事件的权威完整文本为准（不拼接，避免重复）。
 */
internal fun mergeStreamedWithFinal(streamed: String, final: String): String = when {
    final.isEmpty() -> streamed
    streamed.isEmpty() -> final
    final.startsWith(streamed) -> final
    streamed.startsWith(final) -> streamed
    else -> final
}

internal fun parseResponsesUsage(usage: JsonObject?): ResponsesUsage {
    if (usage == null) return ResponsesUsage()
    return ResponsesUsage(
        inputTokens = usage.int("input_tokens"),
        outputTokens = usage.int("output_tokens"),
        cachedInputTokens = usage.obj("input_tokens_details")?.int("cached_tokens") ?: 0,
        cacheCreationTokens = usage.obj("input_tokens_details")?.int("cache_write_tokens") ?: 0
    )
}

/**
 * Responses 的 `status` → 统一 stopReason（沿用 Chat Completions 的取值，供上层复用同一套判定）。
 * 输出被 token 上限截断必须映射成 `length`，否则 [AIResponse.isTruncated] 为 false，
 * Agent 循环不会自动续写，表现为回答被无声截断。截断原因的取值各家不一：
 * OpenAI 官方文档示例给 `max_tokens`，DeepSeek / 部分兼容服务给 `max_output_tokens`。
 */
internal fun responsesStopReason(status: String?, incompleteReason: String?, hasToolCalls: Boolean): String? = when {
    status == "incomplete" && incompleteReason in TRUNCATION_REASONS -> "length"
    hasToolCalls -> "tool_calls"
    status == "completed" -> "stop"
    else -> status
}

private val TRUNCATION_REASONS = setOf("max_output_tokens", "max_tokens")

/** 流式事件产生的增量文本，供上层推送给 UI。 */
internal sealed class ResponsesDelta {
    data class Text(val text: String) : ResponsesDelta()
    data class Reasoning(val text: String) : ResponsesDelta()

    /** 刚开始产出某次 function_call、工具名已知（参数还在流式传输中），供 UI 提前说清「在调什么」。 */
    data class ToolCallDeclared(val name: String) : ResponsesDelta()
}

/**
 * Responses 流式语义事件累积器。
 *
 * 事件按 `output_index` 归组：`response.output_item.added` 给出 function_call 的 call_id/name，
 * `response.function_call_arguments.delta` 逐片追加入参，`response.output_item.done` /
 * `response.function_call_arguments.done` 给出完整入参（用于覆盖，防 delta 丢帧）。
 * 终止事件（completed / incomplete）携带完整 response 对象，用于兜底补齐、取 usage 与 status；
 * failed 直接抛 [StreamApiException] 交给重试判定。
 */
internal class ResponsesStreamAccumulator {
    var receivedContent: Boolean = false
        private set

    private class CallAcc {
        var callId = ""
        var name = ""
        var args = StringBuilder()
        /** 已计入预算的参数长度：完整值覆盖时只计增量，防 delta+done 双计。 */
        var countedArgsLength = 0
    }

    // 正文/思考按 item 分段保存：一轮可有多个 message/reasoning item，
    // 此前全局单 StringBuilder 在第二个 item 的 done 完整文本到达时
    // 会把第一个 item 的正文整体替换掉。
    private val textSegments = LinkedHashMap<String, StringBuilder>()
    private val reasoningSegments = LinkedHashMap<String, StringBuilder>()
    private var finalTextOverride: String? = null
    private var finalReasoningOverride: String? = null
    private var finalReasoning: String? = null

    private fun streamedText(): String =
        finalTextOverride ?: textSegments.values.joinToString("") { it.toString() }

    private fun streamedReasoning(): String =
        finalReasoningOverride ?: reasoningSegments.values.joinToString("") { it.toString() }
    private val budget = StreamBudget()
    private val thinkingSnapshots = mutableListOf<JsonObject>()
    private var countedSignatureLength = 0
    /** item_id → output_index 归组键：args delta 可能只带 item_id，不映射会拆成两个调用丢参数。 */
    private val itemIdToKey = mutableMapOf<String, String>()
    private val calls = LinkedHashMap<String, CallAcc>()
    /** 流中 output_item.done 里到达的图片，按 item id 去重。 */
    private val images = LinkedHashMap<String, AgentImage>()
    /** 终止事件里兜底解析出的图片（流中 delta 事件缺失时的补齐来源）。 */
    private val finalImages = mutableListOf<AgentImage>()
    /** 终止事件里兜底解析出的工具调用（流中 delta 事件缺失时的补齐来源）。 */
    private val finalCalls = mutableListOf<ToolCall>()
    private var status: String? = null
    private var responseId: String? = null
    private var incompleteReason: String? = null
    private var usage = ResponsesUsage()

    /** 是否已收到终止事件。未收到就断流说明流被截断，调用方应按异常处理。 */
    var terminated = false
        private set

    /** 处理一个 SSE data 行解析出的事件对象，返回本次事件带来的增量文本（无则 null）。 */
    fun accept(event: JsonObject): ResponsesDelta? {
        when (event.str("type")) {
            ResponsesEvent.OUTPUT_TEXT_DELTA, ResponsesEvent.REFUSAL_DELTA -> {
                val delta = event.str("delta").orEmpty()
                if (delta.isEmpty()) return null
                budget.add(delta)
                textSegments.getOrPut(event.segmentKey()) { StringBuilder() }.append(delta)
                receivedContent = true
                return ResponsesDelta.Text(delta)
            }

            ResponsesEvent.REASONING_TEXT_DELTA, ResponsesEvent.REASONING_SUMMARY_TEXT_DELTA -> {
                val delta = event.str("delta").orEmpty()
                if (delta.isEmpty()) return null
                budget.add(delta)
                reasoningSegments.getOrPut(event.segmentKey()) { StringBuilder() }.append(delta)
                receivedContent = true
                return ResponsesDelta.Reasoning(delta)
            }

            ResponsesEvent.OUTPUT_ITEM_ADDED, ResponsesEvent.OUTPUT_ITEM_DONE -> {
                val item = event.obj("item") ?: return null
                item.str("id")?.takeIf { it.isNotEmpty() }?.let { itemId ->
                    val key = event.callKey()
                    val orphan = if (itemId != key) calls.remove(itemId) else null
                    if (orphan != null) {
                        val target = calls.getOrPut(key) { CallAcc() }
                        if (target.callId.isEmpty()) target.callId = orphan.callId
                        if (target.name.isEmpty()) target.name = orphan.name
                        if (target.args.isEmpty()) target.args = orphan.args
                        target.countedArgsLength = maxOf(target.countedArgsLength, orphan.countedArgsLength)
                    }
                    itemIdToKey[itemId] = key
                }
                when (item.str("type")) {
                    ResponsesItem.FUNCTION_CALL -> {
                        val acc = calls.getOrPut(event.callKey()) { CallAcc() }
                        item.str("call_id")?.takeIf { it.isNotEmpty() }?.let { acc.callId = it }
                        item.str("arguments")?.takeIf { it.isNotEmpty() }?.let {
                            budget.addGrowth(acc.countedArgsLength, it.length)
                            acc.countedArgsLength = maxOf(acc.countedArgsLength, it.length)
                            acc.args = StringBuilder(it)
                            receivedContent = true
                        }
                        item.str("name")?.takeIf { it.isNotEmpty() }?.let { name ->
                            receivedContent = true
                            val first = acc.name.isEmpty()
                            acc.name = name
                            // 工具名先于参数到达：让 UI 提前把状态说具体（每个调用只推一次）
                            if (first) return ResponsesDelta.ToolCallDeclared(name)
                        }
                    }
                    ResponsesItem.REASONING -> {
                        val encContent = item.str("encrypted_content")?.takeIf { it.isNotEmpty() }
                        if (encContent != null) {
                            val snapshot = JsonObject().apply {
                                addProperty("type", ResponsesItem.REASONING)
                                addProperty("encrypted_content", encContent)
                                item.arr("summary")?.let { add("summary", it) } ?: add("summary", JsonArray())
                            }
                            // added/done 同一 item 会重复带同一快照：按密文去重，不同 item 全保留。
                            if (thinkingSnapshots.none { it.str("encrypted_content") == encContent }) {
                                budget.addSignature(encContent.length)
                                countedSignatureLength += encContent.length
                                thinkingSnapshots.add(snapshot)
                            }
                            receivedContent = true
                        }
                    }
                    ResponsesItem.MESSAGE -> {
                        // output_item.done 带完整正文：delta 丢帧时靠它补齐尾部。
                        val doneText = StringBuilder()
                        item.arr("content")?.forEach { partEl ->
                            val part = partEl.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                            when (part.str("type")) {
                                ResponsesPart.OUTPUT_TEXT -> doneText.append(part.str("text").orEmpty())
                                ResponsesPart.REFUSAL -> doneText.append(part.str("refusal").orEmpty())
                            }
                        }
                        if (doneText.isNotEmpty()) {
                            val segment = textSegments.getOrPut(event.segmentKey()) { StringBuilder() }
                            val merged = mergeStreamedWithFinal(segment.toString(), doneText.toString())
                            if (merged.length > segment.length) {
                                budget.add(merged.substring(segment.length))
                                segment.setLength(0)
                                segment.append(merged)
                                receivedContent = true
                            }
                        }
                    }
                    ResponsesItem.IMAGE_GENERATION_CALL -> {
                        item.str("result")?.takeIf { it.isNotEmpty() }?.let { result ->
                            val key = item.str("id") ?: event.callKey()
                            receivedContent = true
                            // added/done 可能重复带同一张图：按 key 去重计数，不双计张数/字符。
                            val previous = images[key]
                            if (previous == null) budget.addImage(result.length)
                            else budget.addImageGrowth(previous.base64Data.length, result.length)
                            images[key] = AgentImage(mimeType = mimeForImageFormat(item.str("output_format")), base64Data = result)
                        }
                    }
                }
            }

            ResponsesEvent.FUNCTION_CALL_ARGS_DELTA -> {
                val delta = event.str("delta").orEmpty()
                if (delta.isEmpty()) return null
                budget.add(delta)
                // 长工具参数流也属于「正在收到内容」，必须取消首字节超时。
                receivedContent = true
                calls.getOrPut(event.callKey()) { CallAcc() }.also {
                    it.args.append(delta)
                    it.countedArgsLength += delta.length
                }
            }

            ResponsesEvent.FUNCTION_CALL_ARGS_DONE -> {
                val full = event.str("arguments").orEmpty()
                if (full.isEmpty()) return null
                receivedContent = true
                calls.getOrPut(event.callKey()) { CallAcc() }.also {
                    // 完整入参覆盖 delta 累积：只计增量，不与 delta 双计。
                    budget.addGrowth(it.countedArgsLength, full.length)
                    it.countedArgsLength = maxOf(it.countedArgsLength, full.length)
                    it.args = StringBuilder(full)
                }
            }

            ResponsesEvent.COMPLETED, ResponsesEvent.INCOMPLETE -> {
                // 先置位：终止语义不能受 response 对象解析异常影响，否则调用方会继续读到流尾、误报断流。
                terminated = true
                val backfilledReasoning = absorbFinalResponse(event.obj("response"))
                if (backfilledReasoning != null) return ResponsesDelta.Reasoning(backfilledReasoning)
            }

            ResponsesEvent.FAILED -> {
                terminated = true
                val response = event.obj("response")
                absorbFinalResponse(response)
                val error = response?.obj("error") ?: event.obj("error")
                throw StreamApiException(
                    code = error?.errorCodeText() ?: error?.errorTypeText(),
                    message = error?.errorMessageText() ?: "Responses 流以 response.failed 结束"
                )
            }

            // 传输层错误事件：code / message 就在事件自身上（不嵌在 error 对象里）。
            ResponsesEvent.ERROR, ResponsesEvent.RESPONSE_ERROR -> {
                val error = event.obj("error")
                throw StreamApiException(
                    code = event.errorCodeText() ?: event.errorTypeText() ?: error?.errorCodeText() ?: error?.errorTypeText(),
                    message = event.errorMessageText() ?: error?.errorMessageText() ?: "Responses 流返回 error 事件"
                )
            }
        }
        return null
    }

    fun toResponse(): AIResponse {
        val streamed = sanitizeToolCalls(calls.values
            .map { ToolCall(id = it.callId, name = it.name, arguments = parseToolArguments(it.args.toString())) })
        // 终止事件的完整调用与流式合并：同 id 时流式参数为空/残缺用完整者补齐，
        // 流式漏掉的调用追加进来——此前同 id 直接过滤会把完整参数丢掉。
        val toolCalls = sanitizeToolCalls(streamed.map { call ->
            val complete = finalCalls.firstOrNull { it.id.isNotEmpty() && it.id == call.id }
            when {
                complete == null -> call
                call.arguments.isEmpty() && complete.arguments.isNotEmpty() ->
                    call.copy(name = call.name.ifEmpty { complete.name }, arguments = complete.arguments)
                call.name.isEmpty() -> call.copy(name = complete.name)
                else -> call
            }
        } + finalCalls.filter { call ->
            streamed.none { it.id == call.id && call.id.isNotEmpty() }
        })
        val streamedImages = images.values.filter { it.base64Data.isNotEmpty() }
        val mergedImages = streamedImages + finalImages.filter { final ->
            streamedImages.none { it.base64Data == final.base64Data }
        }
        return AIResponse(
            content = streamedText(),
            toolCalls = toolCalls,
            stopReason = responsesStopReason(status, incompleteReason, toolCalls.isNotEmpty()),
            reasoning = streamedReasoning().ifEmpty { finalReasoning.orEmpty() }.takeIf { it.isNotEmpty() },
            thinkingBlocksJson = encodeThinkingSnapshots(thinkingSnapshots),
            inputTokens = usage.inputTokens,
            outputTokens = usage.outputTokens,
            cachedInputTokens = usage.cachedInputTokens,
            cacheCreationTokens = usage.cacheCreationTokens,
            images = mergedImages,
            responseId = responseId
        )
    }

    /** 终止事件携带完整 response：取 status/usage，并用顶层 output 兜底补齐流中漏掉的内容。 */
    private fun absorbFinalResponse(response: JsonObject?): String? {
        if (response == null) return null
        status = response.str("status")
        responseId = response.str("id")
        incompleteReason = response.obj("incomplete_details")?.str("reason")
        usage = parseResponsesUsage(response.obj("usage"))

        val parsed = parseResponsesOutput(response.arr("output"))
        // delta 丢帧时流式文本只是完整文本前缀：合并补齐尾部，而不是非空就放弃兜底。
        val currentText = streamedText()
        val mergedText = mergeStreamedWithFinal(currentText, parsed.text)
        if (mergedText != currentText) {
            if (mergedText.length > currentText.length && mergedText.startsWith(currentText)) {
                budget.add(mergedText.substring(currentText.length))
            }
            finalTextOverride = mergedText
        }
        finalReasoning = parsed.reasoning.takeIf { it.isNotEmpty() }
        var backfilledReasoning: String? = null
        val fallbackReasoning = finalReasoning
        if (fallbackReasoning != null) {
            val currentReasoning = streamedReasoning()
            val mergedReasoning = mergeStreamedWithFinal(currentReasoning, fallbackReasoning)
            if (mergedReasoning != currentReasoning) {
                val suffix = if (mergedReasoning.startsWith(currentReasoning)) {
                    mergedReasoning.substring(currentReasoning.length)
                } else {
                    mergedReasoning
                }
                budget.add(suffix)
                finalReasoningOverride = mergedReasoning
                backfilledReasoning = suffix
            }
        }
        if (thinkingSnapshots.isEmpty() && parsed.thinkingBlocksJson != null) {
            // 终止事件兜底快照（对象或数组形态）整体接管，签名预算按密文长度计。
            val snapshots = decodeThinkingSnapshots(parsed.thinkingBlocksJson)
            snapshots.forEach { snapshot ->
                val enc = snapshot.str("encrypted_content").orEmpty()
                budget.addSignature(enc.length)
                countedSignatureLength += enc.length
                thinkingSnapshots.add(snapshot)
            }
        }
        finalCalls.clear()
        finalCalls.addAll(parsed.toolCalls)
        finalImages.clear()
        finalImages.addAll(parsed.images)
        return backfilledReasoning
    }

    private fun JsonObject.callKey(): String =
        str("output_index")
            ?: str("item_id")?.let { itemIdToKey[it] ?: it }
            ?: "0"

    // 正文/思考分段键：优先 item_id，其次 output_index，都没有时共用一段。
    private fun JsonObject.segmentKey(): String =
        str("item_id") ?: obj("item")?.str("id") ?: str("output_index") ?: "0"
}

private fun JsonObject.str(name: String): String? =
    get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

private fun JsonObject.int(name: String): Int =
    get(name).primitiveIntOrNull() ?: 0

// 下面两个取代 Gson 自带的 getAsJsonArray / getAsJsonObject：它们直接强转，遇到 null
// （如 reasoning item 的 `content: null`、failed 事件里缺失的 `output`）会抛 ClassCastException。
private fun JsonObject.arr(name: String): JsonArray? =
    get(name)?.takeIf { it.isJsonArray }?.asJsonArray

private fun JsonObject.obj(name: String): JsonObject? =
    get(name)?.takeIf { it.isJsonObject }?.asJsonObject

/** 快照 JSON（单对象或数组）→ 快照对象列表；解析失败返回空。 */
internal fun decodeThinkingSnapshots(json: String?): List<JsonObject> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val element = com.google.gson.JsonParser.parseString(json)
        when {
            element.isJsonObject -> listOf(element.asJsonObject)
            element.isJsonArray -> element.asJsonArray
                .filter { it.isJsonObject }.map { it.asJsonObject }
            else -> emptyList()
        }
    }.getOrDefault(emptyList())
}
