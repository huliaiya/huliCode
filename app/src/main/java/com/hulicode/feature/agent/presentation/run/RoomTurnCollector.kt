package com.hulicode.feature.agent.presentation.run

import android.content.Context
import com.hulicode.R
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.subagent.SubAgentEventType
import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.domain.model.COMPACTION_FAILURE_TOOL_NAME
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.presentation.RequestQueueState
import com.hulicode.feature.agent.presentation.RunningToolOutput
import kotlinx.coroutines.CancellationException

/**
 * Room 会话一轮运行的事件收集：把工作流事件翻译为运行态更新与消息落库（助手/工具行、token 计数）。
 *
 * 子代理完成/失败通知与后台完成提醒经构造时注入的回调发出；准入、取消与收尾由 [AgentRunManager] 掌握。
 */
internal class RoomTurnCollector(
    private val sessionId: String,
    private val isSubSession: Boolean,
    private val context: Context,
    private val stream: RunStreamState,
    private val tracker: TurnReasoningTracker,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val chatSessionRepository: ChatSessionRepository,
    private val startPendingTitle: () -> Unit,
    private val onSubAgentEvent: suspend (SubAgentEventType, String?, String?) -> Unit,
    private val onCompleted: suspend () -> Unit,
    private val onFailed: suspend (String) -> Unit = {}
) {
    /** 同一次运行内工具调用 id 可能重复（跨迭代或服务端缺 id 回退工具名），按出现顺序维护各自的落库行 id。 */
    private val activeToolMessageIds = mutableMapOf<String, ArrayDeque<String>>()

    /** 本轮是否收到 Failed 事件；收尾时据此决定不切到成功态。 */
    var failed = false
        private set

    /** 本轮是否有正文或工具产出；目标续跑据此判断是否空转。 */
    var turnHadActivity = false
        private set

    /** 本轮失败的错误文本与原因码（目标 Pro 模式判定可否重试用）。 */
    var failureText: String? = null
        private set
    var failureReasonCode: String? = null
        private set

    suspend fun onEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.RequestQueued -> stream.setRequestQueueState(sessionId, RequestQueueState(event.requestsAhead))
            AgentEvent.RequestStarted -> stream.setRequestQueueState(sessionId, null)
            is AgentEvent.AssistantDelta -> {
                startPendingTitle()
                if (tracker.onAssistantDelta(event)) turnHadActivity = true
            }
            is AgentEvent.ReasoningDelta -> tracker.onReasoningDelta(event)
            is AgentEvent.ToolCallPreparing -> tracker.onToolCallPreparing(event)
            is AgentEvent.Retrying -> tracker.onRetrying(event)
            is AgentEvent.KeySwitched -> tracker.onKeySwitched(event)
            is AgentEvent.CompactionStarted -> {
                tracker.onCompactionStarted()
                stream.onCompactionStarted(sessionId, event)
            }
            is AgentEvent.CompactionProgress -> stream.onCompactionProgress(sessionId, event)
            is AgentEvent.CompactionCompleted -> stream.onCompactionCompleted(sessionId, event.summary)
            is AgentEvent.CompactionCancelled -> stream.onCompactionCancelled(sessionId, event.elapsedMs)
            is AgentEvent.ReasoningLoopDetected -> stream.onReasoningLoopDetected(sessionId, event)
            AgentEvent.CompactionFinished -> stream.onCompactionFinished(sessionId)
            is AgentEvent.ContextUsage -> stream.onContextUsage(sessionId, event)
            is AgentEvent.CompactionFailed -> {
                stream.onCompactionFailed(sessionId, event.reason)
                messagePersistenceUseCase.persist(
                    sessionId,
                    MessageRole.TOOL,
                    event.reason,
                    toolName = COMPACTION_FAILURE_TOOL_NAME,
                    isError = true
                )
            }
            is AgentEvent.AssistantText -> onAssistantText(event)
            is AgentEvent.ToolCallStarted -> onToolCallStarted(event)
            is AgentEvent.ToolCallProgress -> {
                val msgId = activeToolMessageIds[event.id]?.firstOrNull() ?: "tool_${event.id}"
                stream.setRunningTool(
                    sessionId,
                    msgId,
                    RunningToolOutput(
                        msgId,
                        event.accumulated,
                        event.toolName,
                        stream.toolArgsFor(msgId) ?: ""
                    )
                )
            }
            is AgentEvent.ToolCallFinished -> onToolCallFinished(event)
            is AgentEvent.Failed -> {
                stream.setRequestQueueState(sessionId, null)
                failed = true
                stream.setCompacting(sessionId, false)
                val failureText = stream.describeFailure(event)
                this.failureText = failureText
                failureReasonCode = event.reasonCode
                stream.setState(sessionId, AgentUIState.Error(failureText))
                if (isSubSession) onSubAgentEvent(SubAgentEventType.FAILED, failureText, event.reasonCode)
                onFailed(failureText)
            }
            AgentEvent.Completed -> {
                stream.setRequestQueueState(sessionId, null)
                stream.setRetryState(sessionId, null)
                stream.setKeySwitchState(sessionId, null)
                stream.setCompacting(sessionId, false)
                if (!failed) {
                    if (isSubSession) onSubAgentEvent(SubAgentEventType.COMPLETED, null, null)
                    onCompleted()
                }
            }
            is AgentEvent.ModeChanged -> {
            }
            is AgentEvent.TransientInstruction -> {
                // 外部工作流或插件发来的临时指令不写入本地消息表。
            }
            is AgentEvent.WorkflowStateChanged -> {
                // workflowState 由当前 workflow 的 persistence sink 提交。
            }
        }
    }

    private suspend fun onAssistantText(event: AgentEvent.AssistantText) {
        // persisted 信号必须完成：落库抛错时此前信号永不完成，
        // 流水线白等超时、且助手行缺失让后续工具结果成孤儿。
        // 落库失败重试一次，仍失败也完成信号让整轮继续并记日志。
        try {
            onAssistantTextPersist(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.hulicode.core.util.FileLogger.w(
                "RoomTurnCollector", "助手消息落库失败，重试一次: ${e.message}"
            )
            runCatchingCancellable { onAssistantTextPersist(event) }
                .onFailure {
                    com.hulicode.core.util.FileLogger.e(
                        "RoomTurnCollector", "助手消息落库重试仍失败", it
                    )
                }
        } finally {
            event.persisted?.complete(Unit)
        }
    }

    private suspend fun onAssistantTextPersist(event: AgentEvent.AssistantText) {
        val settled = tracker.settleAssistant(event)
        messagePersistenceUseCase.persist(
            sessionId,
            MessageRole.ASSISTANT,
            settled.content,
            id = settled.messageId,
            toolCalls = event.toolCalls,
            reasoning = settled.reasoning,
            signature = event.signature.ifEmpty { null },
            thinkingBlocksJson = event.thinkingBlocksJson.ifEmpty { null },
            attachments = event.attachments,
            inputTokens = event.inputTokens,
            outputTokens = event.outputTokens,
            cachedInputTokens = event.cachedInputTokens,
            ttfbMillis = event.ttfbMillis,
            generationWindowMillis = event.generationWindowMillis
        )
        stream.markAssistantPersisted(sessionId, settled.messageId, settled.content, settled.reasoning.orEmpty())
        if (event.inputTokens > 0 || event.outputTokens > 0) {
            stream.emitLlmCall(sessionId, event.inputTokens, event.outputTokens, event.cachedInputTokens)
            runCatchingCancellable {
                chatSessionRepository.addTokenUsage(sessionId, event.inputTokens, event.outputTokens)
                if (event.inputTokens > 0) {
                    chatSessionRepository.updateLastInputTokens(sessionId, event.inputTokens)
                }
            }
        } else {
            stream.emitLlmCall(sessionId, 0, 0, 0)
        }
    }

    private suspend fun onToolCallStarted(event: AgentEvent.ToolCallStarted) {
        turnHadActivity = true
        val msgId = messagePersistenceUseCase.allocateToolMessageId(event.id).ifBlank { "tool_${event.id}" }
        activeToolMessageIds.getOrPut(event.id) { ArrayDeque() }.addLast(msgId)
        stream.setPreparingTool(sessionId, null)
        stream.rememberToolArgs(msgId, event.argsPreview)
        messagePersistenceUseCase.persist(
            sessionId,
            MessageRole.TOOL,
            "${SessionUseCase.PENDING_TOOL_MARKER} ${context.getString(R.string.agent_tool_executing, event.toolName)}",
            id = msgId,
            toolCallId = event.id,
            toolName = event.toolName,
            toolArgs = event.argsPreview,
            isError = false
        )
        stream.setRunningTool(
            sessionId,
            msgId,
            RunningToolOutput(msgId, "", event.toolName, event.argsPreview)
        )
    }

    private suspend fun onToolCallFinished(event: AgentEvent.ToolCallFinished) {
        try {
            onToolCallFinishedPersist(event)
        } finally {
            event.persisted?.complete(Unit)
        }
    }

    private suspend fun onToolCallFinishedPersist(event: AgentEvent.ToolCallFinished) {
        val active = activeToolMessageIds[event.id]
        val msgId = if (active != null && active.isNotEmpty()) {
            active.removeFirst().also { if (active.isEmpty()) activeToolMessageIds.remove(event.id) }
        } else {
            messagePersistenceUseCase.allocateToolMessageId(event.id).ifBlank { "tool_${event.id}" }
        }
        messagePersistenceUseCase.persist(
            sessionId,
            MessageRole.TOOL,
            event.result,
            id = msgId,
            toolCallId = event.id,
            toolName = event.toolName,
            toolArgs = event.argsPreview ?: stream.toolArgsFor(msgId),
            isError = event.isError,
            attachments = event.attachments
        )
        stream.forgetToolArgs(msgId)
        stream.removeRunningTool(sessionId, msgId)
    }
}
