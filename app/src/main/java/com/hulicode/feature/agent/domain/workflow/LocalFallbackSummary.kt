package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.LOCAL_FALLBACK_SUMMARY_PREFIX

/**
 * 纯本地抽取式兜底摘要：模型摘要全部失败、历史分块过多或预算不足以发出摘要请求时使用。
 *
 * 不调用任何 API、不依赖当前供应商，因此切到任何模型（或离线、没配 Key）都能把上下文压下去。
 * 只抽取可继续工作的要点：用户要求、助手结论首句、路径/命令/报错、工具调用状态；
 * 思考过程、签名与媒体一律不进入摘要。总量按 [maxTokens] 用与压缩分块相同的保守口径截断。
 */
internal object LocalFallbackSummary {

    const val HEADER = LOCAL_FALLBACK_SUMMARY_PREFIX +
        "模型摘要不可用，以下为本地抽取的历史要点，细节可能缺失；继续前请核对关键文件与未完成事项。"

    private const val MAX_USER_ITEMS = 20
    private const val MAX_ASSISTANT_ITEMS = 20
    private const val MAX_EXTRACTED_ITEMS = 30
    /** 待办/关键行抽取给早期消息保留的名额，避免只抽最近。 */
    private const val EARLY_EXTRACT_ITEMS = 6
    private const val MAX_TOOL_ITEMS = 30
    private const val USER_ITEM_CHARS = 300
    private const val ASSISTANT_ITEM_CHARS = 200
    private const val EXTRACT_SCAN_CHARS = 20_000

    private val DATA_URL = Regex("data:(?:image|audio|video)/[^\\s;,]+;base64,[A-Za-z0-9+/=\\r\\n]+")
    private val PATH_PATTERN = Regex("""(?:~|/|\.{1,2}/)[\w.\-/]+[\w.\-]|[A-Za-z]:\\[\w.\-\\]+""")
    private val BACKTICK_PATTERN = Regex("`([^`\\n]{2,200})`")
    private val ERROR_LINE = Regex("(?i)error|exception|failed|failure|报错|失败|异常")
    private val TODO_LINE = Regex("(?i)todo|待办|未完成|下一步|pending|blocked|阻塞|等待.*(确认|审批|回复)")

    fun build(
        material: List<AgentMessage>,
        previousSummary: String?,
        maxTokens: Int
    ): String {
        val budget = maxTokens.coerceAtLeast(64)
        // 按段分配预算而不是拼完再从尾部截断：此前摘要再长也只占五成，
        // 最近的用户要求、待办与工具状态不会被挤出摘要。前序占比由四成
        // 提到五成：多轮压缩后早期目标主要靠前序摘要延续，四成截得太狠。
        val sections = mutableListOf<Pair<String, Int>>()
        if (!previousSummary.isNullOrBlank()) {
            sections += ("## 此前摘要\n" + clean(previousSummary.take(20_000))) to (budget / 2).coerceAtLeast(64)
        }
        val userItems = material.filterIsInstance<AgentMessage.UserMessage>()
            .filter { !it.isCompactionMarker }
            .map { clean(it.content).take(USER_ITEM_CHARS) }
            .filter { it.isNotBlank() }
            .distinct()
        if (userItems.isNotEmpty()) {
            sections += ("## 用户要求\n" + itemsText(userItems, MAX_USER_ITEMS)) to (budget / 4).coerceAtLeast(64)
        }
        val todoItems = extractTodoLines(material)
        if (todoItems.isNotEmpty()) {
            sections += ("## 未完成与待办\n" + itemsText(todoItems, MAX_EXTRACTED_ITEMS)) to (budget / 6).coerceAtLeast(64)
        }
        val assistantItems = material.filterIsInstance<AgentMessage.AssistantMessage>()
            .map { firstSentence(clean(it.content)) }
            .filter { it.isNotBlank() }
            .distinct()
        if (assistantItems.isNotEmpty()) {
            sections += ("## 已完成与关键结论\n" + itemsText(assistantItems, MAX_ASSISTANT_ITEMS)) to (budget / 5).coerceAtLeast(64)
        }
        val extracted = extractKeyLines(material)
        if (extracted.isNotEmpty()) {
            sections += ("## 关键路径、命令与报错\n" + itemsText(extracted, MAX_EXTRACTED_ITEMS)) to (budget / 5).coerceAtLeast(64)
        }
        val toolItems = toolStatusItems(material).distinct()
        if (toolItems.isNotEmpty()) {
            sections += ("## 工具调用状态\n" + itemsText(toolItems, MAX_TOOL_ITEMS)) to (budget / 5).coerceAtLeast(64)
        }
        // 覆盖范围可核对：早期对话是否进摘要看这行条数与下方各段，
        // 用户要求/结论段保留开头与最近条目，待办/关键路径段给早期留名额。
        val coverage = "覆盖范围：共 ${material.size} 条早期消息" +
            "（用户 ${material.count { it is AgentMessage.UserMessage }} 条、" +
            "助手 ${material.count { it is AgentMessage.AssistantMessage }} 条、" +
            "工具 ${material.count { it is AgentMessage.ToolResultMessage }} 条）" +
            "已抽取为下方要点，原文仍保留在历史中可搜索核对。"
        if (sections.isEmpty()) {
            return CompactionText.trimToTokens(
                HEADER + "\n\n" + coverage + "\n\n（历史中没有可抽取的文本要点。）", budget
            ).ifBlank { HEADER }
        }
        val headerTokens = CompactionText.tokens(HEADER) + CompactionText.tokens(coverage) + 2
        var remaining = (budget - headerTokens).coerceAtLeast(0)
        val text = buildString {
            append(HEADER).append("\n\n").append(coverage)
            sections.forEachIndexed { index, (section, cap) ->
                if (remaining <= 0) return@forEachIndexed
                // 后面的段至少各留一点空间，避免前段吃满预算。
                val reserve = (sections.size - index - 1) * 48
                val allowed = minOf(cap, (remaining - reserve).coerceAtLeast(48), remaining)
                val trimmed = trimSectionKeepingRecent(section, allowed)
                if (trimmed.isNotBlank()) {
                    append("\n\n").append(trimmed)
                    remaining -= CompactionText.tokens(trimmed) + 2
                }
            }
        }.trim()
        return CompactionText.trimToTokens(text, budget).ifBlank { HEADER }
    }

