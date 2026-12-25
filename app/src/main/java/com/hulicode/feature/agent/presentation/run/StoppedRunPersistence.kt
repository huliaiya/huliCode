package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.presentation.RunningToolOutput
import com.hulicode.feature.agent.presentation.StreamingAssistantMessage
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 用户中断一轮运行时的落库收尾：把执行中的工具占位、未定稿的助手内容与挂起的工具授权写成「已停止」，
 * 避免悬挂的 spinner 与孤儿记录。中断后的队列接续由 [AgentRunManager] 负责。
 */
@Singleton
class StoppedRunPersistence @Inject constructor(
    private val messagePersistenceUseCase: MessagePersistenceUseCase
) {
    /** [toolArgs] 为该工具输出里没有参数时的回填值。 */
    suspend fun persistInterruptedTool(
        sessionId: String,
        running: RunningToolOutput,
        stoppedText: String,
        toolArgs: String?
    ) {
        val partial = running.text.trimEnd()
        val content = if (partial.isNotEmpty()) "$partial\n\n$stoppedText" else stoppedText
        messagePersistenceUseCase.persist(
            sessionId = sessionId,
            role = MessageRole.TOOL,
            content = content,
            id = running.messageId,
            // 重复 callId 的消息行 id 会带序号后缀，优先从占位行反查真实 toolCallId；旧行回退原格式。
            toolCallId = messagePersistenceUseCase.toolCallIdForMessage(running.messageId)
                ?: running.messageId.removePrefix("tool_"),
            toolName = running.toolName.ifBlank { null },
            toolArgs = running.toolArgs.ifBlank { toolArgs },
            isError = true
        )
    }

    suspend fun persistStoppedAssistant(sessionId: String, stopped: StreamingAssistantMessage) {
        messagePersistenceUseCase.persist(
            sessionId = sessionId,
            role = MessageRole.ASSISTANT,
            content = stopped.content,
            id = stopped.messageId,
            reasoning = stopped.reasoning.ifEmpty { null }
        )
    }

    suspend fun persistInterruptedPermission(
        sessionId: String,
        permission: PendingToolPermission,
        stoppedText: String
    ) {
        val msgId = messagePersistenceUseCase.allocateToolMessageId(permission.id)
            .ifBlank { "tool_${permission.id}" }
        messagePersistenceUseCase.persist(
            sessionId = sessionId,
            role = MessageRole.TOOL,
            content = stoppedText,
            id = msgId,
            toolCallId = permission.id,
            toolName = permission.toolName,
            isError = true
        )
    }
}
