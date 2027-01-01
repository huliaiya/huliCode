package com.hulicode.feature.agent.presentation.notification

import com.hulicode.core.util.AppCoroutineExceptionHandler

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
import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.hulicode.feature.agent.domain.run.runCollectorLoop
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** 审批通知是否该再次响铃/弹窗：出现此前没提醒过的新审批才提醒，同一批更新不重复打扰。 */
internal fun approvalShouldAlert(previousKeys: Set<String>, currentKeys: Set<String>): Boolean =
    currentKeys.any { it !in previousKeys }

/**
 * 审批通知正文的可见预算（字符）：标题行+摘要+详情合计超过它时尾部在通知里
 * 不可见（BigText 展开也有系统上限），此时绝不能挂「允许/批准/选项」按钮，
 * 否则 manageMcp/appControl/remote/长 Bash 的尾部命令会被盲批。
 */
internal const val APPROVAL_NOTIFICATION_VISIBLE_BUDGET_CHARS = 1200

/**
 * 折叠态放行预算（显示宽度，CJK 等宽字计 2、其余计 1）：通知按钮在
 * 未展开（折叠/横幅）时就可点，而折叠态正文只露出约两行（每行约
 * 22 个汉字 / 44 个拉丁字符）。旧 160 字预算按汉字算约七行，尾部
 * 仍可盲批；故收紧到约两行宽度（88），并另限行数（见
 * [APPROVAL_NOTIFICATION_FOLDED_ALLOW_MAX_LINES]），超过一律不挂
 * 允许/批准/选项按钮，用户点通知进 App 看全文后处理。
 */
internal const val APPROVAL_NOTIFICATION_FOLDED_ALLOW_BUDGET_WIDTH = 88

/** 折叠态放行行数上限：标题行+摘要+两行详情/选项，更多行折叠态看不到。 */
internal const val APPROVAL_NOTIFICATION_FOLDED_ALLOW_MAX_LINES = 4

/** 正文显示宽度：CJK/全角计 2，换行不计（行数另行判定）。 */
internal fun approvalNotificationDisplayWidth(body: String): Int =
    body.sumOf { ch ->
        when {
            ch == '\n' -> 0
            ch.code >= 0x1100 && (
                ch.code <= 0x115F || ch.code in 0x2E80..0xA4CF ||
                    ch.code in 0xAC00..0xD7A3 || ch.code in 0xF900..0xFAFF ||
                    ch.code in 0xFE30..0xFE6F || ch.code in 0xFF00..0xFF60
                ) -> 2
            else -> 1
        }
    }

/** 审批通知按钮决策（纯逻辑，供单测）。 */
internal data class ApprovalNotificationDecision(
    /** 正文是否超出展开可见预算被截断。 */
    val truncated: Boolean,
    /** 正文是否超出折叠态放行预算（展开能看全也仍不挂放行按钮）。 */
    val foldedTooLong: Boolean,
    /** 是否可挂「允许/批准」类放行按钮。 */
    val allowActionVisible: Boolean
)

/**
 * 决定审批通知能否挂放行按钮：强确认（requiresInAppConfirmation）一律不挂，
 * PERMISSION/PLAN/QUESTION 同口径；正文超折叠态放行预算同样不挂
 * （含超展开预算被截断的情况），用户只能点通知进 App 看全文后处理
 * （拒绝按钮保留，拒绝不是盲批）。
 */
internal fun approvalNotificationDecision(
    requiresInAppConfirmation: Boolean,
    body: String
): ApprovalNotificationDecision {
    val truncated = body.length > APPROVAL_NOTIFICATION_VISIBLE_BUDGET_CHARS
    val foldedTooLong =
        approvalNotificationDisplayWidth(body) > APPROVAL_NOTIFICATION_FOLDED_ALLOW_BUDGET_WIDTH ||
            body.count { it == '\n' } + 1 > APPROVAL_NOTIFICATION_FOLDED_ALLOW_MAX_LINES
    return ApprovalNotificationDecision(
        truncated = truncated,
        foldedTooLong = foldedTooLong,
        allowActionVisible = !requiresInAppConfirmation && !foldedTooLong
    )
}

/**
 * 审批通知文案清洗：保留命令多行换行，去掉控制/bidi/零宽字符，
 * 防文件名或会话标题用视觉重排伪造审批内容。
 */
