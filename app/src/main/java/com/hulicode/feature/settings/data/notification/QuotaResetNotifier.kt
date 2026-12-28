package com.hulicode.feature.settings.data.notification

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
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
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.settings.data.repository.HuliAccountProfileStore
import com.hulicode.feature.settings.domain.service.HuliGatewayClient
import com.hulicode.feature.settings.domain.service.HuliGatewayException
import com.hulicode.feature.settings.domain.service.QuotaResetNotifyPolicy
import com.hulicode.feature.settings.domain.service.isHuliGatewayProviderIdentity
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

    /** 发出成功后才落盘去重键（先发后记）：发送异常不丢通知，待补发重试。 */
    fun markNotified(resetAtMs: Long) {
        prefs.edit().putLong(KEY_LAST_NOTIFIED, resetAtMs).commit()
    }

    fun pendingMissedResetAtMs(): Long = prefs.getLong(KEY_PENDING_MISSED, 0L)

    fun setPendingMissedResetAtMs(value: Long) {
        prefs.edit().putLong(KEY_PENDING_MISSED, value).commit()
    }

    /** 上次回到前台时通知权限是否已授予：识别「刚授权」这一跳变以补发重排。 */
    fun notificationsGrantedSeen(): Boolean = prefs.getBoolean(KEY_GRANTED_SEEN, false)

    fun setNotificationsGrantedSeen(granted: Boolean) {
        prefs.edit().putBoolean(KEY_GRANTED_SEEN, granted).commit()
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
        const val KEY_GRANTED_SEEN = "notifications_granted_seen"
    }
}

/**
 * 公益站额度（次数 + token）重置的本地通知调度。
 *
 * 优先用 AlarmManager 精确闹钟排到服务端 `reset_at`（北京时间次日午夜）：
 * 本应用 targetSdk 锁定 28，Android 12+ 的精确闹钟权限门槛按 targetSdk 判定，
 * 声明 SCHEDULE_EXACT_ALARM 后默认可用；个别机型/用户在系统设置里关掉时
 * canScheduleExactAlarms() 为假，自动回落 WorkManager 一次性任务（可能被
 * 系统休眠延后，延后同日仍补发最近一次）。闹钟不跨重启，BOOT_COMPLETED /
 * MY_PACKAGE_REPLACED / 改时间时按本机排程记录重排或补发。
 * 触发后按 +24 小时暂排次日，登录/刷新额度拿到新的 reset_at 时重排覆盖。
 */
object QuotaResetNotifier {

