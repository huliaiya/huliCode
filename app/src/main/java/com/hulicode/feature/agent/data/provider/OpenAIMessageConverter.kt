package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.hulicode.feature.agent.data.remote.openai.OpenAIImagePart
import com.hulicode.feature.agent.data.remote.openai.OpenAIToolCall
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.tool.modelToolResultText
import com.google.gson.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

private val OPENAI_O_SERIES = Regex("""^o\d""")

/** OpenAI 官方家族模型：chat/completions 不接受 reasoning_content 等扩展字段。 */
internal fun isOpenAIOfficialModel(model: String): Boolean {
    // 能力表按 / 后段判定（如 openai/gpt-5、openrouter/openai/o3），这里保持一致。
    val id = model.trim().lowercase().substringAfterLast('/')
    return id.startsWith("gpt") || id.startsWith("chatgpt") || id.startsWith("codex") ||
        OPENAI_O_SERIES.containsMatchIn(id)
}

/**
 * 系统提示的 role：o 系列推理模型（o1/o3/o4…）与 gpt-5 系不接受 system，要求 developer。
 * 必须先取 / 后段再判定——带命名空间的 openai/gpt-4、openrouter/deepseek-* 以及
 * ollama/…、omni-* 等以 o 开头的非 o 系列模型都不能误判为 developer。
 */
/**
 * Chat 输出上限字段选择：按**端点主机**判定，不按模型名。
 * 此前模型名像 gpt/o 系列就发 max_completion_tokens——第三方兼容端点
 * （中转/自部署）常不认该字段，整轮 400；反之官方端点新模型不认 max_tokens。
 * 官方主机一律 max_completion_tokens；Azure 仅官方家族模型名时用它
 * （部署名任意、旧 api-version 只认 max_tokens）；其余端点用 max_tokens。
 */
internal fun usesMaxCompletionTokens(baseUrl: String, model: String): Boolean {
    val host = runCatching { java.net.URI(baseUrl.trim()).host?.lowercase() }.getOrNull()
        ?: return false
    return when {
        host == "api.openai.com" -> true
        host.endsWith(".openai.azure.com") || host.endsWith(".cognitiveservices.azure.com") ->
            isOpenAIOfficialModel(model)
        else -> false
    }
}

internal fun openAISystemRole(model: String): String {
    val id = model.trim().lowercase().substringAfterLast('/')
    return if (OPENAI_O_SERIES.containsMatchIn(id) || id.startsWith("gpt-5")) "developer" else "system"
}

/** 仅原始值（字符串/数字/布尔）才取文本；对象/数组/null 返回 null，绝不抛类型异常。 */
internal fun JsonElement?.openAIPrimitiveText(): String? =
    this?.takeIf { it.isJsonPrimitive }?.asString

/** 原始值转 Int（容忍 "12"、12.0 等形态）；非数字/非原始值返回 null。 */
internal fun JsonElement?.openAIPrimitiveInt(): Int? =
    openAIPrimitiveText()?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() }

/**
 * 流式增量的文本提取，容忍各兼容服务的字段形态差异：
 * - 字符串（标准形态）原样返回，数字/布尔原始值转文本；
 * - 数组（content parts）逐个提取文本部分拼接，图片/音频等非文本 part 跳过
 *   （尤其不能把 image_url 的 base64 当正文）；
 * - 对象取 text/content/thinking/refusal 字段递归提取。
 * 直接对数组/对象调用 Gson asString 会抛异常，导致整行 SSE 被跳过、连同
 * 同 chunk 的 tool_calls 一起丢失，故所有增量文本都走这里。
 */