    /**
     * 段内截断保最近：各段条目按时间正序排列，此前用 [CompactionText.trimToTokens]
     * 从头保留、段预算不够时恰好把最近的用户要求/待办/工具状态截掉（方向反了）。
     * 条目段（"- " 开头）保留标题 + 最近的整条条目；散文段（此前摘要）保留尾部，
     * 尾部通常是未完成事项与最新结论。省略处留说明，不静默消失。
     */
    private fun trimSectionKeepingRecent(section: String, allowedTokens: Int): String {
        if (allowedTokens <= 0) return ""
        if (CompactionText.tokens(section) <= allowedTokens) return section
        val heading = section.lineSequence().firstOrNull().orEmpty()
        val body = section.removePrefix(heading).trimStart('\n')
        val lines = body.lineSequence().filter { it.isNotBlank() }.toList()
        val isItemList = lines.isNotEmpty() && lines.all {
            it.startsWith("- ") || it.startsWith("…")
        }
        if (!isItemList) {
            val note = "…（本段前部已省略，保留最近部分）…"
            val bodyBudget = (allowedTokens - CompactionText.tokens(heading) -
                CompactionText.tokens(note) - 2).coerceAtLeast(0)
            if (bodyBudget <= 0) return CompactionText.trimToTokens(heading, allowedTokens)
            return heading + "\n" + note + "\n" + trimKeepingTail(body, bodyBudget)
        }
        val note = "…（本段较早条目已省略，保留最近条目）…"
        var remaining = allowedTokens - CompactionText.tokens(heading) -
            CompactionText.tokens(note) - 2
        if (remaining <= 0) return CompactionText.trimToTokens(heading, allowedTokens)
        val kept = ArrayDeque<String>()
        for (line in lines.asReversed()) {
            val lineTokens = CompactionText.tokens(line) + 1
            if (lineTokens > remaining) {
                // 最近一条本身就超段预算：截短它也要保住，不能整段只剩标题。
                if (kept.isEmpty() && remaining > 16) {
                    kept.addFirst(CompactionText.trimToTokens(line, remaining))
                }
                break
            }
            kept.addFirst(line)
            remaining -= lineTokens
        }
        if (kept.isEmpty()) return CompactionText.trimToTokens(heading, allowedTokens)
        return if (kept.size == lines.size) {
            heading + "\n" + kept.joinToString("\n")
        } else {
            heading + "\n" + note + "\n" + kept.joinToString("\n")
        }
    }

