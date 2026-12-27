package com.hulicode.feature.settings.data.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hulicode.MainActivity
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.settings.data.repository.HuliAccountProfileStore
import com.hulicode.feature.settings.domain.service.QuotaResetNotifyPolicy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * 额度重置通知的本机状态：开关（默认关）、已排程的 reset_at、
 * 上次已发的 reset_at（去重键）、错过待补发的 reset_at。
 * 只存本机 SharedPreferences，不进备份（不在备份导出清单内）。
 */
class QuotaResetNotificationStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun scheduledResetAtMs(): Long = prefs.getLong(KEY_SCHEDULED, 0L)

    fun setScheduledResetAtMs(value: Long) {
        prefs.edit().putLong(KEY_SCHEDULED, value).commit()
    }

    fun lastNotifiedResetAtMs(): Long = prefs.getLong(KEY_LAST_NOTIFIED, 0L)

    /** 先落盘再发通知：进程在发通知前后被杀都不会对同一 reset_at 重发。 */
    fun markNotified(resetAtMs: Long) {
        prefs.edit().putLong(KEY_LAST_NOTIFIED, resetAtMs).commit()
    }

    fun pendingMissedResetAtMs(): Long = prefs.getLong(KEY_PENDING_MISSED, 0L)

    fun setPendingMissedResetAtMs(value: Long) {
        prefs.edit().putLong(KEY_PENDING_MISSED, value).commit()
    }

    /** 取消排程时清排程与待补发；保留开关与去重键（同日重开不重发）。 */
    fun clearSchedule() {
        prefs.edit()
            .putLong(KEY_SCHEDULED, 0L)
            .putLong(KEY_PENDING_MISSED, 0L)
            .commit()
    }

    private companion object {
        const val PREFS_NAME = "huli_quota_reset_notify"
        const val KEY_ENABLED = "enabled"
        const val KEY_SCHEDULED = "scheduled_reset_at_ms"
        const val KEY_LAST_NOTIFIED = "last_notified_reset_at_ms"
        const val KEY_PENDING_MISSED = "pending_missed_reset_at_ms"
    }
}

/**
 * 公益站额度（次数 + token）重置的本地通知调度。
 *
 * 用 WorkManager 一次性任务排到服务端 `reset_at`（北京时间次日午夜），
 * 与保活/自动备份同一套现有调度体系；任务持久化，进程被杀/重启后仍会触发
 * （系统休眠可能延后，延后落在补发窗口内仍发，太旧则跳过）。
 * 触发后按 +24 小时暂排次日，登录/刷新额度拿到新的 reset_at 时重排覆盖。
 */
object QuotaResetNotifier {

    const val CHANNEL_ID = "huli_quota_reset"
    const val EXTRA_OPEN_ACCOUNT_SETTINGS = "open_account_settings"
    private const val UNIQUE_WORK_NAME = "huli-quota-reset-notify"
    private const val NOTIFICATION_ID = 1004
    private const val KEY_RESET_AT_MS = "reset_at_ms"
    private const val TAG = "QuotaResetNotifier"

    fun isEnabled(context: Context): Boolean =
        QuotaResetNotificationStore(context).isEnabled()

    /**
     * 账号设置开关切换：关则取消排程；开则按当前额度 reset_at 排程
     * （[resetAtRaw] 缺失时回落本机缓存的额度，都没有则等下次登录/刷新）。
     */
    fun setEnabled(context: Context, enabled: Boolean, resetAtRaw: String? = null) {
        val store = QuotaResetNotificationStore(context)
        store.setEnabled(enabled)
        if (!enabled) {
            cancel(context)
            return
        }
        onQuotaRefreshed(context, resetAtRaw)
    }

