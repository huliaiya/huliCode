package com.hulicode.feature.agent.domain.tool

import com.google.gson.Gson
import java.util.Collections
import java.util.WeakHashMap

/**
 * 工具 JSON Schema 缓存：同一工具实例在一次请求的估算、重试与多个适配器之间复用
 * `toJsonSchema()` 结果与序列化后的 JSON，避免每轮对全部工具反复构建/序列化 schema。
 * 使用弱引用键，插件/MCP 工具被替换后旧缓存可随对象回收。
 */
object ToolSchemaCache {
    private val gson = Gson()
    private val schemas = Collections.synchronizedMap(WeakHashMap<AgentTool, Map<String, Any>>())
    private val jsonByTool = Collections.synchronizedMap(WeakHashMap<AgentTool, String>())

    fun schema(tool: AgentTool): Map<String, Any> =
        synchronized(schemas) { schemas.getOrPut(tool) { tool.toJsonSchema() } }

    fun schemaJson(tool: AgentTool): String =
        synchronized(jsonByTool) {
            jsonByTool.getOrPut(tool) { gson.toJson(schema(tool)) }
        }
}