    const val CHANNEL_ID = "huli_quota_reset"
    const val EXTRA_OPEN_ACCOUNT_SETTINGS = "open_account_settings"
    private const val UNIQUE_WORK_NAME = "huli-quota-reset-notify"
    private const val DUE_WORK_NAME = "huli-quota-reset-due"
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
        store.setNotificationsGrantedSeen(
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        )
        if (!enabled) {
            cancel(context)
            return
        }
        onQuotaRefreshed(context, resetAtRaw)
    }

    /**
     * 登录成功 / 打开账号页查到额度 / 手动刷新额度后调用：先补发错过的
     * 最近一次重置（同日任意时刻、跨多天只补最近一次），再按新的 reset_at 重排。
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

    /**
     * 回到前台时调用（授权后补发重排）：通知权限刚从未授予变为已授予
     * （权限弹窗点了允许、或去系统设置打开后返回），或有待补发/已过时刻的
     * 排程时，按本机缓存额度补发最近一次并重排下一次。无变化时不做事，
     * 避免每次 resume 都重排闹钟。
     */
    fun onAppResumed(context: Context) {
        val appContext = context.applicationContext
        val store = QuotaResetNotificationStore(appContext)
        val granted = NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        val wasGranted = store.notificationsGrantedSeen()
        if (granted != wasGranted) store.setNotificationsGrantedSeen(granted)
        if (!store.isEnabled() || !granted) return
        val now = System.currentTimeMillis()
        // Always re-arm on resume when enabled: a future alarm may have been
        // lost to exact-alarm revocation or force-stop with no local trace.
        onQuotaRefreshed(appContext, null)
    }

    fun cancel(context: Context) {
        val appContext = context.applicationContext
        WorkManager.getInstance(appContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        WorkManager.getInstance(appContext).cancelUniqueWork(DUE_WORK_NAME)
        cancelAlarm(appContext)
        QuotaResetNotificationStore(appContext).clearSchedule()
    }

    private fun alarmPendingIntent(context: Context, resetAtMs: Long): PendingIntent {
        val intent = Intent(context, QuotaResetAlarmReceiver::class.java)
            .putExtra(KEY_RESET_AT_MS, resetAtMs)
        return PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        // PendingIntent 等价判断忽略 extras，用任意 reset_at 构造即可取消同一闹钟。
        alarmManager.cancel(alarmPendingIntent(context, 0L))
    }

    /** 开机/更新/改时间后：排程还在未来则重排闹钟，已过则补发最近一次并排下一次。 */
    internal fun onBootOrTimeChanged(context: Context) {
        val appContext = context.applicationContext
        val store = QuotaResetNotificationStore(appContext)
        if (!store.isEnabled()) return
        val scheduled = store.scheduledResetAtMs()
        if (scheduled > System.currentTimeMillis()) {
            schedule(appContext, store, scheduled, System.currentTimeMillis(),
                ExistingWorkPolicy.REPLACE)
        } else if (scheduled > 0 || store.pendingMissedResetAtMs() > 0) {
            onQuotaRefreshed(appContext, null)
        }
    }

    /**
     * 补发错过的重置：待补发记录优先，其次已排程但已过时刻的那次。
     * 只补最近一次且未发过才发；通知被系统拦截（权限/渠道关）或发送异常时
     * 记为待补发，下次登录/刷新/授权后重试。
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
        // Do not notify unverified: route through Worker which rechecks the
        // provider token and server 401 before sending.
        store.setPendingMissedResetAtMs(candidate2)
        store.setScheduledResetAtMs(candidate2)
        enqueueDueCheck(context, candidate2)
    }

    internal fun applyPlan(
        context: Context,
        store: QuotaResetNotificationStore,
        plan: QuotaResetNotifyPolicy.Plan,
        nowMs: Long,
        workPolicy: ExistingWorkPolicy,
        verified: Boolean = false,
        accountToken: String? = null
    ) {
        when (plan.action) {
            QuotaResetNotifyPolicy.Action.DISABLED -> cancel(context)
            QuotaResetNotifyPolicy.Action.INVALID -> Unit
            QuotaResetNotifyPolicy.Action.SCHEDULE,
            QuotaResetNotifyPolicy.Action.SKIP_TO_NEXT ->
                plan.scheduleAtMs?.let { schedule(context, store, it, nowMs, workPolicy) }
            QuotaResetNotifyPolicy.Action.NOTIFY_NOW -> {
                val resetAtMs = plan.notifyResetAtMs ?: return
                if (!verified) {
                    store.setPendingMissedResetAtMs(resetAtMs)
                    store.setScheduledResetAtMs(resetAtMs)
                    enqueueDueCheck(context, resetAtMs)
                    return
                }
                if (!notifyNow(context, store, resetAtMs, accountToken)) {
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
        workPolicy: ExistingWorkPolicy,
        verified: Boolean = false
    ) {
        store.setScheduledResetAtMs(resetAtMs)
        if (scheduleExactAlarm(context, resetAtMs)) {
            // 精确闹钟已排：取消可能残留的回落 WorkManager 任务，避免双触发
            // （去重键也能挡住第二次，但没必要让它跑）。Worker 内续排
            // （APPEND_OR_REPLACE）时不取消，会把正在运行的自己停掉。
            if (workPolicy == ExistingWorkPolicy.REPLACE) {
                WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            }
            FileLogger.i(TAG, "额度重置通知已排程（精确闹钟）：$resetAtMs")
            return
        }
        val request = OneTimeWorkRequestBuilder<QuotaResetWorker>()
            .setInitialDelay((resetAtMs - nowMs).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_RESET_AT_MS to resetAtMs))
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, workPolicy, request)
        FileLogger.i(TAG, "额度重置通知已排程（WorkManager 回落）：$resetAtMs")
    }

    /** 精确闹钟可行才排并返回 true；权限被关/机型拒绝时返回 false 走回落。 */
    private fun scheduleExactAlarm(context: Context, resetAtMs: Long): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !alarmManager.canScheduleExactAlarms()
        ) {
            FileLogger.w(TAG, "精确闹钟权限未授予，额度重置通知回落 WorkManager")
            return false
        }
        return runCatching {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                resetAtMs,
                alarmPendingIntent(context, resetAtMs)
            )
            true
        }.onFailure {
            FileLogger.w(TAG, "精确闹钟排程失败，回落 WorkManager：${it.message}")
        }.getOrDefault(false)
    }

    /**
     * 发一条重置通知。同一 reset_at 已发过直接返回 true（视为已处理）；
     * 系统通知/渠道被关或发送抛异常时返回 false 且不记去重键，留待补发重试。
     * 先发后记去重键：发送失败不丢通知；极端情况下进程在发出后、落盘前
     * 被杀可能重发一次，通知 ID 固定会覆盖同一条，不会叠两条。
     */
    internal fun notifyNow(
        context: Context,
        store: QuotaResetNotificationStore,
        resetAtMs: Long,
        accountToken: String? = null
    ): Boolean {
        if (store.lastNotifiedResetAtMs() >= resetAtMs) return true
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
        val title = context.getString(R.string.huli_quota_reset_notification_title)
        val quota = HuliAccountProfileStore(context).load(accountToken)?.quota
        val body = when (
            QuotaResetNotifyPolicy.bodyKind(
                quota?.dailyLimit ?: 0,
                quota?.dailyTokenLimit ?: 0L
            )
        ) {
            QuotaResetNotifyPolicy.BodyKind.BOTH -> context.getString(
                R.string.huli_quota_reset_notification_body_fmt,
                QuotaResetNotifyPolicy.formatCount(quota!!.dailyLimit.toLong()),
                QuotaResetNotifyPolicy.formatCount(quota.dailyTokenLimit)
            )
            QuotaResetNotifyPolicy.BodyKind.REQUESTS_ONLY -> context.getString(
                R.string.huli_quota_reset_notification_body_requests_fmt,
                QuotaResetNotifyPolicy.formatCount(quota!!.dailyLimit.toLong())
            )
            QuotaResetNotifyPolicy.BodyKind.TOKENS_ONLY -> context.getString(
                R.string.huli_quota_reset_notification_body_tokens_fmt,
                QuotaResetNotifyPolicy.formatCount(quota!!.dailyTokenLimit)
            )
            QuotaResetNotifyPolicy.BodyKind.GENERIC ->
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
            // 先发后记：notify 抛异常时不落去重键，调用方记待补发重试。
            store.markNotified(resetAtMs)
            true
        }.onFailure {
            FileLogger.e(TAG, "发送额度重置通知失败，留待补发", it)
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

    internal fun resetAtFromIntent(intent: Intent?): Long =
        intent?.getLongExtra(KEY_RESET_AT_MS, 0L) ?: 0L

    /** 精确闹钟到点：立即入队 Worker 做完整复查（开关/供应商令牌/去重）后发送。 */
    internal fun enqueueDueCheck(context: Context, resetAtMs: Long) {
        // 不用 expedited：API<31 会走前台服务并要求 Worker 提供 ForegroundInfo；
        // 闹钟已唤醒进程，普通一次性任务会立即被调度。
        val request = OneTimeWorkRequestBuilder<QuotaResetWorker>()
            .setInputData(workDataOf(KEY_RESET_AT_MS to resetAtMs))
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(DUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}

/** 精确闹钟到点接收器（不导出，只有本应用的 PendingIntent 能触发）。 */
class QuotaResetAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val resetAtMs = QuotaResetNotifier.resetAtFromIntent(intent)
        if (resetAtMs > 0) QuotaResetNotifier.enqueueDueCheck(context, resetAtMs)
    }
}

/** 开机/应用更新/改时间后重排精确闹钟（闹钟不跨重启）；受保护广播不可被其它应用伪造。 */
class QuotaResetBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        QuotaResetNotifier.onBootOrTimeChanged(context)
    }
}

