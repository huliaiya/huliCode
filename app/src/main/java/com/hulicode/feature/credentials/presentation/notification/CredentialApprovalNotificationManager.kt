package com.hulicode.feature.credentials.presentation.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.MainActivity
import com.hulicode.feature.agent.domain.session.ActiveSessionStore
import com.hulicode.feature.credentials.data.CredentialRequestBridge
import com.hulicode.feature.credentials.data.GenericCredentialRequestManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** 凭证审批通知 ID：每请求独立，多条审批互不覆盖。 */
internal fun credentialNotificationId(requestKey: String): Int =
    30000 + ((requestKey.hashCode()) and 0x3FFFF)

/**
 * 只在后台发：前台已有全局审批弹窗，再弹 heads-up 是重复打扰（截图反馈
 * 弹窗与通知同时出现）；切后台时待处理请求由 onStop 补发，回前台撤销。
 */
internal fun credentialShouldNotify(inForeground: Boolean, approvalEnabled: Boolean): Boolean =
    approvalEnabled && !inForeground

/**
 * 凭证类审批的后台通知：容器请求 Git 凭证（批准/填写）、AI 请求添加/使用通用凭证。
 *
 * 此前这些请求只有前台全局弹窗，用户切后台后完全不知道 AI 在等批准，git 操作
 * 挂到 5 分钟超时才失败。现在与工具审批共用 agent_approval 高优先级渠道：
 * 后台逐条发通知（会话名 + 请求摘要，不含密钥明文），点击直达对应会话，
 * 全局弹窗随即在眼前；请求被处理/超时后自动撤销对应通知。
 * 前台时弹窗本身可见，不发通知打扰。
 */
