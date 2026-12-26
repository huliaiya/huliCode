package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonObject

/** 工具循环检测配置。 */
data class ToolLoopConfig(
    /** 同一工具相同参数连续出现多少次判定循环（默认 3，可调 2..10）。 */
    val repeatLimit: Int = ReasoningLoopDefaults.DEFAULT_TOOL_LOOP_REPEAT_LIMIT,
    /** 两个工具来回横跳判定所需的完整往返轮数（A→B→A→B→A→B 为 3 轮）。 */
    val alternateCycles: Int = ReasoningLoopDefaults.DEFAULT_TOOL_LOOP_ALTERNATE_CYCLES,
    val excerptArgsChars: Int = 120
) {
    init {
        require(repeatLimit >= 2) { "repeatLimit 不能小于 2" }
        require(alternateCycles >= 1) { "alternateCycles 必须大于 0" }
    }
}

data class ToolLoopDetection(
    val reason: String,
    val excerpt: String,
    val toolNames: List<String>
)

/**
 * 工具循环检测器：按执行顺序记录工具名与规范化参数，检测
 * 1. 同一工具相同参数连续达到 [ToolLoopConfig.repeatLimit] 次；
 * 2. 两个不同工具以相同参数来回横跳达到 [ToolLoopConfig.alternateCycles] 轮（A→B→A→B…）。
 *
 * 同一工具连续调用但参数不同（正常多步操作）不会触发；每次运行创建独立实例。
 */
class ToolLoopDetector(
    private val config: ToolLoopConfig = ToolLoopConfig()
) {
    private data class Entry(val name: String, val args: String)

    private val history = ArrayDeque<Entry>()

    fun record(toolCalls: List<ToolCall>): ToolLoopDetection? {
        for (call in toolCalls) {
            val entry = Entry(call.name, canonicalArgs(call.arguments))
            history.addLast(entry)
            while (history.size > MAX_HISTORY) history.removeFirst()
            detectSameRepeat(entry)?.let { return it }
            detectAlternating()?.let { return it }
        }
        return null
    }

    fun reset() = history.clear()

    private fun detectSameRepeat(last: Entry): ToolLoopDetection? {
        if (history.size < config.repeatLimit) return null
        val recent = history.toList().takeLast(config.repeatLimit)
        if (recent.any { it != last }) return null
        return ToolLoopDetection(
            reason = "same_tool_repeat",
            excerpt = "${last.name}(${preview(last.args)}) 连续重复 ${config.repeatLimit} 次",
            toolNames = listOf(last.name)
        )
    }

    private fun detectAlternating(): ToolLoopDetection? {
        val need = config.alternateCycles * 2
        if (history.size < need) return null
        val window = history.toList().takeLast(need)
        val first = window[0]
        val second = window[1]
        if (first.name == second.name) return null
        for (i in window.indices) {
            val expected = if (i % 2 == 0) first else second
            if (window[i] != expected) return null
        }
        return ToolLoopDetection(
            reason = "alternating_tools",
            excerpt = "${first.name}(${preview(first.args)}) ↔ ${second.name}(${preview(second.args)}) " +
                "来回 ${config.alternateCycles} 轮",
            toolNames = listOf(first.name, second.name)
        )
    }

    private fun preview(args: String): String = args.take(config.excerptArgsChars)

    private fun canonicalArgs(arguments: Map<String, kotlinx.serialization.json.JsonElement>): String =
        JsonObject(arguments.toSortedMap()).toString()

    private companion object {
        const val MAX_HISTORY = 32
    }
}
