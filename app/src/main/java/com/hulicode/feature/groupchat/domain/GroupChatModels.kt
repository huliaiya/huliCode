package com.hulicode.feature.groupchat.domain

import kotlinx.serialization.Serializable

/** 群聊里的一个智能体角色：头像、名字、职责与技能都可以单独配置。 */
@Serializable
data class GroupAgentProfile(
    val id: String,
    val name: String,
    /** 默认留空，显示软件图标头像；用户可改为 emoji 或上传图片。 */
    val avatar: String = "",
    /** 自定义头像图片的本地绝对路径；为空时显示 [avatar] emoji。 */
    val avatarImagePath: String? = null,
    val colorArgb: Int = DefaultAgentColor,
    val description: String = "",
    val systemPrompt: String = "",
    /** 绑定的提供商与模型；两者都为空时跟随全局默认模型。 */
    val providerId: String? = null,
    val model: String? = null,
    val skills: List<String> = emptyList(),
    val builtin: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

/** 群文件：保存到 App 配置目录，群内所有智能体可按 [containerPath] 只读访问。 */
@Serializable
data class GroupChatFile(
    val id: String,
    val name: String,
    val path: String,
    val containerPath: String = "",
    val size: Long = 0L,
    val mimeType: String = "",
    val uploadedBy: String = "",
    val uploadedAt: Long = 0L
)

/** 一个 AI 群聊：成员列表 + 指挥官 + 群公告 + 群文件；消息按 groupId 单独保存。 */
@Serializable
data class GroupChat(
    val id: String,
    val name: String,
    /** 默认留空，显示软件图标头像；用户可改为 emoji 或上传图片。 */
    val avatar: String = "",
    /** 自定义群头像图片的本地绝对路径；为空时显示 [avatar] emoji。 */
    val avatarImagePath: String? = null,
    val colorArgb: Int = DefaultGroupColor,
    val commanderId: String = "",
    val memberIds: List<String> = emptyList(),
    val announcement: String = "",
    val announcementUpdatedAt: Long = 0L,
    val files: List<GroupChatFile> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

@Serializable
enum class GroupMessageRole { USER, AGENT, SYSTEM }

/** 一条群聊消息，发送者信息做快照，智能体后续改名/换头像不影响历史消息。 */
@Serializable
data class GroupChatMessage(
    val id: String,
    val groupId: String,
    val role: GroupMessageRole,
    val senderId: String? = null,
    val senderName: String = "",
    val senderAvatar: String = "",
    val senderAvatarImagePath: String? = null,
    val senderColorArgb: Int = DefaultAgentColor,
    val content: String,
    val reasoning: String? = null,
    val timestamp: Long = 0L,
    val mentions: List<String> = emptyList()
)

/** 本地用户在群聊里的展示资料；名字留空时使用本地化默认「我 / Me」。 */
@Serializable
data class GroupChatUserProfile(
    val name: String = "",
    val avatar: String = "🙂",
    val avatarImagePath: String? = null,
    val colorArgb: Int = DefaultUserColor
)

const val LOCAL_USER_SENDER_ID = "local-user"

@Serializable
data class GroupChatSnapshot(
    val agents: List<GroupAgentProfile> = emptyList(),
    val groups: List<GroupChat> = emptyList(),
    val messages: Map<String, List<GroupChatMessage>> = emptyMap(),
    val userProfile: GroupChatUserProfile = GroupChatUserProfile()
)

val DefaultAgentColor: Int = 0xFF3B82F6.toInt()
val DefaultGroupColor: Int = 0xFF6366F1.toInt()
val DefaultUserColor: Int = 0xFF0EA5E9.toInt()

/** 新建智能体时可选的配色。 */
val GroupAgentPalette: List<Int> = listOf(
    0xFF3B82F6.toInt(),
    0xFF8B5CF6.toInt(),
    0xFF10B981.toInt(),
    0xFFF59E0B.toInt(),
    0xFFEF4444.toInt(),
    0xFFEC4899.toInt(),
    0xFF06B6D4.toInt(),
    0xFF64748B.toInt()
)
