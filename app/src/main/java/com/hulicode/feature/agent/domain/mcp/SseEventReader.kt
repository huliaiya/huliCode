package com.hulicode.feature.agent.domain.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import com.hulicode.core.util.BoundedLineReader
import java.io.BufferedReader
import java.io.IOException
import java.io.StringReader

/**
 * 一个 SSE 事件：`event:` 字段类型（省略时按规范为 null，调用方视作 `message`）与
 * 所有 `data:` 行按换行拼接后的负载。
 */
internal data class SseEvent(
    val type: String?,
    val data: String
)

/**
 * 从 SSE 流中读取下一个完整事件，读到流末尾返回 null。
 *
 * 只处理协议必需字段：`event:`、`data:`；`id:` / `retry:` 与以 `:` 开头的注释行忽略
 * （本传输一问一答，不需要断线重放）。字段值按规范去掉冒号后的一个可选空格。
 */
internal const val MAX_MCP_LINE_CHARS = 8 * 1024 * 1024
internal const val MAX_MCP_EVENT_CHARS = 16 * 1024 * 1024

internal fun readSseEvent(reader: BoundedLineReader): SseEvent? {
    var type: String? = null
    val data = StringBuilder()

    while (true) {
        val streamLine = reader.readLine()
        if (streamLine?.truncated == true) throw IOException("SSE 单行超过上限")
        val line = streamLine?.text
            ?: return if (type != null || data.isNotEmpty()) SseEvent(type, data.toString()) else null
        if (line.isEmpty()) {
            if (type != null || data.isNotEmpty()) return SseEvent(type, data.toString())
            continue
        }
        when {
            line.startsWith(":") -> Unit
            line.startsWith("event:") -> type = line.removePrefix("event:").removeSingleLeadingSpace()
            line.startsWith("data:") -> {
                if (data.length > MAX_MCP_EVENT_CHARS) throw IOException("SSE 事件超过上限")
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.removePrefix("data:").removeSingleLeadingSpace())
            }
        }
    }
}

private fun String.removeSingleLeadingSpace(): String =
    if (startsWith(" ")) substring(1) else this

/**
 * 从 Streamable HTTP 的流式响应中取出 JSON-RPC 响应负载。
 *
 * 兼容宝塔面板等服务的流式输出：
 * - 标准 SSE 事件（可能先发空 data 保活、进度通知，再发最终响应）；
 * - 每个 `data:` 行就是一条完整 JSON 的实现（缺少空行分隔也能识别）；
 * - 无 `data:` 前缀的 NDJSON / 裸 JSON 行；
 * - 多行 `data:` 拼接的 JSON。
 * 带 `method` 的服务端通知/请求会被跳过，只返回响应对象。
 */
internal fun readJsonRpcSseResponse(reader: BoundedLineReader, json: Json): String? {
    val data = StringBuilder()

    fun parsePayload(payload: String): Pair<Boolean, String?> {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return true to null
        val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return false to null
        return true to extractResponseFromElement(parsed, trimmed)
    }

    stream@ while (true) {
        val streamLine = reader.readLine() ?: break
        if (streamLine.truncated) throw IOException("SSE 单行超过上限")
        val line = streamLine.text
        if (data.length > MAX_MCP_EVENT_CHARS) throw IOException("SSE 事件超过上限")
        if (line.isEmpty()) {
            if (data.isNotEmpty()) {
                val combined = data.toString().trim()
                data.clear()
                val (_, response) = parsePayload(combined)
                if (response != null) return response
            }
            continue@stream
        }
        when {
            line.startsWith(":") -> Unit
            line.startsWith("event:") || line.startsWith("id:") || line.startsWith("retry:") -> Unit
            line.startsWith("data:") -> {
                val payload = line.removePrefix("data:").removeSingleLeadingSpace()
                val (complete, response) = parsePayload(payload)
                if (response != null) return response
                if (!complete) {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(payload)
                }
            }
            else -> {
                // 部分流式实现直接按行输出 JSON（NDJSON）或裸 JSON 对象。
                val trimmed = line.trim()
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    val (_, response) = parsePayload(trimmed)
                    if (response != null) return response
                }
            }
        }
    }

    if (data.isNotEmpty()) {
        val combined = data.toString().trim()
        if (combined.isNotEmpty()) {
            val (_, response) = parsePayload(combined)
            if (response != null) return response
        }
    }
    return null
}

/**
 * 从任意响应文本中提取 JSON-RPC 响应：支持单条 JSON、JSON 数组、SSE 文本与 NDJSON。
 * 用于 Content-Type 不是 `text/event-stream` 但服务端仍流式输出多段 JSON 的兼容场景。
 */
internal fun extractJsonRpcResponse(raw: String, json: Json): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val direct = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
    if (direct != null) {
        val found = extractResponseFromElement(direct, trimmed)
        if (found != null) return found
        if (direct is JsonObject) return null
    }
    return readJsonRpcSseResponse(BoundedLineReader(BufferedReader(StringReader(trimmed)), MAX_MCP_LINE_CHARS), json)
}

private fun extractResponseFromElement(element: JsonElement, raw: String): String? = when (element) {
    is JsonObject -> responseIfAny(element, raw)
    is JsonArray -> {
        var found: String? = null
        for (item in element) {
            if (item is JsonObject) {
                found = responseIfAny(item, item.toString())
                if (found != null) break
            }
        }
        found
    }
    else -> null
}

private fun responseIfAny(obj: JsonObject, raw: String): String? {
    // 带 method 的是 server→client 的请求/通知（如 notifications/progress），不是本次响应。
    if (obj.containsKey("method")) return null
    val hasResponseShape = obj.containsKey("result") || obj.containsKey("error") || obj.containsKey("id")
    return if (hasResponseShape) raw else null
}