internal fun JsonElement?.openAIStreamText(): String? = when {
    this == null || isJsonNull -> null
    isJsonPrimitive -> asString
    isJsonArray -> asJsonArray.joinToString("") { it.openAIStreamText().orEmpty() }
    isJsonObject -> {
        val obj = asJsonObject
        when (obj.get("type").openAIPrimitiveText()?.lowercase()) {
            "image_url", "input_image", "image", "audio", "input_audio", "file" -> null
            else -> obj.get("text").openAIStreamText()?.takeIf { it.isNotEmpty() }
                ?: obj.get("content").openAIStreamText()?.takeIf { it.isNotEmpty() }
                ?: obj.get("thinking").openAIStreamText()?.takeIf { it.isNotEmpty() }
                ?: obj.get("refusal").openAIStreamText()?.takeIf { it.isNotEmpty() }
        }
    }
    else -> null
}

/**
 * 工具入参增量 → 可累积的 JSON 文本：字符串片段原样返回（靠拼接成完整 JSON）；
 * 对象/数组形态是已结构化的完整入参，序列化为紧凑 JSON（调用方按快照替换而非拼接）。
 * 直接对对象调用 asString 同样会抛异常丢掉整行 tool_calls。
 */
internal fun JsonElement?.openAIToolArgumentsText(): String? = when {
    this == null || isJsonNull -> null
    isJsonPrimitive -> asString
    isJsonObject || isJsonArray -> toString()
    else -> null
}

/**
 * 合并工具名/id 增量：部分服务把 name/id 切成片段逐 chunk 发（"read"+"File"、
 * "call_"+"42"），必须拼接而非覆盖；但也有服务每 chunk 重复发完整值或累计值，
 * 故相等/累计（fragment 以 current 为前缀）时取 fragment、空片段不清空已收到的值，
 * 避免重复拼接出 "readFilereadFile"。
 */
internal fun mergeOpenAIToolCallFragment(current: String, fragment: String?): String = when {
    fragment.isNullOrEmpty() -> current
    current.isEmpty() || fragment == current || fragment.startsWith(current) -> fragment
    current.startsWith(fragment) -> current
    else -> current + fragment
}

