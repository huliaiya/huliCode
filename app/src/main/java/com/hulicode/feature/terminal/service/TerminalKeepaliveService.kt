package com.hulicode.feature.terminal.service

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hulicode.MainActivity
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.rethrowIfFatalOrCancellation
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.runIsolatedCallback
import com.hulicode.R
import com.hulicode.feature.terminal.domain.KeepalivePreferences
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class TerminalKeepaliveService : Service() {
    private val binder = LocalBinder()

    /**
     * 已登记的保活 owner（agent 运行 / 后台终端 / SSH 各一个）。
     * 幂等登记：同一 owner 重复 start 不重复计数，stop 只摘自己，
     * 避免计数泄漏导致服务永不停止、或一方结束误停另一方的保活。
     * 带 generation 的 owner（agent 运行）另做过期启停过滤，见 [KeepaliveOwnerRegistry]。
     */
    private val sessionOwners = KeepaliveOwnerRegistry()
    private val sessionCount: Int get() = sessionOwners.count

    /** 当前是否已成功进入前台。 */
    private var inForeground = false

    /** 用户在设置页开启的常驻保活：为 true 时即便没有后台会话也保持前台通知。 */
    private var persistent = false

    /** 已收到显式启停常驻的动作：onCreate 的异步恢复不得覆盖其后的显式关闭。 */
    private var explicitPersistentAction = false

    /** 任务已被划掉：异步恢复不得在 onTaskRemoved 之后把服务重新拉起。 */
    private var taskRemoved = false

    @Inject
    lateinit var keepaliveSettings: KeepalivePreferences

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + AppCoroutineExceptionHandler())

    /** 有 owner 时持有的单把 Wi-Fi 锁（模式按 API 版本选有效档，见 acquireWifiLocks）。 */
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiLockInitialized = false

    /**
     * 有 owner 时持有的 CPU 唤醒锁：终端/SSH 没有 Agent 的唤醒锁兜底，靠它防息屏冻结。
     * 仅常驻保活（无 owner）不持双锁，允许 CPU 休眠，见 syncLocks。
     */
    private var wakeLock: PowerManager.WakeLock? = null

    inner class LocalBinder : Binder() {
        fun getService(): TerminalKeepaliveService = this@TerminalKeepaliveService
    }

    override fun onCreate() {
        super.onCreate()
        // 非协程系统回调隔离：普通 Exception 只记日志不崩进程，Error 上抛。
        // Hilt 注入在生成的父类 onCreate，注入失败不在此隔离范围内。
        runIsolatedCallback("保活服务 onCreate", Unit) { onCreateInternal() }
    }

    private fun onCreateInternal() {
        FileLogger.i(TAG, "Service created")
        // 服务内统一心跳：仅有 owner 时每 5 分钟重申前台并续期双锁
        // （唤醒锁超时 6 小时，5 分钟续期足够）。仅常驻保活不持锁，
        // 无需心跳唤醒，通知文案也不随时间变化。此前服务锁 6 小时到期
        // 无人续期（终端/SSH 长跑会静默失去唤醒锁），服务被厂商杀后
        // 重建 owner 登记丢失也靠心跳+RunKeepalive 看门狗补登记。
        serviceScope.launch {
            while (true) {
                kotlinx.coroutines.delay(HEARTBEAT_INTERVAL_MS)
                // 轻量 owner（无障碍）不持锁，无需心跳续期。
                if (sessionOwners.snapshot().any { it !in LIGHTWEIGHT_OWNERS }) ensureForeground()
            }
        }
        // 进程被系统回收后 START_STICKY 重建：persistent 是内存态会丢失。
        // 从持久化开关恢复常驻前台，否则服务空转后 stopSelf，保活形同虚设。
        serviceScope.launch {
            if (keepaliveSettings.isEnabled() && !explicitPersistentAction && !taskRemoved &&
                !isTaskRemovedSuppressed(this@TerminalKeepaliveService)
            ) {
                persistent = true
                ensureForeground()
                FileLogger.i(TAG, "Restored persistent keepalive after restart")
            } else if (!persistent && sessionOwners.isEmpty && !explicitPersistentAction) {
                // START_STICKY 空重建且无人持有：先前 ensureForeground 只是占位满足
                // 前台启动时限，确认无常驻需求后撤下，不留常驻通知。
                stopForegroundAndSelf()
            }
        }
    }

    override fun onDestroy() {
        // 每步独立隔离：一步抛错不能挡住放锁与 super.onDestroy。
        runIsolatedCallback("保活服务 onDestroy", Unit) {
            startRequested = false
            inForeground = false
            serviceScope.cancel()
        }
        runIsolatedCallback("保活服务 onDestroy 放锁", Unit) {
            releaseWifiLocks()
            releaseWakeLock()
        }
        runIsolatedCallback("保活服务 super.onDestroy", Unit) { super.onDestroy() }
    }

    /** Android 15+ dataSync 前台服务超时回调：必须在时限内停前台，否则系统强杀进程。 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        runIsolatedCallback("保活服务 onTimeout", Unit) {
            FileLogger.w(TAG, "Foreground service timeout startId=$startId type=$fgsType, stopping")
            stopForegroundAndSelf()
        }
    }

    private fun stopForegroundAndSelf() {
        // stopForeground 本身也可能抛（服务记录已被系统回收等），
        // 不能让它挡住后面的放锁与 stopSelf，更不能崩进程。
        runCatchingNonFatal { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            .onFailure { FileLogger.w(TAG, "stopForeground failed", it) }
        inForeground = false
        releaseWifiLocks()
        releaseWakeLock()
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        runIsolatedCallback("保活服务 onTaskRemoved", Unit) { onTaskRemovedInternal(rootIntent) }
    }

    private fun onTaskRemovedInternal(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 有活跃 owner（Agent 运行/后台终端/SSH）时划掉任务/一键清理不撤保活：
        // 任务还在进程里跑却失去前台服务保护，正是部分机型后台异常中断的主因。
        // 只在仅常驻保活、无活跃 owner 时才按「划掉即停」处理。
        if (!sessionOwners.isEmpty) {
            FileLogger.i(TAG, "Task removed but sessions active, keepalive retained owners=${sessionOwners.snapshot()}")
            ensureForeground()
            return
        }
        // 用户从最近任务划掉 app = 明确不要后台运行：停掉前台服务并取消 WorkManager 周期兜底，
        // 否则进程被杀后服务会被 START_STICKY 或 KeepaliveWorker 重新拉起并弹通知。
        // 开关本身保持不变，下次打开 app 时由 MainActivity / AIEditorApp 自动恢复。
        // 抑制标记持久化：进程存活时 RunKeepalive 看门狗、进程重启后 START_STICKY/
        // Worker/初始化恢复都不得把服务拉回，直到用户下次前台打开 app 清除标记。
        taskRemoved = true
        setTaskRemovedSuppression(this, true)
        KeepaliveWorker.cancel(this)
        stopForegroundAndSelf()
        FileLogger.i(TAG, "Task removed, keepalive stopped")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        try {
            onStartCommandInternal(intent, flags, startId)
        } catch (t: Throwable) {
            // 非协程系统回调隔离：普通 Exception 只记日志不崩进程，Error 上抛。
            // 尚未进前台时失败必须 stopSelf，否则 FGS 启动时限到期系统强杀进程。
            t.rethrowIfFatalOrCancellation()
            FileLogger.e(TAG, "onStartCommand failed, action=${intent?.action}", t)
            if (!inForeground) {
                startRequested = false
                runCatchingNonFatal { stopSelf() }
            }
            START_NOT_STICKY
        }

    private fun onStartCommandInternal(intent: Intent?, flags: Int, startId: Int): Int {
        // 活跃工作例外：无障碍保活与正在执行的 AI/终端/SSH 会话不得被划掉抑制挡住。
        // 此前仅无障碍例外：服务被厂商杀后重建、owner 登记表为空的窗口里用户
        // 一键清理/划掉任务即写入抑制，看门狗此后每周期 startSession 都被拒，
        // 运行在无前台保护下被冻结/回收——后台莫名停止的主链之一。
        // 活跃 owner 的 start 本身即证明有任务在跑，清抑制并恢复保活；
        // 常驻保活（无任务）仍受抑制，不会划掉后自己弹回。
        val intentOwner = intent?.getStringExtra(EXTRA_OWNER)
        val isActiveWorkAction = intentOwner != null && intentOwner in ACTIVE_WORK_OWNERS &&
            (intent?.action == ACTION_START_SESSION || intent?.action == ACTION_STOP_SESSION)
        if (isActiveWorkAction && intent?.action == ACTION_START_SESSION) {
            taskRemoved = false
            if (isTaskRemovedSuppressed(this)) setTaskRemovedSuppression(this, false)
        }
        if ((taskRemoved || isTaskRemovedSuppressed(this)) && !isActiveWorkAction) {
            // 划掉任务后任何拉起（看门狗 startSession、START_STICKY 重建、
            // Worker/初始化恢复）一律拒绝且不粘性重启，用户前台打开 app 后才恢复。
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }
        if (intent == null) {
            // START_STICKY 重建：立即进前台满足启动时限，常驻与否由 onCreate
            // 异步核对开关后决定（无人持有时在那里撤下）。
            ensureForeground()
            return START_STICKY
        }
        when (intent.action) {
            ACTION_START_SESSION -> {
                val owner = intent.getStringExtra(EXTRA_OWNER) ?: OWNER_LEGACY
                if (!sessionOwners.start(owner, intent.generationExtra())) {
                    // 过期 generation 的 start（旧一轮的 intent 迟到/乱序）：
                    // 不登记、更不能把已停的服务重新拉进前台。
                    FileLogger.i(TAG, "Stale session start ignored, owner=$owner owners=${sessionOwners.snapshot()}")
                    if (sessionOwners.isEmpty && !persistent) stopForegroundAndSelf() else ensureForeground()
                } else {
                    ensureForeground()
                    FileLogger.i(TAG, "Session started, owners=${sessionOwners.snapshot()}")
                }
            }
            ACTION_STOP_SESSION -> {
                val owner = intent.getStringExtra(EXTRA_OWNER) ?: OWNER_LEGACY
                if (!sessionOwners.stop(owner, intent.generationExtra())) {
                    FileLogger.i(TAG, "Stale session stop ignored, owner=$owner owners=${sessionOwners.snapshot()}")
                }
                if (sessionOwners.isEmpty && !persistent) {
                    stopForegroundAndSelf()
                    FileLogger.i(TAG, "All sessions ended, stopping service")
                } else {
                    ensureForeground()
                    FileLogger.i(TAG, "Session ended, owners=${sessionOwners.snapshot()}, persistent=$persistent")
                }
            }
            ACTION_ENABLE_PERSISTENT -> {
                explicitPersistentAction = true
                persistent = true
                ensureForeground()
                FileLogger.i(TAG, "Persistent keepalive enabled")
            }
            ACTION_DISABLE_PERSISTENT -> {
                explicitPersistentAction = true
                persistent = false
                if (sessionOwners.isEmpty) {
                    stopForegroundAndSelf()
                    FileLogger.i(TAG, "Persistent keepalive disabled, no sessions, stopping service")
                } else {
                    ensureForeground()
                    FileLogger.i(TAG, "Persistent keepalive disabled, sessions still running count=$sessionCount")
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder =
        runIsolatedCallback("保活服务 onBind", binder) { binder }

    /**
     * 进入前台并刷新通知；文案随「常驻保活 / 后台会话」组合变化。
     * 双锁按 owner 分档（见 syncLocks）：所有 owner 登记/摘除与常驻
     * 开关入口最终都经此处或 stopForegroundAndSelf，故锁状态在此统一同步。
     *
     * startForeground 在 Android 12+ 从后台启动前台服务时可能抛
     * ForegroundServiceStartNotAllowedException，此处捕获仅记录——常驻通知本次未能展示，
     * 不应让进程崩溃（设置页的开关仍是开启态，下次前台时由 [com.hulicode.MainActivity] 恢复）。
     *
     * 经 startForegroundService 拉起的服务若始终没调用 startForeground，系统到期会抛
     * ForegroundServiceDidNotStartInTimeException 直接杀进程；所以尚未进前台时失败必须立刻停掉服务。
     *
     * 通知构建（getString/PendingIntent/Builder）与 startForeground 同属
     * 一条失败链，整段兜底：构建期抛错与进前台失败同口径处理，
     * 不崩进程（ForegroundServiceStartNotAllowedException /
     * SecurityException 等均在此或内层 runCatching 被捕获）。
     */
    private fun ensureForeground() {
        try {
            ensureForegroundInternal()
        } catch (e: Exception) {
            FileLogger.e(TAG, "ensureForeground failed", e)
            if (!inForeground) {
                startRequested = false
                stopSelf()
            } else {
                syncLocks()
            }
        }
    }

    private fun ensureForegroundInternal() {
        // 轻量 owner（无障碍）不算后台会话，通知文案不报会话数。
        val activeCount = sessionOwners.snapshot().count { it !in LIGHTWEIGHT_OWNERS }
        val text = when {
            activeCount > 0 && persistent ->
                getString(R.string.notification_keepalive_persistent_sessions, activeCount)
            activeCount > 0 ->
                getString(R.string.notification_keepalive_running_sessions, activeCount)
            else -> getString(R.string.notification_keepalive_enabled)
        }
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            // 锁屏只显示应用名与脱敏提示，不暴露会话数量等细节。
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            // 立即展示：DEFERRED 会被部分厂商当低优先级后台服务治理。
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

        // 渠道兜底：正常由 NotificationInitStep 在 Application.onCreate 创建，
        // 但初始化步失败/渠道被删时 startForeground 会因通知无效抛错、服务
        // 被迫 stopSelf，退后台后整轮运行失去前台保活。进前台前幂等补建。
        ensureNotificationChannel()
        runCatchingNonFatal {
            // Android 14+ 传 specialUse（Manifest 同步声明）：dataSync 在
            // Android 15+ 累计 6 小时超时，onTimeout 停前台后长任务失去
            // 保护被回收；specialUse 无此超时，适合用户显式启动的长任务。
            // 低版本回落 dataSync（与 Manifest 声明的并集一致）。
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
            .onSuccess {
                inForeground = true
                syncLocks()
            }
            .onFailure {
                FileLogger.e(TAG, "startForeground failed", it)
                if (!inForeground) {
                    startRequested = false
                    stopSelf()
                } else {
                    // 已在前台仅刷新失败：锁状态仍须跟随 owner 变化，
                    // 否则最后一个 owner 摘除时放锁会被失败吞掉而泄漏。
                    syncLocks()
                }
            }
    }

    /** 幂等补建保活通知渠道（重要性与 NotificationInitStep 一致，已存在时系统忽略）。 */
    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatchingNonFatal {
            val manager = getSystemService(android.app.NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                android.app.NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel_terminal_service),
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = getString(R.string.notification_channel_terminal_service_desc)
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                }
            )
        }.onFailure { FileLogger.w(TAG, "ensureNotificationChannel failed", it) }
    }

    /**
     * 按 owner 有无同步双锁：有 owner（agent 运行/后台终端/SSH）才持
     * Wi-Fi 锁与 CPU 唤醒锁防息屏冻结；无 owner（仅常驻保活）只保留
     * 前台通知、释放双锁，允许 CPU 休眠，避免常驻开关开着就 24 小时
     * 不休眠。owner 从 0 到 1 时拿锁、从 1 到 0 且仅剩常驻时放锁，
     * 均由 ensureForeground 调用本函数统一处理；服务停止/onDestroy
     * 的原有 release 路径保留兜底。
     */
    private fun syncLocks() {
        // 轻量 owner（无障碍保活）只借前台服务防厂商杀进程/关开关，
        // 不持 Wi-Fi/CPU 锁，避免无障碍开着就 24 小时不休眠耗电。
        if (sessionOwners.snapshot().any { it !in LIGHTWEIGHT_OWNERS }) {
            acquireWifiLocks()
            acquireWakeLock()
        } else {
            releaseWifiLocks()
            releaseWakeLock()
        }
    }

    /**
     * 获取单把 Wi-Fi 锁。WIFI_MODE_FULL 自 API 29 起废弃且无实际作用
     * （息屏后 Wi-Fi 照样休眠断流），按版本选有效模式：29-33 高性能、
     * 34+ 低延迟（仅亮屏前台有效，后台可靠性仍靠 FGS+唤醒锁+电池无限制）、
     * 低版本 FULL。WifiLock.acquire() 无带超时重载（与 WakeLock 不同），
     * 非引用计数下重复 acquire 幂等，有 owner 时每次 ensureForeground
     * 与心跳确保持有，无 owner 时由 syncLocks 释放，服务停止时亦 release。
     */
    private fun acquireWifiLocks() {
        runCatchingNonFatal {
            if (!wifiLockInitialized) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                @Suppress("DEPRECATION")
                val mode = when {
                    Build.VERSION.SDK_INT >= 34 -> WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    else -> WifiManager.WIFI_MODE_FULL
                }
                wifiLock = wm.createWifiLock(mode, "HuliCode:Keepalive")
                    .apply { setReferenceCounted(false) }
                wifiLockInitialized = true
            }
            // WifiLock 无 acquire(timeout) 重载，传参会编译失败；无超时持有靠 release 释放。
            wifiLock?.acquire()
        }.onFailure { FileLogger.w(TAG, "acquireWifiLock failed", it) }
    }

    private fun releaseWifiLocks() {
        wifiLock?.let { lock ->
            runCatchingNonFatal { if (lock.isHeld) lock.release() }
        }
    }

    private fun acquireWakeLock() {
        runCatchingNonFatal {
            val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HuliCode:KeepaliveService")
                ?.apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            // 带超时获取、有 owner 时每次 ensureForeground 与 5 分钟心跳续期：
            // owner 泄漏/服务异常时唤醒锁不会无界持有耗电。
            lock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        }.onFailure { FileLogger.w(TAG, "acquireWakeLock failed", it) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatchingNonFatal { if (lock.isHeld) lock.release() } }
    }

    companion object {
        private const val TAG = "TerminalKeepaliveService"
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60 * 60 * 1000
        // 心跳 5 分钟：仅有 owner 时续锁，唤醒锁超时 6 小时足够覆盖。
        private const val HEARTBEAT_INTERVAL_MS = 5L * 60_000L
        private const val NOTIFICATION_ID = 1
        // v2：旧渠道 IMPORTANCE_LOW 创建后不可改，低重要性常驻通知在部分厂商
        // 被当可清理后台服务；换 id 升 DEFAULT（静音无振动，只借重要性保活）。
        private const val CHANNEL_ID = "terminal_service_v2"
        const val ACTION_START_SESSION = "com.hulicode.action.START_SESSION"
        const val ACTION_STOP_SESSION = "com.hulicode.action.STOP_SESSION"
        const val ACTION_ENABLE_PERSISTENT = "com.hulicode.action.ENABLE_PERSISTENT"
        const val ACTION_DISABLE_PERSISTENT = "com.hulicode.action.DISABLE_PERSISTENT"
        private const val EXTRA_OWNER = "owner"
        private const val EXTRA_GENERATION = "generation"
        private const val OWNER_LEGACY = "legacy"
        const val OWNER_TERMINAL = "terminal-background"
        const val OWNER_SSH = "ssh"
        /** AI 运行 owner（与 RunKeepalive.OWNER 同值）。 */
        const val OWNER_AGENT_RUN = "agent-run"
        /** 有真实任务在跑的 owner：划掉抑制不得挡其保活登记。 */
        private val ACTIVE_WORK_OWNERS =
            setOf(OWNER_ACCESSIBILITY, OWNER_AGENT_RUN, OWNER_TERMINAL, OWNER_SSH)
        /** 无障碍保活 owner：轻量档，只保前台服务不持双锁，划掉任务不撤。 */
        const val OWNER_ACCESSIBILITY = "accessibility"
        private val LIGHTWEIGHT_OWNERS = setOf(OWNER_ACCESSIBILITY)

        @Volatile
        private var startRequested = false

        private const val SUPPRESSION_PREFS = "keepalive_suppression"
        private const val KEY_TASK_REMOVED = "task_removed"

        /** 划掉任务后的保活抑制是否生效（持久化，跨进程重启有效）。 */
        fun isTaskRemovedSuppressed(context: Context): Boolean =
            context.getSharedPreferences(SUPPRESSION_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_TASK_REMOVED, false)

        internal fun setTaskRemovedSuppression(context: Context, suppressed: Boolean) {
            context.getSharedPreferences(SUPPRESSION_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_TASK_REMOVED, suppressed).commit()
        }

        /** 用户前台打开 app 时清除划掉抑制，保活恢复正常启停。 */
        fun clearTaskRemovedSuppression(context: Context) {
            if (isTaskRemovedSuppressed(context)) setTaskRemovedSuppression(context, false)
        }

        /** 开启常驻保活（幂等）。返回是否成功投递启动请求。划掉抑制期直接拒绝。 */
        fun enablePersistent(context: Context): Boolean {
            if (isTaskRemovedSuppressed(context)) return false
            val intent = Intent(context, TerminalKeepaliveService::class.java).apply {
                action = ACTION_ENABLE_PERSISTENT
            }
            return runCatchingNonFatal {
                ContextCompat.startForegroundService(context, intent)
                startRequested = true
                true
            }.onFailure {
                if (isBackgroundStartRestriction(it)) {
                    FileLogger.i(TAG, "enablePersistent skipped: app in background, alarm retry scheduled")
                    scheduleRetry(context, owner = null, generation = null)
                } else {
                    FileLogger.e(TAG, "enablePersistent startService failed", it)
                }
            }.getOrDefault(false)
        }

        /** 关闭常驻保活（幂等）。仅在确曾启动或服务运行中时发送停止动作，避免后台凭空拉起服务。 */
        fun disablePersistent(context: Context) {
            cancelRetry(context, owner = null)
            if (!startRequested && !isRunning(context)) return
            val intent = Intent(context, TerminalKeepaliveService::class.java).apply {
                action = ACTION_DISABLE_PERSISTENT
            }
            runCatchingNonFatal { context.startService(intent) }
                .onFailure {
                    if (isBackgroundStartRestriction(it)) {
                        startRequested = false
                    } else {
                        FileLogger.e(TAG, "disablePersistent startService failed", it)
                    }
                }
        }

        /**
         * 以 owner 幂等登记保活（不改变用户常驻开关）；返回是否投递成功。
         * [generation] 非空时服务侧按 generation 过滤过期启停（intent 乱序兜底）：
         * 同一 owner 的 start/stop 须用单调递增的 generation，stop 大于其 start。
         */
        fun startSession(context: Context, owner: String, generation: Long? = null): Boolean {
            // 划掉抑制只挡常驻保活自拉回；活跃工作 owner 登记即证明任务在跑，
            // 清抑制恢复保活（见 onStartCommand 同口径说明）。
            if (owner in ACTIVE_WORK_OWNERS) {
                if (isTaskRemovedSuppressed(context)) setTaskRemovedSuppression(context, false)
            } else if (isTaskRemovedSuppressed(context)) return false
            val intent = Intent(context, TerminalKeepaliveService::class.java).apply {
                action = ACTION_START_SESSION
                putExtra(EXTRA_OWNER, owner)
                generation?.let { putExtra(EXTRA_GENERATION, it) }
            }
            return runCatchingNonFatal {
                ContextCompat.startForegroundService(context, intent)
                startRequested = true
                true
            }.onFailure {
                if (isBackgroundStartRestriction(it)) {
                    // 后台启动 FGS 被拒（机器人触发/服务被杀后看门狗补登记）：
                    // 精确闹钟触发属系统豁免，1 分钟后经闹钟重试拉起，
                    // 不再靠看门狗在后台反复被拒、运行无保护被冻结。
                    FileLogger.i(TAG, "startSession skipped: app in background, alarm retry scheduled")
                    scheduleRetry(context, owner, generation)
                } else {
                    FileLogger.e(TAG, "startSession startService failed", it)
                }
            }.getOrDefault(false)
        }

        /** 摘除 owner 的保活登记。服务未启动且未运行中时跳过，避免在后台拉起已停止服务。 */
        fun stopSession(context: Context, owner: String, generation: Long? = null) {
            cancelRetry(context, owner)
            if (!startRequested && !isRunning(context)) return
            val intent = Intent(context, TerminalKeepaliveService::class.java).apply {
                action = ACTION_STOP_SESSION
                putExtra(EXTRA_OWNER, owner)
                generation?.let { putExtra(EXTRA_GENERATION, it) }
            }
            runCatchingNonFatal { context.startService(intent) }
                .onFailure {
                    if (isBackgroundStartRestriction(it)) {
                        startRequested = false
                    } else {
                        FileLogger.e(TAG, "stopSession startService failed", it)
                    }
                }
        }

        private const val RETRY_DELAY_MS = 60_000L
        internal const val EXTRA_RETRY_OWNER = "retry_owner"
        internal const val EXTRA_RETRY_GENERATION = "retry_generation"
        internal const val EXTRA_RETRY_PERSISTENT = "retry_persistent"

        private fun retryPendingIntent(
            context: Context,
            owner: String?,
            generation: Long?
        ): PendingIntent {
            val intent = Intent(context, KeepaliveRetryReceiver::class.java).apply {
                putExtra(EXTRA_RETRY_PERSISTENT, owner == null)
                owner?.let { putExtra(EXTRA_RETRY_OWNER, it) }
                generation?.let { putExtra(EXTRA_RETRY_GENERATION, it) }
            }
            return PendingIntent.getBroadcast(
                context,
                // owner 为空（常驻）用固定码；各 owner 独立闹钟互不覆盖。
                owner?.hashCode() ?: 0x4B50,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /** 后台启动被拒后排精确闹钟重试；无精确闹钟权限时回落普通闹钟。 */
        private fun scheduleRetry(context: Context, owner: String?, generation: Long?) {
            runCatchingNonFatal {
                val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    ?: return
                val triggerAt = SystemClock.elapsedRealtime() + RETRY_DELAY_MS
                val pending = retryPendingIntent(context, owner, generation)
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    alarm.canScheduleExactAlarms()
                if (canExact) {
                    alarm.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending
                    )
                } else {
                    alarm.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending
                    )
                }
            }.onFailure { FileLogger.w(TAG, "scheduleRetry failed", it) }
        }

        private fun cancelRetry(context: Context, owner: String?) {
            runCatchingNonFatal {
                val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    ?: return
                alarm.cancel(retryPendingIntent(context, owner, null))
            }
        }

        private fun isBackgroundStartRestriction(error: Throwable): Boolean =
            error.message?.contains("app is in background") == true ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    error is android.app.ForegroundServiceStartNotAllowedException)

        private fun Intent.generationExtra(): Long? =
            if (hasExtra(EXTRA_GENERATION)) getLongExtra(EXTRA_GENERATION, 0L) else null

        /** 判断保活服务当前是否在运行。WorkManager 兜底拉起前先探测，避免反复 startService。 */
        @Suppress("DEPRECATION")
        fun isRunning(context: Context): Boolean = runCatchingNonFatal {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val serviceName = TerminalKeepaliveService::class.java.name
            am.getRunningServices(Int.MAX_VALUE)
                .any { it.service.packageName == context.packageName && it.service.className == serviceName }
        }.getOrDefault(false)
    }
}