@Singleton
class CredentialApprovalNotificationManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val bridge: CredentialRequestBridge,
    private val genericRequestManager: GenericCredentialRequestManager,
    private val settings: AgentNotificationPreferences,
    private val activeSessionStore: ActiveSessionStore,
    private val sessionUseCase: SessionUseCase
) {
    private data class Item(
        val key: String,
        val sessionId: String?,
        val title: String,
        val body: String,
        /** 通知按钮种类与请求 id；[canAllow] 为 false 时只挂拒绝（需进 App 填密钥）。 */
        val actionKind: String,
        val requestId: String,
        val canAllow: Boolean
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val renderMutex = Mutex()
    /** 已发出的通知：key -> 通知 ID，请求消失时逐条撤销。 */
    private val posted = mutableMapOf<String, Int>()
    private var warnedDisabled = false
    private var recheckJob: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // 回前台弹窗可见：撤销通知；切后台：待处理请求立即补发。
                scope.launch { render() }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope.launch { render() }
            }
        })
        scope.launch {
            combine(
                bridge.request,
                genericRequestManager.addRequest,
                genericRequestManager.useRequest
            ) { git, add, use -> Triple(git, add, use) }
                .collect { render() }
        }
        scope.launch {
            settings.approvalNotificationEnabled.collect { render() }
        }
    }

    private suspend fun currentItems(): List<Item> {
        val items = mutableListOf<Item>()
        bridge.request.value?.let { req ->
            val host = if (req.port != null && req.port != 443) "${req.host}:${req.port}" else req.host
            // Git 请求来自容器、无会话归属：用最近查看的会话标注并作为点击落点。
            val sessionId = activeSessionStore.current.value
            val body = if (req.savedUsername != null) {
                context.getString(R.string.notification_credential_git_approve_body, host, req.savedUsername)
            } else {
                context.getString(R.string.notification_credential_git_fill_body, host)
            }
            items += Item(
                key = "git:${req.requestId}",
                sessionId = sessionId,
                title = context.getString(
                    if (req.savedUsername != null) R.string.git_credential_approve_title
                    else R.string.notification_credential_git_fill_title
                ),
                body = withSessionTitle(sessionId, body),
                actionKind = CredentialApprovalActionReceiver.KIND_GIT,
                requestId = req.requestId,
                // 已保存凭据通知正文带主机+账号，可直接批准/拒绝；
                // 未保存需填写新凭据，只挂拒绝，点通知进 App 填写。
                canAllow = req.savedUsername != null
            )
        }
        genericRequestManager.addRequest.value?.let { req ->
            val sessionId = req.sessionId.ifBlank { activeSessionStore.current.value }
            val detail = listOf(req.name, req.server, req.reason)
                .filter { it.isNotBlank() }.joinToString(" · ")
            items += Item(
                key = "generic-add:${req.requestId}",
                sessionId = sessionId,
                title = context.getString(R.string.generic_credential_request_title),
                body = withSessionTitle(sessionId, detail),
                actionKind = CredentialApprovalActionReceiver.KIND_GENERIC_ADD,
                requestId = req.requestId,
                // 添加凭证要用户填密钥，通知只挂拒绝。
                canAllow = false
            )
        }
        genericRequestManager.useRequest.value?.let { req ->
            val sessionId = req.sessionId.ifBlank { activeSessionStore.current.value }
            val detail = listOf(req.name, req.server, req.purpose)
                .filter { it.isNotBlank() }.joinToString(" · ")
            items += Item(
                key = "generic-use:${req.requestId}",
                sessionId = sessionId,
                title = context.getString(R.string.generic_credential_use_title),
                body = withSessionTitle(sessionId, detail),
                actionKind = CredentialApprovalActionReceiver.KIND_GENERIC_USE,
                requestId = req.requestId,
                // 使用已保存通用凭证：通知带名称/服务器/用途，可直接批准/拒绝。
                canAllow = true
            )
        }
        return items
    }

    private suspend fun withSessionTitle(sessionId: String?, body: String): String {
        val title = sessionId?.let { sid ->
            runCatching { sessionUseCase.getSessionById(sid) }.getOrNull()
                ?.takeIf { it.parentId == null }?.title
                ?.ifBlank { context.getString(R.string.chat_default_session_title) }
        }
        return if (title.isNullOrBlank()) body else "$title · $body"
    }

    private suspend fun render() = renderMutex.withLock {
        val manager = NotificationManagerCompat.from(context)
        val items = currentItems()
        val shouldNotify = credentialShouldNotify(
            inForeground = ProcessLifecycleOwner.get().lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED),
            approvalEnabled = settings.approvalNotificationEnabled.first()
        )
        if (!shouldNotify || items.isEmpty()) {
            recheckJob?.cancel()
            recheckJob = null
            posted.values.forEach { manager.cancel(it) }
            posted.clear()
            return@withLock
        }
        if (!manager.areNotificationsEnabled()) {
            if (!warnedDisabled) {
                warnedDisabled = true
                FileLogger.w(TAG, "通知权限未开启，凭证审批通知无法弹出")
            }
            scheduleRecheck()
            return@withLock
        }
        warnedDisabled = false
        val currentKeys = items.map { it.key }.toSet()
        // 已处理/超时的请求逐条撤销，其余保留。
        posted.keys.filter { it !in currentKeys }.forEach { key ->
            posted.remove(key)?.let { manager.cancel(it) }
        }
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(context.getString(R.string.notification_public_title))
            .build()
        items.forEach { item ->
            val id = credentialNotificationId(item.key)
            val isNew = item.key !in posted
            val bodyWithHint = if (item.canAllow) {
                item.body
            } else {
                item.body + "\n" + context.getString(R.string.notification_approval_in_app_only)
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle(item.title)
                .setContentText(bodyWithHint)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bodyWithHint))
                .setContentIntent(openSessionIntent(item.sessionId, id))
                .setAutoCancel(true)
                .setGroup(GROUP)
                // 新请求弹窗+响铃；同请求重复渲染不重复打扰。
                .setOnlyAlertOnce(!isNew)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                // 锁屏只显示脱敏公开版本，主机/账号/用途不外露。
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
            builder.addAction(
                0, context.getString(R.string.notification_approval_action_reject),
                actionIntent(item, allow = false, notificationId = id)
            )
            if (item.canAllow) {
                builder.addAction(
                    0, context.getString(R.string.notification_approval_action_allow),
                    actionIntent(item, allow = true, notificationId = id)
                )
            }
            runCatching { manager.notify(id, builder.build()) }
                .onSuccess { posted[item.key] = id }
                .onFailure { FileLogger.w(TAG, "凭证审批通知发送失败", it) }
        }
    }

    /** 通知权限被关时周期复查，用户打开后待处理请求立即补弹。 */
    private fun scheduleRecheck() {
        recheckJob?.cancel()
        recheckJob = scope.launch {
            delay(RECHECK_MS)
            if (bridge.request.value != null ||
                genericRequestManager.addRequest.value != null ||
                genericRequestManager.useRequest.value != null
            ) {
                render()
            }
        }
    }

    /** 允许/拒绝按钮：data 含种类+请求 id+选择，避免 PendingIntent 等价判断串话。 */
    private fun actionIntent(item: Item, allow: Boolean, notificationId: Int): PendingIntent {
        val intent = Intent(context, CredentialApprovalActionReceiver::class.java).apply {
            action = CredentialApprovalActionReceiver.ACTION
            data = Uri.Builder().scheme("hulicode").authority("credential-approval")
                .appendPath(item.actionKind).appendPath(item.requestId)
                .appendPath(if (allow) "allow" else "reject").build()
            putExtra(CredentialApprovalActionReceiver.EXTRA_KIND, item.actionKind)
            putExtra(CredentialApprovalActionReceiver.EXTRA_REQUEST_ID, item.requestId)
            putExtra(CredentialApprovalActionReceiver.EXTRA_ALLOW, allow)
            putExtra(CredentialApprovalActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        return PendingIntent.getBroadcast(
            context, notificationId + if (allow) 1 else 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** 点击直达会话：extra 键与通知会话 Intent 约定一致，MainActivity 消费后打开该会话。 */
    private fun openSessionIntent(sessionId: String?, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (!sessionId.isNullOrBlank()) {
                putExtra(EXTRA_SESSION_ID, sessionId)
                data = Uri.Builder().scheme("hulicode").authority("session")
                    .appendPath(sessionId).build()
            }
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private companion object {
        const val EXTRA_SESSION_ID = "hulicode_notification_session_id"
        const val TAG = "CredentialApprovalNotification"
        const val CHANNEL_ID = "agent_approval"
        const val GROUP = "agent_approvals"
        const val RECHECK_MS = 30_000L
    }
}