    /** 按 token 预算保留文本尾部，尽量落在行边界；二分定位切点，入参已被 clean 限长。 */
    private fun trimKeepingTail(text: String, maxTokens: Int): String {
        if (maxTokens <= 0) return ""
        if (CompactionText.tokens(text) <= maxTokens) return text
        var low = 0
        var high = text.length
        while (low < high) {
            val mid = (low + high) / 2
            if (CompactionText.tokens(text.substring(mid)) <= maxTokens) {
                high = mid
            } else {
                low = mid + 1
            }
        }
        var cut = low
        if (cut in 1 until text.length &&
            text[cut - 1].isHighSurrogate() && text[cut].isLowSurrogate()
        ) {
            cut++
        }
        // 切点后不远处有换行就从下一行开始，不从半句话中间接起。
        val newline = text.indexOf('\n', cut)
        if (newline in cut..minOf(text.length - 1, cut + 200)) cut = newline + 1
        return text.substring(cut.coerceAtMost(text.length)).trimStart()
    }

    private fun itemsText(items: List<String>, maxItems: Int): String = buildString {
        appendItems(items, maxItems)
    }.trimEnd()

    private fun extractTodoLines(material: List<AgentMessage>): List<String> {
        val found = LinkedHashSet<String>()
        // 从最近往前扫：待办以最新状态为准；但给早期留名额再正向补扫，
        // 否则两万条历史里最早的目标/待办永远进不了摘要。
        fun scan(messages: List<AgentMessage>, cap: Int) {
            for (message in messages) {
                if (found.size >= cap) break
                val raw = when (message) {
                    is AgentMessage.UserMessage -> message.content
                    is AgentMessage.AssistantMessage -> message.content
                    is AgentMessage.ToolResultMessage -> continue
                }
                clean(raw).take(EXTRACT_SCAN_CHARS).lineSequence().forEach { line ->
                    val trimmed = line.trim().trimStart('-', '*', '•', ' ')
                    if (trimmed.length in 4..300 && TODO_LINE.containsMatchIn(trimmed) &&
                        found.size < cap
                    ) {
                        found.add(trimmed)
                    }
                }
            }
        }
        scan(material.asReversed(), MAX_EXTRACTED_ITEMS - EARLY_EXTRACT_ITEMS)
        scan(material, MAX_EXTRACTED_ITEMS)
        return found.toList().asReversed()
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
        // 同待办：最近优先，但给早期关键文件/命令留名额正向补扫。
        fun scan(messages: List<AgentMessage>, cap: Int) {
            for (message in messages) {
                if (found.size >= cap) break
                val raw = when (message) {
                    is AgentMessage.UserMessage -> message.content
                    is AgentMessage.AssistantMessage -> message.content
                    is AgentMessage.ToolResultMessage -> message.modelResult ?: message.result
                }
                val text = clean(raw).take(EXTRACT_SCAN_CHARS)
                PATH_PATTERN.findAll(text).forEach { if (found.size < cap) found.add(it.value) }
                BACKTICK_PATTERN.findAll(text).forEach {
                    val value = it.groupValues[1].trim()
                    if (value.isNotBlank() && found.size < cap) found.add(value)
                }
                text.lineSequence().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.length in 4..300 && ERROR_LINE.containsMatchIn(trimmed) &&
                        found.size < cap
                    ) {
                        found.add(trimmed)
                    }
                }
            }
        }
        scan(material.asReversed(), MAX_EXTRACTED_ITEMS - EARLY_EXTRACT_ITEMS)
        scan(material, MAX_EXTRACTED_ITEMS)
        return found.toList().asReversed()
    }

    private fun toolStatusItems(material: List<AgentMessage>): List<String> {
        val items = mutableListOf<String>()
        for (message in material) {
            when (message) {
                is AgentMessage.AssistantMessage -> message.toolCalls.forEach { call ->
                    // 工具入参先脱敏再进摘要：manageCredentials 等敏感参数
                    // 此前原样抽进本地兜底摘要，随后作为上下文发给模型。
                    val redacted = com.hulicode.feature.agent.domain.permission
                        .SensitiveToolArguments.redactArguments(call.name, call.arguments)
                    val args = redacted.entries.joinToString(", ") { (key, value) ->
                        "$key=${value.toString().take(80)}"
                    }
                    items.add(clean("调用 ${call.name}($args)").take(240))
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

    private fun clean(text: String): String {
        // 先截断再清洗：整条巨型原文跑正则易 OOM/卡死，摘要只需头尾。
        val bounded = if (text.length > 40_000) {
            text.take(30_000) + "\n…\n" + text.takeLast(10_000)
        } else text
        return com.hulicode.core.util.LogRedactor.redactInlineSecrets(
            DATA_URL.replace(bounded, "[media omitted]")
        ).trim()
    }
}
