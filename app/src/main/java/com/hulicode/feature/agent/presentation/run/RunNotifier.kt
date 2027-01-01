package com.hulicode.feature.agent.presentation.run

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.notification.AgentPushNotifier
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.run.runCollectorLoop
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.hulicode.feature.agent.domain.tool.mode.requiresInAppConfirmation
import com.hulicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.RunningToolOutput
import com.hulicode.feature.agent.presentation.component.superIslandText
import com.hulicode.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.hulicode.feature.agent.presentation.notification.ApprovalQuestionOption
import com.hulicode.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.hulicode.feature.agent.presentation.notification.AgentFloatingWindowManager
import com.hulicode.feature.agent.presentation.notification.AgentLiveNotificationManager
import com.hulicode.feature.agent.presentation.notification.FloatingStatusKind
import com.hulicode.feature.agent.presentation.notification.NotificationSessionIntent
import com.hulicode.feature.agent.presentation.notification.VisibleSessionTracker
import com.hulicode.feature.agent.presentation.notification.notificationChannelBlocked
import com.hulicode.feature.agent.presentation.notification.notificationChannelImportance
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行通知：实时进度（Android 16 Live Updates）、阻塞等待审批、后台完成提醒三类系统通知。
 *
 * 只读取运行态并交给各通知管理器渲染；运行态的来源由 [AgentRunManager] 在进程级启动时交入。
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@Singleton
class RunNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sessionUseCase: SessionUseCase,
    private val toolPermissionManager: ToolPermissionManager,
    private val askUserQuestionManager: AskUserQuestionManager,
    private val planApprovalManager: PlanApprovalManager,
    private val agentNotificationPreferences: AgentNotificationPreferences,
    private val agentLiveNotificationManager: AgentLiveNotificationManager,
    private val agentFloatingWindowManager: AgentFloatingWindowManager,
    private val agentApprovalNotificationManager: AgentApprovalNotificationManager,
    private val agentPushNotifier: AgentPushNotifier,
    private val visibleSessionTracker: VisibleSessionTracker
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler())

    private data class ApprovalEntry(
        val sessionId: String,
        val kind: ApprovalKind,
        val requestId: String?,
        val summary: String = "",
        val details: String = "",
        val requiresInAppConfirmation: Boolean = false,
        val questionOptions: List<ApprovalQuestionOption> = emptyList()
    )

    /** 审批文案进通知前脱敏：命令/参数里可能内嵌明文令牌。 */
    private fun redactApprovalText(text: String): String =
        com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
            .redactInlineSecrets(text)

    private data class RunningSnapshot(
        val states: Map<String, AgentUIState>,
        val tools: Map<String, Map<String, RunningToolOutput>>,
        val preparing: Map<String, String>,
        val compacting: Map<String, Boolean>,
        val approvals: Set<String>,
        val cancelling: Set<String>,
        val retrying: Set<String>
    ) {
        /** 岛文案投影：运行会话集合 + 工具名/参数 + 准备/压缩/审批/停止/重试，排除流式内容与工具输出。 */
        fun projection(): List<Any?> = listOf(
            states.filterValues { it is AgentUIState.Loading || it is AgentUIState.Streaming }.keys,
            tools.mapValues { (_, byId) -> byId.values.map { it.toolName to it.toolArgs } },
            preparing,
            compacting,
            approvals,
            cancelling,
            retrying
        )
    }

    /** 会话标题短时缓存，避免每次状态刷新都查库；子代理会话缓存为 null 标题。多协程并发读写用并发容器。 */
    private val titleCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, Long>>()

    private suspend fun sessionTitle(sessionId: String): String? {
        val now = System.currentTimeMillis()
        titleCache[sessionId]?.let { (title, at) ->
            if (now - at < TITLE_CACHE_TTL_MS) return title
        }
        val session = sessionUseCase.getSessionById(sessionId)
        val title = session?.takeIf { it.parentId == null }?.title
            ?.ifBlank { context.getString(R.string.chat_default_session_title) }
        if (titleCache.size > 64) titleCache.clear()
        titleCache[sessionId] = title to now
        return title
    }

    /** 订阅通知开关与待审批会话；由 [AgentRunManager.start] 的幂等入口调用一次。 */
    fun start() {
        // 长驻收集器统一走重启环：任一处理异常此前直接终止收集协程，
        // 通知/超级岛静默冻结且 started 幂等挡住重启。
        scope.launch {
            runCollectorLoop("超级岛开关") {
                // 超级岛/实时通知任一开关变化都按当前运行态重渲染：关时 render
                // 内部隐藏/降级、开时立即恢复。绝不能在关时清空运行列表——
                // 运行态按状态去重，状态不变不会重推，再开开关岛就恢复不了。
                combine(
                    agentNotificationPreferences.superIslandEnabled,
                    agentNotificationPreferences.liveNotificationEnabled
                ) { island, live -> island to live }
                    .collectLatest { agentLiveNotificationManager.refresh() }
            }
        }

        scope.launch {
            runCollectorLoop("审批通知开关") {
                // 同理：审批开关关只隐藏不清空待审批列表，再开立即恢复。
                agentNotificationPreferences.approvalNotificationEnabled.collectLatest {
                    agentApprovalNotificationManager.refresh()
                }
            }
        }

        scope.launch {
            // 已推送 key 放重启环外：收集重启重放当前审批时不重复外推。
            val pushedApprovalKeys = mutableSetOf<String>()
            runCollectorLoop("待审批聚合") {
            combine(
                toolPermissionManager.pendingRequests,
                askUserQuestionManager.pendingQuestion,
                planApprovalManager.pendingApprovals
            ) { permissionRequests, question, plans ->
                // 按条目而非按会话聚合：同一会话同时有权限+提问+计划、
                // 同会话多个授权、或多个会话各自等计划审批时，按会话
                // 聚合会把后面的审批整条吞掉（会话集合不变时连发射都没有）。
                buildList {
                    permissionRequests.forEach { request ->
                        request.sessionId.takeIf { it.isNotBlank() }?.let { sid ->
                            // 摘要/详情/强确认标记一并带上：此前只传通用标签，
                            // 通知栏点「允许」时看不到改什么（盲批）。
                            add(
                                ApprovalEntry(
                                    sid, ApprovalKind.PERMISSION, request.id,
                                    summary = redactApprovalText(request.summary),
                                    details = redactApprovalText(request.details),
                                    // 强确认标记：本地通知与桥接/插件同口径不挂允许，须回 App。
                                    requiresInAppConfirmation = request.requiresInAppConfirmation ||
                                        request.details.length > 1200 ||
                                        request.summary.length > 1200
                                )
                            )
                        }
                    }
                    question?.sessionId?.takeIf { it.isNotBlank() }?.let { sid ->
                        add(
                            ApprovalEntry(
                                sid, ApprovalKind.QUESTION, question.id,
                                summary = redactApprovalText(
                                    question.questions.joinToString("；") { it.question }
                                ),
                                // 单问题单选且选项 ≤3：通知按钮直接作答。
                                // label+description 都带上进正文计预算并展示，
                                // 只带 label 会让用户看不到选项含义就作答。
                                questionOptions = question.questions.singleOrNull()
                                    ?.takeIf { !it.multiSelect && it.options.size in 1..3 }
                                    ?.options?.map { option ->
                                        ApprovalQuestionOption(
                                            label = redactApprovalText(option.label),
                                            description = redactApprovalText(option.description)
                                        )
                                    } ?: emptyList()
                            )
                        )
                    }
                    plans.forEach { plan ->
                        plan.sessionId?.takeIf { it.isNotBlank() }?.let { sid ->
                            add(
                            ApprovalEntry(
                                sid, ApprovalKind.PLAN, plan.id,
                                // 计划通知显示完整内容：摘要取首行，详情带全文；
                                // 超长或批准后恢复 AUTO 时不挂批准按钮，须回 App。
                                summary = redactApprovalText(
                                    plan.reason.lineSequence().firstOrNull().orEmpty()
                                ),
                                details = redactApprovalText(plan.reason),
                                requiresInAppConfirmation = plan.requiresInAppConfirmation()
                            )
                        )
                        }
                    }
                }
            }.distinctUntilChanged().collect { entries ->
                val pending = entries.mapNotNull { entry ->
                    val session = sessionUseCase.getSessionById(entry.sessionId)
                        ?: return@mapNotNull null
                    val labelRes = when (entry.kind) {
                        ApprovalKind.PERMISSION -> R.string.notification_approval_label_permission
                        ApprovalKind.QUESTION -> R.string.notification_approval_label_question
                        ApprovalKind.PLAN -> R.string.notification_approval_label_plan
                    }
                    AgentApprovalNotificationManager.PendingApproval(
                        sessionId = entry.sessionId,
                        sessionTitle = session.title.ifBlank { context.getString(R.string.chat_default_session_title) },
                        label = context.getString(labelRes),
                        kind = entry.kind,
                        requestId = entry.requestId,
                        summary = entry.summary,
                        details = entry.details,
                        requiresInAppConfirmation = entry.requiresInAppConfirmation,
                        questionOptions = entry.questionOptions
                    )
                }
                agentApprovalNotificationManager.update(pending)
                val keys = pending.map { "${it.sessionId}:${it.kind}:${it.requestId.orEmpty()}:${it.label}" }
                val fresh = pending.filter { "${it.sessionId}:${it.kind}:${it.requestId.orEmpty()}:${it.label}" !in pushedApprovalKeys }
                pushedApprovalKeys.retainAll(keys.toSet())
                pushedApprovalKeys.addAll(keys)
                fresh.forEach { item ->
                    scope.launch {
                        runCatchingCancellable {
                            // 外部推送（webhook/邮件）只带标签不带详情；强确认明示须回 App。
                            agentPushNotifier.notifyApprovalRequired(
                                item.sessionTitle,
                                if (item.requiresInAppConfirmation && item.kind == ApprovalKind.PLAN) {
                                    item.label + " · " +
                                        context.getString(R.string.notification_approval_in_app_only)
                                } else {
                                    item.label
                                }
                            )
                        }.onFailure { FileLogger.w(TAG, "发送审批消息推送失败", it) }
                    }
                }
            }
            }
        }
    }

    /** 订阅运行中的会话状态，节流后刷新实时通知。 */
    fun observeRunningSessions(
        agentStates: StateFlow<Map<String, AgentUIState>>,
        runningTools: StateFlow<Map<String, Map<String, RunningToolOutput>>>,
        preparingTools: StateFlow<Map<String, String>>,
        compactingSessions: StateFlow<Map<String, Boolean>>,
        cancellingSessions: StateFlow<Set<String>>,
        retryingSessions: Flow<Set<String>>
    ) {
        scope.launch {
          runCollectorLoop("运行中会话通知") {
            // 先投影去重再采样：流式 token 高频变更 agentStates，此前
            // debounce(500) 在 token 间隔 <500ms 时永远等不到静默期，
            // 超级岛整轮不出现/状态冻结（debounce 饿死）。投影只保留
            // 岛文案相关字段，内容增量不触发；sample 保证持续变化时
            // 也每 500ms 发射最新状态。
            // 审批/停止/重试三组会话标记先合并，避免 combine 超过五路。
            // 停止与重试必须接真实状态：此前写死 false，设置文案宣称的
            // 「正在停止/正在重试」在岛上永远显示不出来。
            val flags = combine(
                approvalSessionIds(),
                cancellingSessions,
                retryingSessions
            ) { approvals, cancelling, retrying -> Triple(approvals, cancelling, retrying) }
            combine(
                agentStates,
                runningTools,
                preparingTools,
                compactingSessions,
                flags
            ) { states, tools, preparing, compacting, flagTriple ->
                RunningSnapshot(
                    states, tools, preparing, compacting,
                    flagTriple.first, flagTriple.second, flagTriple.third
                )
            }.distinctUntilChanged { old, new -> old.projection() == new.projection() }
                .sample(500)
                .map { (states, tools, preparing, compacting, approvals, cancelling, retrying) ->
                states.filterValues { it is AgentUIState.Loading || it is AgentUIState.Streaming }
                    .keys
                    .associateWith { sid ->
                        val activeTool = tools[sid]?.values?.lastOrNull()?.takeIf { it.toolName.isNotBlank() }
                        // 超级岛文案推导：状态主干 + 细节（文件名/MCP 服务器·工具/命令），
                        // 系统岛显示与状态推导一致。
                        val islandText = superIslandText(
                            isBusy = true,
                            runningToolName = activeTool?.toolName,
                            runningToolArgs = activeTool?.toolArgs,
                            preparingTool = preparing[sid],
                            pluginThinkingLabel = null,
                            isCompacting = compacting[sid] == true,
                            awaitingApproval = sid in approvals,
                            isCancelling = sid in cancelling,
                            runningToolCount = tools[sid]?.size ?: 0,
                            isRetrying = sid in retrying
                        )
                        val label = when {
                            islandText == null -> context.getString(R.string.chat_status_thinking)
                            islandText.labelRes == 0 -> islandText.detail.orEmpty()
                            islandText.detail.isNullOrBlank() -> context.getString(islandText.labelRes)
                            else -> "${context.getString(islandText.labelRes)} · ${islandText.detail}"
                        }
                        val kind = when {
                            sid in approvals -> FloatingStatusKind.APPROVAL
                            compacting[sid] == true -> FloatingStatusKind.COMPACTING
                            activeTool != null || preparing[sid] != null -> FloatingStatusKind.TOOL
                            else -> FloatingStatusKind.THINKING
                        }
                        label to kind
                    }
            }.distinctUntilChanged()
                .collect { statusMap ->
                    val running = statusMap.mapNotNull { (sid, labelKind) ->
                        val (label, kind) = labelKind
                        val title = sessionTitle(sid) ?: return@mapNotNull null
                        AgentLiveNotificationManager.RunningSession(
                            sessionId = sid,
                            title = title,
                            statusLabel = label,
                            kind = kind
                        )
                    }
                    agentLiveNotificationManager.update(running)
                    agentFloatingWindowManager.update(running)
                }
          }
        }
    }

    /** 一轮完成时弹系统完成通知，并发送外部消息推送（跳过子代理会话）。 */
    suspend fun notifyCompletedInBackground(userRequest: String, sessionId: String? = null) {
        val session = sessionId?.let { sid ->
            runCatchingCancellable { sessionUseCase.getSessionById(sid) }.getOrNull()
        }
        if (session?.parentId != null) return
        val title = session?.title?.ifBlank { context.getString(R.string.chat_default_session_title) }
            ?: context.getString(R.string.chat_default_session_title)
        agentFloatingWindowManager.showTransient(
            sessionId, title,
            context.getString(R.string.agent_complete_notification_title),
            FloatingStatusKind.DONE
        )
        if (shouldNotifyResult(sessionId) && agentNotificationPreferences.isSoundEnabled()) {
            showResultNotification(
                sessionId = sessionId,
                title = context.getString(R.string.agent_complete_notification_title),
                body = context.getString(R.string.agent_complete_notification_session_body, title)
            )
        }
        if (sessionId != null) {
            scope.launch {
                runCatchingCancellable { agentPushNotifier.notifyAgentCompleted(title, userRequest) }
                    .onFailure { FileLogger.w(TAG, "发送完成消息推送失败", it) }
            }
        }
    }

    /** 一轮异常失败时发送外部消息推送（跳过子代理会话）。 */
    fun notifyRunFailed(sessionId: String, userRequest: String, error: String) {
        scope.launch {
            val session = runCatchingCancellable { sessionUseCase.getSessionById(sessionId) }.getOrNull()
            if (session?.parentId != null) return@launch
            val title = session?.title?.ifBlank { context.getString(R.string.chat_default_session_title) }
                ?: context.getString(R.string.chat_default_session_title)
            agentFloatingWindowManager.showTransient(
                sessionId, title,
                context.getString(R.string.agent_failed_notification_title),
                FloatingStatusKind.ERROR
            )
            if (shouldNotifyResult(sessionId) && agentNotificationPreferences.isSoundEnabled()) {
                showResultNotification(
                    sessionId = sessionId,
                    title = context.getString(R.string.agent_failed_notification_title),
                    body = context.getString(
                        R.string.agent_failed_notification_body,
                        title,
                        com.hulicode.feature.agent.presentation.notification
                            .truncateGraphemes(error.replace(WHITESPACE_REGEX, " "), 120)
                    )
                )
            }
            runCatchingCancellable { agentPushNotifier.notifyAgentFailed(title, userRequest, error) }
                .onFailure { FileLogger.w(TAG, "发送失败消息推送失败", it) }
        }
    }

    /**
     * 一轮在后台被中断（非用户主动停止的取消）时弹系统通知（跳过子代理会话）。
     * 此前取消路径不发任何通知，退后台被系统/链路中断后用户无从知晓；
     * 正在前台看该会话时不弹，用户主动停止由调用方过滤、不进这里。
     */
    fun notifyRunInterrupted(sessionId: String, userRequest: String) {
        scope.launch {
            val session = runCatchingCancellable { sessionUseCase.getSessionById(sessionId) }.getOrNull()
            if (session?.parentId != null) return@launch
            val title = session?.title?.ifBlank { context.getString(R.string.chat_default_session_title) }
                ?: context.getString(R.string.chat_default_session_title)
            agentFloatingWindowManager.showTransient(
                sessionId, title,
                context.getString(R.string.agent_failed_notification_title),
                FloatingStatusKind.ERROR
            )
            if (shouldNotifyResult(sessionId) && agentNotificationPreferences.isSoundEnabled()) {
                showResultNotification(
                    sessionId = sessionId,
                    title = context.getString(R.string.agent_failed_notification_title),
                    body = context.getString(R.string.agent_interrupted_notification_body, title)
                )
            }
            runCatchingCancellable {
                agentPushNotifier.notifyAgentFailed(
                    title, userRequest,
                    context.getString(R.string.agent_interrupted_notification_body, title)
                )
            }.onFailure { FileLogger.w(TAG, "发送中断消息推送失败", it) }
        }
    }

    private fun approvalSessionIds(): Flow<Set<String>> = combine(
        toolPermissionManager.awaitingSessionIds,
        askUserQuestionManager.pendingQuestion,
        planApprovalManager.pendingApprovals
    ) { awaiting, question, plans ->
        buildSet {
            addAll(awaiting)
            question?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
            plans.forEach { plan -> plan.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) } }
        }
    }

    /**
     * 后台必弹；前台只在没看该会话时弹，正在看不打扰。
     * 「正在看」须收窄：进程 STARTED 只说明有 Activity 可见（分屏/被其它
     * Activity 盖住/息屏未锁都算），据此抑制会把完成通知吞掉。要求
     * RESUMED 且屏幕亮着未锁定，才认定用户真在看该会话。
     */
    private fun shouldNotifyResult(sessionId: String?): Boolean {
        val resumed = ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(Lifecycle.State.RESUMED)
        val screenOn = context.getSystemService(android.os.PowerManager::class.java)
            ?.isInteractive != false
        val locked = context.getSystemService(android.app.KeyguardManager::class.java)
            ?.isKeyguardLocked == true
        val actuallyViewing = resumed && screenOn && !locked &&
            visibleSessionTracker.isVisible(sessionId)
        return !actuallyViewing
    }

    private fun showResultNotification(sessionId: String?, title: String, body: String) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled() ||
            notificationChannelBlocked(notificationChannelImportance(context, AGENT_COMPLETE_CHANNEL))
        ) {
            // 渠道被单独关掉时 areNotificationsEnabled 仍为 true、notify 被
            // 静默丢弃，必须连渠道一起查并留日志，不能误以为已提醒。
            FileLogger.w(TAG, "系统通知/完成通知渠道未开启，结果通知无法弹出，请在设置中开启")
            return
        }
        val publicVersion = NotificationCompat.Builder(context, AGENT_COMPLETE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(context.getString(R.string.notification_public_title))
            .build()
        val notification = NotificationCompat.Builder(context, AGENT_COMPLETE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            // 锁屏只显示脱敏公开版本，会话名/错误细节不泄露。
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(
                NotificationSessionIntent.pendingIntent(
                    context, sessionId, NotificationSessionIntent.notificationId(sessionId)
                )
            )
            .setAutoCancel(true)
            .setGroup(RESULT_GROUP)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            manager.notify(NotificationSessionIntent.notificationId(sessionId), notification)
        }.onFailure { FileLogger.e(TAG, "发送 agent 结果通知失败", it) }
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "AgentRunManager"
        const val AGENT_COMPLETE_CHANNEL = "agent_complete"
        const val RESULT_GROUP = "agent_results"
        const val TITLE_CACHE_TTL_MS = 30_000L
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
