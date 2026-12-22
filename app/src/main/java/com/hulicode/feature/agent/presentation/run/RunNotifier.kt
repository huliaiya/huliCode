package com.hulicode.feature.agent.presentation.run

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.MainActivity
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.notification.AgentPushNotifier
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.hulicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.domain.model.BACKGROUND_NOTIFICATION_PREFIX
import com.hulicode.feature.agent.presentation.RunningToolOutput
import com.hulicode.feature.agent.presentation.component.toolRunningLabelRes
import com.hulicode.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.hulicode.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.hulicode.feature.agent.presentation.notification.AgentLiveNotificationManager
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
    private val agentApprovalNotificationManager: AgentApprovalNotificationManager,
    private val agentPushNotifier: AgentPushNotifier
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 订阅通知开关与待审批会话；由 [AgentRunManager.start] 的幂等入口调用一次。 */
    fun start() {
        scope.launch {
            agentNotificationPreferences.liveNotificationEnabled.collectLatest { enabled ->
                if (!enabled) agentLiveNotificationManager.dismiss()
            }
        }

        scope.launch {
            agentNotificationPreferences.approvalNotificationEnabled.collectLatest { enabled ->
                if (!enabled) agentApprovalNotificationManager.dismiss()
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
            }.collect { labels ->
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
            combine(
                agentStates,
                runningTools,
                preparingTools,
                compactingSessions,
                approvalSessionIds()
            ) { states, tools, preparing, compacting, approvals ->
                states.filterValues { it is AgentUIState.Loading || it is AgentUIState.Streaming }
                    .keys
                    .associateWith { sid ->
                        val activeTool = tools[sid]?.values?.lastOrNull()?.takeIf { it.toolName.isNotBlank() }
                        val preparingName = preparing[sid]
                        when {
                            sid in approvals -> context.getString(R.string.notification_approval_needed)
                            activeTool != null -> context.getString(
                                toolRunningLabelRes(activeTool.toolName, activeTool.toolArgs)
                            )
                            preparingName != null -> context.getString(toolRunningLabelRes(preparingName))
                            compacting[sid] == true -> context.getString(R.string.chat_compressing_context)
                            else -> context.getString(R.string.chat_status_thinking)
                        }
                    }
            }.debounce(500)
                .collect { statusMap ->
                    val running = statusMap.mapNotNull { (sid, label) ->
                        val session = sessionUseCase.getSessionById(sid) ?: return@mapNotNull null
                        if (session.parentId != null) return@mapNotNull null
                        AgentLiveNotificationManager.RunningSession(
                            sessionId = sid,
                            title = session.title.ifBlank { context.getString(R.string.chat_default_session_title) },
                            statusLabel = label
                        )
                    }
                    agentLiveNotificationManager.update(running)
                }
        }
    }

    /** 一轮完成时弹系统完成通知，并发送外部消息推送（跳过子代理会话）。 */
    suspend fun notifyCompletedInBackground(userRequest: String, sessionId: String? = null) {
        val session = sessionId?.let { sid ->
            runCatching { sessionUseCase.getSessionById(sid) }.getOrNull()
        }
        if (session?.parentId != null) return
        val inForeground = ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(Lifecycle.State.STARTED)
        if (!inForeground && agentNotificationPreferences.isSoundEnabled()) {
            showAgentCompletedNotification(userRequest)
        }
        if (sessionId != null) {
            val title = session?.title?.ifBlank { context.getString(R.string.chat_default_session_title) }
                ?: context.getString(R.string.chat_default_session_title)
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

    private fun showAgentCompletedNotification(userRequest: String) {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AGENT_COMPLETE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(context.getString(R.string.agent_complete_notification_title))
            .setContentText(agentCompleteNotificationBody(userRequest))
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(AGENT_COMPLETE_NOTIFICATION_ID, notification)
        }.onFailure { FileLogger.e(TAG, "发送 agent 完成通知失败", it) }
    }

    private fun agentCompleteNotificationBody(userRequest: String): String {
        if (userRequest.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) {
            val titles = TASK_NOTIFICATION_TITLE_REGEX.findAll(userRequest)
                .map { it.groupValues[1] }
                .filter { it.isNotBlank() }
                .toList()
            return when {
                titles.isEmpty() -> context.getString(R.string.agent_complete_notification_body)
                titles.size == 1 -> context.getString(
                    R.string.agent_complete_notification_background_body, titles.first()
                )
                else -> context.getString(
                    R.string.agent_complete_notification_background_multi_body, titles.size
                )
            }
        }
        return userRequest.ifBlank { context.getString(R.string.agent_complete_notification_body) }
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "AgentRunManager"
        const val AGENT_COMPLETE_CHANNEL = "agent_complete"
        const val AGENT_COMPLETE_NOTIFICATION_ID = 100
        val TASK_NOTIFICATION_TITLE_REGEX = Regex("<title>([^<]+)</title>")
    }
}