/**
 * 到点触发的 Worker（精确闹钟到点或 WorkManager 回落）：复查开关、排程
 * 是否仍是自己这一代、公益站供应商与账号令牌是否还在、去重，
 * 发通知后按 +24 小时暂排次日（登录/刷新时以服务端 reset_at 重排覆盖）。
 * 排下一次用 APPEND_OR_REPLACE，避免 REPLACE 把正在运行的自己取消掉。
 */
@HiltWorker
class QuotaResetWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val aiProviderDao: AIProviderDao
) : CoroutineWorker(context, workerParameters) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val store = QuotaResetNotificationStore(context)
        val resetAtMs = QuotaResetNotifier.resetAtFromInput(this)
        if (resetAtMs <= 0) return Result.success()
        if (!store.isEnabled()) {
            QuotaResetNotifier.cancel(context)
            return Result.success()
        }
        // 删供应商/清令牌后不通知：本地资料缓存可能还留着，以供应商表为准复查
        // （删除路径已主动取消排程，这里兜住备份还原等绕过仓库的路径）。
        // profile 校验必须带当前 token：旧账号缓存（或无 hash 的旧 profile）
        // 不能冒充当前账号触发通知。
        val accountToken = aiProviderDao.getAllProvidersOnce()
            .firstOrNull { provider ->
                isHuliGatewayProviderIdentity(provider.id, provider.baseUrl) &&
                    KeystoreCipher.decryptString(provider.apiKey).isNotBlank()
            }
            ?.let { KeystoreCipher.decryptString(it.apiKey) }
        // profile 与当前 token 不匹配（旧账号缓存/无 hash 旧 profile）时
        // 不直接取消：下方服务端校验成功后 save 会以当前 token 重建；
        // 校验失败/离线时 notifyNow 带 token 读取拿到 null，正文走通用版，
        // 绝不展示旧账号额度。
        if (accountToken == null) {
            HuliAccountProfileStore(context).clear()
            QuotaResetNotifier.cancel(context)
            return Result.success()
        }
        // 服务端撤销令牌本地无从得知：到点先验一次，401 才取消不通知；
        // 网络失败不误杀（本地令牌还在，照常通知），成功则顺带刷新额度缓存
        // 让通知正文用最新上限。
        val client = HuliGatewayClient()
        if (client.isConfigured) {
            val verified = runCatching { client.me(accountToken, forceRefresh = true) }
            // Account may have switched while verifying: never clear or
            // overwrite the new account based on the old token.
            val currentToken = aiProviderDao.getAllProvidersOnce()
                .firstOrNull { isHuliGatewayProviderIdentity(it.id, it.baseUrl) }
                ?.let { KeystoreCipher.decryptString(it.apiKey) }
            if (currentToken != accountToken) return Result.success()
            val error = verified.exceptionOrNull()
            if (error is HuliGatewayException && error.httpStatus == 401) {
                HuliAccountProfileStore(context).clear()
                QuotaResetNotifier.cancel(context)
                return Result.success()
            }
            verified.getOrNull()?.let { me ->
                HuliAccountProfileStore(context).save(me.account, me.quota, accountToken)
            }
        }
        // 已被更新的排程取代（刷新重排/开关重开）：旧任务不发、不再续排。
        if (store.scheduledResetAtMs() != resetAtMs && store.pendingMissedResetAtMs() != resetAtMs) return Result.success()
        val now = System.currentTimeMillis()
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = now,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = store.lastNotifiedResetAtMs()
        )
        QuotaResetNotifier.applyPlan(
            context, store, plan, now, ExistingWorkPolicy.APPEND_OR_REPLACE,
            verified = true, accountToken = accountToken
        )
        return Result.success()
    }
}
