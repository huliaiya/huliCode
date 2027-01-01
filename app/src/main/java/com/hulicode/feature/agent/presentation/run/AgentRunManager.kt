package com.hulicode.feature.agent.presentation.run

import android.content.Context
import android.widget.Toast
import com.hulicode.R
import com.hulicode.core.util.AppCoroutineExceptionHandler
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.toUserMessage
import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.feature.agent.domain.command.SlashCommandContext
import com.hulicode.feature.agent.domain.command.SlashCommandRegistry
import com.hulicode.feature.agent.domain.command.SlashCommandRegistry.ResolvedCommand
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.hulicode.feature.agent.domain.notification.AgentNotificationKind
import com.hulicode.feature.agent.domain.notification.AgentInterjection
import com.hulicode.feature.agent.domain.notification.InterjectionQueue
import com.hulicode.feature.agent.domain.notification.NotificationOutcome
import com.hulicode.feature.agent.domain.notification.PendingNotification
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.repository.TodoRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.prompt.SessionSkills
import com.hulicode.feature.agent.domain.run.RunKeepalive
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.run.runCollectorLoop
import com.hulicode.feature.agent.domain.session.AgentChatRequest
import com.hulicode.feature.agent.domain.session.AgentChatRequestBus
import com.hulicode.feature.agent.domain.session.AgentRunStateStore
import com.hulicode.feature.agent.domain.session.ChatObservationEvents
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.subagent.SubAgentEvent
import com.hulicode.feature.agent.domain.subagent.SubAgentEventBus
import com.hulicode.feature.agent.domain.subagent.SubAgentEventType
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.hulicode.feature.agent.domain.workflow.ContextUsageEstimate
import com.hulicode.feature.agent.domain.workflow.SessionRef
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.presentation.QueuedRequest
import com.hulicode.feature.agent.domain.model.LoopGuardRunOptions
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty
import com.hulicode.feature.agent.domain.workflow.loop.LoopRetryPolicy
import com.hulicode.feature.agent.presentation.SubAgentCardState
import com.hulicode.feature.agent.presentation.SubAgentCardStatus
import com.hulicode.feature.agent.presentation.WorkflowStatus
import com.hulicode.feature.execution.domain.BackendExecutionContext
import com.hulicode.feature.execution.domain.TabFinishedEvent
import com.hulicode.feature.execution.domain.TerminalSessionProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

sealed interface RewindContextUsage {
    class Calculating : RewindContextUsage
    data class Ready(
        val estimate: ContextUsageEstimate,
        val workspaceRef: WorkspaceRef?,
        val workspacePath: String
    ) : RewindContextUsage
}

/**
 * 进程级 AI 执行器：承载 agent 运行态与执行协程，不随 Activity 重建销毁。
 *
 * 本类只做编排——准入与 job 登记、请求队列消费、停止与回滚的生命周期、斜杠命令路由与各类接续；
 * 运行态展示由 [RunStreamState] 持有，通知由 [RunNotifier] 发出，一轮内部的事件翻译与落库交给
 * [RoomTurnCollector] / [ExternalTurnCollector]。
 *
 * 聊天页在 Activity 重建后通过 ViewModel 重新订阅这里的 StateFlow，接上进行中的流式输出与工具进度；
 * 进程被杀时运行态随之丢失（不在本类处理）。
 */
