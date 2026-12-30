package com.hulicode.feature.agent.domain.phone

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import com.hulicode.core.util.FileLogger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Keeper 决策动作。 */
enum class KeeperAction { NONE, ADD, REBIND }

/**
 * 无障碍自动恢复纯逻辑：决策状态机 + 系统名单合并。
 * 名单只增删自己的条目，其他服务原样保留原顺序，无法解析的条目不丢弃；
 * 组件名短/长两种写法（包名/.服务 与 包名/包名.服务）视为同一服务。
 */
object KeeperPlan {

    fun next(
        featureEnabled: Boolean,
        autoRestoreEnabled: Boolean,
        granted: Boolean,
        inEnabledList: Boolean,
        serviceConnected: Boolean,
        rebindGraceElapsed: Boolean,
        manualOffSuspected: Boolean = false
    ): KeeperAction = when {
        !featureEnabled || !autoRestoreEnabled -> KeeperAction.NONE
        !granted -> KeeperAction.NONE
        serviceConnected -> KeeperAction.NONE
        // 疑似用户在系统设置手动关闭：不再自动加回（REBIND 不受影响，
        // 名单里有自己说明用户没关）。用户在应用内重开自动恢复或
        // 在系统设置重新开启后标志清除。
        !inEnabledList && manualOffSuspected -> KeeperAction.NONE
        !inEnabledList -> KeeperAction.ADD
        // 名单里有自己但未绑定：等系统自绑宽限期过了再摘除重加，
        // 避免刚开机/刚写回就反复摘加。
        rebindGraceElapsed -> KeeperAction.REBIND
        else -> KeeperAction.NONE
    }

    /** 退避间隔：2s→5s→15s→30s→1m→5m→最长 10m，防与厂商清理高频对抗。 */
    fun backoffMs(consecutiveFailures: Int): Long = when {
        consecutiveFailures <= 0 -> 0L
        consecutiveFailures == 1 -> 2_000L
        consecutiveFailures == 2 -> 5_000L
        consecutiveFailures == 3 -> 15_000L
        consecutiveFailures == 4 -> 30_000L
        consecutiveFailures == 5 -> 60_000L
        consecutiveFailures == 6 -> 300_000L
        else -> 600_000L
    }

    private data class Entry(val raw: String, val component: ComponentName?)

    private fun parse(current: String?): List<Entry> =
        current.orEmpty().split(':').filter { it.isNotBlank() }
            .map { Entry(it.trim(), ComponentName.unflattenFromString(it.trim())) }

    fun contains(current: String?, me: ComponentName): Boolean =
        parse(current).any { it.component == me }

    /** 把自己合并写回名单（已在则原样），保留他人条目与顺序。 */
    fun withMe(current: String?, me: ComponentName): String {
        val entries = parse(current).toMutableList()
        if (entries.none { it.component == me }) {
            entries += Entry(me.flattenToString(), me)
        }
        return entries.joinToString(":") { it.raw }
    }

    /** 只摘掉自己的条目，保留他人。 */
    fun withoutMe(current: String?, me: ComponentName): String =
        parse(current).filterNot { it.component == me }.joinToString(":") { it.raw }
}

/**
 * 无障碍自动恢复执行器（借鉴公开 A11yKeeper 机制思路，重新实现）：
 * 用户曾明确开启无障碍（was_enabled）且自动恢复开关开着、并已取得
 * WRITE_SECURE_SETTINGS 时，检查系统名单：自己被摘掉就合并写回并置
 * accessibility_enabled=1；名单里有自己但服务未绑定（宽限期后）就
 * 摘除→等 1 秒→加回促系统重绑。应用内关掉自动恢复开关立即停止一切写回；
 * 从未开启过绝不自动加入。触发：管理器 refresh（启动/前台/状态变化/开机更新广播）、
 * 名单 ContentObserver、未连接时 2 秒周期复查、服务断开延迟复查、工具调用前。
 */