/**
 * 保活 owner 登记表：幂等登记/摘除，带 generation 的 owner 过滤过期启停。
 *
 * RunKeepalive 的计数与 start/stop 调用已同锁串行，但 intent 投递到服务
 * 仍可能乱序：旧一轮的 stop 迟到会摘掉新一轮的登记，旧 start 迟到会让
 * 已停的服务复活。规则：记住每个 owner 见过的最大 generation（摘除后
 * 保留墓碑），generation 更小的 start/stop 一律忽略；stop 的 generation
 * 须大于其 start（RunKeepalive 归零时递增），看门狗同 generation 重启
 * 仍可登记。无 generation 的 owner（终端/SSH）保持原幂等语义。
 * 仅在服务主线程调用，无需加锁。
 */
internal class KeepaliveOwnerRegistry {
    private val owners = mutableMapOf<String, Long?>()
    private val highestGeneration = mutableMapOf<String, Long>()

    val count: Int get() = owners.size
    val isEmpty: Boolean get() = owners.isEmpty()

    fun snapshot(): Set<String> = owners.keys.toSet()

    /** 登记 owner；过期 generation 返回 false 且不登记。 */
    fun start(owner: String, generation: Long?): Boolean {
        if (generation != null) {
            val highest = highestGeneration[owner]
            if (highest != null && generation < highest) return false
            highestGeneration[owner] = generation
        }
        owners[owner] = generation
        return true
    }

