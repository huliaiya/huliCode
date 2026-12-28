package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.google.gson.JsonElement
import java.util.UUID

// 各 Adapter 共用的请求/响应清洗。集中在这里，避免四条协议面各自复制一份后
// 出现「一家修了、另一家漏了」的漂移（流式 Final 丢 reasoning 就是这样来的）。

// 模型返回的工具调用清洗：
// - name 为空的调用无法执行、回传也会被服务端拒，直接丢弃；
// - id 为空时生成本地唯一 id，否则工具结果无法与调用配对，下一轮必 400；
// - 同 id 重复到达（网关重发终止帧等）只保留第一份，避免同一工具被执行两次。
internal fun sanitizeToolCalls(calls: List<ToolCall>): List<ToolCall> {
    val seenIds = HashSet<String>()
    val result = ArrayList<ToolCall>(calls.size)
    for (call in calls) {
        if (call.name.isBlank()) continue
        val id = call.id.takeIf { it.isNotBlank() } ?: ("call_" + UUID.randomUUID().toString())
        if (!seenIds.add(id)) continue
        result.add(if (id == call.id) call else call.copy(id = id))
    }
    return result
}

/**
 * 未配对工具调用的保留说明：调用无结果时不能原样发出（服务端整请求 400），
 * 但静默裁掉会让模型以为没提过、可能重复执行。转成正文注记保留调用名与入参摘要，
 * 并明确结果缺失、不要假设已执行。
 */
internal fun unpairedToolCallNote(calls: List<ToolCall>): String? {
    if (calls.isEmpty()) return null
    val summary = calls.joinToString("; ") { call ->
        val args = runCatching {
            kotlinx.serialization.json.JsonObject(call.arguments).toString()
        }.getOrDefault("{}")
        "${call.name}(${args.take(300)}${if (args.length > 300) "…" else ""})"
    }
    return "[未配对的工具调用已省略：$summary。结果缺失，不要假设已执行；需要时重新调用。]"
}

/**
 * 孤立工具结果的保留文本：原调用已被压缩/裁剪时不能发 tool/function_result
 * （无配对声明必 400），但结果本身是已执行工作的证据，静默丢弃会让模型重做。
 * 转成用户文本保留（有界截断并注明）。
 */
internal fun orphanToolResultText(toolName: String, text: String): String {
    val name = toolName.ifBlank { "unknown" }
    val body = text.take(ORPHAN_TOOL_RESULT_MAX_CHARS)
    val truncated = if (text.length > ORPHAN_TOOL_RESULT_MAX_CHARS) "\n[结果过长，已截断]" else ""
    return "[工具结果 $name（原调用已不在历史中）]\n$body$truncated"
}

private const val ORPHAN_TOOL_RESULT_MAX_CHARS = 8_000

// 图片 MIME 归一：去掉参数段、jpg 别名改 jpeg、大小写统一。
// 上游（相册/截图/生图回放）给出的 mime 偶带 charset 之类参数或非标准别名，
// Anthropic/Gemini 对 media_type 做严格枚举校验，带参数直接整请求 400。
internal fun normalizedImageMimeType(raw: String?): String {
    val mime = raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    return when (mime) {
        "image/jpg", "image/pjpeg" -> "image/jpeg"
        "image/x-png" -> "image/png"
        "" -> "image/png"
        else -> mime
    }
}

// base64 去掉全部空白：部分来源按 76 列折行，Anthropic/Gemini 的严格校验会拒收带换行的 data。
internal fun normalizedBase64(raw: String): String =
    if (raw.none { it.isWhitespace() }) raw else raw.filterNot { it.isWhitespace() }

internal fun AgentImage.normalizedForRequest(): AgentImage = copy(
    mimeType = normalizedImageMimeType(mimeType),
    base64Data = normalizedBase64(base64Data)
)

// 输出上限的上下文 clamp 状态机：clamp 可重复调用（瘦身重试会再次进入），
// 只有第一次记录原值；restore 幂等，恢复后再次 clamp 仍以原值为准。
// 此前 Anthropic 的实现每次 clamp 都覆盖原值，第二次 clamp 后 restore
// 恢复的是已收紧的值，输出上限被永久压小。
internal class OutputTokenClamp {
    private var original: Int? = null
    private var clamped = false

    // 返回收紧后的上限；上下文剩余不足时给一个最小可用值而不是 0/负数
    // （max_tokens 小于等于 0 会被服务端直接 400，至少还能让上层拿到截断信号）。
    fun clamp(current: Int?, predictedInputTokens: Int, contextTokens: Int, fallbackOutputTokens: Int): Int {
        if (!clamped) {
            original = current
            clamped = true
        }
        val ceiling = (contextTokens - predictedInputTokens).coerceAtLeast(MIN_CLAMPED_OUTPUT_TOKENS)
        return fallbackOutputTokens.coerceAtMost(ceiling).coerceAtLeast(MIN_CLAMPED_OUTPUT_TOKENS)
    }

    fun restore(): Int? {
        val value = original
        original = null
        clamped = false
        return value
    }

    val isClamped: Boolean get() = clamped

    companion object {
        const val MIN_CLAMPED_OUTPUT_TOKENS = 256
    }
}

// JSON 原始值转 Int：容忍字符串数字与浮点写法，非数字返回 null。
// 直接 asInt 对字符串形态会抛异常，导致整行 SSE 被跳过、连同 stop_reason 一起丢。
internal fun JsonElement?.primitiveIntOrNull(): Int? {
    val element = this?.takeIf { it.isJsonPrimitive } ?: return null
    val text = runCatching { element.asString }.getOrNull() ?: return null
    return text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt()
}

internal fun JsonElement?.primitiveTextOrNull(): String? =
    this?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }

// Gemini generateContent 的 functionDeclarations.parameters 是 OpenAPI 子集，
// JSON Schema 的 $schema/additionalProperties 等关键字会被严格校验拒收（整请求 400）。
// 这里深拷贝并剔除已知不支持的关键字；含 $ref 时原样返回，剔除定义反而会让引用悬空。
internal fun sanitizeGeminiToolSchema(schema: Map<String, Any>): Map<String, Any> {
    if (containsRef(schema)) return schema
    @Suppress("UNCHECKED_CAST")
    return sanitizeSchemaValue(schema) as Map<String, Any>
}

private fun containsRef(value: Any?): Boolean = when (value) {
    is Map<*, *> -> value.containsKey("\$ref") || value.values.any { containsRef(it) }
    is Iterable<*> -> value.any { containsRef(it) }
    else -> false
}

private val GEMINI_UNSUPPORTED_SCHEMA_KEYS = setOf(
    "\$schema", "\$id", "\$defs", "definitions", "additionalProperties",
    "patternProperties", "unevaluatedProperties", "propertyNames",
    "exclusiveMinimum", "exclusiveMaximum", "examples"
)

private fun sanitizeSchemaValue(value: Any?): Any? = when (value) {
    is Map<*, *> -> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, entry) in value) {
            val name = key.toString()
            if (name in GEMINI_UNSUPPORTED_SCHEMA_KEYS) continue
            // const 在 OpenAPI 子集里不存在，降级为单值 enum 保留约束语义。
            if (name == "const") {
                if (!value.containsKey("enum")) out["enum"] = listOf(sanitizeSchemaValue(entry))
                continue
            }
            out[name] = sanitizeSchemaValue(entry)
        }
        out
    }
    is Iterable<*> -> value.map { sanitizeSchemaValue(it) }
    is Array<*> -> value.map { sanitizeSchemaValue(it) }
    else -> value
}
