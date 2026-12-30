package com.hulicode.feature.credentials.presentation.notification

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.app.ActivityManager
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
    0x300000 + ((requestKey.hashCode()) and 0xFFFFF)

/**
 * 只在后台发：前台已有全局审批弹窗，再弹 heads-up 是重复打扰（截图反馈
 * 弹窗与通知同时出现）；切后台时待处理请求由 onStop 补发，回前台撤销。
 */
internal fun credentialShouldNotify(inForeground: Boolean, approvalEnabled: Boolean): Boolean =
    approvalEnabled && !inForeground

/**
 * 「用户正看着 App」判定：进程已 STARTED 还不够——分屏/自由窗口里
 * App 可见但未聚焦（另一窗格在操作、或被其他窗口遮挡）时生命周期仍是
 * STARTED，旧判定会把凭证通知压掉、用户根本没注意到弹窗。故再要求
 * 进程 importance 到 FOREGROUND 档：分屏未聚焦窗格一般是 VISIBLE 档，
 * 此时照常发通知。个别 ROM 分屏双窗格都报 FOREGROUND、或系统弹窗
 * （权限框等）短暂压低 importance 时，判定可能偏松/偏紧一档，
 * 后果只是少弹或多弹一条，不影响审批本身。
 */
internal fun credentialVisiblyForeground(processStarted: Boolean, processImportance: Int): Boolean =
    processStarted && processImportance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

/**
 * 通知文案清洗：通用凭证的名称/服务器/账号/用途由 AI 填写，可含换行、
 * 控制字符、双向文本覆盖（U+202E 等）与零宽字符，能在通知里伪造
 * 「已批准」假行或把主机名视觉重排成另一个域名。统一把控制/格式/
 * 分隔类字符换成空格并折叠空白，通知只剩单行可读文本；[maxLength]
 * 截断长字段（用途类），防其把关键字段挤出可视区。
 */
internal fun sanitizeCredentialNotificationText(raw: String, maxLength: Int = Int.MAX_VALUE): String {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            val misleading = ch.category in setOf(
                CharCategory.CONTROL,
                CharCategory.FORMAT,
                CharCategory.LINE_SEPARATOR,
                CharCategory.PARAGRAPH_SEPARATOR
            )
            // 字段分隔符 · 本身也替换：字段内含 · 可伪造字段边界误导批准。
            append(if (misleading || ch.isWhitespace() || ch == '·') ' ' else ch)
        }
    }.replace(Regex(" +"), " ").trim()
    return if (cleaned.length > maxLength) {
        cleaned.take((maxLength - 1).coerceAtLeast(0)).trimEnd() + "…"
    } else {
        cleaned
    }
}

/**
 * 通知正文组装：主机/账号或服务器/名称等关键信息在最前（折叠态通知
 * 只露一行，先被截断的只能是后面的），会话标题置于末行标注归属。
 */
internal fun credentialNotificationBody(detail: String, sessionLine: String?): String =
    if (sessionLine.isNullOrBlank()) detail else "$detail\n$sessionLine"