internal fun convertToOpenAIMessages(
    model: String,
    messages: List<AgentMessage>,
    hasTools: Boolean = messages.any {
        (it is AgentMessage.AssistantMessage && it.toolCalls.isNotEmpty()) || it is AgentMessage.ToolResultMessage
    }
): MutableList<OpenAIChatMessage> {
    val modelId = model.trim().lowercase().substringAfterLast('/')
    val isDeepSeek = modelId.startsWith("deepseek")
    val isOpenAIOfficial = isOpenAIOfficialModel(model)
    val raw = messages.filter { message ->
        when (message) {
            is AgentMessage.UserMessage -> message.content.isNotBlank() || message.images.isNotEmpty()
            is AgentMessage.AssistantMessage ->
                message.content.isNotBlank() || message.toolCalls.isNotEmpty() || message.reasoning.isNotBlank()
            is AgentMessage.ToolResultMessage -> true
        }
    }.map { message ->
        when (message) {
            is AgentMessage.UserMessage -> OpenAIChatMessage(
                role = "user",
                content = message.toOpenAIUserContent()
            )
            is AgentMessage.AssistantMessage -> {
                val toolCalls = if (message.toolCalls.isNotEmpty()) {
                    message.toolCalls.map { convertToOpenAIToolCall(it) }
                } else null
                // DeepSeek 思考模式：请求带 tools 时历史每轮 assistant 的 reasoning_content 字段
                // 必须存在（即使是空串也要带上），否则工具调用轮回传时 API 报 400；
                // 不带 tools 时该字段会被忽略，只需回传非空思考。
                // OpenAI 官方模型（gpt/o/chatgpt/codex 系列）不认识该未知字段，直接 400；
                // 旧对话里残留的其他模型 reasoning 也不发，避免切模型后同对话反复 400。
                val reasoningContent = when {
                    isDeepSeek && hasTools -> message.reasoning
                    isOpenAIOfficial -> null
                    else -> message.reasoning.ifEmpty { null }
                }
                OpenAIChatMessage(
                    role = "assistant",
                    content = message.content,
                    tool_calls = toolCalls,
                    reasoning_content = reasoningContent
                )
            }
            is AgentMessage.ToolResultMessage -> {
                // 文件类工具喂模型用精简投影文本（减少完整 diff 回传的 token），UI/持久化仍走完整 result。
                val modelText = message.modelResult
                    ?: modelToolResultText(message.toolName, message.result)
                    ?: message.result
                val content: Any = if (message.images.isNotEmpty()) {
                    val parts = mutableListOf<Map<String, Any>>()
                    if (modelText.isNotBlank()) {
                        parts.add(mapOf("type" to "text", "text" to modelText))
                    }
                    message.images.forEach { image ->
                        parts.add(image.toOpenAIImagePart())
                    }
                    parts
                } else {
                    modelText
                }
                OpenAIChatMessage(
                    role = "tool",
                    content = content,
                    name = message.toolName.takeIf { it.isNotBlank() },
                    tool_call_id = message.id
                )
            }
        }
    }

    // 防御性清理：保证 assistant(tool_calls) 与其 tool 响应消息按 tool_call_id 一一配对并紧跟，
    // 避免上游 400。可能破坏配对的场景：
    // 1) 并发/异步工具结果乱序落位（如 askUserQuestion 阻塞等待期间其他工具结果插队），
    //    assistant(tool_calls) 与其响应被其他消息隔开 → 将匹配的 tool 响应吸附回紧跟其后；
    // 2) 孤立 tool 消息（前驱 assistant 无 tool_calls，如上下文压缩导致配对断裂）→
    //    转用户文本保留结果（不静默丢弃），否则 OpenAI 报 "Messages with role 'tool'
    //    must be a response to a preceding message with 'tool_calls'"；
    // 3) assistant 声明的 tool_calls 无对应响应（如用户拒绝导致部分调用未执行）→
    //    裁剪调用并在正文留注记，否则 OpenAI 报 "insufficient tool messages"。
    val cleaned = mutableListOf<OpenAIChatMessage>()
    val consumed = BooleanArray(raw.size)
    for (i in raw.indices) {
        if (consumed[i]) continue
        val msg = raw[i]
        if (msg.role == "assistant" && msg.tool_calls?.isNotEmpty() == true) {
            val remaining = msg.tool_calls!!.map { it.id }.toMutableSet()
            val matchedTools = mutableListOf<OpenAIChatMessage>()
            for (j in i + 1 until raw.size) {
                if (consumed[j]) continue
                val m = raw[j]
                if (m.role == "tool" && m.tool_call_id != null && m.tool_call_id in remaining) {
                    matchedTools.add(m)
                    consumed[j] = true
                    remaining.remove(m.tool_call_id)
                    if (remaining.isEmpty()) break
                }
            }
            val keptCalls = msg.tool_calls!!.filter { it.id !in remaining }
                .distinctBy { it.id }
            val droppedCalls = msg.tool_calls!!.filter { it.id in remaining }
                .map { convertToToolCall(it) }
            val note = unpairedToolCallNote(droppedCalls)
            cleaned.add(
                if (keptCalls == msg.tool_calls && note == null) msg else msg.copy(
                    tool_calls = keptCalls.ifEmpty { null },
                    content = listOfNotNull(
                        (msg.content as? String)?.takeIf { it.isNotBlank() }, note
                    ).joinToString("\n")
                )
            )
            cleaned.addAll(matchedTools)
        } else if (msg.role == "tool") {
            consumed[i] = true
            // 孤立结果转用户文本保留，不静默丢弃已执行工作的证据。
            cleaned.add(
                OpenAIChatMessage(
                    role = "user",
                    content = orphanToolResultText(msg.name.orEmpty(), msg.content.asTextContent())
                )
            )
        } else {
            cleaned.add(msg)
        }
    }
    return cleaned
}

private fun AgentMessage.UserMessage.toOpenAIUserContent(): Any {
    if (images.isEmpty()) return content

    val parts = mutableListOf<Map<String, Any>>()
    if (content.isNotBlank()) {
        parts.add(mapOf("type" to "text", "text" to content))
    }
    images.forEach { image ->
        parts.add(image.toOpenAIImagePart())
    }
    return parts
}

