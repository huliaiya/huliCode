package com.hulicode.feature.agent.domain.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * MCP server 下发的 inputSchema 是不可信输入：深嵌套会让递归转换栈溢出，
 * 海量节点/超长字符串会撑爆上下文与内存。入库（tools/list）与转模型 schema
 * 两处都先过本守卫：迭代遍历（不用递归），超限部分截断为安全占位。
 */
object McpSchemaGuard {
    const val MAX_DEPTH = 32
    const val MAX_NODES = 4096
    const val MAX_STRING_CHARS = 8192
    const val MAX_ARRAY_ITEMS = 512
    const val MAX_OBJECT_KEYS = 512

    /** 返回深度/规模有界的 schema 副本；超限子树替换为 `{"type":"object"}` 占位。 */
    fun sanitize(schema: JsonObject): JsonObject =
        sanitizeElement(schema) as? JsonObject
            ?: JsonObject(mapOf("type" to JsonPrimitive("object")))

    internal fun sanitizeElement(root: JsonElement): JsonElement {
        var nodes = 0
        // 显式栈做后序重建，避免递归深度随输入增长。
        val stack = ArrayDeque<SchemaFrame>()
        val results = ArrayDeque<JsonElement>()
        stack.addLast(SchemaFrame.Visit(root, 0))
        while (stack.isNotEmpty()) {
            when (val frame = stack.removeLast()) {
                is SchemaFrame.Visit -> {
                    nodes++
                    val element = frame.element
                    when {
                        nodes > MAX_NODES || frame.depth > MAX_DEPTH ->
                            results.addLast(JsonObject(mapOf("type" to JsonPrimitive("object"))))
                        element is JsonObject -> {
                            val entries = element.entries.take(MAX_OBJECT_KEYS)
                            stack.addLast(SchemaFrame.BuildObject(entries.map { it.key.take(MAX_STRING_CHARS) }))
                            entries.asReversed().forEach {
                                stack.addLast(SchemaFrame.Visit(it.value, frame.depth + 1))
                            }
                        }
                        element is JsonArray -> {
                            val items = element.take(MAX_ARRAY_ITEMS)
                            stack.addLast(SchemaFrame.BuildArray(items.size))
                            items.asReversed().forEach {
                                stack.addLast(SchemaFrame.Visit(it, frame.depth + 1))
                            }
                        }
                        element is JsonPrimitive && element.isString ->
                            results.addLast(JsonPrimitive(element.content.take(MAX_STRING_CHARS)))
                        else -> results.addLast(element)
                    }
                }
                is SchemaFrame.BuildObject -> {
                    val values = List(frame.keys.size) { results.removeLast() }.asReversed()
                    results.addLast(JsonObject(frame.keys.zip(values).toMap()))
                }
                is SchemaFrame.BuildArray -> {
                    val values = List(frame.count) { results.removeLast() }.asReversed()
                    results.addLast(JsonArray(values))
                }
            }
        }
        return results.removeLastOrNull() ?: JsonNull
    }
}

private sealed interface SchemaFrame {
    data class Visit(val element: JsonElement, val depth: Int) : SchemaFrame
    data class BuildObject(val keys: List<String>) : SchemaFrame
    data class BuildArray(val count: Int) : SchemaFrame
}
