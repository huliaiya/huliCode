package com.hulicode.feature.groupchat.domain

/** 解析群聊文本里的 @全体 / @成员名；成员名按长度从长到短匹配，避免前缀互相误伤。 */
object GroupChatMentions {
    data class Result(
        val all: Boolean,
        val memberIds: List<String>
    )

    fun parse(text: String, members: List<GroupAgentProfile>): Result {
        val lower = text.lowercase()
        val all = lower.contains("@all") ||
            lower.contains("@everyone") ||
            text.contains("@全体") ||
            text.contains("@所有人")

        var remaining = text
        val matched = mutableListOf<String>()
        members.sortedByDescending { it.name.length }.forEach { member ->
            val name = member.name.trim()
            if (name.isEmpty()) return@forEach
            val token = "@$name"
            if (remaining.contains(token, ignoreCase = true)) {
                matched += member.id
                remaining = remaining.replace(token, " ", ignoreCase = true)
            }
        }
        return Result(all = all, memberIds = matched.distinct())
    }
}