    /**
     * 登录成功 / 打开账号页查到额度 / 手动刷新额度后调用：先处理错过的
     * 上一次重置（窗口内补发一次、太旧跳过），再按新的 reset_at 重排。
     * 开关关时确保无残留排程；reset_at 缺失/不可解析时不动已有排程
     * （一次额度查询失败不该把已排好的通知弄丢）。
     */
    fun onQuotaRefreshed(context: Context, resetAtRaw: String?) {
        val appContext = context.applicationContext
        val store = QuotaResetNotificationStore(appContext)
        if (!store.isEnabled()) {
            cancel(appContext)
            return
        }
        val now = System.currentTimeMillis()
        catchUpMissed(appContext, store, now)
        val raw = resetAtRaw?.takeIf { it.isNotBlank() }
            ?: HuliAccountProfileStore(appContext).load()?.quota?.resetAt
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = now,
            resetAtMs = QuotaResetNotifyPolicy.parseResetAtMs(raw),
            lastNotifiedResetAtMs = store.lastNotifiedResetAtMs()
        )
        applyPlan(appContext, store, plan, now, ExistingWorkPolicy.REPLACE)
    }

    /** 退出登录：取消排程（开关与去重键保留，重新登录后按开关状态恢复）。 */
    fun onLoggedOut(context: Context) {
        cancel(context)
    }

    fun cancel(context: Context) {
        val appContext = context.applicationContext
        WorkManager.getInstance(appContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        QuotaResetNotificationStore(appContext).clearSchedule()
    }

    /**
     * 补发错过的重置：待补发记录优先，其次已排程但已过时刻的那次。
     * 窗口内且未发过才补发；通知被系统拦截（权限/渠道关）时记为待补发，
     * 下次登录/刷新在窗口内重试；太旧直接丢弃。
     */
    private fun catchUpMissed(
        context: Context,
        store: QuotaResetNotificationStore,
        nowMs: Long
    ) {
        val candidate = store.pendingMissedResetAtMs().takeIf { it > 0 }
            ?: store.scheduledResetAtMs().takeIf { it in 1..nowMs }
            ?: return
        if (store.lastNotifiedResetAtMs() == candidate) {
            store.setPendingMissedResetAtMs(0L)
            return
        }
        // 跨多天只补最近一次：把旧候选推进到最近的午夜。
        val latest = QuotaResetNotifyPolicy.nextAfter(candidate, nowMs) -
            QuotaResetNotifyPolicy.DAY_MS
        if (store.lastNotifiedResetAtMs() >= latest) {
            store.setPendingMissedResetAtMs(0L)
            return
        }
        val candidate2 = latest
        if (notifyNow(context, store, candidate2)) {
            store.setPendingMissedResetAtMs(0L)
        } else {
            store.setPendingMissedResetAtMs(candidate2)
        }
    }

    internal fun applyPlan(
        context: Context,
        store: QuotaResetNotificationStore,
        plan: QuotaResetNotifyPolicy.Plan,
        nowMs: Long,
        workPolicy: ExistingWorkPolicy
    ) {
        when (plan.action) {
            QuotaResetNotifyPolicy.Action.DISABLED -> cancel(context)
            QuotaResetNotifyPolicy.Action.INVALID -> Unit
            QuotaResetNotifyPolicy.Action.SCHEDULE,
            QuotaResetNotifyPolicy.Action.SKIP_TO_NEXT ->
                plan.scheduleAtMs?.let { schedule(context, store, it, nowMs, workPolicy) }
            QuotaResetNotifyPolicy.Action.NOTIFY_NOW -> {
                val resetAtMs = plan.notifyResetAtMs ?: return
                if (!notifyNow(context, store, resetAtMs)) {
                    store.setPendingMissedResetAtMs(resetAtMs)
                }
                plan.scheduleAtMs?.let { schedule(context, store, it, nowMs, workPolicy) }
            }
        }
    }

    private fun schedule(
        context: Context,
        store: QuotaResetNotificationStore,
        resetAtMs: Long,
        nowMs: Long,
        workPolicy: ExistingWorkPolicy
    ) {
        store.setScheduledResetAtMs(resetAtMs)
        val request = OneTimeWorkRequestBuilder<QuotaResetWorker>()
            .setInitialDelay((resetAtMs - nowMs).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_RESET_AT_MS to resetAtMs))
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, workPolicy, request)
        FileLogger.i(TAG, "额度重置通知已排程：$resetAtMs")
    }

    /**
     * 发一条重置通知。同一 reset_at 已发过直接返回 true（视为已处理）；
     * 系统通知/渠道被关时返回 false 且不记去重键，留待补发重试。
     */
    internal fun notifyNow(
        context: Context,
        store: QuotaResetNotificationStore,
        resetAtMs: Long
    ): Boolean {
        if (store.lastNotifiedResetAtMs() == resetAtMs) return true
        ensureChannel(context)
        val manager = NotificationManagerCompat.from(context)
        val channelBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID)?.importance ==
            NotificationManager.IMPORTANCE_NONE
        if (!manager.areNotificationsEnabled() || channelBlocked) {
            FileLogger.w(TAG, "系统通知/额度重置渠道未开启，重置通知暂缓补发")
            return false
        }
        // 先记去重键再发：宁可极端情况下少发一次，也不重复打扰。
        store.markNotified(resetAtMs)
        val title = context.getString(R.string.huli_quota_reset_notification_title)
        val quota = HuliAccountProfileStore(context).load()?.quota
        val body = if (quota != null && quota.dailyLimit > 0) {
            context.getString(
                R.string.huli_quota_reset_notification_body_fmt,
                quota.dailyLimit, quota.dailyTokenLimit
            )
        } else {
            context.getString(R.string.huli_quota_reset_notification_body)
        }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_ACCOUNT_SETTINGS, true)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        return runCatching {
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.onFailure {
            FileLogger.e(TAG, "发送额度重置通知失败", it)
        }.getOrDefault(false)
    }

    /** 渠道在 NotificationInitStep 统一创建；这里兜底 Worker 先于初始化跑到的情况。 */
    internal fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_huli_quota_reset),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description =
                    context.getString(R.string.notification_channel_huli_quota_reset_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }

    internal fun resetAtFromInput(worker: CoroutineWorker): Long =
        worker.inputData.getLong(KEY_RESET_AT_MS, 0L)
}

/**
 * 到点触发的 Worker：复查开关、排程是否仍是自己这一代、去重与补发窗口，
 * 发通知后按 +24 小时暂排次日（登录/刷新时以服务端 reset_at 重排覆盖）。
 * 排下一次用 APPEND_OR_REPLACE，避免 REPLACE 把正在运行的自己取消掉。
 */
@HiltWorker
class QuotaResetWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters
) : CoroutineWorker(context, workerParameters) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val store = QuotaResetNotificationStore(context)
        val resetAtMs = QuotaResetNotifier.resetAtFromInput(this)
        if (resetAtMs <= 0) return Result.success()
        if (!store.isEnabled() || HuliAccountProfileStore(context).load() == null) {
            QuotaResetNotifier.cancel(context)
            return Result.success()
        }
        // 已被更新的排程取代（刷新重排/开关重开）：旧任务不发、不再续排。
        if (store.scheduledResetAtMs() != resetAtMs) return Result.success()
        val now = System.currentTimeMillis()
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = now,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = store.lastNotifiedResetAtMs()
        )
        QuotaResetNotifier.applyPlan(
            context, store, plan, now, ExistingWorkPolicy.APPEND_OR_REPLACE
        )
        return Result.success()
    }
}
