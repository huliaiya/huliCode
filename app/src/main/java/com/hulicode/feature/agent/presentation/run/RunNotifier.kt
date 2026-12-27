package com.hulicode.feature.agent.presentation.run

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.notification.AgentPushNotifier
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.hulicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.RunningToolOutput
import com.hulicode.feature.agent.presentation.component.superIslandText
import com.hulicode.feature.agent.presentation.notification.AgentApprovalNotificationManager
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
import kotlinx.coroutines.flow.debounce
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private data class RunningSnapshot(
        val states: Map<String, AgentUIState>,
        val tools: Map<String, Map<String, RunningToolOutput>>,
        val preparing: Map<String, String>,
        val compacting: Map<String, Boolean>,
        val approvals: Set<String>
    )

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
        scope.launch {
            // 超级岛/实时通知任一开关变化都按当前运行态重渲染：关时 render
            // 内部隐藏/降级、开时立即恢复。绝不能在关时清空运行列表——
            // 运行态按状态去重，状态不变不会重推，再开开关岛就恢复不了。
            combine(
                agentNotificationPreferences.superIslandEnabled,
                agentNotificationPreferences.liveNotificationEnabled
            ) { island, live -> island to live }
                .collectLatest { agentLiveNotificationManager.refresh() }
        }

        scope.launch {
            // 同理：审批开关关只隐藏不清空待审批列表，再开立即恢复。
            agentNotificationPreferences.approvalNotificationEnabled.collectLatest {
                agentApprovalNotificationManager.refresh()
            }
        }

        scope.launch {
            val pushedApprovalKeys = mutableSetOf<String>()
            combine(
                toolPermissionManager.awaitingSessionIds,
                askUserQuestionManager.pendingQuestion,
                planApprovalManager.pendingApproval,
                toolPermissionManager.pendingRequest
            ) { awaiting, question, plan, permission ->
                val labels = LinkedHashMap<String, Triple<Int, ApprovalKind, String?>>()
                awaiting.forEach {
                    labels[it] = Triple(
                        R.string.notification_approval_label_permission,
                        ApprovalKind.PERMISSION,
                        permission?.takeIf { request -> request.sessionId == it }?.id
                    )
                }
                question?.sessionId?.takeIf { it.isNotBlank() }?.let {
                    labels.putIfAbsent(
                        it,
                        Triple(R.string.notification_approval_label_question, ApprovalKind.QUESTION, null)
                    )
                }
                plan?.sessionId?.takeIf { it.isNotBlank() }?.let {
                    labels.putIfAbsent(it, Triple(R.string.notification_approval_label_plan, ApprovalKind.PLAN, plan.id))
                }
                labels
            }.distinctUntilChanged().collect { labels ->
                val pending = labels.mapNotNull { (sid, info) ->
                    val session = sessionUseCase.getSessionById(sid) ?: return@mapNotNull null
                    AgentApprovalNotificationManager.PendingApproval(
                        sessionId = sid,
                        sessionTitle = session.title.ifBlank { context.getString(R.string.chat_default_session_title) },
                        label = context.getString(info.first),
                        kind = info.second,
                        requestId = info.third
                    )
                }
                agentApprovalNotificationManager.update(pending)
                val keys = pending.map { "${it.sessionId}:${it.kind}:${it.requestId.orEmpty()}:${it.label}" }
                val fresh = pending.filter { "${it.sessionId}:${it.kind}:${it.requestId.orEmpty()}:${it.label}" !in pushedApprovalKeys }
                pushedApprovalKeys.retainAll(keys.toSet())
                pushedApprovalKeys.addAll(keys)
                fresh.forEach { item ->
                    scope.launch {
                        runCatching {
                            agentPushNotifier.notifyApprovalRequired(item.sessionTitle, item.label)
                        }.onFailure { FileLogger.w(TAG, "发送审批消息推送失败", it) }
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
        compactingSessions: StateFlow<Map<String, Boolean>>
    ) {
        scope.launch {
            // 先节流再推导文案：流式输出高频变更 agentStates，若在 combine
            // 变换里推导，每个 token 都要跑一遍状态推导与字符串拼接。
            combine(
                agentStates,
                runningTools,
                preparingTools,
                compactingSessions,
                approvalSessionIds()
            ) { states, tools, preparing, compacting, approvals ->
                RunningSnapshot(states, tools, preparing, compacting, approvals)
            }.debounce(500).map { (states, tools, preparing, compacting, approvals) ->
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
                            isCancelling = false,
                            runningToolCount = tools[sid]?.size ?: 0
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

    /** 一轮完成时弹系统完成通知，并发送外部消息推送（跳过子代理会话）。 */
    suspend fun notifyCompletedInBackground(userRequest: String, sessionId: String? = null) {
        val session = sessionId?.let { sid ->
            runCatching { sessionUseCase.getSessionById(sid) }.getOrNull()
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
                runCatching { agentPushNotifier.notifyAgentCompleted(title, userRequest) }
                    .onFailure { FileLogger.w(TAG, "发送完成消息推送失败", it) }
            }
        }
    }

    /** 一轮异常失败时发送外部消息推送（跳过子代理会话）。 */
    fun notifyRunFailed(sessionId: String, userRequest: String, error: String) {
        scope.launch {
            val session = runCatching { sessionUseCase.getSessionById(sessionId) }.getOrNull()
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
                        error.replace(WHITESPACE_REGEX, " ").take(120)
                    )
                )
            }
            runCatching { agentPushNotifier.notifyAgentFailed(title, userRequest, error) }
                .onFailure { FileLogger.w(TAG, "发送失败消息推送失败", it) }
        }
    }

    private fun approvalSessionIds(): Flow<Set<String>> = combine(
        toolPermissionManager.awaitingSessionIds,
        askUserQuestionManager.pendingQuestion,
        planApprovalManager.pendingApproval
    ) { awaiting, question, plan ->
        buildSet {
            addAll(awaiting)
            question?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
            plan?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }

    /** 后台必弹；前台只在没看该会话时弹，正在看不打扰。 */
    private fun shouldNotifyResult(sessionId: String?): Boolean {
        val inForeground = ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(Lifecycle.State.STARTED)
        return !inForeground || !visibleSessionTracker.isVisible(sessionId)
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