internal fun sanitizeApprovalNotificationText(raw: String): String = buildString(raw.length) {
    for (ch in raw) {
        when {
            ch == '\n' || ch == '\t' -> append(ch)
            ch.isISOControl() || ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
                ch in '\u200B'..'\u200F' || ch == '\uFEFF' ||
                ch == '\u2028' || ch == '\u2029' -> append(' ')
            else -> append(ch)
        }
    }
}

/** 提问选项在审批通知里的展示形态：按钮只挂 [label]，正文同时展示 [description]。 */
data class ApprovalQuestionOption(
    val label: String,
    val description: String = ""
)

/**
 * 审批通知正文全文（已清洗）：标题行+摘要+详情+提问选项（label 与
 * description 都在内）。渲染与接收端复查共用同一拼法，预算判定口径
 * 不会两处漂移——此前 QUESTION 的 label 不计预算、description 不展示。
 */
internal fun approvalNotificationBodyText(
    item: AgentApprovalNotificationManager.PendingApproval
): String = sanitizeApprovalNotificationText(buildString {
    append(item.sessionTitle).append(" · ").append(item.label)
    if (item.summary.isNotBlank()) append("\n").append(item.summary)
    if (item.details.isNotBlank()) append("\n").append(item.details)
    item.questionOptions.take(3).forEach { option ->
        append("\n• ").append(option.label)
        if (option.description.isNotBlank()) {
            append(" — ").append(option.description)
        }
    }
})

/**
 * 接收端复查：放行类选择（允许/批准/提问作答）到达时，按当前待审批
 * 项重算决策；通知发出后内容变长、强确认、或待审批项已不在列表
 * （过期通知）时一律不放行。单靠渲染时不挂按钮是单点防线，旧通知/
 * 重放广播仍可能带着放行选择到达。
 */
internal fun approvalAllowRecheck(
    item: AgentApprovalNotificationManager.PendingApproval?
): Boolean = item != null && approvalNotificationDecision(
    requiresInAppConfirmation = item.requiresInAppConfirmation,
    body = approvalNotificationBodyText(item)
).allowActionVisible

/**
 * 授权审批通知：AI 在后台阻塞等待用户确认（工具授权 / askUserQuestion 提问 / 退出 PLAN 计划审批）时弹出。
 *
 * 每条审批一条独立通知（多条互不覆盖、各自带按钮）；仅在开关开启且用户没在前台看该会话时展示，
 * 回到前台看该会话或全部解决后立即撤销。
 * 与 [AgentLiveNotificationManager] 的静默常驻通知不同，本通知需要弹窗+声音提醒用户处理：
 * 新审批出现时提醒，同一批审批的内容更新不再重复响（onlyAlertOnce 按批计算）。
 *
 * 渲染经 [renderMutex] 串行且在锁内读最新列表，避免旧渲染在撤销后完成把通知复活；
 * 周期刷新续期过期时间，进程被杀后通知自动消失不残留死按钮。
 */
