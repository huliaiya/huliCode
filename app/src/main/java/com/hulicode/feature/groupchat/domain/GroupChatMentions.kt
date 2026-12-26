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
        members.sortedByDescending { it.name.trim().length }.forEach { member ->
            val name = member.name.trim()
            if (name.isEmpty() || name in listOf("全体", "所有人", "all", "everyone")) return@forEach
            val token = "@$name"
            var from = 0
            while (true) {
                val idx = normalized.indexOf(token, from, ignoreCase = true)
                if (idx < 0) break
                val range = idx until idx + token.length
                if (boundaryBefore(normalized, idx) && boundaryAfter(normalized, idx + token.length) &&
                    claimed.none { it.first <= range.last && range.first <= it.last }
                ) {
                    hits += idx to member.id
                    claimed += range
                    break
                }
                from = idx + 1
            }
        }
        return Result(all = all, memberIds = hits.sortedBy { it.first }.map { it.second }.distinct())
    }

    /** 指挥官派发只认结构化行「派发 @成员名：任务」，正文里提到 @ 不触发派发，避免自循环。 */
    fun parseDispatch(text: String, members: List<GroupAgentProfile>): Result {
        val dispatchLines = text.lines().filter { line ->
            val t = line.trim()
            t.startsWith("派发") || t.startsWith("DISPATCH", ignoreCase = true)
        }
        if (dispatchLines.isEmpty()) return Result(false, emptyList())
        return parse(dispatchLines.joinToString("\n"), members)
    }
}
