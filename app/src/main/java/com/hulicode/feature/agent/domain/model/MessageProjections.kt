package com.hulicode.feature.agent.domain.model

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * 聊天页分页查询的列投影：只含 UI 渲染用到的列。回放专用的 toolCallsJson / signature /
 * thinkingBlocksJson 单条可达 100KB，长会话整页加载时不应随每条消息读进内存。
 */
data class AgentMessageUiRow(
    val id: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val isError: Boolean = false,
    val reasoning: String? = null,
    val attachmentsJson: String? = null,
    /** 分页查询因 attachmentsJson 超限未返回附件元数据（见 DAO）。 */
    val attachmentsTruncated: Boolean = false,
    val isCompactionMarker: Boolean = false,
    val isContextSummary: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    val ttfbMillis: Int? = null,
    val generationWindowMillis: Int? = null
) {
    fun toUIMessage(): AgentUIMessage {
        val roleEnum = parseMessageRole(role)
        val decodedAttachments = decodeAttachments(attachmentsJson)
        return AgentUIMessage(
            id = id,
            role = roleEnum,
            content = content,
            timestamp = timestamp,
            toolName = toolName,
            toolArgs = toolArgs,
            isError = isError,
            reasoning = reasoning,
            attachments = decodedAttachments.first,
            attachmentsTruncated = attachmentsTruncated || decodedAttachments.second,
            isCompactionMarker = isCompactionMarker,
            isContextSummary = isContextSummary,
            isCompactionFailure = roleEnum == MessageRole.TOOL && toolName == COMPACTION_FAILURE_TOOL_NAME,
            isBackgroundNotification = roleEnum == MessageRole.USER &&
                content.startsWith(BACKGROUND_NOTIFICATION_PREFIX),
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens,
            ttfbMillis = ttfbMillis,
            generationWindowMillis = generationWindowMillis
        )
    }

    /** 返回附件列表与「元数据损坏/被截断」标记：解码失败不静默当无附件。 */
    private fun decodeAttachments(value: String?): Pair<List<AgentAttachment>, Boolean> {
        if (value.isNullOrBlank()) return emptyList<AgentAttachment>() to false
        val decoded = runCatching {
            json.decodeFromString<List<AgentAttachment>>(value)
        }.getOrNull()
        return if (decoded != null) decoded to false else emptyList<AgentAttachment>() to true
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** 跨会话聊天记录搜索的命中投影。 */
data class ChatSearchMatch(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val workspacePath: String = ""
)

/** 带工作区身份的作用域搜索结果（侧边栏切区用）。 */
data class ScopedChatSearchMatch(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val workspacePath: String,
    val backendInstanceId: String?,
    val workspaceId: String?
)

/** 导航条用的用户消息定位信息（id + timestamp + 正文开头）。 */
data class UserMessageAnchor(
    val id: String,
    val timestamp: Long,
    val content: String
)

/** 单个会话的消息占用估算（[com.hulicode.feature.agent.domain.repository.MessageRepository.sessionStorageUsage] 的投影）。 */
data class SessionStorageUsage(
    val sessionId: String,
    val title: String?,
    val messageCount: Int,
    val bytes: Long
)

/** 单个会话的消息条数投影（会话管理页按会话显示消息数）。 */
data class SessionMessageCount(
    val sessionId: String,
    val messageCount: Int
)
