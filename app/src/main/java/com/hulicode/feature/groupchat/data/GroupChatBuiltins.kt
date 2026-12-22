package com.hulicode.feature.groupchat.data

import android.content.Context
import com.hulicode.R
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupChat

/** 内置群聊智能体模板；用户可编辑它们的名字、头像、技能与设定。 */
object GroupChatBuiltins {
    const val COMMANDER_ID = "builtin:commander"
    const val REVIEWER_ID = "builtin:reviewer"
    const val ARCHITECT_ID = "builtin:architect"
    const val ENGINEER_ID = "builtin:engineer"
    const val TESTER_ID = "builtin:tester"
    const val RESEARCHER_ID = "builtin:researcher"
    const val WRITER_ID = "builtin:writer"

    /** 旧版内置智能体默认 emoji；升级后迁移为软件图标默认头像。 */
    internal val LEGACY_DEFAULT_AVATARS: Map<String, String> = mapOf(
        COMMANDER_ID to "🧭",
        REVIEWER_ID to "🔍",
        ARCHITECT_ID to "🏗️",
        ENGINEER_ID to "💻",
        TESTER_ID to "🧪",
        RESEARCHER_ID to "📚",
        WRITER_ID to "✍️"
    )

    fun seedAgents(context: Context): List<GroupAgentProfile> = listOf(
        GroupAgentProfile(
            id = COMMANDER_ID,
            name = context.getString(R.string.group_builtin_commander_name),
            avatar = "",
            colorArgb = 0xFF6366F1.toInt(),
            description = context.getString(R.string.group_builtin_commander_desc),
            systemPrompt = context.getString(R.string.group_builtin_commander_prompt),
            builtin = true
        ),
        GroupAgentProfile(
            id = REVIEWER_ID,
            name = context.getString(R.string.group_builtin_reviewer_name),
            avatar = "",
            colorArgb = 0xFFEF4444.toInt(),
            description = context.getString(R.string.group_builtin_reviewer_desc),
            systemPrompt = context.getString(R.string.group_builtin_reviewer_prompt),
            builtin = true
        ),
        GroupAgentProfile(
            id = ARCHITECT_ID,
            name = context.getString(R.string.group_builtin_architect_name),
            avatar = "",
            colorArgb = 0xFF8B5CF6.toInt(),
            description = context.getString(R.string.group_builtin_architect_desc),
            systemPrompt = context.getString(R.string.group_builtin_architect_prompt),
            builtin = true
        ),
        GroupAgentProfile(
            id = ENGINEER_ID,
            name = context.getString(R.string.group_builtin_engineer_name),
            avatar = "",
            colorArgb = 0xFF3B82F6.toInt(),
            description = context.getString(R.string.group_builtin_engineer_desc),
            systemPrompt = context.getString(R.string.group_builtin_engineer_prompt),
            builtin = true
        ),
        GroupAgentProfile(
            id = TESTER_ID,
            name = context.getString(R.string.group_builtin_tester_name),
            avatar = "",
            colorArgb = 0xFF10B981.toInt(),
            description = context.getString(R.string.group_builtin_tester_desc),
            systemPrompt = context.getString(R.string.group_builtin_tester_prompt),
            builtin = true
        ),
        GroupAgentProfile(
            id = RESEARCHER_ID,
            name = context.getString(R.string.group_builtin_researcher_name),
            avatar = "",
            colorArgb = 0xFFF59E0B.toInt(),
            description = context.getString(R.string.group_builtin_researcher_desc),
            systemPrompt = context.getString(R.string.group_builtin_researcher_prompt),
            builtin = true
        ),
        GroupAgentProfile(
            id = WRITER_ID,
            name = context.getString(R.string.group_builtin_writer_name),
            avatar = "",
            colorArgb = 0xFFEC4899.toInt(),
            description = context.getString(R.string.group_builtin_writer_desc),
            systemPrompt = context.getString(R.string.group_builtin_writer_prompt),
            builtin = true
        )
    )

    fun defaultGroup(context: Context, now: Long = System.currentTimeMillis()): GroupChat = GroupChat(
        id = "default",
        name = context.getString(R.string.group_chat_default_group_name),
        avatar = "",
        colorArgb = 0xFF6366F1.toInt(),
        commanderId = COMMANDER_ID,
        memberIds = listOf(COMMANDER_ID, REVIEWER_ID, ENGINEER_ID, RESEARCHER_ID),
        createdAt = now,
        updatedAt = now
    )
}