private fun AgentImage.toOpenAIImagePart(): Map<String, Any> {
    val image = normalizedForRequest()
    return mapOf(
        "type" to "image_url",
        "image_url" to mapOf(
            "url" to "data:${image.mimeType};base64,${image.base64Data}",
            "detail" to "auto"
        )
    )
}

/** `data:` URL（base64 内嵌）→ AgentImage；远程 URL / 非 base64 / 非法一律返回 null。 */
private fun dataUrlToAgentImage(url: String): AgentImage? {
    if (!url.startsWith("data:", ignoreCase = true)) return null
    val comma = url.indexOf(',')
    if (comma < 0) return null
    val header = url.substring(5, comma)
    if (!header.contains(";base64", ignoreCase = true)) return null
    val mime = header.substringBefore(';').ifBlank { "image/png" }
    val data = url.substring(comma + 1)
    if (data.isBlank()) return null
    return AgentImage(mimeType = mime, base64Data = data)
}

/** 流式 delta.images 里的单个元素 → AgentImage。 */
internal fun com.google.gson.JsonObject.toOpenAIAgentImage(): AgentImage? {
    val url = when (val img = get("image_url")) {
        is com.google.gson.JsonPrimitive -> img.asString
        is com.google.gson.JsonObject -> img.get("url")?.takeIf { it.isJsonPrimitive }?.asString
        else -> null
    } ?: return null
    return dataUrlToAgentImage(url)
}

/** 非流式 message.images 的单个图片项 → AgentImage。 */
internal fun OpenAIImagePart.toAgentImage(): AgentImage? {
    val url = image_url?.url ?: return null
    return dataUrlToAgentImage(url)
}

/**
 * OpenAI chat completion 返回的 content 可能是字符串或数组（多模态/生图模型）。
 * 数组元素里可能含 image_url 的 base64 data URL（几 MB），直接 toString() 会把整段 base64
 * 当成 assistant 文本落库，撑爆 SQLite CursorWindow 导致启动崩溃。这里只提取文本部分，
 * 图片只保留说明/远程 URL 引用，绝不把 base64 写进 content。
 */
internal fun Any?.asTextContent(): String = when (this) {
    null -> ""
    is String -> this
    is List<*> -> extractTextFromContentParts(this)
    else -> toString()
}

private fun extractTextFromContentParts(parts: List<*>): String {
    val text = StringBuilder()
    for (part in parts) {
        when (part) {
            is Map<*, *> -> {
                when (val type = part["type"] as? String) {
                    "text", "input_text", "output_text" -> {
                        (part["text"] as? String)?.let { text.append(it) }
                    }
                    "image_url" -> {
                        val url = when (val img = part["image_url"]) {
                            is String -> img
                            is Map<*, *> -> img["url"] as? String
                            else -> null
                        }
                        if (url != null && url.startsWith("data:image", ignoreCase = true)) {
                            text.append("\n[图片已省略：内嵌图片数据过大]")
                        } else if (!url.isNullOrBlank()) {
                            text.append("\n[图片：").append(url).append("]")
                        }
                    }
                    "input_image" -> {
                        text.append("\n[图片已省略：内嵌图片数据过大]")
                    }
                    else -> {}
                }
            }
            is String -> text.append(part)
            else -> {}
        }
    }
    return text.toString()
}

internal fun convertToToolCall(openAIToolCall: OpenAIToolCall): ToolCall {
    val argumentsJson = runCatching {
        Json.parseToJsonElement(openAIToolCall.function.arguments).jsonObject
    }.getOrElse { JsonObject(emptyMap()) }
    return ToolCall(
        id = openAIToolCall.id,
        name = openAIToolCall.function.name,
        arguments = argumentsJson
    )
}

private fun convertToOpenAIToolCall(toolCall: ToolCall): OpenAIToolCall {
    return OpenAIToolCall(
        id = toolCall.id,
        type = "function",
        function = com.hulicode.feature.agent.data.remote.openai.OpenAIFunctionCall(
            name = toolCall.name,
            arguments = JsonObject(toolCall.arguments).toString()
        )
    )
}