class A11yKeeper(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val isServiceConnected: () -> Boolean,
    private val wasEnabledBefore: () -> Boolean,
    private val onStateMaybeChanged: () -> Unit
) {
    private val lock = Any()
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "a11y-keeper").apply { isDaemon = true }
        }

    @Volatile private var consecutiveFailures = 0
    @Volatile private var lastAttemptAtMs = 0L
    @Volatile private var notConnectedSinceMs = 0L
    @Volatile private var periodicScheduled = false
    @Volatile private var observerRegistered = false
    /** 本进程内服务曾连接过：此后被实时摘除名单疑似手动关闭。 */
    @Volatile private var everConnectedThisProcess = false
    /** REBIND 摘除窗口：自己摘的不能误判手动关闭。 */
    @Volatile private var rebindInProgress = false

    val autoRestoreEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RESTORE, true)

    fun setAutoRestoreEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_RESTORE, enabled).apply()
        if (!enabled) {
            synchronized(lock) {
                consecutiveFailures = 0
                lastAttemptAtMs = 0L
                notConnectedSinceMs = 0L
            }
            FileLogger.i(TAG, "自动恢复无障碍已在应用内关闭，停止一切写回")
        } else {
            // 用户在应用内重新打开自动恢复：清除手动关闭嫌疑，恢复写回。
            prefs.edit().putBoolean(KEY_MANUAL_OFF, false).apply()
            checkAsync("开关开启")
        }
    }

    fun writeSecureSettingsGranted(): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /** 注册名单变化监听（幂等）：系统里单独关掉无障碍也能触发恢复。 */
    fun ensureObserver() {
        synchronized(lock) {
            if (observerRegistered) return
            // 注册成功才置位：此前先置位，注册失败永不重试。
            val ok = runCatching {
            val thread = HandlerThread("a11y-keeper-observer").apply { start() }
            val observer = object : ContentObserver(Handler(thread.looper)) {
                override fun onChange(selfChange: Boolean) {
                    checkAsync("名单变化")
                }
            }
            val resolver = context.contentResolver
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false, observer
            )
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false, observer
            )
            }.onFailure { FileLogger.w(TAG, "名单监听注册失败: ${it.message}") }
            observerRegistered = ok.isSuccess
        }
    }

    fun checkAsync(reason: String, delayMs: Long = 0L) {
        runCatching {
            executor.schedule({ runCatching { check(reason) } }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /** 服务稳定连接 60 秒后清零退避。 */
    fun onConnected() {
        everConnectedThisProcess = true
        rebindInProgress = false
        if (prefs.getBoolean(KEY_MANUAL_OFF, false)) {
            prefs.edit().putBoolean(KEY_MANUAL_OFF, false).apply()
        }
        notConnectedSinceMs = 0L
        runCatching {
            executor.schedule({
                if (isServiceConnected()) {
                    synchronized(lock) {
                        consecutiveFailures = 0
                        lastAttemptAtMs = 0L
                    }
                }
            }, STABLE_RESET_MS, TimeUnit.MILLISECONDS)
        }
    }

    fun onDisconnected() {
        if (notConnectedSinceMs == 0L) notConnectedSinceMs = System.currentTimeMillis()
        checkAsync("服务断开", delayMs = 2_000L)
    }

    private fun check(reason: String) {
        ensureObserver()
        if (isServiceConnected()) {
            notConnectedSinceMs = 0L
            return
        }
        if (notConnectedSinceMs == 0L) notConnectedSinceMs = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            // 锁内复查开关/授权/连接，防与用户关闭开关竞态。
            if (isServiceConnected()) return
            val inList = KeeperPlan.contains(readEnabledList(), me())
            if (inList && prefs.getBoolean(KEY_MANUAL_OFF, false)) {
                // 名单里重新出现自己：用户已在系统设置重新开启。
                prefs.edit().putBoolean(KEY_MANUAL_OFF, false).apply()
            }
            if (!inList && everConnectedThisProcess && !rebindInProgress &&
                wasEnabledBefore() && autoRestoreEnabled &&
                !prefs.getBoolean(KEY_MANUAL_OFF, false)
            ) {
                // 服务在本进程存活期间被实时摘除名单：大概率用户在
                // 系统设置手动关闭。此前 was_enabled 永不清除，手动
                // 关掉立刻被写回，用户根本关不掉。置持久化嫌疑标志
                // 抑制 ADD（重启后也不自动加回）；代价是厂商在本进程
                // 存活时实时摘除同样被抑制，需用户重开一次开关恢复。
                prefs.edit().putBoolean(KEY_MANUAL_OFF, true).apply()
                FileLogger.i(TAG, "无障碍疑似被手动关闭，停止自动加回（应用内重开自动恢复可恢复）")
            }
            val action = KeeperPlan.next(
                featureEnabled = wasEnabledBefore(),
                autoRestoreEnabled = autoRestoreEnabled,
                granted = writeSecureSettingsGranted(),
                inEnabledList = inList,
                serviceConnected = false,
                rebindGraceElapsed = now - notConnectedSinceMs >= REBIND_GRACE_MS,
                manualOffSuspected = prefs.getBoolean(KEY_MANUAL_OFF, false)
            )
            if (action == KeeperAction.NONE) {
                schedulePeriodicIfNeeded()
                return
            }
            val backoff = KeeperPlan.backoffMs(consecutiveFailures)
            if (lastAttemptAtMs > 0L && now - lastAttemptAtMs < backoff) {
                schedulePeriodicIfNeeded()
                return
            }
            when (action) {
                KeeperAction.ADD -> {
                    // 写前锁内重读最新名单再合并，不覆盖刚发生的变化。
                    val ok = writeEnabledList(KeeperPlan.withMe(readEnabledList(), me()), enable = true)
                    recordAttempt(now)
                    if (ok) {
                        FileLogger.i(TAG, "无障碍被摘掉已合并写回名单（$reason）")
                    } else {
                        FileLogger.w(TAG, "无障碍名单写回失败，退避后重试（$reason）")
                    }
                }
                KeeperAction.REBIND -> {
                    rebindInProgress = true
                    writeEnabledList(KeeperPlan.withoutMe(readEnabledList(), me()), enable = false)
                    recordAttempt(now)
                    FileLogger.i(TAG, "无障碍在名单未绑定，摘除后重加（$reason）")
                    executor.schedule({ reAddAfterRebind() }, REBIND_DELAY_MS, TimeUnit.MILLISECONDS)
                }
                KeeperAction.NONE -> Unit
            }
        }
        onStateMaybeChanged()
        schedulePeriodicIfNeeded()
    }

    /** REBIND 第二步：执行前再次核对开关/授权，用户中途关闭绝不加回。 */
    private fun reAddAfterRebind() {
        synchronized(lock) {
            rebindInProgress = false
            if (isServiceConnected()) return
            if (!wasEnabledBefore() || !autoRestoreEnabled || !writeSecureSettingsGranted()) {
                FileLogger.i(TAG, "重加前开关/授权已变化，放弃加回")
                return
            }
            writeEnabledList(KeeperPlan.withMe(readEnabledList(), me()), enable = true)
            notConnectedSinceMs = System.currentTimeMillis()
        }
        onStateMaybeChanged()
        schedulePeriodicIfNeeded()
    }

    /** 未连接且可恢复时周期复查；退避期按退避间隔睡，不再固定 2 秒空转。 */
    private fun schedulePeriodicIfNeeded() {
        if (periodicScheduled) return
        if (isServiceConnected() || !wasEnabledBefore() || !autoRestoreEnabled ||
            !writeSecureSettingsGranted()
        ) return
        periodicScheduled = true
        val backoff = KeeperPlan.backoffMs(consecutiveFailures)
        val elapsed = if (lastAttemptAtMs > 0L) {
            System.currentTimeMillis() - lastAttemptAtMs
        } else {
            Long.MAX_VALUE
        }
        val delayMs = maxOf(PERIODIC_MS, backoff - elapsed)
        runCatching {
            executor.schedule({
                periodicScheduled = false
                runCatching { check("周期复查") }
            }, delayMs, TimeUnit.MILLISECONDS)
        }.onFailure { periodicScheduled = false }
    }

    private fun recordAttempt(now: Long) {
        lastAttemptAtMs = now
        consecutiveFailures++
    }

    private fun me(): ComponentName =
        ComponentName(context, PhoneControlAccessibilityService::class.java)

    private fun readEnabledList(): String? = runCatching {
        Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
    }.getOrNull()

    private fun writeEnabledList(list: String, enable: Boolean): Boolean =
        runCatching {
            val resolver = context.contentResolver
            Settings.Secure.putString(
                resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list
            )
            if (enable) {
                Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
        }.onFailure { FileLogger.w(TAG, "写回无障碍名单失败: ${it.message}") }.isSuccess

    private companion object {
        const val TAG = "A11yKeeper"
        const val KEY_AUTO_RESTORE = "auto_restore_enabled"
        const val KEY_MANUAL_OFF = "manual_off_suspected"
        const val REBIND_GRACE_MS = 10_000L
        const val REBIND_DELAY_MS = 1_000L
        const val PERIODIC_MS = 2_000L
        const val STABLE_RESET_MS = 60_000L
    }
}
