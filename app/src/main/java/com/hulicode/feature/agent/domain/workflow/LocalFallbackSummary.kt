package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER

/**
 * 纯本地抽取式兜底摘要：模型摘要全部失败、历史分块过多或预算不足以发出摘要请求时使用。
 *
 * 不调用任何 API、不依赖当前供应商，因此切到任何模型（或离线、没配 Key）都能把上下文压下去。
 * 只抽取可继续工作的要点：用户要求、助手结论首句、路径/命令/报错、工具调用状态；
 * 思考过程、签名与媒体一律不进入摘要。总量按 [maxTokens] 用与压缩分块相同的保守口径截断。
 */
internal object LocalFallbackSummary {

    const val HEADER = "【本地兜底摘要】模型摘要不可用，以下为本地抽取的历史要点，细节可能缺失；继续前请核对关键文件与未完成事项。"

    private const val MAX_USER_ITEMS = 20
    private const val MAX_ASSISTANT_ITEMS = 20
    private const val MAX_EXTRACTED_ITEMS = 30
    private const val MAX_TOOL_ITEMS = 30
    private const val USER_ITEM_CHARS = 300
    private const val ASSISTANT_ITEM_CHARS = 200
    private const val EXTRACT_SCAN_CHARS = 20_000

    private val DATA_URL = Regex("data:(?:image|audio|video)/[^\\s;,]+;base64,[A-Za-z0-9+/=\\r\\n]+")
    private val PATH_PATTERN = Regex("""(?:~|/|\.{1,2}/)[\w.\-/]+[\w.\-]|[A-Za-z]:\\[\w.\-\\]+""")
    private val BACKTICK_PATTERN = Regex("`([^`\\n]{2,200})`")
    private val ERROR_LINE = Regex("(?i)error|exception|failed|failure|报错|失败|异常")

    fun build(
        material: List<AgentMessage>,
        previousSummary: String?,
        maxTokens: Int
    ): String {
        val budget = maxTokens.coerceAtLeast(64)
        val text = buildString {
            append(HEADER)
            if (!previousSummary.isNullOrBlank()) {
                append("\n\n## 此前摘要\n")
                append(previousSummary.trim())
            }
            val userItems = material.filterIsInstance<AgentMessage.UserMessage>()
                .filter { it.content != CONTEXT_COMPACTION_MARKER }
                .map { clean(it.content).take(USER_ITEM_CHARS) }
                .filter { it.isNotBlank() }
            if (userItems.isNotEmpty()) {
                append("\n\n## 用户要求\n")
                appendItems(userItems, MAX_USER_ITEMS)
            }
            val assistantItems = material.filterIsInstance<AgentMessage.AssistantMessage>()
                .map { firstSentence(clean(it.content)) }
                .filter { it.isNotBlank() }
            if (assistantItems.isNotEmpty()) {
                append("\n\n## 已完成与关键结论\n")
                appendItems(assistantItems, MAX_ASSISTANT_ITEMS)
            }
            val extracted = extractKeyLines(material)
            if (extracted.isNotEmpty()) {
                append("\n\n## 关键路径、命令与报错\n")
                extracted.forEach { append("- ").append(it).append('\n') }
            }
            val toolItems = toolStatusItems(material)
            if (toolItems.isNotEmpty()) {
                append("\n\n## 工具调用状态\n")
                appendItems(toolItems, MAX_TOOL_ITEMS)
            }
            if (userItems.isEmpty() && assistantItems.isEmpty() && extracted.isEmpty() && toolItems.isEmpty() &&
                previousSummary.isNullOrBlank()
            ) {
                append("\n\n（历史中没有可抽取的文本要点。）")
            }
        }.trim()
        return CompactionText.trimToTokens(text, budget).ifBlank { HEADER }
    }

    /** 条目过多时保留开头与最近的，中间省略，避免最早的目标和最新进展被挤掉。 */
    private fun StringBuilder.appendItems(items: List<String>, maxItems: Int) {
        val shown = if (items.size <= maxItems) {
            items
        } else {
            val headCount = maxItems / 4
            items.take(headCount) + "…（省略 ${items.size - maxItems} 条）…" + items.takeLast(maxItems - headCount)
        }
        shown.forEach { append("- ").append(it.replace('\n', ' ')).append('\n') }
    }

    private fun firstSentence(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() } ?: return ""
        val end = line.indexOfFirst { it in "。！？.!?" }
        val sentence = if (end >= 0) line.substring(0, end + 1) else line
        return sentence.take(ASSISTANT_ITEM_CHARS)
    }

    private fun extractKeyLines(material: List<AgentMessage>): List<String> {
        val found = LinkedHashSet<String>()
        for (message in material) {
            if (found.size >= MAX_EXTRACTED_ITEMS) break
            val raw = when (message) {
                is AgentMessage.UserMessage -> message.content
                is AgentMessage.AssistantMessage -> message.content
                is AgentMessage.ToolResultMessage -> message.modelResult ?: message.result
            }
            val text = clean(raw).take(EXTRACT_SCAN_CHARS)
            PATH_PATTERN.findAll(text).forEach { if (found.size < MAX_EXTRACTED_ITEMS) found.add(it.value) }
            BACKTICK_PATTERN.findAll(text).forEach {
                val value = it.groupValues[1].trim()
                if (value.isNotBlank() && found.size < MAX_EXTRACTED_ITEMS) found.add(value)
            }
            text.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.length in 4..300 && ERROR_LINE.containsMatchIn(trimmed) &&
                    found.size < MAX_EXTRACTED_ITEMS
                ) {
                    found.add(trimmed)
                }
            }
        }
        return found.toList()
    }

    private fun toolStatusItems(material: List<AgentMessage>): List<String> {
        val items = mutableListOf<String>()
        for (message in material) {
            when (message) {
                is AgentMessage.AssistantMessage -> message.toolCalls.forEach { call ->
                    val args = call.arguments.entries.joinToString(", ") { (key, value) ->
                        "$key=${value.toString().take(80)}"
                    }
                    items.add("调用 ${call.name}($args)".take(240))
                }
                is AgentMessage.ToolResultMessage -> {
                    val result = clean(message.modelResult ?: message.result)
                    val firstLine = result.lineSequence().map { it.trim() }
                        .firstOrNull { it.isNotBlank() }?.take(200).orEmpty()
                    val status = if (ERROR_LINE.containsMatchIn(result.take(1_000))) "失败/报错" else "完成"
                    items.add("${message.toolName} $status：$firstLine")
                }
                is AgentMessage.UserMessage -> Unit
            }
        }
        return items
    }

    private fun clean(text: String): String = DATA_URL.replace(text, "[media omitted]").trim()
}