/**
 * 凭证类审批的后台通知：容器请求 Git 凭证（批准/填写）、AI 请求添加/使用通用凭证。
 *
 * 此前这些请求只有前台全局弹窗，用户切后台后完全不知道 AI 在等批准，git 操作
 * 挂到 5 分钟超时才失败。现在与工具审批共用 agent_approval 高优先级渠道：
 * 后台逐条发通知（主机/账号或服务器/名称在前、会话名置后，不含密钥明文），
 * 点击直达对应会话，全局弹窗随即在眼前；请求被处理/超时后自动撤销对应通知。
 * 用户正看着 App（聚焦前台）时弹窗本身可见，不发通知打扰；分屏未聚焦
 * 仍发。锁屏完全不显示（VISIBILITY_SECRET），解锁后才可见可批准。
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler())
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
            // 主机/账号是批准决策的关键信息，放正文最前且先清洗，
            // 防异常字符把主机名伪装成别的域名。
            val rawHost = if (req.port != null && req.port != 443) "${req.host}:${req.port}" else req.host
            val host = sanitizeCredentialNotificationText(rawHost, 96)
            // Git 请求来自容器、无会话归属：用最近查看的会话标注并作为点击落点。
            val sessionId = activeSessionStore.current.value
            val body = if (req.savedUsername != null) {
                context.getString(
                    R.string.notification_credential_git_approve_body,
                    host,
                    sanitizeCredentialNotificationText(req.savedUsername, 64)
                )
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
            // 服务器/账号/名称在前（决策关键信息），AI 写的理由截断置后；
            // 全部清洗控制/双向字符，防伪造文案误导批准。
            // 各字段限长：长 server 不得把 username/name 挤出折叠态（半盲批）。
            val detail = listOf(
                sanitizeCredentialNotificationText(req.server, 80),
                sanitizeCredentialNotificationText(req.username, 64),
                sanitizeCredentialNotificationText(req.name, 48),
                sanitizeCredentialNotificationText(req.reason, MAX_REASON_LENGTH)
            ).filter { it.isNotBlank() }.joinToString(" · ")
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
            // 各字段限长：长 server 不得把 username/name 挤出折叠态（半盲批）。
            val detail = listOf(
                sanitizeCredentialNotificationText(req.server, 80),
                sanitizeCredentialNotificationText(req.username, 64),
                sanitizeCredentialNotificationText(req.name, 48),
                sanitizeCredentialNotificationText(req.purpose, MAX_REASON_LENGTH)
            ).filter { it.isNotBlank() }.joinToString(" · ")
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

    /** 会话标题置于正文末行：长标题不再把主机/服务器挤出折叠态可视区。 */
    private suspend fun withSessionTitle(sessionId: String?, body: String): String {
        val title = sessionId?.let { sid ->
            runCatching { sessionUseCase.getSessionById(sid) }.getOrNull()
                ?.takeIf { it.parentId == null }?.title
                ?.ifBlank { context.getString(R.string.chat_default_session_title) }
        }
        val sessionLine = title
            ?.let { sanitizeCredentialNotificationText(it, MAX_SESSION_TITLE_LENGTH) }
            ?.takeIf { it.isNotBlank() }
            ?.let { context.getString(R.string.notification_credential_session_line, it) }
        return credentialNotificationBody(body, sessionLine)
    }

    private suspend fun render() = renderMutex.withLock {
        val manager = NotificationManagerCompat.from(context)
        val items = currentItems()
        val processInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(processInfo)
        val shouldNotify = credentialShouldNotify(
            inForeground = credentialVisiblyForeground(
                processStarted = ProcessLifecycleOwner.get().lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED),
                processImportance = processInfo.importance
            ),
            approvalEnabled = settings.approvalNotificationEnabled.first()
        )
        if (!shouldNotify || items.isEmpty()) {
            posted.values.forEach { manager.cancel(it) }
            posted.clear()
            if (items.isEmpty()) {
                recheckJob?.cancel()
                recheckJob = null
            } else {
                // 分屏/自由窗口失焦不触发 onStop，进程重要性下降无人复查：
                // 待处理请求在前台时周期复查，失焦后立即补发通知。
                scheduleRecheck()
            }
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
                // 锁屏完全不显示（VISIBILITY_SECRET）：主机/账号/用途不外露，
                // 批准/拒绝按钮在锁屏也不可见、不可点，须解锁后才能操作；
                // 代价是锁屏没有任何待审批提示。个别 ROM 仍可能在锁屏露出
                // 应用图标/通知计数，或用户在系统设置里把渠道锁屏可见性
                // 改高后覆盖此设置——接收器侧另有锁态拦截批准兜底
                // （见 CredentialApprovalActionReceiver）。
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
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
        /** 理由/用途在通知里的截断长度，防长文案挤掉关键字段。 */
        const val MAX_REASON_LENGTH = 160
        const val MAX_SESSION_TITLE_LENGTH = 80
    }
}