    /** 摘除 owner；过期 generation 返回 false 且不摘除（新一轮登记不受旧 stop 影响）。 */
    fun stop(owner: String, generation: Long?): Boolean {
        if (generation != null) {
            val highest = highestGeneration[owner]
            if (highest != null && generation < highest) return false
            highestGeneration[owner] = generation
        }
        owners.remove(owner)
        return true
    }
}

/**
 * 保活闹钟重试入口：后台启动前台服务被 Android 12+ 拒绝时由精确闹钟触发，
 * 闹钟触发在系统豁免名单内，可合法拉起前台服务。任务已结束时 stopSession
 * 已取消对应闹钟；常驻重试在划掉抑制期被 enablePersistent 直接挡回不循环。
 */
class KeepaliveRetryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // 非协程系统回调隔离：普通 Exception 只记日志不崩进程，Error 上抛；
        // 本次重试丢失由看门狗/Worker 下一周期补拉，不在此循环重试。
        runIsolatedCallback("保活闹钟重试接收器", Unit) { onReceiveInternal(context, intent) }
    }

    private fun onReceiveInternal(context: Context, intent: Intent?) {
        val persistent = intent?.getBooleanExtra(
            TerminalKeepaliveService.EXTRA_RETRY_PERSISTENT, false
        ) == true
        if (persistent) {
            TerminalKeepaliveService.enablePersistent(context)
            return
        }
        val owner = intent?.getStringExtra(TerminalKeepaliveService.EXTRA_RETRY_OWNER) ?: return
        val generation = if (intent.hasExtra(TerminalKeepaliveService.EXTRA_RETRY_GENERATION)) {
            intent.getLongExtra(TerminalKeepaliveService.EXTRA_RETRY_GENERATION, 0L)
        } else {
            null
        }
        TerminalKeepaliveService.startSession(context, owner, generation)
    }
}