@Singleton
class AgentApprovalNotificationManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: AgentNotificationPreferences,
    private val visibleSessionTracker: VisibleSessionTracker
) {
    /** 待审批项的类型，决定通知上挂哪组按钮。 */
    enum class ApprovalKind { PERMISSION, QUESTION, PLAN }

    /** 一个等待用户审批的会话在通知里的展示信息。 */
    data class PendingApproval(
        val sessionId: String,
        val sessionTitle: String,
        val label: String,
        val kind: ApprovalKind,
        val requestId: String?,
        /** 审批摘要/详情（已脱敏）：通知正文必须带上，否则通知栏按钮是盲批。 */
        val summary: String = "",
        val details: String = "",
        /** 强确认：不挂「允许/批准」按钮（PERMISSION/PLAN 同口径），须回 App 看全文确认；拒绝仍可挂。 */
        val requiresInAppConfirmation: Boolean = false,
        /**
         * 单选提问的选项（≤3 个时挂成通知按钮直接作答）；多选/多问题为空。
         * label 与 description 都进正文并计入可见/折叠预算：只挂 label
         * 按钮不展示说明，用户看不到每个选项的含义就作答同样是盲批。
         */
        val questionOptions: List<ApprovalQuestionOption> = emptyList()
    ) {
        /** 提醒去重键：同一请求重复渲染只提醒一次，新请求必提醒。 */
        val alertKey: String get() = "$sessionId:$kind:${requestId.orEmpty()}"
    }

    companion object {
        const val NOTIFICATION_ID = 1003
        private const val GROUP = "agent_approvals"
        private const val TAG = "ApprovalNotification"
        private const val CHANNEL_ID = "agent_approval"
        /** 划掉审批通知后的重发延迟：给用户喘息，但远短于 25 分钟周期刷新。 */
        private const val DISMISS_REPOST_DELAY_MS = 90_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler())
    private val approvals = MutableStateFlow<List<PendingApproval>>(emptyList())
    private val renderMutex = Mutex()
    /** 已成功弹窗提醒过的审批键；对应通知撤销后移除，重新出现时再次提醒。 */
    private val alertedKeys = mutableSetOf<String>()
    /** 已发出的逐条通知：alertKey -> 通知 ID，多条审批互不覆盖、逐条撤销。 */
    private val postedIds = mutableMapOf<String, Int>()
    private var refreshJob: Job? = null
    private var warnedNotificationsDisabled = false
    private var warnedChannelSilent = false
    /** 无声渠道下已静默发出过的审批键：复查时同批不再重复 notify。 */
    private val silentNotifiedKeys = mutableSetOf<String>()

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // 回到前台：正在看的会话审批不再弹，其余按最新状态重渲染。
                scope.launch { render() }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope.launch { render() }
            }
        })
        // 初始空列表的渲染会清掉上一进程被杀时残留的审批通知。
        scope.launch {
            runCollectorLoop("审批通知渲染") { approvals.collect { render() } }
        }
        // 切会话触发重渲染：正在看的会话审批被抑制时切走要立即补弹，
        // 切回来要立即撤销（生命周期/审批列表此时都不会变化）。
        scope.launch {
            runCollectorLoop("审批通知可见会话") {
                visibleSessionTracker.visibleSessionId.collect { render() }
            }
        }
    }

    /** 推入当前等待审批的会话列表；空列表等价于撤销。 */
    fun update(pending: List<PendingApproval>) {
        approvals.value = pending
    }

    /** 当前待审批快照：接收端放行前按它复查（见 [approvalAllowRecheck]）。 */
    fun currentPending(): List<PendingApproval> = approvals.value

    /**
     * 开关变化后按当前待审批列表重渲染。关闭只隐藏、绝不清空列表：
     * 上游按状态去重推列表，清空后重新打开开关待审批通知恢复不了。
     */
    fun refresh() {
        scope.launch { render() }
    }

    /**
     * 通知按钮已点击：只移除被点的那一条并重渲染，其余待审批保留。
     * 不能整表清空等上游重推——上游去重后状态不变时不会重推，
     * 剩余审批的通知就再也发不出来。
     */
    fun removePending(kind: ApprovalKind, requestId: String) {
        approvals.value = approvals.value.filterNot {
            it.kind == kind && it.requestId == requestId
        }
        scope.launch { render() }
    }

    /**
     * 用户划掉了某条审批通知：审批仍在阻塞等待，短延迟后静默重发回通知栏
     * （不重新响铃），而不是等 25 分钟周期刷新。期间审批已解决则不重发。
     */
    fun onNotificationDismissed(alertKey: String) {
        scope.launch {
            delay(DISMISS_REPOST_DELAY_MS)
            if (approvals.value.any { it.alertKey == alertKey }) render()
        }
    }

    /** 每条审批的独立通知 ID：按 alertKey 派生，多条互不覆盖。 */
    private fun notificationIdFor(item: PendingApproval): Int =
        0x200000 + ((item.alertKey.hashCode()) and 0xFFFFF)

    private suspend fun render() = renderMutex.withLock {
        // 锁内读最新状态：排队期间已解决/撤销时，旧渲染不会复活通知。
        val manager = NotificationManagerCompat.from(context)
        // 前后台都弹 heads-up 带按钮：用户反馈执行命令时只能在软件里允许，
        // 希望像系统通知一样直接点拒绝/允许。同一请求只提醒一次（alertedKeys），
        // 处理完逐条撤销，不重复打扰。
        val pending = approvals.value
        if (pending.isEmpty() || !settings.approvalNotificationEnabled.first()) {
            refreshJob?.cancel()
            refreshJob = null
            alertedKeys.clear()
            silentNotifiedKeys.clear()
            postedIds.values.forEach { manager.cancel(it) }
            postedIds.clear()
            manager.cancel(NOTIFICATION_ID)
            return@withLock
        }
        val channelImportance = notificationChannelImportance(context, CHANNEL_ID)
        if (!manager.areNotificationsEnabled() || notificationChannelBlocked(channelImportance)) {
            // 应用级开关开着时审批渠道仍可能被单独关掉：notify 会被系统静默
            // 丢弃，绝不能标记已提醒。权限/渠道状态不走 Flow，待审批还在时
            // 周期复查，用户重新打开后立即补弹。
            if (!warnedNotificationsDisabled) {
                warnedNotificationsDisabled = true
                FileLogger.w(TAG, "通知权限/审批通知渠道未开启，审批通知无法弹出")
            }
            schedulePermissionRecheck()
            return@withLock
        }
        warnedNotificationsDisabled = false
        val channelSilent = approvalChannelSilent(channelImportance)
        if (channelSilent && !warnedChannelSilent) {
            warnedChannelSilent = true
            FileLogger.w(TAG, "审批通知渠道被降为无声，审批通知只进通知栏不弹窗")
        }
        if (!channelSilent) warnedChannelSilent = false
        val currentKeys = pending.map { it.alertKey }.toSet()
        // 已解决/切到前台看的审批逐条撤销，其余保留。
        postedIds.keys.filter { it !in currentKeys }.forEach { key ->
            postedIds.remove(key)?.let { manager.cancel(it) }
            alertedKeys.remove(key)
            silentNotifiedKeys.remove(key)
        }
        if (channelSilent && currentKeys == silentNotifiedKeys) {
            // 无声渠道复查只等渠道恢复：同批审批不重复 notify，否则用户
            // 划掉通知后每 30 秒又静默「复活」。渠道恢复有声时正常补弹。
            schedulePermissionRecheck()
            return@withLock
        }
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(context.getString(R.string.notification_public_title))
            .build()
        var anySent = false
        pending.forEach { item ->
            val id = notificationIdFor(item)
            // 全文先拼再判预算：标题行+摘要+详情+提问选项合计超折叠预算
            // 即禁用放行按钮（按钮未展开就可点，1200 字展开预算挡不住
            // 折叠盲批），超展开预算再截断正文并明示。
            val fullBody = approvalNotificationBodyText(item)
            val decision = approvalNotificationDecision(
                requiresInAppConfirmation = item.requiresInAppConfirmation,
                body = fullBody
            )
            val body = buildString {
                if (decision.truncated) {
                    append(fullBody.take(APPROVAL_NOTIFICATION_VISIBLE_BUDGET_CHARS))
                    append("\n").append(
                        context.getString(R.string.notification_approval_truncated_in_app_only)
                    )
                } else {
                    append(fullBody)
                }
                if (item.requiresInAppConfirmation && !decision.truncated) {
                    append("\n").append(context.getString(R.string.notification_approval_in_app_only))
                } else if (decision.foldedTooLong && !decision.truncated) {
                    // 未截断但超折叠预算：明示为何没有放行按钮，须进 App 确认。
                    append("\n").append(context.getString(R.string.notification_approval_long_in_app_only))
                }
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle(context.getString(R.string.notification_approval_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(
                    NotificationSessionIntent.pendingIntent(context, item.sessionId, id)
                )
                .setDeleteIntent(dismissIntent(item))
                .setAutoCancel(true)
                .setGroup(GROUP)
                // 新审批必须重新弹窗+响铃；同一条重复渲染（含周期刷新）不重复打扰。
                // 渠道无声时先静默发出占位，不标记已提醒，渠道恢复后补弹。
                .setOnlyAlertOnce(channelSilent || item.alertKey in alertedKeys)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                // 锁屏只显示脱敏公开版本，会话名/审批细节不泄露。
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                // 进程被杀后自动过期，按钮不残留；存活时周期刷新续期。
                .setTimeoutAfter(NOTIFICATION_TIMEOUT_AFTER_MS)
            val requestId = item.requestId
            if (requestId != null) {
                when (item.kind) {
                    ApprovalKind.PERMISSION -> {
                        // 拒绝始终可挂；允许只在正文完整可见且非强确认时挂：
                        // 强确认/超预算截断时尾部不可见，挂允许即盲批，须回 App。
                        // 锁屏点允许由接收器拦截，解锁后可直接处理不必进 App。
                        builder.addAction(0, context.getString(R.string.notification_approval_action_reject), actionIntent(ApprovalKind.PERMISSION, PermissionChoice.REJECT.name, requestId, 11))
                        if (decision.allowActionVisible) {
                            builder.addAction(0, context.getString(R.string.notification_approval_action_allow), actionIntent(ApprovalKind.PERMISSION, PermissionChoice.ONCE.name, requestId, 12))
                        }
                    }
                    ApprovalKind.PLAN -> {
                        // 强确认计划（全文超通知上限/恢复 AUTO）不挂批准按钮，防盲批。
                        if (decision.allowActionVisible) {
                            builder.addAction(0, context.getString(R.string.notification_approval_action_approve_plan), actionIntent(ApprovalKind.PLAN, PlanApprovalChoice.APPROVE.name, requestId, 13))
                        }
                        builder.addAction(0, context.getString(R.string.notification_approval_action_reject), actionIntent(ApprovalKind.PLAN, PlanApprovalChoice.REFINE.name, requestId, 14))
                    }
                    ApprovalKind.QUESTION -> {
                        // 单选提问选项直接挂按钮作答；问题正文被截断时不挂，
                        // 否则看不到完整问题就作答同样是盲批，点通知进 App。
                        if (decision.allowActionVisible) {
                            item.questionOptions.take(3).forEachIndexed { index, option ->
                                builder.addAction(
                                    0, sanitizeApprovalNotificationText(option.label),
                                    actionIntent(ApprovalKind.QUESTION, index.toString(), requestId, 20 + index)
                                )
                            }
                        }
                    }
                }
            }
            val sent = runCatching { manager.notify(id, builder.build()) }
                .onFailure { FileLogger.w(TAG, "审批通知发送失败", it) }
                .isSuccess
            if (sent) {
                anySent = true
                postedIds[item.alertKey] = id
                if (channelSilent) {
                    silentNotifiedKeys.add(item.alertKey)
                } else {
                    alertedKeys.add(item.alertKey)
                    silentNotifiedKeys.remove(item.alertKey)
                }
            }
        }
        // 无声渠道靠短周期复查等恢复；正常有声走长周期续期即可。
        if (channelSilent || !anySent) schedulePermissionRecheck() else scheduleRefresh()
    }

    /** 长时间等待审批时续期过期时间，避免通知先于审批消失。 */
    private fun scheduleRefresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(NOTIFICATION_REFRESH_INTERVAL_MS)
            if (approvals.value.isNotEmpty()) render()
        }
    }

    /** 通知权限/渠道被关或降为无声时周期复查，恢复后补弹（审批解决则停）。 */
    private fun schedulePermissionRecheck() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(NOTIFICATION_PERMISSION_RECHECK_MS)
            if (approvals.value.isNotEmpty()) render()
        }
    }

    /**
     * PendingIntent 的等价判断忽略 extras，故 data 必须包含请求 id 和选择，
     * 避免新通知更新旧按钮，使旧通知意外批准后来的请求。
     */
    private fun actionIntent(kind: ApprovalKind, choice: String, requestId: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, AgentApprovalActionReceiver::class.java).apply {
            action = AgentApprovalActionReceiver.ACTION
            data = Uri.Builder().scheme("hulicode").authority("approval")
                .appendPath(kind.name).appendPath(requestId).appendPath(choice).build()
            putExtra(AgentApprovalActionReceiver.EXTRA_REQUEST_ID, requestId)
            putExtra(AgentApprovalActionReceiver.EXTRA_KIND, kind.name)
            putExtra(AgentApprovalActionReceiver.EXTRA_CHOICE, choice)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** 划掉通知的回调：data 带 alertKey 区分每条审批（PendingIntent 等价忽略 extras）。 */
    private fun dismissIntent(item: PendingApproval): PendingIntent {
        val intent = Intent(context, AgentApprovalActionReceiver::class.java).apply {
            action = AgentApprovalActionReceiver.ACTION_DISMISSED
            data = Uri.Builder().scheme("hulicode").authority("approval-dismissed")
                .appendPath(item.alertKey).build()
            putExtra(AgentApprovalActionReceiver.EXTRA_ALERT_KEY, item.alertKey)
        }
        return PendingIntent.getBroadcast(
            context,
            notificationIdFor(item),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun inForeground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}
