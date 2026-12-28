package com.hulicode.feature.groupchat.domain

/** 解析群聊文本里的 @全体 / @成员名。要求 @ 前为行首/空白/标点，避免邮箱与子串误触发；按出现顺序返回。 */
object GroupChatMentions {
    data class Result(
        val all: Boolean,
        val memberIds: List<String>
    )

    private fun boundaryBefore(text: String, index: Int): Boolean =
        index == 0 || text[index - 1].let { it.isWhitespace() || it in "，。！？、；：,.!?;:()（）【】[]\"'" }

    private fun boundaryAfter(text: String, index: Int): Boolean {
        if (index >= text.length) return true
        val c = text[index]
        return c.isWhitespace() || c in "，。！？、；：,.!?;:()（）【】[]：:的请帮看说回答"
    }

    fun parse(text: String, members: List<GroupAgentProfile>): Result {
        val normalized = text.replace('＠', '@')
        val allTokens = listOf("@全体", "@所有人", "@all", "@everyone")
        val all = allTokens.any { token ->
            var from = 0
            var found = false
            while (!found) {
                val idx = normalized.indexOf(token, from, ignoreCase = true)
                if (idx < 0) break
                if (boundaryBefore(normalized, idx) && boundaryAfter(normalized, idx + token.length)) found = true
                from = idx + token.length
            }
            found
        }
        val hits = mutableListOf<Pair<Int, String>>()
        val claimed = mutableListOf<IntRange>()
        // 按名字分组：同名成员无法靠 @名字 区分，此前 claimed 区间让
        // 第二个同名成员永远命中不了。一次 @同名 命中全部同名成员，
        // 行为可预期；要只叫其中一个需先改名区分。
        val byName = members.groupBy { it.name.trim().lowercase() }
        byName.entries.sortedByDescending { it.key.length }.forEach { (nameKey, sameName) ->
            val name = sameName.first().name.trim()
            if (name.isEmpty() || nameKey in listOf("全体", "所有人", "all", "everyone")) {
                return@forEach
            }
            val token = "@$name"
            var from = 0
            while (true) {
                val idx = normalized.indexOf(token, from, ignoreCase = true)
                if (idx < 0) break
                val range = idx until idx + token.length
                if (boundaryBefore(normalized, idx) && boundaryAfter(normalized, idx + token.length) &&
                    claimed.none { it.first <= range.last && range.first <= it.last }
                ) {
                    sameName.forEach { hits += idx to it.id }
                    claimed += range
                    break
                }
                from = idx + 1
            }
        }
        return Result(all = all, memberIds = hits.sortedBy { it.first }.map { it.second }.distinct())
    }

    /**
     * 指挥官派发只认结构化行「派发 @成员名：任务」，正文里提到 @ 不触发
     * 派发，避免自循环。行首容忍模型常见的 Markdown 装饰：列表符号、
     * 编号、引用、加粗与「请/现在」等短前缀，以及「派发：」「派发任务」
     * 写法；派发关键词仍须出现在行首附近，正文中间提到不算。
     */
    fun parseDispatch(text: String, members: List<GroupAgentProfile>): Result {
        val dispatchLines = text.lines().mapNotNull { line ->
            var stripped = line.trim()
            // 装饰可叠加（"- **派发**"）：反复剥行首标记直到稳定。
            while (true) {
                val next = stripped.replace(DISPATCH_PREFIX_REGEX, "").trim()
                if (next == stripped) break
                stripped = next
            }
            val keyword = DISPATCH_KEYWORD_REGEX.find(stripped) ?: return@mapNotNull null
            if (keyword.range.first > 0) return@mapNotNull null
            stripped.substring(keyword.range.last + 1)
                .trimStart(' ', '\t', ':', '：', '-', '—', '*', '_')
                .takeIf { it.isNotBlank() }
        }
        if (dispatchLines.isEmpty()) return Result(false, emptyList())
        return parse(dispatchLines.joinToString("\n"), members)
    }

    /** 行首装饰：引用/列表/编号/标题符号与加粗标记，可叠加。 */
    private val DISPATCH_PREFIX_REGEX =
        Regex("""^[\s>*#\-+•·]+|^(\d+|[一二三四五六七八九十]+)[.、)）]\s*|^\*\*|^__""")

    /** 派发关键词：可选短前缀 + 派发/DISPATCH + 可选「任务」。 */
    private val DISPATCH_KEYWORD_REGEX =
        Regex("""^(请|现在|接下来|下面)?\s*(派发|DISPATCH)(\s*任务)?""", RegexOption.IGNORE_CASE)
}
