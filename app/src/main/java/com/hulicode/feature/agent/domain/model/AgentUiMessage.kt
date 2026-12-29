package com.hulicode.feature.agent.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Immutable
data class AgentUIMessage(
    val id: String,
    val role: MessageRole,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val attachments: List<AgentAttachment> = emptyList(),
    // 分页加载时附件元数据超限/损坏未完整返回：UI 明示，不静默消失。
    val attachmentsTruncated: Boolean = false,
    // 仅 TOOL 消息：渲染用，不参与上下文回放。
    val toolName: String? = null,
    // 仅 TOOL 消息：本次调用传入的参数（JSON 文本），渲染「执行的指令」用。
    val toolArgs: String? = null,
    val isError: Boolean = false,
    // 仅 ASSISTANT 消息：本轮模型的思考过程，渲染为可折叠「思考过程」气泡；无则为 null。
    val reasoning: String? = null,
    // 上下文压缩内部锚点：不显示用户气泡，渲染为压缩分隔线。
    val isCompactionMarker: Boolean = false,
    // 上下文压缩生成的摘要消息：渲染为可展开的压缩摘要卡片，颜色与工具调用区分。
    val isContextSummary: Boolean = false,
    // 上下文压缩失败记录（TOOL 消息）：渲染为可展开的失败卡片，展示失败原因。
    val isCompactionFailure: Boolean = false,
    // 后台任务完成通知：参与模型上下文但不显示为普通用户气泡，渲染为轻量提示条。
    val isBackgroundNotification: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    // 仅 ASSISTANT 消息：本次调用输入中命中服务端缓存的 token 数，气泡下方据此算缓存命中率。
    val cachedInputTokens: Int = 0,
    val ttfbMillis: Int? = null,
    val generationWindowMillis: Int? = null
) {
    /** AI 新建仓库后自动绑定到会话的轻提示行，不进入模型上下文。 */
    val isRepoBoundHint: Boolean
        get() = role == MessageRole.TOOL && toolName == REPO_BOUND_TOOL_NAME
}

@Immutable
@Serializable
data class AgentAttachment(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isImage: Boolean,
    /** 外部会话历史附件：来源键、会话、消息与附件身份；仅用于按用户点击回读，不含路径。 */
    val externalSourceKey: String? = null,
    val externalPluginId: String? = null,
    val externalSessionId: String? = null,
    val externalMessageId: String? = null,
    val externalAttachmentId: String? = null,
    /** 加载该历史卡片时的外部会话选择令牌；会话切换/来源更新后旧卡片失效。 */
    val externalSelectionToken: String? = null
) {
    val hasExternalSource: Boolean
        get() = !externalSourceKey.isNullOrBlank() &&
            !externalPluginId.isNullOrBlank() &&
            !externalSessionId.isNullOrBlank() &&
            !externalMessageId.isNullOrBlank() &&
            !externalAttachmentId.isNullOrBlank() &&
            !externalSelectionToken.isNullOrBlank()
}

enum class MessageRole {
    USER, ASSISTANT, TOOL
}

/**
 * 解析落库/备份的 role 字符串。未知值（未来版本新角色、备份损坏/被篡改）
 * 兜底 TOOL 而非 USER：TOOL 无配对 toolCallId 时回放自动丢弃、不进模型
 * 上下文；兜底 USER 会让未知内容冒充用户指令进上下文并显示为用户气泡。
 */
fun parseMessageRole(raw: String): MessageRole =
    MessageRole.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: MessageRole.TOOL

/**
 * 后台任务完成通知的固定前缀。既是
 * [com.hulicode.feature.agent.domain.notification.AgentNotificationFormatter] 生成通知消息时的起首文本，
 * 也是 UI 层识别此类消息（不渲染为普通用户气泡）的依据。改这里需同步两边。
 */
const val BACKGROUND_NOTIFICATION_PREFIX = "[系统通知 - 非用户输入]"

/**
 * 上下文压缩失败记录的 TOOL 消息 toolName。既是落库时的标记，也是 UI 识别失败卡片的依据；
 * 该消息无配对 toolCallId，[com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase.buildHistory] 回放时会自动丢弃，不进入模型上下文。
 */
const val COMPACTION_FAILURE_TOOL_NAME = "上下文压缩"

/** 会话仓库自动绑定后的轻提示 TOOL 消息 toolName；无配对 toolCallId，回放时被自动丢弃，不进模型上下文。 */
const val REPO_BOUND_TOOL_NAME = "仓库绑定"
