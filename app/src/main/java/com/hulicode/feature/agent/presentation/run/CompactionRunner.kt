package com.hulicode.feature.agent.presentation.run

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.hulicode.feature.agent.domain.model.COMPACTION_FAILURE_TOOL_NAME
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.execution.domain.BackendExecutionContext
import kotlinx.coroutines.CancellationException

/**
 * /compress：手动压缩当前会话上下文。压缩失败原因与「无需压缩」的提示都落为会话消息；
 * 命令占用、取消与队列接续由 [AgentRunManager] 掌握。
 */
internal class CompactionRunner(
    private val context: Context,
    private val workflowRegistry: AgentWorkflowRegistry,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val turnContextFactory: TurnContextFactory,
    private val stream: RunStreamState
) {
    suspend fun run(sessionId: String) {
        stream.clearStreamingAssistant(sessionId)
        stream.setCompacting(sessionId, true)
        var failed = false
        try {
            val session = sessionUseCase.getSessionById(sessionId)
            val workspacePath = BackendExecutionContext.binding()?.workspace?.path ?: session?.workspacePath.orEmpty()
            val compactionContext = turnContextFactory.forCompaction(
                session = session,
                sessionId = sessionId,
                workspacePath = workspacePath,
                persistence = turnContextFactory.roomPersistence(sessionId)
            )
            val changed = workflowRegistry.resolve(session?.workflowId).compactSession(compactionContext) { event ->
                when (event) {
                    is AgentEvent.CompactionStarted -> stream.onCompactionStarted(sessionId, event)
                    is AgentEvent.CompactionProgress -> stream.onCompactionProgress(sessionId, event)
                    is AgentEvent.CompactionCompleted -> stream.onCompactionCompleted(sessionId, event.summary)
                    is AgentEvent.CompactionCancelled -> stream.onCompactionCancelled(sessionId, event.elapsedMs)
                    AgentEvent.CompactionFinished -> {
                        stream.onCompactionFinished(sessionId)
                        if (!failed) stream.clearUsage(sessionId)
                    }
                    is AgentEvent.CompactionFailed -> {
                        failed = true
                        stream.onCompactionFailed(sessionId, event.reason)
                        // 落库再抛错会逃逸到只认取消的压缩 job 闪退，隔离之。
                        runCatching {
                        messagePersistenceUseCase.persist(
                            sessionId = sessionId,
                            role = MessageRole.TOOL,
                            content = event.reason,
                            toolName = COMPACTION_FAILURE_TOOL_NAME,
                            isError = true
                        )
                        }.onFailure {
                            if (it is CancellationException) throw it
                            FileLogger.w(TAG, "压缩失败提示落库失败: session=$sessionId", it)
                        }
                    }
                    else -> {}
                }
            }
            if (!failed && !changed) {
                messagePersistenceUseCase.persist(
                    sessionId = sessionId,
                    role = MessageRole.ASSISTANT,
                    content = context.getString(R.string.agent_context_no_compaction)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "手动压缩失败: session=$sessionId", e)
            // catch 体内落库未隔离时二次抛错直接逃逸 launch 闪退。
            runCatching {
                messagePersistenceUseCase.persist(
                    sessionId = sessionId,
                    role = MessageRole.ASSISTANT,
                    content = context.getString(R.string.agent_compaction_failed, e.message)
                )
            }.onFailure {
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "压缩失败提示落库失败: session=$sessionId", it)
            }
        } finally {
            runCatching { stream.setCompacting(sessionId, false) }
                .onFailure { FileLogger.w(TAG, "压缩状态重置失败: session=$sessionId", it) }
        }
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "AgentRunManager"
    }
}
