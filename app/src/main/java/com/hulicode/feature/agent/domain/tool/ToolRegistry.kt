package com.hulicode.feature.agent.domain.tool

import java.util.Collections
import javax.inject.Singleton

@Singleton
class ToolRegistry {
    // LinkedHashMap 保留注册顺序（内置工具固定顺序 + MCP 动态追加），避免工具增删后
    // 前缀顺序漂移打断隐式前缀缓存；synchronizedMap 保证并发注册/读取安全。
    private val tools = Collections.synchronizedMap(LinkedHashMap<String, AgentTool>())

    @Volatile
    private var cachedAvailable: List<AgentTool>? = null

    @Volatile
    private var cachedNames: Set<String>? = null

    fun register(name: String, tool: AgentTool) {
        synchronized(tools) {
            tools[name] = tool
            cachedAvailable = null
            cachedNames = null
        }
    }

    fun getTool(name: String): AgentTool? {
        return tools[name]
    }

    fun unregister(name: String) {
        synchronized(tools) {
            tools.remove(name)
            cachedAvailable = null
            cachedNames = null
        }
    }

    fun getToolNames(): Set<String> {
        cachedNames?.let { return it }
        return synchronized(tools) {
            cachedNames ?: tools.keys.toSet().also { cachedNames = it }
        }
    }

    /**
     * 返回可用工具列表。PLAN 模式下仍返回全部工具定义（让 AI 知道这些工具存在，可在计划中引用），
     * 写操作工具由 [com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine] 在运行时拦截并返回 PLAN_MODE_REJECTED。
     */
    fun getAvailableTools(): List<AgentTool> {
        cachedAvailable?.let { return it }
        return synchronized(tools) {
            cachedAvailable ?: tools.values.toList().also { cachedAvailable = it }
        }
    }

    fun hasTool(name: String): Boolean {
        return tools.containsKey(name)
    }
}
