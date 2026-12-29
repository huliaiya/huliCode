package com.hulicode.feature.groupchat.domain

import java.io.File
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
    /** 是否启用：关闭后不参与发言（仍保留在成员列表）。旧数据缺失时默认启用。 */
    val enabled: Boolean = true,
    /** 主动发言：自由模式下可主动补充观点；关闭时只在被点名/派发时发言。 */
    val proactive: Boolean = true,
    val speakFrequency: GroupSpeakFrequency = GroupSpeakFrequency.NORMAL,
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
    /** 群规：所有成员发言时遵守；旧数据缺失为空。 */
    val rules: String = "",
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

/**
 * 群聊头像路径 containment：头像只认 App 私有 group_chat 目录内的文件
 * （选图落点 filesDir/group_chat/avatars/）。state.json/消息 JSONL/
 * 备份还原/appControl 都能写 avatarImagePath，此前只 trim+限长，
 * 恶意备份可把路径指向目录外任意图片文件，GroupAvatar 直接解码显示
 * （路径逃逸）。canonical 解析后必须在 [groupChatDir] 之内（符号链接
 * 指向目录外同样拒绝）；不合规返回 null，显示回落 emoji/图标。
 */
fun sanitizeGroupAvatarPath(path: String?, groupChatDir: File): String? {
    val raw = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (raw.any { it.isISOControl() }) return null
    val base = runCatching { groupChatDir.canonicalFile }.getOrNull() ?: return null
    val target = runCatching { File(raw).canonicalFile }.getOrNull() ?: return null
    return target.path.takeIf { it.startsWith(base.path + File.separator) }
}

const val LOCAL_USER_SENDER_ID = "local-user"

@Serializable
enum class GroupSpeakFrequency { LOW, NORMAL, HIGH }

@Serializable
enum class GroupReplyMode {
    /** 指挥官统筹派发（默认，旧行为）。 */
    COMMANDER,
    /** 自由发言：被 @ 的成员先答，指挥官再汇总派发。 */
    FREE,
    /** 仅 @ 回复：没被 @ 的成员不发言。 */
    MENTION_ONLY
}

/** AI 群聊全局设置（设置 → AI 群聊）。旧数据缺失时用默认值，历史不丢。 */
@Serializable
data class GroupChatSettings(
    /** 群聊默认模型：所有智能体共用；单个智能体单独设了模型则覆盖。都为空跟随全局默认。 */
    val defaultProviderId: String? = null,
    val defaultModel: String? = null,
    val replyMode: GroupReplyMode = GroupReplyMode.COMMANDER,
    /** 指挥官最大协作轮次。 */
    val maxRounds: Int = 12,
    /** 同时发言上限（当前逐个发言，预留并钳制 1..8）。 */
    val maxConcurrent: Int = 1,
    /** 消息气泡显示头像与昵称。 */
    val showAvatarNickname: Boolean = true
) {
    fun normalized(): GroupChatSettings {
        val provider = defaultProviderId?.trim()?.takeIf { it.isNotEmpty() }
        val model = defaultModel?.trim()?.takeIf { it.isNotEmpty() }
        val paired = provider != null && model != null
        return copy(
        defaultProviderId = if (paired) provider else null,
        defaultModel = if (paired) model else null,
        maxRounds = maxRounds.coerceIn(1, 20),
        maxConcurrent = maxConcurrent.coerceIn(1, 8)
        )
    }
}

/** 智能体实际模型：单独设置优先，未单独设跟随群聊默认模型，再未设跟随全局默认（null）。 */
fun GroupAgentProfile.effectiveModel(settings: GroupChatSettings): GroupAgentProfile =
    if (!providerId.isNullOrBlank() && !model.isNullOrBlank()) this
    else copy(providerId = settings.defaultProviderId, model = settings.defaultModel)

@Serializable
data class GroupChatSnapshot(
    val agents: List<GroupAgentProfile> = emptyList(),
    val groups: List<GroupChat> = emptyList(),
    val messages: Map<String, List<GroupChatMessage>> = emptyMap(),
    val userProfile: GroupChatUserProfile = GroupChatUserProfile(),
    val settings: GroupChatSettings = GroupChatSettings()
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