@Singleton
class AgentRunManager @Inject constructor(
    private val workflowRegistry: AgentWorkflowRegistry,
    private val messageRepository: MessageRepository,
    private val chatSessionRepository: ChatSessionRepository,
    private val todoRepository: TodoRepository,
    private val toolPermissionManager: ToolPermissionManager,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val slashCommandRegistry: SlashCommandRegistry,
    private val agentChatRequestBus: AgentChatRequestBus,
    private val agentRunStateStore: AgentRunStateStore,
    private val terminalSessionProvider: TerminalSessionProvider,
    private val generalSettingsRepository: AgentRuntimeSettings,
    private val subAgentEventBus: SubAgentEventBus,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val interjectionQueue: InterjectionQueue,
    private val observationEvents: ChatObservationEvents,
    private val runNotifier: RunNotifier,
    private val runKeepalive: RunKeepalive,
    private val runContextResolver: RunContextResolver,
    private val turnContextFactory: TurnContextFactory,
    private val llmCallUsageStore: LlmCallUsageStore,
    private val roomTurnPreparer: RoomTurnPreparer,
    private val stoppedRunPersistence: StoppedRunPersistence,
    @ApplicationContext private val context: Context
) {

    // SupervisorJob 只防连带取消、不吞异常：游离 launch（标题/通知/子代理通知等）
    // 任一抛错都会变未捕获异常闪退。处理器作安全网记日志；各 launch 仍逐个隔离，
    // 不能只靠这里，否则状态会不一致。
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler("运行器游离协程")
    )

    private val sessionJobs = ConcurrentHashMap<String, Job>()
    private val externalSessionIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val commandJobs = ConcurrentHashMap<String, Job>()
    private val localJobs = mutableMapOf<String, MutableSet<Job>>()

    /**
     * 停止结算的代次令牌（按会话）：点停止认领时同步登记、结算结束按身份移除。
     * 结算落库期间会话算忙（见 [isSessionBusy]），否则主 job 先退出、接续立刻
     * 拉起新一轮，结算的迟到落库/状态写入会与新一轮并发互相覆盖；令牌同时是
     * 代次校验——令牌已被移除/替换说明会话已被清/删/新一轮接管，结算的流式
     * 状态写入必须跳过，不能落到新一轮头上。
     */
    private val settlementTokens = ConcurrentHashMap<String, Any>()

    /** 插话投递串行锁（按会话）：先落库后入队时保住多条插话的先后序。 */
    private val interjectionDeliveryLocks = ConcurrentHashMap<String, Mutex>()
    private val rewindingSessions = MutableStateFlow<Set<String>>(emptySet())

    /**
     * 已点「停止」但 job 尚未真正退出的会话。
     *
     * 用户停止时 UI 立刻切到 Idle（见 [stopAgentSession]），准入判定却不能跟着立刻放行——
     * 旧 job 的 finally 还在落库，放行新 run 会重现「同会话并发多个 run」（issue #81）。
     * 这段真空期里进来的请求照常入队，但由 [processNextInQueue] 在旧 job 结束时立刻消费，
     * 队列面板据此展示「正在停止上一轮」而不是常规排队，避免用户误以为消息被丢弃。
     */
    private val _cancellingSessions = MutableStateFlow<Set<String>>(emptySet())
    val cancellingSessions: StateFlow<Set<String>> = _cancellingSessions.asStateFlow()

    private val requestQueue = RequestQueue()

    /** 忙时请求的手动压缩：当前占用结束后执行，不静默丢弃。 */
    private val pendingCompactionSessions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 最近一次用户请求的参数，供防循环打断后的重试复用（不重复落库用户消息）。 */
    private data class LastTurnRequest(
        val request: String,
        val modelRequest: String,
        val currentFile: String?,
        val selectedCode: String?,
        val projectRoot: String,
        val inputImages: List<AgentImage>,
        val inputAttachments: List<AgentAttachment>
    )

    private val lastTurnRequests = ConcurrentHashMap<String, LastTurnRequest>()

    /** 各会话最近一次点「停止」的时刻：停止前插入的消息不复活已停运行，停止后新发的照常启动。 */
    private val stoppedAtMs = ConcurrentHashMap<String, Long>()

    /** 主动取消（停止全部/删会话/清运行态）的会话：取消收尾不发「后台中断」通知。 */
    private val intentionalCancelSessions = ConcurrentHashMap.newKeySet<String>()

    /** 各会话的待执行请求；准入与消费时机见 [processNextInQueue]。 */
    val queuedRequests: StateFlow<Map<String, List<QueuedRequest>>> = requestQueue.requests

    private val stream = RunStreamState(context, agentRunStateStore)

    val agentStates: StateFlow<Map<String, AgentUIState>> = stream.agentStates

    val completedSessions: StateFlow<Set<String>> = stream.completedSessions

    val runningTools = stream.runningTools

    val preparingTools = stream.preparingTools

    val compactingSessions = stream.compactingSessions

    val compactionStates = stream.compactionStates

    val loopInterruptions = stream.loopInterruptions

    val contextUsages = stream.contextUsages

    private val _rewindContextUsages = MutableStateFlow<Map<String, RewindContextUsage>>(emptyMap())
    val rewindContextUsages: StateFlow<Map<String, RewindContextUsage>> = _rewindContextUsages.asStateFlow()

    val llmCallEvents = stream.llmCallEvents

    val reasoningDurationEvents = stream.reasoningDurationEvents

    val streamingAssistants = stream.streamingAssistants

    fun acknowledgeRenderedAssistant(sessionId: String, messageId: String) {
        stream.acknowledgeRenderedAssistant(sessionId, messageId)
    }

    fun setSelectedLocalSession(ownerToken: Any, sessionId: String?) {
        stream.setSelectedLocalSession(ownerToken, sessionId)
    }

    val retryStates = stream.retryStates

    val requestQueueStates = stream.requestQueueStates

    val keySwitchStates = stream.keySwitchStates

    private val _runningCommandSessions = MutableStateFlow<Set<String>>(emptySet())
    val runningCommandSessions: StateFlow<Set<String>> = _runningCommandSessions.asStateFlow()

    /** UI 请求（切换会话/写草稿/删除会话）：运行器不持有 UI 状态，转发给聊天页处理。 */
    private val _uiRequests = MutableSharedFlow<AgentChatRequest>(extraBufferCapacity = 32)
    val uiRequests: SharedFlow<AgentChatRequest> = _uiRequests.asSharedFlow()

    // 准入和登记共用 sessionJobs 锁，回滚持有占用直到旧任务退出并提交截断。
    private fun isSessionBusy(sessionId: String): Boolean =
        sessionJobs[sessionId]?.isCompleted == false || sessionId in _runningCommandSessions.value ||
            sessionId in rewindingSessions.value || settlementTokens.containsKey(sessionId)

    private fun trackLocalJob(sessionId: String, job: Job) {
        localJobs.getOrPut(sessionId) { mutableSetOf() }.add(job)
        job.invokeOnCompletion {
            synchronized(sessionJobs) {
                localJobs[sessionId]?.let { jobs ->
                    jobs.remove(job)
                    if (jobs.isEmpty()) localJobs.remove(sessionId)
                }
            }
        }
    }

    private val chatRequestConsumerId = UUID.randomUUID().toString()

    private val goalCoordinator = GoalCoordinator(
        context = context,
        scope = scope,
        sessionUseCase = sessionUseCase,
        messagePersistenceUseCase = messagePersistenceUseCase,
        generalSettingsRepository = generalSettingsRepository,
        observationEvents = observationEvents,
        resolveRunContext = ::resolveGoalRunContext,
        rejectRun = ::rejectRun,
        enqueueGoalTurn = ::enqueueGoalTurn,
        hasQueuedRequests = { sessionId -> requestQueue.head(sessionId) != null },
        holdKeepalive = { runKeepalive.acquire() },
        releaseKeepalive = { runKeepalive.release() }
    )

    private val subAgentEventCoordinator = SubAgentEventCoordinator(
        scope = scope,
        sessionUseCase = sessionUseCase,
        subAgentEventBus = subAgentEventBus,
        agentRunStateStore = agentRunStateStore,
        messageRepository = messageRepository,
        context = context,
        startRun = ::startSubAgentRun,
        deliverEvent = ::deliverSystemEvent,
        isSessionActive = ::isSessionRunning
    )
    val subAgentCards: StateFlow<Map<String, SubAgentCardState>> get() = subAgentEventCoordinator.subAgentCards

    private val compactionRunner = CompactionRunner(
        context = context,
        workflowRegistry = workflowRegistry,
        sessionUseCase = sessionUseCase,
        messagePersistenceUseCase = messagePersistenceUseCase,
        turnContextFactory = turnContextFactory,
        stream = stream
    )

    @Volatile
    private var started = false

    fun started(sessionId: String) = agentRunStateStore.started(sessionId)

    /**
     * 外部会话的运行登记键：外部 id 由插件给出，与 Room 会话 id
     * 共用一张 sessionJobs 表时同名即串话（误判忙、停错运行）。
     * 登记键加命名空间；界面状态仍按原始 id 展示。
     */
    private fun externalRunKey(externalSessionId: String): String =
        "external:$externalSessionId"

    fun isSessionRunning(sessionId: String): Boolean =
        sessionJobs[sessionId]?.isActive == true ||
            sessionJobs[externalRunKey(sessionId)]?.isActive == true

    fun hasActiveSessions(sessionIds: Collection<String>): Boolean =
        sessionIds.any { sessionJobs[it]?.isActive == true }

    fun activeSessionIds(): Set<String> = sessionJobs.filterValues { it.isActive }.keys

    private suspend fun resolveGoalRunContext(sessionId: String): RunContext? = runContextResolver.resolve(sessionId)

    /** 运行上下文不可用：显式报错并清空该会话的排队请求，避免表单在错误项目里继续执行。 */
    private fun rejectRun(sessionId: String): Job {
        stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_workspace_unavailable)))
        requestQueue.clear(sessionId)
        return Job().apply { complete() }
    }

    /** 进程启动时拉起订阅；重复调用幂等。各收集器走重启环，单个异常退出不静默冻结。 */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            try {
                // 重启不 detach：detach 会 drain 已排队的插件请求，重启窗口内
                // submit 也会因无消费者被拒；attach 幂等，队列原样保留续收。
                // 只有本协程真被取消（进程级 scope 实际不取消）才 detach。
                runCollectorLoop("插件会话请求") {
                    agentChatRequestBus.attach(chatRequestConsumerId)
                    while (true) {
                        val request = agentChatRequestBus.receive()
                        try {
                            handleAgentChatRequest(request)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            FileLogger.w(TAG, "处理插件会话请求失败: $request", e)
                        }
                    }
                }
            } finally {
                agentChatRequestBus.detach(chatRequestConsumerId)
            }
        }

        scope.launch {
            runCollectorLoop("终端完成事件") {
                terminalSessionProvider.tabFinishedEvents.collect { event ->
                    try {
                        handleBackgroundCommandFinished(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        FileLogger.w(TAG, "处理终端完成事件失败", e)
                    }
                }
            }
        }

        runNotifier.start()
        runNotifier.observeRunningSessions(
            agentStates = stream.agentStates,
            runningTools = stream.runningTools,
            preparingTools = stream.preparingTools,
            compactingSessions = stream.compactingSessions,
            cancellingSessions = cancellingSessions,
            retryingSessions = stream.retryStates.map { states ->
                states.filterValues { it != null }.keys
            }
        )

        scope.launch {
          runCollectorLoop("子代理事件") {
            subAgentEventBus.events.collect { event ->
                // 单个事件处理失败（DB/流程异常）不能终止整个 collector，否则后续所有子代理事件静默失效。
                try {
                    when (event.type) {
                        SubAgentEventType.SPAWNED -> {
                            subAgentEventCoordinator.markSubAgentRunning(event.subSessionId)
                            subAgentEventCoordinator.spawnSubAgentWorkflow(event)
                        }
                        SubAgentEventType.STOPPED -> {
                            subAgentEventCoordinator.markSubAgentFinished(event.subSessionId, SubAgentCardStatus.STOPPED)
                            stopAgentSession(event.subSessionId)
                        }
                        SubAgentEventType.DELETED -> {
                            subAgentEventCoordinator.markSubAgentFinished(event.subSessionId, SubAgentCardStatus.STOPPED)
                            clearSessionRuntimeState(event.subSessionId)
                        }
                        SubAgentEventType.COMPLETED, SubAgentEventType.FAILED -> {
                            subAgentEventCoordinator.enqueueSubAgentNotification(event)
                        }
                        SubAgentEventType.MESSAGE_FROM_PARENT -> subAgentEventCoordinator.deliverMessageToSubAgent(event)
                        SubAgentEventType.MESSAGE_FROM_SUB -> subAgentEventCoordinator.deliverMessageToParent(event)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.w(TAG, "处理子代理事件失败: ${event.type}", e)
                }
            }
          }
        }
    }

    fun enqueueAgentRequest(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String = "",
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        isAutoTrigger: Boolean = false,
        persistUserMessage: Boolean = true,
        targetSessionId: String? = null,
        loopGuard: LoopGuardRunOptions = LoopGuardRunOptions.DEFAULT,
        skipTitleUpdate: Boolean = false
    ) {
        val sid = targetSessionId ?: return
        val started = executeAgentRequestStream(
            request = request,
            modelRequest = modelRequest,
            currentFile = currentFile,
            selectedCode = selectedCode,
            projectRoot = projectRoot,
            inputImages = inputImages,
            inputAttachments = inputAttachments,
            targetSessionId = sid,
            isAutoTrigger = isAutoTrigger,
            persistUserMessage = persistUserMessage,
            skipTitleUpdate = skipTitleUpdate,
            loopGuard = loopGuard
        )
        if (started != null) return
        val req = QueuedRequest(
            id = UUID.randomUUID().toString(),
            request = request,
            modelRequest = modelRequest,
            currentFile = currentFile,
            selectedCode = selectedCode,
            projectRoot = projectRoot,
            inputImages = inputImages,
            inputAttachments = inputAttachments,
            isAutoTrigger = isAutoTrigger,
            persistUserMessage = persistUserMessage,
            skipTitleUpdate = skipTitleUpdate,
            loopGuard = loopGuard
        )
        if (!requestQueue.add(sid, req)) {
            FileLogger.w(TAG, "请求队列已满，拒绝入队: sid=$sid")
            showInterjectionToast(R.string.group_chat_queue_full)
            return
        }
        // 入队期间阻塞方可能刚好结束并已走完消费队列的步骤，这里复查一次避免请求滞留。
        processNextInQueue(sid)
    }

    fun removeQueuedRequest(sessionId: String, id: String) {
        requestQueue.remove(sessionId, id)
    }

    fun moveQueuedRequest(sessionId: String, fromIndex: Int, toIndex: Int) {
        requestQueue.move(sessionId, fromIndex, toIndex)
    }

    fun updateQueuedRequest(sessionId: String, id: String, newText: String) {
        requestQueue.updateText(sessionId, id, newText)
    }

    fun interjectQueuedRequest(sessionId: String, id: String) {
        val req = requestQueue.find(sessionId, id) ?: return
        requestQueue.remove(sessionId, id)
        deliverUserInterjection(
            sessionId = sessionId,
            request = req.request,
            modelRequest = req.modelRequest,
            inputImages = req.inputImages,
            inputAttachments = req.inputAttachments
        )
    }

    /**
     * 运行中发送文字且设置选择「插入对话」：插话作为普通用户消息进入当前轮。
     * 空闲时退化为普通发送；斜杠命令仍走队列/命令解析，不在这里绕过。
     */
    fun interjectAgentRequest(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String = "",
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        targetSessionId: String? = null,
        skipTitleUpdate: Boolean = false
    ) {
        val sid = targetSessionId ?: return
        if (!isSessionBusy(sid)) {
            enqueueAgentRequest(
                request = request,
                modelRequest = modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                inputImages = inputImages,
                inputAttachments = inputAttachments,
                targetSessionId = sid,
                skipTitleUpdate = skipTitleUpdate
            )
            return
        }
        deliverUserInterjection(
            sessionId = sid,
            request = request,
            modelRequest = modelRequest,
            inputImages = inputImages,
            inputAttachments = inputAttachments
        )
    }

    /**
     * 把插话落库为普通用户消息（界面显示原文、无系统通知前缀）并入队：
     * 模型生成阶段工作流立即打断当前生成、保留已产出内容，随即带插话
     * 重新请求模型（直接插入）；工具阶段（权限确认 + 工具批执行）不打断，
     * 本批跑完后在下一次请求模型前注入。不重开一轮、不取消整轮。
     */
    private fun deliverUserInterjection(
        sessionId: String,
        request: String,
        modelRequest: String,
        inputImages: List<AgentImage>,
        inputAttachments: List<AgentAttachment>
    ) {
        val message = modelRequest.ifBlank { request }
        val id = UUID.randomUUID().toString()
        // 先落库、后入队：此前同步入队再异步落库，工作流注入后 ack
        // 移除队列时气泡可能还没落库；落库失败/进程被杀后历史里没有
        // 这条插话，下一轮上下文重建即丢消息。落库是单条 Room 写入，
        // 延迟可忽略。运行恰在落库期间结束的竞态由入队后的
        // flushPendingInterjections 兜底（空闲即补发一轮），不再无人消费。
        // 同会话多条插话经串行锁保序入队。
        val deliveryJob = scope.launch(start = CoroutineStart.LAZY) {
            interjectionDeliveryLocks.computeIfAbsent(sessionId) { Mutex() }.withLock {
                runCatching {
                    messagePersistenceUseCase.persist(
                        sessionId = sessionId,
                        role = MessageRole.USER,
                        content = request,
                        id = id,
                        attachments = inputAttachments
                    )
                    messagePersistenceUseCase.invalidateHistory(sessionId)
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    // 落库失败仍入队让本轮模型读到，但必须告诉用户历史
                    // 可能缺这条，不能静默假装已保存。
                    FileLogger.w(TAG, "插话落库失败: sid=$sessionId", e)
                    showInterjectionToast(R.string.chat_interjection_persist_failed)
                }
                // 入队/补发尾段无兜底时任一异常逃逸投递协程即闪退（SupervisorJob
                // 只防连带取消，不吞 launch 异常）：失败只记日志，气泡已落库，
                // 下一轮上下文重建仍能读到这条插话。
                try {
                val enqueueResult = interjectionQueue.enqueueWithResult(
                    sessionId,
                    AgentInterjection(
                        message = request,
                        modelMessage = message,
                        inputImages = inputImages,
                        inputAttachments = inputAttachments,
                        dbId = id
                    )
                )
                if (!enqueueResult.accepted) {
                    // 队列已满/体量超限：不静默丢。气泡已落库（下一轮
                    // 历史里模型仍能看到），但本轮插不进去，明确告知。
                    FileLogger.w(
                        TAG,
                        "插话入队被拒: sid=$sessionId, reason=${enqueueResult.rejectReason}"
                    )
                    showInterjectionToast(
                        if (enqueueResult.rejectReason == "too_large") {
                            R.string.chat_interjection_too_large
                        } else {
                            R.string.chat_interjection_queue_full
                        }
                    )
                }
                // 忙时由工作流消费（生成阶段打断重发、工具阶段本批后
                // 注入、或收尾续跑）；已空闲则立即补发一轮。
                flushPendingInterjections(sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.w(TAG, "插话入队/补发失败: sid=$sessionId", e)
                }
            }
        }
        // 登记为本地 job：删会话/回滚会取消并等待 localJobs，插话投递
        // 不再游离，不会在删除/截断之后迟到写回或入队复活。
        synchronized(sessionJobs) { trackLocalJob(sessionId, deliveryJob); deliveryJob.start() }
    }

    /** 插话被拒/舍弃时在主线程 Toast 告知用户，不静默丢。 */
    private fun showInterjectionToast(messageRes: Int) {
        scope.launch(Dispatchers.Main) {
            runCatching {
                Toast.makeText(context, context.getString(messageRes), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 补发启动失败放回插话；放不下被舍弃时告知用户。 */
    private fun restoreInterjections(sessionId: String, items: List<AgentInterjection>) {
        val dropped = interjectionQueue.restore(sessionId, items)
        if (dropped > 0) {
            FileLogger.w(TAG, "插话放回舍弃: sid=$sessionId, dropped=$dropped")
            showInterjectionToast(R.string.chat_interjection_queue_full)
        }
    }

    /**
     * 补发无人消费的插话：运行在插话入队后直接结束（最终回复、报错、命令占用等，
     * 没有下一次模型请求）时，把待读插话合并成一轮新请求启动。
     * 插话已落库为用户气泡，补发轮次不重复落库，并从历史里排除这几条，
     * 由本轮输入携带，避免同一条消息在上下文出现两遍。
     * 返回是否实际启动了运行；忙时不认领，交给占用方收尾时再补发。
     */
    private fun flushPendingInterjections(sessionId: String): Boolean {
        if (isSessionBusy(sessionId)) return false
        // claim 只认领丢弃水位之后的插话：停止前残留已被水位过滤，
        // 命令/回滚/失败等任何收尾路径补发都不会把它复活。
        val items = interjectionQueue.claim(sessionId)
        if (items.isEmpty()) return false
        FileLogger.d(TAG, "flushPendingInterjections: sid=$sessionId items=${items.size}")
        val job = try {
            executeAgentRequestStream(
            request = items.joinToString("\n\n") { it.message },
            modelRequest = items.joinToString("\n\n") { it.modelMessage },
            inputImages = items.flatMap { it.inputImages },
            inputAttachments = items.flatMap { it.inputAttachments },
            targetSessionId = sessionId,
            persistUserMessage = false,
            isInterjectionFlush = true,
            excludeHistoryMessageIds = items.map { it.dbId }.filter { it.isNotBlank() }.toSet(),
            // claim 后启动被拒（运行上下文不可用/启动前取消）时原序放回，
            // 否则这批插话已从队列移除、又没进任何一轮，等于被吞。
            // 停止/回滚后水位已越过这批 seq，restore 会自行过滤，不复活。
            onRejectedBeforeStart = { restoreInterjections(sessionId, items) }
            )
        } catch (e: CancellationException) {
            // 取消必须原样上抛（结构化并发），但已 claim 的插话先放回，
            // 不能随取消被吞。
            restoreInterjections(sessionId, items)
            throw e
        } catch (e: Exception) {
            // 准入同步段抛错不能逃逸到投递/finally/invoke 接续里闪退；
            // 已 claim 的插话原序放回，等下一次外部触发再补发，并把
            // 失败显式报到会话状态，不静默滞留。
            FileLogger.w(TAG, "插话补发启动失败: sid=$sessionId", e)
            restoreInterjections(sessionId, items)
            stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_run_start_failed)))
            return false
        }
        if (job == null) {
            restoreInterjections(sessionId, items)
            return false
        }
        return true
    }

    private fun processNextInQueue(sessionId: String): Boolean = synchronized(sessionJobs) {
        val next = requestQueue.head(sessionId) ?: return@synchronized false
        // 先准入再出队：会话仍被占用时请求留在队列里，由占用方结束时的 finally/finishCommand 继续消费。
        try {
            executeAgentRequestStream(
                request = next.request,
                modelRequest = next.modelRequest,
                currentFile = next.currentFile,
                selectedCode = next.selectedCode,
                projectRoot = next.projectRoot,
                inputImages = next.inputImages,
                inputAttachments = next.inputAttachments,
                targetSessionId = sessionId,
                isAutoTrigger = next.isAutoTrigger,
                persistUserMessage = next.persistUserMessage,
                skipTitleUpdate = next.skipTitleUpdate,
                loopGuard = next.loopGuard
            ) ?: return@synchronized false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 启动后抛错（job 已登记/已启动）时请求已被消费：必须出队，
            // 否则占用结束接续会把同一请求再启动一遍（队列重放、重复
            // 计费）。启动前抛错则保留队首等下次触发，不静默丢；两种
            // 情况都把失败报到会话状态，不静默滞留。
            FileLogger.w(TAG, "排队请求启动失败: sid=$sessionId", e)
            stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_run_start_failed)))
            if (isSessionBusy(sessionId)) {
                requestQueue.remove(sessionId, next.id)
                return@synchronized true
            }
            return@synchronized false
        }
        requestQueue.remove(sessionId, next.id)
        true
    }

    /**
     * 占用结束后的统一接续：插话 → 通知 → 待压缩 → 排队请求，任一启动即停。
     * 接续入口永不抛错：它被 finally / invokeOnCompletion / 命令收尾同步调用，
     * 任一步抛错逃逸 launch 即闪退，还会跳过保活释放；逐步隔离并记日志。
     * [includeInterjections] 为 false 时跳过插话补发——启动前被拒的补发轮
     * 已把插话 restore 回队列，其完成回调若再补发同一批，上下文仍不可用
     * 就会 claim→restore→再 claim 无界空转（日志刷盘/ANR），须等下一次
     * 外部触发（新发送/新插话/占用结束）再试。[includeNotifications] 为
     * false 时同理跳过通知补发——通知轮在调度前被取消时通知尚未消费，
     * 立即补发等于把刚停掉的轮次原样拉起，留待下一次占用结束再补。
     */
    private fun flushPendingWork(
        sessionId: String,
        includeInterjections: Boolean = true,
        includeNotifications: Boolean = true
    ): Boolean {
        fun step(name: String, block: () -> Boolean): Boolean = try {
            block()
        } catch (e: CancellationException) {
            // 取消不是接续失败：原样上抛给协程调用方，不吞成 false
            // 让上层误以为只是没接续上。
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "接续 $name 失败: sid=$sessionId", e)
            // 处理器本身再抛错会逃逸 finally/invokeOnCompletion 闪退，再包一层。
            runCatching {
                stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_run_start_failed)))
            }.onFailure { FileLogger.w(TAG, "接续失败状态写入失败: sid=$sessionId", it) }
            false
        }
        return (includeInterjections && step("interjections") { flushPendingInterjections(sessionId) }) ||
            (includeNotifications && step("notifications") { flushPendingNotifications(sessionId) }) ||
            step("compaction") { tryStartPendingCompaction(sessionId) } ||
            step("queue") { processNextInQueue(sessionId) }
    }

    /**
     * 标记待压缩并防迟到滞留：标记与占用结束的 flush 竞态时
     * （占用刚结束、flush 已走过压缩步，标记才落下），标记会滞留
     * 到下一次占用结束才执行。落标记后复查空闲，空闲即立即接续。
     */
    private fun markPendingCompaction(sessionId: String) {
        pendingCompactionSessions.add(sessionId)
        if (!isSessionBusy(sessionId)) flushPendingWork(sessionId)
    }

    private fun tryStartPendingCompaction(sessionId: String): Boolean {
        if (sessionId !in pendingCompactionSessions) return false
        if (isSessionBusy(sessionId)) return false
        // 先启动成功再摘标记：启动同步抛错时标记保留，下次占用结束
        // 接续重试，不静默丢失待压缩请求；失败同时报到会话状态。
        val launched = try {
            compactSession(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "启动待压缩失败，保留标记待重试: sid=$sessionId", e)
            stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_run_start_failed)))
            return false
        }
        // compactSession 忙时已转待压缩标记（返回 false），标记保留；
        // 已启动异步解析才摘标记，解析失败会在其 catch 里重新标记。
        if (launched) pendingCompactionSessions.remove(sessionId)
        return true
    }

    /** 命令执行结束后的接续：清理命令占用并按需启动后续动作或消费队列。 */
    fun onCommandFinished(sessionId: String) {
        finishCommand(sessionId, cancelled = false, followUp = null)
    }

    private fun startCommand(sessionId: String, job: Job): Boolean = synchronized(sessionJobs) {
        if (isSessionBusy(sessionId) || job.isCancelled) {
            // 已取消的 LAZY job 登记后 body 永不执行、finally 永不收尾，
            // 命令占用会永久泄漏；忙/已取消都在登记前拒绝，调用方转待办/入队。
            job.cancel()
            return@synchronized false
        }
        _runningCommandSessions.update { it + sessionId }
        _rewindContextUsages.update { it - sessionId }
        stream.setCommandRunning(sessionId, true)
        commandJobs[sessionId] = job
        trackLocalJob(sessionId, job)
        stoppedAtMs.remove(sessionId)
        // LAZY job 在首次调度前被取消（停止/停全部/删会话/回滚）时 body
        // 根本不执行，体内 finally 的 finishCommand 永不触发，命令占用与
        // 队列接续就此泄漏。完成回调兜底收尾：body 正常跑过时 owner 已被
        // finishCommand 按身份移除，这里二次调用直接返回，不重复接续。
        // 注册顺序在保活释放之前：兜底接续拉起新一轮先 acquire 再 release，
        // 保活计数不归零。
        job.invokeOnCompletion { cause ->
            finishCommand(
                sessionId,
                cancelled = cause is CancellationException,
                followUp = null,
                owner = job
            )
        }
        // 命令/压缩同样保活：登记时同步 acquire，job 结束配对 release。
        runKeepalive.acquire()
        job.invokeOnCompletion {
            runCatching { runKeepalive.release() }
                .onFailure { FileLogger.w(TAG, "命令保活释放失败: sid=$sessionId", it) }
        }
        job.start()
        true
    }

    private fun finishCommand(sessionId: String, cancelled: Boolean, followUp: (() -> Unit)?, owner: Job? = null) {
        // 本函数被命令/压缩 job 的 finally 同步调用：任一步抛错都会替换原始
        // 取消异常逃逸 launch 闪退（点停止取消压缩/命令时最容易撞上）。
        // 清理、followUp、队列接续三段各自隔离，一段失败不挡其余收尾。
        var runFollowUp = false
        var flushQueue = false
        try {
            synchronized(sessionJobs) {
                if (owner != null && !commandJobs.remove(sessionId, owner)) return
                _runningCommandSessions.update { it - sessionId }
                // 停止认领命令 job 时登记的「取消中」在此清除（含回滚提前返回
                // 路径），否则会话永久误报正在停止。
                _cancellingSessions.update { it - sessionId }
                stream.setCommandRunning(sessionId, false)
                if (sessionId in rewindingSessions.value) return
                if (!cancelled && followUp != null) {
                    runFollowUp = true
                } else {
                    flushQueue = true
                }
            }
        } catch (e: Exception) {
            FileLogger.w(TAG, "命令收尾清理失败: sid=$sessionId", e)
            flushQueue = true
        }
        if (runFollowUp) {
            // followUp 移出 sessionJobs 锁执行：它会登记新运行/抢同一把锁，
            // 锁内调用放大主线程与完成回调的阻塞。
            runCatching { followUp?.invoke() }
                .onFailure {
                    if (it is CancellationException) throw it
                    FileLogger.w(TAG, "命令收尾 followUp 失败: sid=$sessionId", it)
                    flushQueue = true
                }
        }
        if (flushQueue) {
            // 取消命令同样接续：命令占用期间插入的插话/排队请求不能因取消而滞留
            // （停止/回滚场景的插话已被丢弃水位过滤，队列已清，不会复活）。
            runCatching { flushPendingWork(sessionId) }
                .onFailure {
                    if (it is CancellationException) throw it
                    FileLogger.w(TAG, "命令收尾接续队列失败: sid=$sessionId", it)
                }
        }
    }

    suspend fun withSessionRewind(sessionId: String, rewind: suspend () -> Unit): Boolean {
        val runContext = runContextResolver.resolve(sessionId) ?: return false
        val jobs = synchronized(sessionJobs) {
            if (sessionId in rewindingSessions.value) return false
            rewindingSessions.update { it + sessionId }
            requestQueue.clear(sessionId)
            // 回滚清插话队列并推进水位：回滚前插入的、以及已被 claim 的补发轮次
            // 被取消后 restore 回来的，都不能在回滚收尾被补发复活；
            // 回滚期间新插入的 seq 在水位之后，收尾照常补发。
            interjectionQueue.clear(sessionId)
            localJobs[sessionId].orEmpty().toList()
        }
        try {
            agentNotificationCenter.clear(sessionId)
            jobs.forEach { it.cancel() }
            withContext(NonCancellable) { jobs.forEach { it.join() } }
            synchronized(sessionJobs) {
                sessionJobs.remove(sessionId)
                commandJobs.remove(sessionId)
                settlementTokens.remove(sessionId)
                _runningCommandSessions.update { it - sessionId }
                stream.resetForRewind(sessionId)
                _rewindContextUsages.update { it - sessionId }
            }
            currentCoroutineContext().ensureActive()
            return withContext(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
                runContextResolver.checkActiveBackend()
                rewind()
                true
            }
        } finally {
            synchronized(sessionJobs) { rewindingSessions.update { it - sessionId } }
            // finally 里接续抛错会替换回滚原始异常逃逸闪退：隔离记日志。
            try {
                flushPendingWork(sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "回滚收尾接续失败: sid=$sessionId", e)
            }
        }
    }

    internal fun estimateRewoundContext(sessionId: String): Job {
        val calculating = RewindContextUsage.Calculating()
        synchronized(sessionJobs) {
            _rewindContextUsages.update { it + (sessionId to calculating) }
        }
        val inherited = BackendExecutionContext.binding()
        val launchContext = if (inherited != null) {
            BackendExecutionContext.bind(inherited.backend, inherited.workspace)
        } else {
            BackendExecutionContext.bind(runContextResolver.currentBackend())
        }
        return scope.launch(launchContext) {
            try {
                val session = sessionUseCase.getSessionById(sessionId) ?: return@launch
                val history = messagePersistenceUseCase.buildHistory(sessionId, SessionUseCase.PENDING_TOOL_MARKER)
                val workspacePath = BackendExecutionContext.binding()?.workspace?.path ?: session.workspacePath
                val estimateContext = turnContextFactory.forEstimate(session, history, workspacePath)
                val estimate = workflowRegistry.resolve(session.workflowId).estimateContextUsage(
                    estimateContext.context, estimateContext.tools
                ) ?: return@launch
                runContextResolver.checkActiveBackend()
                synchronized(sessionJobs) {
                    if (_rewindContextUsages.value[sessionId] === calculating) {
                        val ready = RewindContextUsage.Ready(estimate, session.workspaceRef, workspacePath)
                        _rewindContextUsages.update { it + (sessionId to ready) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "回滚后估算上下文失败", e)
            } finally {
                synchronized(sessionJobs) {
                    if (_rewindContextUsages.value[sessionId] === calculating) {
                        _rewindContextUsages.update { it - sessionId }
                    }
                }
            }
        }.also { job ->
            // 调度前被取消时 body/finally 永不执行，Calculating 登记会永久
            // 泄漏（界面一直显示计算中）；完成回调按身份兜底清理，Ready
            // 已替换登记时身份不符、不误删。
            job.invokeOnCompletion {
                synchronized(sessionJobs) {
                    if (_rewindContextUsages.value[sessionId] === calculating) {
                        _rewindContextUsages.update { it - sessionId }
                    }
                }
            }
        }
    }

    /** 防循环打断后的重试：带防循环指令、思考档位降一档、重试档重复惩罚，同一轮最多重试一次。 */
    fun retryAfterLoop(sessionId: String) {
        // 同步原子认领：异步 launch 里再读再清时连点会两边都读到、重复重试。
        val interruption = stream.claimLoopInterruption(sessionId) ?: return
        if (!interruption.canRetry) return
        scope.launch {
          try {
            val last = lastTurnRequests[sessionId] ?: return@launch
            val attempt = interruption.attempt.coerceAtLeast(1)
            val session = sessionUseCase.getSessionById(sessionId)
            val options = LoopGuardRunOptions(
                triggerCount = attempt,
                retryAttempt = attempt,
                antiLoopRetry = true,
                antiLoopInstruction = LoopRetryPolicy.ANTI_LOOP_INSTRUCTION,
                reasoningEffortOverride = LoopRetryPolicy.downgradeEffort(session?.reasoningEffort?.apiValue),
                frequencyPenalty = RepetitionPenalty.RETRY_FREQUENCY_PENALTY,
                presencePenalty = RepetitionPenalty.RETRY_PRESENCE_PENALTY
            )
            enqueueAgentRequest(
                request = last.request,
                modelRequest = last.modelRequest,
                currentFile = last.currentFile,
                selectedCode = last.selectedCode,
                projectRoot = last.projectRoot,
                inputImages = last.inputImages,
                inputAttachments = last.inputAttachments,
                targetSessionId = sessionId,
                persistUserMessage = false,
                loopGuard = options
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            FileLogger.w(TAG, "防循环重试启动失败: sid=$sessionId", e)
          }
        }
    }

    /** 取消当前会话正在进行的上下文压缩（手动命令直接取消任务；自动压缩则停止本轮，原历史不受影响）。 */
    fun cancelCompaction(sessionId: String) {
        pendingCompactionSessions.remove(sessionId)
        // 命令 job 与主运行统一走停止认领：停止时刻、插话水位、取消中登记
        // 与状态重置口径一致，不再单独裸 cancel 命令 job。
        if (commandJobs[sessionId]?.isActive == true ||
            sessionJobs[sessionId]?.isActive == true
        ) {
            stopAgentSession(sessionId)
        }
    }

    /**
     * /compress：手动压缩当前会话上下文；忙时排队等占用结束后执行，不静默丢弃；
     * 结束后续跑队列。返回是否已启动异步解析（false = 已转待压缩标记）。
     */
    fun compactSession(sessionId: String): Boolean {
        if (isSessionBusy(sessionId)) {
            markPendingCompaction(sessionId)
            return false
        }
        scope.launch {
            try {
                val runContext = runContextResolver.resolve(sessionId)
                if (runContext == null) {
                    rejectRun(sessionId)
                    return@launch
                }
                val job = scope.launch(
                    context = BackendExecutionContext.bind(runContext.backend, runContext.workspace),
                    start = CoroutineStart.LAZY
                ) {
                    var cancelled = false
                    try {
                        compactionRunner.run(sessionId)
                    } catch (e: CancellationException) {
                        cancelled = true
                        throw e
                    } catch (e: Exception) {
                        // 压缩中点停止/取消时收尾二次抛错不能逃逸 launch 闪退。
                        FileLogger.w(TAG, "手动压缩失败: sid=$sessionId", e)
                        runCatching { stream.setCompacting(sessionId, false) }
                    } finally {
                        finishCommand(sessionId, cancelled, followUp = null, owner = requireNotNull(coroutineContext[Job]))
                    }
                }
                if (!startCommand(sessionId, job)) {
                    // 解析上下文期间会话被占用：转待压缩，占用结束时由 flushPendingWork 拉起；
                    // 占用恰已结束时 markPendingCompaction 立即接续，不滞留。
                    markPendingCompaction(sessionId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 启动段抛错（上下文解析等）不能逃逸 launch 闪退，也不能
                // 静默丢掉压缩请求：报到会话状态并转待压缩标记，下次
                // 占用结束接续重试（空闲时标记滞留到下轮结束，不空转）。
                FileLogger.w(TAG, "压缩启动失败，转待压缩待重试: sid=$sessionId", e)
                stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_run_start_failed)))
                pendingCompactionSessions.add(sessionId)
            }
        }
        return true
    }

    /** /usage：输出今日与累计调用次数、token 用量与预估费用。 */
    fun showUsage(sessionId: String) {
        scope.launch {
            try {
                llmCallUsageStore.persistReport(sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "用量报告落库失败: sid=$sessionId", e)
            }
        }
    }

    /** /goal：管理指定会话的持续目标。 */
    fun setSessionGoal(sessionId: String, rawArgs: String, workspacePath: String = "") {
        goalCoordinator.setSessionGoal(sessionId, rawArgs)
    }

    fun setGoalPaused(sessionId: String, paused: Boolean) {
        goalCoordinator.setGoalPaused(sessionId, paused)
    }

    fun clearGoal(sessionId: String) {
        goalCoordinator.clearGoal(sessionId)
    }

    private fun launchResolvedCommand(
        resolved: ResolvedCommand.Action,
        input: String,
        sessionId: String
    ): Job? {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            val runContext = try {
                runContextResolver.resolve(sessionId)
            } catch (e: CancellationException) {
                finishCommand(sessionId, cancelled = true, followUp = null, owner = owner)
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "命令上下文解析失败: sid=$sessionId", e)
                null
            }
            if (runContext == null) {
                rejectRun(sessionId)
                finishCommand(sessionId, cancelled = false, followUp = null, owner = owner)
                return@launch
            }
            withContext(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
            var cancelled = false
            var followUp: (() -> Unit)? = null
            var suspendAction: (suspend () -> Unit)? = null
            try {
                messagePersistenceUseCase.persist(sessionId, MessageRole.USER, input)
                sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
                val workspacePath = runContext.workspacePath
                val commandContext = object : SlashCommandContext {
                    override fun compactCurrentSession() {
                        suspendAction = { compactionRunner.run(sessionId) }
                    }

                    override fun showUsage() {
                        suspendAction = { llmCallUsageStore.persistReport(sessionId) }
                    }

                    override fun initProject(prompt: String) {
                        followUp = {
                            enqueueAgentRequest(
                                request = prompt,
                                projectRoot = workspacePath,
                                targetSessionId = sessionId,
                                isAutoTrigger = true
                            )
                        }
                    }

                    override fun setSessionGoal(rawArgs: String) {
                        suspendAction = {
                            goalCoordinator.handleSetSessionGoal(sessionId, rawArgs, workspacePath) { goalPrompt, root ->
                                followUp = { enqueueGoalTurn(sessionId, root, goalPrompt) }
                            }
                        }
                    }
                }
                resolved.handler.execute(commandContext, resolved.args)
                suspendAction?.invoke()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: Exception) {
                // 命令 handler/落库抛错只让本命令失败，不能逃逸 launch 闪退；
                // finally 照常接续插话/队列。
                FileLogger.e(TAG, "命令执行失败: sid=$sessionId", e)
                stream.setState(sessionId, AgentUIState.Error(e.toUserMessage(context)))
            } finally {
                finishCommand(sessionId, cancelled, followUp, owner = owner)
            }
            }
        }
        return job.takeIf { startCommand(sessionId, it) }
    }

    private suspend fun notifyParentSubAgent(sessionId: String, type: SubAgentEventType, detail: String?, errorCode: String? = null) {
        sessionUseCase.getSessionById(sessionId)?.parentId?.let { parentId ->
            subAgentEventBus.emit(
                SubAgentEvent(
                    subSessionId = sessionId,
                    parentSessionId = parentId,
                    type = type,
                    detail = detail.orEmpty(),
                    errorCode = errorCode
                )
            )
        }
    }

    fun stopAgentSession(sessionId: String) {
        // 原子认领：身份复查、取消中登记、停止时刻与插话水位必须在同一把锁内
        // 一次完成。此前锁外读 job、先做释放子代理名额/结算流式助手等副作用、
        // 最后才复查身份：job 恰好自然结束且队列已登记新一轮时，副作用会落到
        // 新一轮头上；并发双停（UI + 插件 Stop/子代理事件/取消压缩）还会重复
        // 结算、重复落「已停止」授权行。认领失败直接返回，副作用一律不做。
        // 主运行与命令 job（斜杠命令/手动压缩）都可被停止认领：此前只认
        // sessionJobs，命令占用期间点停止直接返回、命令照常跑完；已完成的
        // 主 job 登记残留还会挡住后面的命令认领。两者异常并存时一并取消。
        data class StopClaim(
            val jobs: List<Job>,
            val sessionJob: Job?,
            val isExternal: Boolean,
            val settlementToken: Any?,
            val settlementKeepaliveHeld: Boolean
        )
        val claimed: StopClaim = synchronized(sessionJobs) {
            if (sessionId in rewindingSessions.value) return
            if (sessionId in _cancellingSessions.value) return
            val sessionJob = listOfNotNull(
                sessionJobs[sessionId],
                sessionJobs[externalRunKey(sessionId)]
            ).firstOrNull { it.isActive }
            val commandJob = commandJobs[sessionId]?.takeIf { it.isActive }
            if (sessionJob == null && commandJob == null) return
            val isExternal = sessionJob != null &&
                (sessionId in externalSessionIds ||
                    externalRunKey(sessionId) in externalSessionIds)
            stoppedAtMs[sessionId] = System.currentTimeMillis()
            // 停止前插入的插话就地丢弃并推进水位：取消收尾只补发停止后新发的，
            // 残留也不会被之后的命令/失败收尾或下一轮 peek 复活。
            interjectionQueue.discardUpToNow(sessionId)
            if (commandJob != null) {
                // 被停掉的命令/压缩不能在收尾接续里被待压缩标记原样拉起。
                pendingCompactionSessions.remove(sessionId)
            }
            // 先登记「取消中」再取消 job：job 结束回调里会把它清掉，顺序反了会漏掉这段真空期。
            _cancellingSessions.update { it + sessionId }
            // 结算令牌在认领同锁登记占忙：主 job 退出与结算 job 创建/启动
            // 之间没有空档，接续不会抢在结算落库前拉起新一轮。结算期间
            // 同步持有保活，退后台不被冻结；释放与接续在结算收尾配对。
            val settlementToken = if (sessionJob != null && !isExternal) Any() else null
            var keepaliveHeld = false
            if (settlementToken != null) {
                settlementTokens[sessionId] = settlementToken
                keepaliveHeld = runCatching { runKeepalive.acquire() }
                    .onFailure { FileLogger.w(TAG, "停止结算保活登记失败: sid=$sessionId", it) }
                    .isSuccess
            }
            StopClaim(
                jobs = listOfNotNull(sessionJob, commandJob).distinct(),
                sessionJob = sessionJob,
                isExternal = isExternal,
                settlementToken = settlementToken,
                settlementKeepaliveHeld = keepaliveHeld
            )
        }
        val job = claimed.sessionJob
        val isExternal = claimed.isExternal
        var settlement: Job? = null
        // 结算收尾恰好一次：按身份摘令牌、摘成功才接续（被清/删/新代次
        // 取代时接续归取代方），保活在接续之后释放（新一轮先 acquire）。
        // body finally 与完成回调都调用它——调度前取消时 body 永不执行，
        // 靠完成回调摘令牌防占忙永久泄漏。
        val settlementFinished = AtomicBoolean(false)
        val finishSettlement: () -> Unit = {
            if (settlementFinished.compareAndSet(false, true)) {
                val token = claimed.settlementToken
                if (token != null && settlementTokens.remove(sessionId, token)) {
                    try {
                        flushPendingWork(sessionId)
                    } catch (e: Exception) {
                        // 非协程上下文（finally/完成回调）抛错即未捕获闪退，隔离记日志。
                        FileLogger.w(TAG, "停止结算接续失败: sid=$sessionId", e)
                    }
                }
                if (claimed.settlementKeepaliveHeld) {
                    runCatching { runKeepalive.release() }
                        .onFailure { FileLogger.w(TAG, "停止结算保活释放失败: sid=$sessionId", it) }
                }
            }
        }
        try {
            if (job != null && !isExternal && subAgentEventBus.release(sessionId)) {
                scope.launch {
                    try {
                        val sub = sessionUseCase.getSessionById(sessionId)
                        val parentId = sub?.parentId
                        if (parentId != null) {
                            subAgentEventCoordinator.notifyParentSubAgentStopped(
                                parentSessionId = parentId,
                                subSessionId = sessionId,
                                title = sub.title,
                                detail = context.getString(R.string.chat_subagent_stopped_detail)
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 游离 launch 无人接异常：查库/通知抛错不能变未捕获异常闪退。
                        FileLogger.w(TAG, "停止子代理通知父会话失败: sid=$sessionId", e)
                    }
                }
            }
            val runningTools = if (job == null) emptyList()
                else stream.runningTools.value[sessionId]?.values?.toList() ?: emptyList()
            val pendingPermission = if (job == null || isExternal) null
                else toolPermissionManager.pendingChatForSession(sessionId)
            val stoppedText = context.getString(R.string.agent_stopped_by_user)
            val pendingNotifs = agentNotificationCenter.pendingCount(sessionId)
            FileLogger.d(
                TAG,
                "stopAgent: sid=$sessionId runningTools=${runningTools.size} pendingPerm=${pendingPermission?.id} " +
                    "pendingNotifs=$pendingNotifs state=${stream.stateOf(sessionId)}"
            )
            val stoppedAssistant = if (job == null) null else stream.settlePartialAssistant(
                sessionId = sessionId,
                stoppedText = stoppedText,
                stoppedAt = System.currentTimeMillis(),
                hasRunningTools = runningTools.isNotEmpty()
            )
            stoppedAssistant?.reasoningStartMs?.let { start ->
                stoppedAssistant.reasoningEndMs?.minus(start)?.takeIf { it > 0 }?.let { duration ->
                    stream.emitReasoningDuration(stoppedAssistant.messageId, duration)
                }
            }
            settlement = if (claimed.settlementToken == null) null else scope.launch(start = CoroutineStart.LAZY) {
              // 代次校验：令牌仍是本代次、且会话登记仍是被停的 job（或已
              // 退出未被新一轮占用）才落库/写流式状态。令牌被清/删/新代次
              // 取代后迟到结算一律跳过，不把已停止行写回已删会话、也不
              // 把 compacting/retry 等状态写到新一轮头上。
              fun settlementCurrent(): Boolean =
                settlementTokens[sessionId] === claimed.settlementToken &&
                    (sessionJobs[sessionId] == null || sessionJobs[sessionId] === job)
              try {
                if (settlementCurrent()) {
                    if (runningTools.isNotEmpty()) {
                        runningTools.forEach { running ->
                            if (!settlementCurrent()) return@forEach
                            stoppedRunPersistence.persistInterruptedTool(
                                sessionId = sessionId,
                                running = running,
                                stoppedText = stoppedText,
                                toolArgs = stream.toolArgsFor(running.messageId)
                            )
                            if (settlementCurrent()) stream.forgetToolArgs(running.messageId)
                        }
                    } else if (stoppedAssistant != null) {
                        stoppedRunPersistence.persistStoppedAssistant(sessionId, stoppedAssistant)
                        if (settlementCurrent()) {
                            stream.markAssistantPersisted(
                                sessionId, stoppedAssistant.messageId, stoppedAssistant.content, stoppedAssistant.reasoning
                            )
                        }
                    }
                    if (pendingPermission != null && settlementCurrent()) {
                        stoppedRunPersistence.persistInterruptedPermission(sessionId, pendingPermission, stoppedText)
                    }
                    if (settlementCurrent()) {
                        stream.setCompacting(sessionId, false)
                        stream.setRetryState(sessionId, null)
                    }
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                // 停止结算落库失败只记日志，不能逃逸 launch 闪退；
                // 接续放 finally，结算失败不让插话/通知/待压缩/队列滞留。
                FileLogger.w(TAG, "停止结算失败: sid=$sessionId", e)
              } finally {
                finishSettlement()
              }
            }
            if (settlement != null) {
                synchronized(sessionJobs) {
                    trackLocalJob(sessionId, settlement)
                    // 调度前取消时 body/finally 永不执行，完成回调摘令牌
                    // 并接续，防结算占忙永久泄漏、队列静默滞留。
                    settlement.invokeOnCompletion { finishSettlement() }
                }
            }
        } catch (e: Exception) {
            // 本函数在点击主线程同步执行：认领后的任一副作用抛错都不能闪退，
            // 更不能挡住 finally 里的 job.cancel()（否则 UI 卡在 busy 停不掉）。
            FileLogger.w(TAG, "停止会话副作用失败（仍继续取消）: sid=$sessionId", e)
            settlement?.cancel()
            settlement = null
        } finally {
            // 锁外取消与状态重置：持 sessionJobs 锁做 cancel + 一串 StateFlow
            // 更新会与 job 完成回调抢锁，放大点击线程阻塞（ANR）。
            claimed.jobs.forEach { claimedJob ->
                runCatching { claimedJob.cancel() }
                    .onFailure { FileLogger.w(TAG, "停止取消 job 失败: sid=$sessionId", it) }
            }
            runCatching {
                stream.setState(sessionId, AgentUIState.Idle)
                stream.resetStoppedTurn(sessionId)
            }.onFailure { FileLogger.w(TAG, "停止状态重置失败: sid=$sessionId", it) }
            val settlementJob = settlement
            if (settlementJob == null) {
                // 结算未创建（外部/命令/副作用失败）：摘令牌并接续，
                // 主 job 仍在取消中时接续因忙返回、由其完成回调再接续。
                finishSettlement()
            } else if (!runCatching { settlementJob.start() }.getOrDefault(false) &&
                settlementJob.isCompleted
            ) {
                // 启动前已被取消/完成且完成回调可能未登记：就地收尾摘令牌。
                finishSettlement()
            }
        }
    }

    fun resetGoalEmptyTurns(sessionId: String) {
        goalCoordinator.resetGoalEmptyTurns(sessionId)
    }

    fun clearContextUsage(sessionId: String) = synchronized(sessionJobs) {
        stream.clearUsage(sessionId)
        _rewindContextUsages.update { it - sessionId }
    }

    suspend fun stopAllAgentsAndJoin() {
        // 本地 job（停止结算/插话投递）一并等待：只等主/命令 job 时结算
        // 可能在返回后才落库，与紧随的后端切换/新一轮并发。
        fun snapshotJobs(): List<Job> = synchronized(sessionJobs) {
            (sessionJobs.values + commandJobs.values +
                localJobs.values.flatten()).distinct()
        }
        val jobs = snapshotJobs()
        runCatching { stopAllAgents() }
        // 有界等待：已完成泄漏登记 join 立即返回，无超时 while 会无限忙转冻死。
        withTimeoutOrNull(15_000L) {
            jobs.forEach { it.join() }
            while (true) {
                val pending = snapshotJobs().filter { it.isActive }
                // 结算令牌已登记但结算 job 尚未创建的空档也要等，不能提前返回。
                if (pending.isEmpty() && settlementTokens.isEmpty()) break
                pending.forEach { it.join() }
                delay(50L)
            }
        }
    }

    fun stopAllAgents() {
        agentNotificationCenter.clearAll()
        interjectionQueue.clearAll()
        stoppedAtMs.clear()
        requestQueue.clearAll()
        pendingCompactionSessions.clear()
        goalCoordinator.clearGoalEmptyTurns()
        goalCoordinator.cancelAllProRetries()
        val activeSubIds = subAgentEventBus.activeSubSessionIds.value.toList()
        activeSubIds.forEach { subAgentEventBus.release(it) }
        activeSubIds.forEach { id ->
            if (subAgentCards.value.containsKey(id)) {
                subAgentEventCoordinator.markSubAgentFinished(id, SubAgentCardStatus.STOPPED)
            }
            subAgentEventCoordinator.forgetSubAgent(id)
        }
        // 只取消、不清登记：旧 job 的 finally 还在落库，立刻清登记会让紧随的
        // 新发送误判空闲与旧运行并发落库、互相覆盖状态。登记由各 job 完成
        // 回调/finally 按身份移除；这段真空期新请求照常入队，旧 job 退出时消费。
        val jobsToCancel = synchronized(sessionJobs) {
            _cancellingSessions.update { it + sessionJobs.keys + commandJobs.keys }
            // 主动停止全部：取消收尾不发「后台中断」通知。
            intentionalCancelSessions.addAll(sessionJobs.keys)
            intentionalCancelSessions.addAll(commandJobs.keys)
            // 本地 job（停止结算/插话投递）一并取消：否则投递在清队列后
            // 迟到入队并补发，把刚停全部的会话重新拉起；结算取消后由
            // 完成回调摘令牌，队列已清、接续无事可做。
            (sessionJobs.values + commandJobs.values +
                localJobs.values.flatten()).distinct()
        }
        // 逐步隔离：单个 cancel 同步触发完成回调抛错不能中断其余取消与重置。
        jobsToCancel.forEach { job -> runCatching { job.cancel() } }
        runCatching { stream.resetAll() }
        // 保活引用计数随各 job 完成回调配对释放，不在此强行清零，
        // 免得旧 job 的迟到 release 扣掉停止后新启动运行的保活。
    }

    /**
     * 删除会话前停止其全部运行并等待退出（审查 P0-10「删运行中复活」）：
     * 只 cancel 不 join 时，运行协程随后落盘会把已删会话/消息重新写回。
     * 先清队列与通知防新轮次被拉起，再取消会话/命令/本地结算 job 并有界等待；
     * 超时仍未退出也返回（调用方照常删库，残留落盘由消息仓储的会话存在性兜底）。
     */
    suspend fun cancelSessionAndJoin(sessionId: String, timeoutMs: Long = 10_000L) {
        // 删会话主动取消：不发「后台中断」通知。
        intentionalCancelSessions.add(sessionId)
        requestQueue.clear(sessionId)
        agentNotificationCenter.clear(sessionId)
        interjectionQueue.clear(sessionId)
        pendingCompactionSessions.remove(sessionId)
        stoppedAtMs.remove(sessionId)
        val jobs = synchronized(sessionJobs) {
            listOfNotNull(sessionJobs[sessionId], commandJobs[sessionId]) +
                localJobs[sessionId].orEmpty().toList()
        }.distinct()
        if (jobs.isEmpty()) {
            clearSessionRuntimeState(sessionId)
            return
        }
        // 调用方就在该会话的运行协程内（如工具删自身会话）时不能取消/等待
        // 自己：只清队列，删除墓碑负责拦截迟到落盘，避免自等待死锁到超时。
        val selfJob = currentCoroutineContext()[Job]
        fun containsSelf(job: Job, depth: Int = 0): Boolean =
            job == selfJob || (depth < 16 && job.children.any { containsSelf(it, depth + 1) })
        val cancellable = jobs.filterNot { selfJob != null && containsSelf(it) }
        cancellable.forEach { it.cancel() }
        withTimeoutOrNull(timeoutMs) { cancellable.forEach { it.join() } }
        // 结算 job 可能在 join 期间新登记（stop 路径），再扫一轮。
        val late = synchronized(sessionJobs) {
            listOfNotNull(sessionJobs[sessionId], commandJobs[sessionId]) +
                localJobs[sessionId].orEmpty().toList()
        }.distinct().filter { it.isActive }
        val lateCancellable = late.filterNot { selfJob != null && containsSelf(it) }
        if (lateCancellable.isNotEmpty()) {
            lateCancellable.forEach { it.cancel() }
            withTimeoutOrNull(timeoutMs) { lateCancellable.forEach { it.join() } }
        }
        // 自删时 clearSessionRuntimeState 会取消调用方 job，跳过；运行时状态
        // 随该 job 自然结束的 finally 注销。
        if (selfJob == null || jobs.none { containsSelf(it) }) {
            clearSessionRuntimeState(sessionId)
        }
    }

    fun clearSessionRuntimeState(sessionId: String) {
        // 主动清运行态取消：不发「后台中断」通知。
        intentionalCancelSessions.add(sessionId)
        clearContextUsage(sessionId)
        stream.clearSession(sessionId)
        subAgentEventBus.release(sessionId)
        subAgentEventCoordinator.forgetSubAgent(sessionId)
        agentNotificationCenter.clear(sessionId)
        interjectionQueue.clear(sessionId)
        pendingCompactionSessions.remove(sessionId)
        stoppedAtMs.remove(sessionId)
        requestQueue.clear(sessionId)
        // 按身份注销：无条件 remove 会在旧 job 收尾接续已登记新补发轮时
        // 把新 job 登记摘掉，下一次发送误判空闲造成同会话双 run 并发。
        val jobsToCancel = synchronized(sessionJobs) {
            val sessionJob = sessionJobs[sessionId]
            if (sessionJob != null) sessionJobs.remove(sessionId, sessionJob)
            val externalJob = sessionJobs[externalRunKey(sessionId)]
            if (externalJob != null) {
                sessionJobs.remove(externalRunKey(sessionId), externalJob)
            }
            val commandJob = commandJobs[sessionId]
            if (commandJob != null) commandJobs.remove(sessionId, commandJob)
            // 结算令牌同步摘除：迟到结算代次校验不通过，不再落库/写状态；
            // 本地 job（结算/插话投递）一并取消，不在清运行态后迟到写回。
            settlementTokens.remove(sessionId)
            (listOfNotNull(sessionJob, externalJob, commandJob) +
                localJobs[sessionId].orEmpty()).distinct()
        }
        externalSessionIds.remove(sessionId)
        externalSessionIds.remove(externalRunKey(sessionId))
        jobsToCancel.forEach { it.cancel() }
        _runningCommandSessions.update { it - sessionId }
        _cancellingSessions.update { it - sessionId }
    }

    private suspend fun startSubAgentRun(parentSessionId: String, subSessionId: String, detail: String) {
        val workspacePath = sessionUseCase.getSessionById(parentSessionId)?.workspacePath ?: return
        try {
            executeAgentRequestStream(
                request = detail,
                projectRoot = workspacePath,
                targetSessionId = subSessionId,
                skipTitleUpdate = true
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "启动子代理失败: session=$subSessionId", e)
            notifyParentSubAgent(
                subSessionId,
                SubAgentEventType.FAILED,
                e.toUserMessage(context)
            )
        }
    }

    suspend fun notifyParentSubAgentStopped(
        parentSessionId: String,
        subSessionId: String,
        title: String,
        detail: String
    ) {
        subAgentEventCoordinator.notifyParentSubAgentStopped(parentSessionId, subSessionId, title, detail)
    }

    private fun handleBackgroundCommandFinished(event: TabFinishedEvent) {
        val sessionId = event.sourceSessionId ?: return
        val jobActive = sessionJobs[sessionId]?.isActive == true
        FileLogger.d(
            TAG,
            "handleBgFinished: eventSid=$sessionId jobActive=$jobActive state=${stream.stateOf(sessionId)}"
        )
        deliverSystemEvent(sessionId, event.toPendingNotification())
    }

    private fun deliverSystemEvent(sessionId: String, item: PendingNotification) {
        agentNotificationCenter.enqueue(sessionId, item)
        flushPendingNotifications(sessionId)
    }

    private fun TabFinishedEvent.toPendingNotification() = PendingNotification(
        kind = AgentNotificationKind.BACKGROUND_TASK,
        sourceId = tabId,
        title = title,
        outcome = if (exitCode == 0) NotificationOutcome.COMPLETED else NotificationOutcome.FAILED,
        command = command,
        exitCode = exitCode,
        tailOutput = tailOutput
    )

    /** 通知补发启动中标记：防多条收尾路径并发重复启动同一批通知。 */
    private val notificationFlushInFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * 补发待通知；返回是否已认领启动。忙时不启动，交给后续 finish 再补发。
     * 异步启动失败（解析异常/登记被拒且会话已空闲）时有界重试，不假报成功后滞留；
     * 登记被拒且会话忙时由占用方收尾的 flushPendingWork 再次补发。
     */
    private fun flushPendingNotifications(sessionId: String, attempt: Int = 0): Boolean {
        if (isSessionBusy(sessionId)) return false
        val items = agentNotificationCenter.peek(sessionId)
        if (items.isEmpty()) return false
        if (!notificationFlushInFlight.add(sessionId)) return true
        FileLogger.d(
            TAG,
            "flushPendingNotifications: sid=$sessionId items=${items.size} state=${stream.stateOf(sessionId)}"
        )
        // 异步启动空档先持有保活：旧轮次释放后服务撤下，退后台再拉起会被系统拒绝。
        runKeepalive.acquire()
        scope.launch {
            var started = false
            try {
                val workspacePath = sessionUseCase.getSessionById(sessionId)?.workspacePath.orEmpty()
                started = executeAgentRequestStream(
                    request = AgentNotificationFormatter.buildMessage(items),
                    projectRoot = workspacePath,
                    inputImages = items.flatMap { it.inputImages },
                    inputAttachments = items.flatMap { it.inputAttachments },
                    targetSessionId = sessionId,
                    notificationSeqs = items.map { it.seq }
                ) != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "通知补发启动失败: sid=$sessionId attempt=$attempt", e)
            } finally {
                notificationFlushInFlight.remove(sessionId)
                runKeepalive.release()
                if (!started && attempt < 2 && !isSessionBusy(sessionId) &&
                    agentNotificationCenter.peek(sessionId).isNotEmpty()
                ) {
                    flushPendingNotifications(sessionId, attempt + 1)
                } else if (!started && !isSessionBusy(sessionId)) {
                    // 通知已不存在/重试用完：继续接续待压缩与队列，不让它们陪滞留。
                    if (!tryStartPendingCompaction(sessionId)) processNextInQueue(sessionId)
                }
            }
        }
        return true
    }

    private suspend fun handleAgentChatRequest(request: AgentChatRequest) {
        when (request) {
            is AgentChatRequest.Send -> {
                if (sessionUseCase.getSessionById(request.sessionId) == null) return
                val mode = runCatchingCancellable { generalSettingsRepository.runMessageDeliveryMode() }
                    .getOrDefault(com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode.QUEUE)
                if (mode == com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode.INTERJECT &&
                    !request.text.trimStart().startsWith("/")
                ) {
                    interjectAgentRequest(
                        request = request.text,
                        projectRoot = request.workspacePath,
                        targetSessionId = request.sessionId,
                        skipTitleUpdate = request.skipTitleUpdate
                    )
                } else {
                    enqueueAgentRequest(
                        request = request.text,
                        projectRoot = request.workspacePath,
                        targetSessionId = request.sessionId,
                        skipTitleUpdate = request.skipTitleUpdate
                    )
                }
            }
            is AgentChatRequest.Stop -> stopAgentSession(request.sessionId)
            is AgentChatRequest.Select,
            is AgentChatRequest.SetDraft,
            is AgentChatRequest.Delete -> _uiRequests.tryEmit(request)
        }
    }

    fun executeAgentRequestStream(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String = "",
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        targetSessionId: String? = null,
        isAutoTrigger: Boolean = false,
        persistUserMessage: Boolean = true,
        skipTitleUpdate: Boolean = false,
        notificationSeqs: List<Long> = emptyList(),
        loopGuard: LoopGuardRunOptions = LoopGuardRunOptions.DEFAULT,
        isInterjectionFlush: Boolean = false,
        excludeHistoryMessageIds: Set<String> = emptySet(),
        onRejectedBeforeStart: (() -> Unit)? = null
    ): Job? {
        val sessionId = targetSessionId ?: return null
        // 会话忙时保持原有「入队」语义，等占用方结束后再解析固定的工作区上下文。
        if (isSessionBusy(sessionId)) return null
        // lastTurnRequests 只在准入登记成功时写（见下方同步段）：
        // 此前准入前就写，竞态下被拒的请求会污染防循环重试的复用参数，
        // 重试时重发的是没被接受的那条而不是真正运行的那条。
        val resolvedCommand = if (
            !isAutoTrigger && persistUserMessage && notificationSeqs.isEmpty() &&
            request.trimStart().startsWith("/")
        ) {
            slashCommandRegistry.resolve(request)
        } else {
            null
        }
        if (resolvedCommand is ResolvedCommand.Action) {
            return launchResolvedCommand(resolvedCommand, request, sessionId)
        }
        val runToken = Any()
        // 启动前被拒标记：job 体与完成回调共享。被拒时已 claim 的插话已
        // restore 回队列，完成回调不得再补发同一批（上下文仍不可用会
        // claim→restore 无界空转），只接续通知/压缩/队列。
        val rejectedBeforeStart = AtomicBoolean(false)
        // body 是否真正开始执行：LAZY job 调度前被取消时 body 永不执行，
        // 体内 notifyRejectedBeforeStart 永不触发，已 claim 的插话会随
        // 取消被吞、未消费的通知还会被完成回调立即补发拉起。标记与
        // 通知函数放 body 外，完成回调据此兜底回收。
        val bodyStarted = AtomicBoolean(false)
        val rejectedNotified = AtomicBoolean(false)
        fun notifyRejectedBeforeStart() {
            rejectedBeforeStart.set(true)
            if (!rejectedNotified.compareAndSet(false, true)) return
            onRejectedBeforeStart?.invoke()
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
        bodyStarted.set(true)
        val ownerJob = coroutineContext[Job]
        val runContext = try {
            runContextResolver.resolve(sessionId)
        } catch (e: CancellationException) {
            // 启动前被取消（还没进轮次 try/finally）：先通知调用方回收
            // 已 claim 的插话再抛；停止/回滚场景 restore 会被水位过滤。
            notifyRejectedBeforeStart()
            throw e
        } catch (e: Exception) {
            // 上下文解析非取消异常同样走被拒通道：回收已 claim 插话并
            // 显式报错，不能逃逸 launch 闪退、也不能把插话吞掉。
            FileLogger.w(TAG, "运行上下文解析失败: sid=$sessionId", e)
            notifyRejectedBeforeStart()
            rejectRun(sessionId)
            notifyParentSubAgent(
                sessionId,
                SubAgentEventType.FAILED,
                context.getString(R.string.chat_workspace_unavailable)
            )
            return@launch
        }
        if (runContext == null) {
            notifyRejectedBeforeStart()
            rejectRun(sessionId)
            notifyParentSubAgent(
                sessionId,
                SubAgentEventType.FAILED,
                context.getString(R.string.chat_workspace_unavailable)
            )
            return@launch
        }
        if (notificationSeqs.isNotEmpty() && agentNotificationCenter.peek(sessionId).none { it.seq in notificationSeqs }) {
            return@launch
        }
        withContext(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
        var bindFailed = false
        val currentSession = try {
            roomTurnPreparer.bindDefaultModel(sessionId)
        } catch (e: CancellationException) {
            notifyRejectedBeforeStart()
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "绑定默认模型失败: sid=$sessionId", e)
            bindFailed = true
            null
        }
        if (bindFailed) {
            notifyRejectedBeforeStart()
            rejectRun(sessionId)
            notifyParentSubAgent(
                sessionId,
                SubAgentEventType.FAILED,
                context.getString(R.string.chat_workspace_unavailable)
            )
            return@withContext
        }

        FileLogger.d(TAG, "stream start: sid=$sessionId prevState=${stream.stateOf(sessionId)} isAutoTrigger=$isAutoTrigger")
        stream.setState(sessionId, AgentUIState.Streaming)

        val isSubSession = currentSession?.parentId != null
        var turnSucceeded = false
        var goalActiveAtTurn = false
        var pendingTitleRequest: (() -> Unit)? = null
        fun startPendingTitle() {
            val start = pendingTitleRequest ?: return
            pendingTitleRequest = null
            start()
        }
        // 插话补发轮次同样不落库，但它是用户输入而非目标续跑，不能按目标轮次计空转。
        val isGoalTurn = isAutoTrigger && !persistUserMessage && !isInterjectionFlush
        if (isGoalTurn) {
            // 目标续跑入队后、真正启动前复查：期间用户暂停/清除/目标完成时
            // 不再拉起这一轮（入队时检查与启动之间隔着排队与异步解析）。
            val latest = sessionUseCase.getSessionById(sessionId)
            if (latest?.goal.isNullOrBlank() || latest?.goalStatus != GoalStatus.ACTIVE) {
                stream.setState(sessionId, AgentUIState.Idle)
                return@withContext
            }
        }
        val tracker = TurnReasoningTracker(stream, sessionId)
        val collector = RoomTurnCollector(
            sessionId = sessionId,
            isSubSession = isSubSession,
            context = context,
            stream = stream,
            tracker = tracker,
            messagePersistenceUseCase = messagePersistenceUseCase,
            chatSessionRepository = chatSessionRepository,
            startPendingTitle = ::startPendingTitle,
            onSubAgentEvent = { type, detail, errorCode -> notifyParentSubAgent(sessionId, type, detail, errorCode) },
            onFailed = { error -> runNotifier.notifyRunFailed(sessionId, modelRequest, error) },
            onCompleted = { runNotifier.notifyCompletedInBackground(modelRequest, sessionId) }
        )
        var runStatus = "success"
        var runError: String? = null
        try {
            agentRunStateStore.started(sessionId)
            var skillHash: String? = null
            if (resolvedCommand is ResolvedCommand.SkillCommand) {
                val bound = slashCommandRegistry.resolveInCurrentContext(resolvedCommand) as? ResolvedCommand.SkillCommand
                if (bound == null) {
                    messagePersistenceUseCase.persist(sessionId, MessageRole.USER, request, attachments = inputAttachments)
                    messagePersistenceUseCase.persist(
                        sessionId, MessageRole.ASSISTANT,
                        context.getString(R.string.chat_skill_unavailable_in_workspace, resolvedCommand.name),
                        isContextExcluded = true
                    )
                    stream.setState(sessionId, AgentUIState.Idle)
                    return@withContext
                }
                skillHash = SessionSkills.hash(bound.skill.instructions)
                val events = messageRepository.getSkillEvents(sessionId)
                val activation = SessionSkills.activation(events, bound.name, skillHash)
                if (activation != SessionSkills.Activation.ENABLED) {
                    val updated = activation == SessionSkills.Activation.UPDATED
                    val label = if (updated) R.string.chat_skill_updated else R.string.chat_skill_already_enabled
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, context.getString(label, bound.name), Toast.LENGTH_SHORT).show()
                    }
                    if (!updated && bound.args.isEmpty() && inputAttachments.isEmpty() && inputImages.isEmpty()) {
                        stream.setState(sessionId, AgentUIState.Idle)
                        return@withContext
                    }
                }
            }
            val setup = roomTurnPreparer.prepare(
                scope = scope,
                sessionId = sessionId,
                runContext = runContext,
                runId = runToken.toString(),
                currentSession = currentSession,
                request = request,
                modelRequest = modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                inputImages = inputImages,
                inputAttachments = inputAttachments,
                isAutoTrigger = isAutoTrigger,
                persistUserMessage = persistUserMessage,
                skipTitleUpdate = skipTitleUpdate,
                notificationSeqs = notificationSeqs,
                skillHash = skillHash,
                loopGuard = loopGuard,
                excludeHistoryMessageIds = excludeHistoryMessageIds
            )
            pendingTitleRequest = setup.pendingTitleRequest
            goalActiveAtTurn = setup.turn.goalActive
            workflowRegistry.resolve(setup.session?.workflowId).executeEvents(
                userRequest = modelRequest,
                context = setup.turn.context,
                tools = setup.turn.tools
            ).collect { event -> collector.onEvent(event) }
            turnSucceeded = !collector.failed
            // 正常结束一轮且没有目标续跑时，把 AI 忘记更新的剩余待办统一打勾，避免界面停留在未完成状态。
            val goalCompleted = !goalActiveAtTurn ||
                sessionUseCase.getSessionById(sessionId)?.goalStatus == GoalStatus.COMPLETED
            if (!isSubSession && goalCompleted && !collector.failed) {
                runCatchingCancellable { todoRepository.completeRemaining(sessionId, System.currentTimeMillis()) }
            }

            sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
            val finishedState = stream.stateOf(sessionId)
            if (!collector.failed && (finishedState is AgentUIState.Loading || finishedState is AgentUIState.Streaming)) {
                stream.setState(sessionId, AgentUIState.Result(WorkflowStatus.SUCCESS))
                stream.markCompleted(sessionId)
            }

        } catch (e: CancellationException) {
            val cancelledState = stream.stateOf(sessionId)
            val isOwnJob = sessionJobs[sessionId] == ownerJob
            FileLogger.d(TAG, "stream cancelled: sid=$sessionId isOwnJob=$isOwnJob state=$cancelledState")
            if (isOwnJob && (cancelledState is AgentUIState.Loading || cancelledState is AgentUIState.Streaming)) {
                stream.setState(sessionId, AgentUIState.Idle)
                stream.unmarkCompleted(sessionId)
            }
            if (goalActiveAtTurn) {
                withContext(NonCancellable) {
                    // NonCancellable 清理块内刻意吞取消：目标状态必须落下，
                    // 不能被 DB 调用抛出的 CancellationException 打断收尾。
                    runCatching { sessionUseCase.updateGoalStatus(sessionId, GoalStatus.PAUSED) }
                }
            }
            runStatus = "cancelled"
            // 后台被中断（非用户主动停止/删会话等主动取消）发通知；
            // 正在前台看该会话时 RunNotifier 内部抑制，不打扰。
            if (isOwnJob && stoppedAtMs[sessionId] == null &&
                sessionId !in intentionalCancelSessions
            ) {
                runCatching { runNotifier.notifyRunInterrupted(sessionId, modelRequest) }
            }
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "executeAgentRequestStream 失败: request=$request", e)
            runStatus = "error"
            runError = e.toUserMessage(context)
            stream.setState(sessionId, AgentUIState.Error(e.toUserMessage(context)))
            stream.unmarkCompleted(sessionId)
            if (isSubSession) {
                runCatchingCancellable {
                    notifyParentSubAgent(sessionId, SubAgentEventType.FAILED, e.toUserMessage(context))
                }
            }
            if (!collector.failed) {
                runCatching {
                    runNotifier.notifyRunFailed(sessionId, modelRequest, runError ?: e.toUserMessage(context))
                }
            }
        } finally {
            if (sessionId !in rewindingSessions.value) {
                runCatching { startPendingTitle() }
                    .onFailure { FileLogger.w(TAG, "收尾启动标题生成失败: sid=$sessionId", it) }
            }
            val canContinue = synchronized(sessionJobs) {
                val registered = sessionJobs[sessionId]
                if (registered !== ownerJob) {
                    if (registered == null && agentRunStateStore.snapshot(sessionId)?.running == true) {
                        agentRunStateStore.finished(sessionId, runStatus, runError)
                    }
                    return@synchronized false
                }
                if (isSubSession) subAgentEventBus.release(sessionId)
                stream.resetTurnState(sessionId)
                stream.finishRun(sessionId, runToken, System.currentTimeMillis())

                val finishState = stream.stateOf(sessionId)
                val finishStatus = when {
                    runStatus != "success" -> runStatus
                    finishState is AgentUIState.Error -> "error"
                    else -> "success"
                }
                val finishError = runError ?: (finishState as? AgentUIState.Error)?.message
                agentRunStateStore.finished(sessionId, finishStatus, finishError)
                val idle = finishState !is AgentUIState.Loading && finishState !is AgentUIState.Streaming
                if (idle && finishState !is AgentUIState.Error) stream.setState(sessionId, AgentUIState.Idle)
                sessionJobs.remove(sessionId)
                idle && sessionId !in rewindingSessions.value
            }
            if (canContinue) {
                // 插话兜底：本轮没有下一次模型请求可注入时（最终回复后入队、
                // 报错结束、迭代上限等）补发一轮。停止前插入的已在点停止时被
                // 丢弃水位过滤，这里只会补发停止后新发的；非用户停止的取消
                // （stoppedAtMs 已在新轮登记时清除）不补发，避免复活被取消的运行。
                // 补发成功则目标续跑/队列交给补发轮收尾。
                // finally 接续逐步隔离：任一步抛错不能替换本轮结果逃逸闪退，
                // 也不能挡住后面的通知/目标/队列接续。
                val interjectionFlushed = if (runStatus == "cancelled" && stoppedAtMs[sessionId] == null) {
                    false
                } else {
                    runCatching { flushPendingInterjections(sessionId) }
                        .onFailure { if (it is CancellationException) throw it; FileLogger.w(TAG, "收尾补发插话失败: sid=$sessionId", it) }
                        .getOrDefault(false)
                }
                if (!interjectionFlushed) {
                    if (notificationSeqs.isEmpty() || agentNotificationCenter.peek(sessionId).none { it.seq in notificationSeqs }) {
                        runCatching { flushPendingNotifications(sessionId) }
                            .onFailure { if (it is CancellationException) throw it; FileLogger.w(TAG, "收尾补发通知失败: sid=$sessionId", it) }
                    }
                    if (turnSucceeded) {
                        runCatchingCancellable { goalCoordinator.maybeQueueGoalContinuation(sessionId, isGoalTurn, collector.turnHadActivity) }
                    } else if (goalActiveAtTurn && runStatus != "cancelled") {
                        // 目标 Pro 模式：轮次失败不结束目标，退避后保留上下文自动重试（Pro 关时内部直接返回）。
                        runCatchingCancellable {
                            goalCoordinator.maybeQueueGoalProRetry(
                                sessionId,
                                collector.failureText ?: runError,
                                collector.failureReasonCode
                            )
                        }
                    }
                    val compactionStarted = runCatching { tryStartPendingCompaction(sessionId) }
                        .onFailure { if (it is CancellationException) throw it; FileLogger.w(TAG, "收尾启动待压缩失败: sid=$sessionId", it) }
                        .getOrDefault(false)
                    if (!compactionStarted) {
                        runCatching { processNextInQueue(sessionId) }
                            .onFailure { if (it is CancellationException) throw it; FileLogger.w(TAG, "收尾消费队列失败: sid=$sessionId", it) }
                    }
                }
            }
        }
        }
    }
        // LAZY job 在 start() 前 isActive 为 false，登记与启动必须在同一把锁内完成，其他入口才不会在空档里误判空闲。
        synchronized(sessionJobs) {
            if (isSessionBusy(sessionId)) {
                job.cancel()
                return null
            }
            sessionJobs[sessionId] = job
            trackLocalJob(sessionId, job)
            if (persistUserMessage) {
                lastTurnRequests[sessionId] = LastTurnRequest(
                    request = request,
                    modelRequest = modelRequest,
                    currentFile = currentFile,
                    selectedCode = selectedCode,
                    projectRoot = projectRoot,
                    inputImages = inputImages,
                    inputAttachments = inputAttachments
                )
                stream.clearLoopInterruption(sessionId)
            }
            // 新轮登记即清掉上一次停止标记：本轮若被非用户路径取消，
            // 收尾不能凭旧标记补发插话复活。
            stoppedAtMs.remove(sessionId)
            intentionalCancelSessions.remove(sessionId)
            _rewindContextUsages.update { it - sessionId }
            stream.startRun(sessionId, runToken)
            // 登记时同步保活（不等 job 体内异步解析），结束配对释放；
            // processNext 先启动下一轮 acquire，计数不归零、无保活空档。
            runKeepalive.acquire()
            job.invokeOnCompletion {
                try {
                    val removed = sessionJobs.remove(sessionId, job)
                    _cancellingSessions.update { it - sessionId }
                    stream.finishRun(sessionId, runToken)
                    // finally 收尾状态异常（canContinue=false）时插话/通知/待压缩/队列
                    // 不能滞留：登记确由本 job 移除时在此统一接续（finally 已接续并
                    // 登记新 job 时 removed=false，不重复）。启动前被拒的补发轮
                    // 已 restore 插话，此处跳过插话项防无界重补发回路。
                    if (removed) {
                        if (!bodyStarted.get()) {
                            // 调度前取消：回收已 claim 的插话（停止/回滚场景
                            // restore 被水位过滤），且不补发插话/通知——
                            // 通知尚未消费，立即补发等于拉起刚停掉的轮次；
                            // 待压缩/队列照常接续不滞留。
                            runCatching { notifyRejectedBeforeStart() }
                                .onFailure { FileLogger.w(TAG, "调度前取消回收插话失败: sid=$sessionId", it) }
                            flushPendingWork(
                                sessionId,
                                includeInterjections = false,
                                includeNotifications = false
                            )
                        } else {
                            flushPendingWork(
                                sessionId,
                                includeInterjections = !rejectedBeforeStart.get()
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    // 完成回调不在协程里、无可取消的当前 job，重抛只会
                    // 变未捕获异常闪退；记录并保留队列/插话原状，等下次
                    // 外部触发接续。协程内的取消已在各接续入口原样上抛。
                    FileLogger.w(TAG, "运行完成回调被取消: sid=$sessionId", e)
                } catch (e: Exception) {
                    FileLogger.w(TAG, "运行完成回调失败: sid=$sessionId", e)
                    stream.setState(sessionId, AgentUIState.Error(context.getString(R.string.chat_run_start_failed)))
                } finally {
                    runCatching { runKeepalive.release() }
                        .onFailure { FileLogger.w(TAG, "运行保活释放失败: sid=$sessionId", it) }
                }
            }
            job.start()
        }
        return job
    }

    /**
     * 外部会话单轮执行：复用保活、`sessionJobs` 互斥与取消、`agentStates`、流式内容、工具进度与
     * `AgentWorkflowRegistry` 路由，但不写入 Room 数据库（`chatSessionRepository` / `messageRepository` / `checkpointManager`）。
     */
    fun launchExternalTurn(
        externalSessionId: String,
        workflowId: String?,
        request: String,
        workspacePath: String,
        history: List<AgentMessage> = emptyList(),
        providerId: String? = null,
        model: String? = null,
        mode: AgentMode = AgentMode.BUILD,
        workflowState: String? = null,
        sessionRef: SessionRef = SessionRef.External(owner = "plugin", opaqueId = externalSessionId),
        workspaceId: String? = null,
        backendId: String? = null,
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        onCommittedEvent: suspend (AgentEvent) -> Unit = {},
        onFinished: suspend (succeeded: Boolean) -> Unit = {}
    ): Job {
        val runKey = externalRunKey(externalSessionId)
        // LAZY job 启动前 isActive=false：以未完成判定占用，防登记空档登记第二个运行互相覆盖。
        sessionJobs[runKey]?.takeIf { !it.isCompleted }?.let { return it }
        val runToken = Any()
        val runContext = runContextResolver.resolveExternal(workspacePath, workspaceId, backendId)
            ?: return rejectRun(externalSessionId)
        // 调度前取消时 body/finally 永不执行：登记清理与 onFinished 必须
        // 由完成回调兜底，且 onFinished 全程恰好一次（调用方靠它清
        // thinking 并续接订阅，漏调即外部会话静默冻结）。
        val bodyStarted = AtomicBoolean(false)
        val onFinishedCalled = AtomicBoolean(false)
        val job: Job = synchronized(sessionJobs) {
            sessionJobs[runKey]?.takeIf { !it.isCompleted }?.let { return it }
            externalSessionIds.add(runKey)
            stream.startRun(externalSessionId, runToken)
            stream.setState(externalSessionId, AgentUIState.Streaming)
            runKeepalive.acquire()
            scope.launch(
                context = BackendExecutionContext.bind(runContext.backend, runContext.workspace),
                start = CoroutineStart.LAZY
            ) {
                bodyStarted.set(true)
                var turnSucceeded = false
                var runStatus = "success"
                var runError: String? = null
                try {
                    agentRunStateStore.started(externalSessionId)
                    val tracker = TurnReasoningTracker(stream, externalSessionId)
                    val collector = ExternalTurnCollector(
                        sessionId = externalSessionId,
                        stream = stream,
                        tracker = tracker,
                        onCommittedEvent = onCommittedEvent
                    )
                    val prepared = turnContextFactory.forExternalTurn(
                        sessionId = externalSessionId,
                        runId = runToken.toString(),
                        sessionRef = sessionRef,
                        request = request,
                        history = history,
                        inputImages = inputImages,
                        inputAttachments = inputAttachments,
                        providerId = providerId,
                        model = model,
                        mode = mode,
                        workflowState = workflowState,
                        workspacePath = runContext.workspacePath,
                        browserToken = runContext.browserToken,
                        persistence = turnContextFactory.externalPersistence(onCommittedEvent)
                    )

                    workflowRegistry.resolve(workflowId).executeEvents(
                        userRequest = request,
                        context = prepared.context,
                        tools = prepared.tools
                    ).collect { event -> collector.onEvent(event) }
                    turnSucceeded = !collector.failed
                    val finishedState = stream.stateOf(externalSessionId)
                    if (!collector.failed && (finishedState is AgentUIState.Loading || finishedState is AgentUIState.Streaming)) {
                        stream.setState(externalSessionId, AgentUIState.Result(WorkflowStatus.SUCCESS))
                        stream.markCompleted(externalSessionId)
                    }
                } catch (e: CancellationException) {
                    turnSucceeded = false
                    val cancelledState = stream.stateOf(externalSessionId)
                    val isOwnJob = sessionJobs[runKey] == coroutineContext[Job]
                    if (isOwnJob && (cancelledState is AgentUIState.Loading || cancelledState is AgentUIState.Streaming)) {
                        stream.setState(externalSessionId, AgentUIState.Idle)
                        stream.unmarkCompleted(externalSessionId)
                    }
                    runStatus = "cancelled"
                    throw e
                } catch (e: Exception) {
                    turnSucceeded = false
                    FileLogger.e(TAG, "launchExternalTurn 失败: sid=$externalSessionId request=$request", e)
                    runStatus = "error"
                    runError = e.toUserMessage(context)
                    stream.setState(externalSessionId, AgentUIState.Error(runError))
                    stream.unmarkCompleted(externalSessionId)
                } finally {
                    val isOwnJob = synchronized(sessionJobs) {
                        val own = sessionJobs[runKey] == coroutineContext[Job]
                        if (own) {
                            sessionJobs.remove(runKey)
                            externalSessionIds.remove(runKey)
                        }
                        own
                    }
                    stream.resetTurnState(externalSessionId)
                    if (isOwnJob) {
                        stream.finishRun(externalSessionId, runToken, System.currentTimeMillis())
                    }

                    val finishState = stream.stateOf(externalSessionId)
                    val finishStatus = when {
                        runStatus != "success" -> runStatus
                        finishState is AgentUIState.Error -> "error"
                        else -> "success"
                    }
                    val finishError = runError ?: (finishState as? AgentUIState.Error)?.message
                    agentRunStateStore.finished(externalSessionId, finishStatus, finishError)

                    val currentState = stream.stateOf(externalSessionId)
                    if (currentState !is AgentUIState.Error &&
                        currentState !is AgentUIState.Loading &&
                        currentState !is AgentUIState.Streaming
                    ) {
                        stream.setState(externalSessionId, AgentUIState.Idle)
                    }
                    if (onFinishedCalled.compareAndSet(false, true)) {
                        withContext(NonCancellable) {
                            // NonCancellable finally 内刻意吞取消：回调抛
                            // CancellationException 不能替换本轮终态。
                            runCatching { onFinished(turnSucceeded) }
                                .onFailure {
                                    FileLogger.w(TAG, "launchExternalTurn onFinished 回调失败: sid=$externalSessionId", it)
                                }
                        }
                    }
                }
            }.also { created ->
                sessionJobs[runKey] = created
                created.invokeOnCompletion {
                    // 外部会话停止时登记的 cancelling 必须在此清除，否则同 id
                    // 再打开会永久误报「正在停止上一轮」且集合只增不删。
                    // 回调里抛错即未捕获异常，逐步隔离，保活释放放最后必达。
                    try {
                        _cancellingSessions.update { it - externalSessionId - runKey }
                        stream.finishRun(externalSessionId, runToken)
                        if (!bodyStarted.get()) {
                            // 调度前取消：body finally 的注销永不执行，按
                            // 身份摘登记（新一轮已登记时不误删其外部标记），
                            // 状态从登记时的 Streaming 归 Idle，并补调
                            // onFinished(false) 让调用方清 thinking/续订阅。
                            val removedOwn = sessionJobs.remove(runKey, created)
                            if (removedOwn) {
                                externalSessionIds.remove(runKey)
                                val state = stream.stateOf(externalSessionId)
                                if (state is AgentUIState.Loading ||
                                    state is AgentUIState.Streaming
                                ) {
                                    stream.setState(externalSessionId, AgentUIState.Idle)
                                    stream.unmarkCompleted(externalSessionId)
                                }
                            }
                            if (onFinishedCalled.compareAndSet(false, true)) {
                                scope.launch {
                                    try {
                                        onFinished(false)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        FileLogger.w(TAG, "launchExternalTurn onFinished 回调失败: sid=$externalSessionId", e)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        FileLogger.w(TAG, "外部运行完成回调失败: sid=$externalSessionId", e)
                    } finally {
                        runCatching { runKeepalive.release() }
                            .onFailure { FileLogger.w(TAG, "外部运行保活释放失败: sid=$externalSessionId", it) }
                    }
                }
                // 登记与启动同锁：锁外 start 的空档里第二个调用会误判空闲再登记一个。
                created.start()
            }
        }
        return job
    }

    private fun enqueueGoalTurn(sessionId: String, workspacePath: String, prompt: String) {
        enqueueAgentRequest(
            request = prompt,
            modelRequest = prompt,
            projectRoot = workspacePath,
            isAutoTrigger = true,
            persistUserMessage = false,
            targetSessionId = sessionId
        )
    }

    private companion object {
        const val TAG = "AgentRunManager"
    }
}
