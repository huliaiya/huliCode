package com.hulicode.feature.agent.presentation.run

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.checkpoint.CheckpointManager
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.id
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.LoopGuardRunOptions
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.prompt.SkillEvent
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.execution.domain.BackendExecutionContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Room 会话一轮开跑前的准备结果。 */
internal data class RoomTurnSetup(
    val session: ChatSession?,
    val turn: PreparedTurnContext,
    /** 首轮标题生成：等第一段可见内容到达后再启动，避免为空回复浪费一次调用。 */
    val pendingTitleRequest: (() -> Unit)?
)

/**
 * Room 会话一轮开跑前的准备：补齐会话默认模型、构建历史、落库用户消息、建检查点并组装工作流上下文。
 * 运行准入、状态切换与收尾仍由 [AgentRunManager] 掌握。
 */
@Singleton
class RoomTurnPreparer @Inject constructor(
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val checkpointManager: CheckpointManager,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val workflowRegistry: AgentWorkflowRegistry,
    private val turnContextFactory: TurnContextFactory
) {
    /** 会话未绑定模型时写入「新会话默认模型」；返回补齐前的会话快照供后续步骤使用。 */
    suspend fun bindDefaultModel(sessionId: String): ChatSession? {
        val currentSession = sessionUseCase.getSessionById(sessionId)
        if (currentSession != null && (currentSession.providerId.isNullOrBlank() || currentSession.model.isNullOrBlank())) {
            val (providerId, model) = turnContextFactory.effectiveRoomModel(currentSession)
            if (!providerId.isNullOrBlank() && !model.isNullOrBlank()) {
                sessionUseCase.updateProviderModel(sessionId, providerId, model)
            }
        }
        return currentSession
    }

    internal suspend fun prepare(
        scope: CoroutineScope,
        sessionId: String,
        runContext: RunContext,
        runId: String,
        currentSession: ChatSession?,
        request: String,
        modelRequest: String,
        currentFile: String?,
        selectedCode: String?,
        inputImages: List<AgentImage>,
        inputAttachments: List<AgentAttachment>,
        isAutoTrigger: Boolean,
        persistUserMessage: Boolean,
        skipTitleUpdate: Boolean,
        notificationSeqs: List<Long>,
        skillHash: String? = null,
        loopGuard: LoopGuardRunOptions = LoopGuardRunOptions.DEFAULT,
        excludeHistoryMessageIds: Set<String> = emptySet()
    ): RoomTurnSetup {
        val historyStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(
            TAG,
            "history.start",
            details = "operation=$historyStartedNs requestChars=${request.length} attachments=${inputAttachments.size}"
        )
        // 插话补发：消息已落库、本轮输入又携带原文，从历史排除防上下文重复出现两遍。
        val history = messagePersistenceUseCase.buildHistory(sessionId, SessionUseCase.PENDING_TOOL_MARKER)
            .filterNot { it.id in excludeHistoryMessageIds }
        FileLogger.memoryCheckpoint(
            TAG,
            "history.ready",
            elapsedMs = (System.nanoTime() - historyStartedNs) / 1_000_000,
            details = "operation=$historyStartedNs messages=${history.size}"
        )
        val isFirst = history.isEmpty()

        val userMsgId = UUID.randomUUID().toString()
        var pendingTitleRequest: (() -> Unit)? = null
        if (!persistUserMessage) {
            // 目标续跑等内部轮次：不落库、不建检查点。
        } else if (!isAutoTrigger) {
            if (notificationSeqs.isEmpty()) {
                messagePersistenceUseCase.persist(
                    sessionId, MessageRole.USER, request, id = userMsgId, attachments = inputAttachments,
                    toolName = skillHash?.let { SkillEvent.MARKER }, toolArgs = skillHash
                )
            } else {
                withContext(NonCancellable) {
                    messagePersistenceUseCase.persist(
                        sessionId, MessageRole.USER, request, id = userMsgId, attachments = inputAttachments
                    )
                    agentNotificationCenter.ack(sessionId, notificationSeqs)
                }
            }
            checkpointManager.createCheckpoint(sessionId, userMsgId, request)
            if (isFirst && !skipTitleUpdate) {
                sessionUseCase.updateTitle(sessionId, sessionUseCase.deriveTitle(request))
                pendingTitleRequest = {
                    // 游离 launch：首轮未出字就点停止时由运行 finally 启动，
                    // finally 的 runCatching 只罩 launch 调用、罩不住 launch 体，
                    // 标题生成/落库抛错此前直接闪退。
                    scope.launch(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
                      try {
                        workflowRegistry.resolve(currentSession?.workflowId)
                            .generateTitle(
                                turnContextFactory.forTitle(
                                    session = currentSession,
                                    sessionId = sessionId,
                                    workspacePath = runContext.workspacePath,
                                    persistence = turnContextFactory.roomPersistence(sessionId)
                                ),
                                request
                            )?.let {
                                sessionUseCase.updateTitle(sessionId, it)
                            }
                      } catch (e: CancellationException) {
                        throw e
                      } catch (e: Exception) {
                        FileLogger.w(TAG, "标题生成失败: sid=$sessionId", e)
                      }
                    }
                }
            }
        } else {
            messagePersistenceUseCase.persist(
                sessionId, MessageRole.USER, modelRequest, id = userMsgId, attachments = inputAttachments
            )
        }
        messagePersistenceUseCase.invalidateHistory(sessionId)
        sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())

        val session = sessionUseCase.getSessionById(sessionId)
        val turn = turnContextFactory.forRoomTurn(
            sessionId = sessionId,
            runId = runId,
            session = session,
            isSub = currentSession?.parentId != null,
            history = history,
            request = request,
            userMsgId = userMsgId,
            currentFile = currentFile,
            selectedCode = selectedCode,
            workspacePath = runContext.workspacePath,
            browserToken = runContext.browserToken,
            inputImages = inputImages,
            inputAttachments = inputAttachments,
            persistence = turnContextFactory.roomPersistence(sessionId),
            loopGuard = loopGuard
        )
        return RoomTurnSetup(
            session = session,
            turn = turn,
            pendingTitleRequest = pendingTitleRequest
        )
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "AgentRunManager"
    }
}
