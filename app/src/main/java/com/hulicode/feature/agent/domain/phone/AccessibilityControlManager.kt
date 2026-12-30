package com.hulicode.feature.agent.domain.phone

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationCompat
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow

/** 无障碍节点选择条件；至少提供一项匹配条件。 */
data class PhoneUiSelector(
    val text: String? = null,
    val textContains: String? = null,
    val contentDescription: String? = null,
    val viewId: String? = null,
    val index: Int = 0
) {
    val isEmpty: Boolean
        get() = text.isNullOrBlank() && textContains.isNullOrBlank() &&
            contentDescription.isNullOrBlank() && viewId.isNullOrBlank()
}

/**
 * 无障碍手机控制后端：维护 [PhoneControlAccessibilityService] 连接状态，
 * 并在工具调用时把界面读取、点击、滑动、输入等操作转交给无障碍服务执行。
 *
 * 持久化策略（开启后尽量不掉、掉了能快速恢复）：
 * - 实时监听系统无障碍开关变化（[AccessibilityManager.AccessibilityStateChangeListener]），
 *   状态分三档：已连接 / 开关已开待系统重绑 / 未开启，设置页实时显示；
 * - 持久化记录「曾经开启过、上次连接时间、上次掉线提醒时间」：更新/重启/被系统关闭后
 *   能区分「从未开启」与「掉线」，掉线时发一次通知引导一键去系统设置重新开启，
 *   冷却期内不重复提醒；
 * - 开关已开但实例未连接（进程被杀、刚开机）时不误报未授权：系统会自动重绑服务，
 *   等待即可，无需用户重新授权。
 * 未取得 WRITE_SECURE_SETTINGS 时只检测与引导；用户曾明确开启且自动恢复开关开着并已授权时，由 A11yKeeper 合并写回名单自动恢复，应用内关开关立即停止。
 *
 * 保活（退后台/划掉任务不被关）：服务连接（或开关已开待重绑）期间向
 * [TerminalKeepaliveService] 登记轻量 owner，借前台服务防厂商清理杀进程
 * ——小米/HyperOS 等划掉任务会杀进程并顺手关掉无障碍开关，这是「关闭
 * 软件退后台后无障碍被关闭」的主因。轻量 owner 不持 Wi-Fi/CPU 锁，
 * 不额外耗电；开关被关/服务断开时摘除。工具调用时开关已开但实例未
 * 连接（系统重绑中）先等待重绑再执行，不再直接报不可用。
 */
@Singleton
class AccessibilityControlManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _status = MutableStateFlow(AccessibilityStatus())
    val status: StateFlow<AccessibilityStatus> = _status.asStateFlow()

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _autoRestoreEnabled = MutableStateFlow(true)
    val autoRestoreEnabled: StateFlow<Boolean> = _autoRestoreEnabled.asStateFlow()

    private val _writeSecureGranted = MutableStateFlow(false)
    val writeSecureGranted: StateFlow<Boolean> = _writeSecureGranted.asStateFlow()

    /**
     * 自动恢复执行器：曾开启+开关开+已授权 WRITE_SECURE_SETTINGS 时，
     * 被摘掉合并写回名单、在名单未绑定摘除重加。onStateMaybeChanged
     * 回调 refresh 刷新状态（refresh 内再触发 check 靠退避/宽限防循环）。
     */
    val keeper: A11yKeeper by lazy {
        A11yKeeper(
            context = context,
            prefs = prefs,
            isServiceConnected = { service != null },
            wasEnabledBefore = { prefs.getBoolean(KEY_WAS_ENABLED, false) },
            onStateMaybeChanged = { refresh() }
        )
    }

    @Volatile
    private var service: PhoneControlAccessibilityService? = null

    @Volatile
    private var lastEventRefreshAtMs: Long = 0L

    private val stateChangeListener = AccessibilityManager.AccessibilityStateChangeListener {
        refresh()
    }

    init {
        runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            am?.addAccessibilityStateChangeListener(stateChangeListener)
        }
        refresh()
    }

    fun attach(service: PhoneControlAccessibilityService) {
        this.service = service
        // 连接即登记保活 owner：退后台/划掉任务时前台服务保留，
        // 厂商清理不易杀进程关开关。
        TerminalKeepaliveService.startSession(
            context, TerminalKeepaliveService.OWNER_ACCESSIBILITY
        )
        prefs.edit()
            .putBoolean(KEY_WAS_ENABLED, true)
            .putLong(KEY_LAST_CONNECTED_AT, System.currentTimeMillis())
            .apply()
        FileLogger.i(TAG, "无障碍服务已连接")
        keeper.onConnected()
        refresh()
    }

    fun detach(service: PhoneControlAccessibilityService) {
        if (this.service === service) this.service = null
        // 断开多为开关被关/系统解绑：摘除保活 owner，不再占前台通知。
        // 若开关仍开（重绑中），refresh 会重新登记。
        TerminalKeepaliveService.stopSession(
            context, TerminalKeepaliveService.OWNER_ACCESSIBILITY
        )
        FileLogger.w(TAG, "无障碍服务已断开（开关状态以系统设置为准）")
        keeper.onDisconnected()
        refresh()
    }

    /**
     * 重新检测状态并更新 [status]/[enabled]；检测到掉线（曾经开启、现在开关已关）
     * 且不在提醒冷却期内时，发一次恢复通知。开机/更新后由广播接收器调用同一入口。
     */
    @Volatile private var lastOwnerRegistered: Boolean? = null
    @Volatile private var lastKeeperCheckAtMs = 0L
    @Volatile private var lastRefreshState: AccessibilityState? = null

    fun refresh() {
        val enabledInSettings = isServiceEnabled()
        // was_enabled 只在变化时写：此前每次 refresh 都写 prefs。
        if (enabledInSettings && !prefs.getBoolean(KEY_WAS_ENABLED, false)) {
            prefs.edit().putBoolean(KEY_WAS_ENABLED, true).apply()
        }
        val wasEnabledBefore = prefs.getBoolean(KEY_WAS_ENABLED, false)
        val state = AccessibilityPersistencePolicy.resolveState(
            enabledInSettings = enabledInSettings,
            serviceConnected = service != null
        )
        val dropped = AccessibilityPersistencePolicy.isDropped(wasEnabledBefore, state)
        _status.value = AccessibilityStatus(
            state = state,
            wasEnabledBefore = wasEnabledBefore,
            dropped = dropped,
            lastConnectedAtMs = prefs.getLong(KEY_LAST_CONNECTED_AT, 0L)
        )
        _enabled.value = state != AccessibilityState.DISABLED
        // 保活 owner 只在状态迁移时登记/摘除：此前每次 refresh 都
        // start/stop，与 keeper 回调互相触发时反复抖动前台服务。
        val wantOwner = state != AccessibilityState.DISABLED
        if (lastOwnerRegistered != wantOwner) {
            lastOwnerRegistered = wantOwner
            if (wantOwner) {
                TerminalKeepaliveService.startSession(
                    context, TerminalKeepaliveService.OWNER_ACCESSIBILITY
                )
            } else {
                TerminalKeepaliveService.stopSession(
                    context, TerminalKeepaliveService.OWNER_ACCESSIBILITY
                )
            }
        }
        _autoRestoreEnabled.value = keeper.autoRestoreEnabled
        _writeSecureGranted.value = keeper.writeSecureSettingsGranted()
        // 自动恢复检查：启动/前台/状态变化/开机更新广播都汇入 refresh，
        // 名单被摘写回、在名单未绑定宽限后摘除重加；未授权/开关关时
        // Keeper 内部直接 NONE，掉线仍走下方通知引导手动开启。
        // 状态变化立即查；状态未变 5 秒内不重复触发，防 refresh 与
        // keeper 回调循环互相唤醒。
        val nowMs = System.currentTimeMillis()
        if (state != AccessibilityState.CONNECTED &&
            (state != lastRefreshState || nowMs - lastKeeperCheckAtMs >= 5_000L)
        ) {
            lastKeeperCheckAtMs = nowMs
            keeper.checkAsync("状态刷新")
        }
        lastRefreshState = state
        if (dropped && !_writeSecureGranted.value) maybeNotifyDropped()
    }

    /** 应用内自动恢复开关：关掉立即停止一切写回（系统里关无障碍也不会被恢复）。 */
    fun setAutoRestoreEnabled(enabled: Boolean) {
        keeper.setAutoRestoreEnabled(enabled)
        _autoRestoreEnabled.value = enabled
        refresh()
    }

    private fun isServiceEnabled(): Boolean {
        // 双通道检测：系统已开启服务列表 + Settings.Secure 原始串。
        // 部分 OEM 上前者在刚开机/刚更新后有延迟，后者更即时；任一命中即视为已开启。
        val expected = ComponentName(context, PhoneControlAccessibilityService::class.java)
        val inEnabledList = runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return@runCatching false
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
                val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
                serviceInfo.packageName == expected.packageName && serviceInfo.name == expected.className
            }
        }.getOrDefault(false)
        if (inEnabledList) return true
        val settingValue = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull()
        return AccessibilityPersistencePolicy.isEnabledInSettingsString(
            settingValue, expected.packageName, expected.className
        )
    }

    /** 掉线恢复通知：点击直达系统无障碍设置；冷却期内不重复发，避免反复申请式打扰。 */
    private fun maybeNotifyDropped() {
        val now = System.currentTimeMillis()
        val lastPromptAt = prefs.getLong(KEY_LAST_DROP_PROMPT_AT, 0L)
        if (!AccessibilityPersistencePolicy.shouldPromptRecovery(true, lastPromptAt, now)) return
        prefs.edit().putLong(KEY_LAST_DROP_PROMPT_AT, now).apply()
        FileLogger.w(TAG, "无障碍服务掉线（曾经开启、现在开关已关），已发恢复提醒")
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.accessibility_drop_channel),
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pending = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(context.getString(R.string.accessibility_drop_title))
                .setContentText(context.getString(R.string.accessibility_drop_text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        }
    }

    fun openAccessibilitySettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * 取已连接服务；开关已开但实例未连接（进程被杀后系统重绑中、刚开机）
     * 时等待重绑最多 [REBIND_WAIT_MS] 再判定。此前直接抛「重连中」，
     * 正是「开启了有时候用不了」：开关开着、等几秒就能用却被报失败。
     */
    private suspend fun requireService(): PhoneControlAccessibilityService {
        service?.let { return it }
        // 工具调用前先触发自动恢复（被摘写回/未绑定重加），再等待重绑。
        keeper.checkAsync("工具调用前")
        refresh()
        if (_status.value.state == AccessibilityState.ENABLED_NOT_CONNECTED) {
            val deadline = System.currentTimeMillis() + REBIND_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                delay(REBIND_POLL_MS)
                service?.let { return it }
                refresh()
                if (_status.value.state == AccessibilityState.DISABLED) break
            }
            service?.let { return it }
        }
        throw IllegalStateException(
            context.getString(
                if (_status.value.state == AccessibilityState.ENABLED_NOT_CONNECTED) {
                    R.string.tool_phone_control_rebinding
                } else {
                    R.string.tool_phone_control_not_ready
                }
            )
        )
    }

    /** 无障碍事件心跳（节流）：状态/保活登记定期校准，防前台服务被厂商回收后无人补登。 */
    fun onServiceEvent() {
        val now = System.currentTimeMillis()
        if (now - lastEventRefreshAtMs < EVENT_REFRESH_INTERVAL_MS) return
        lastEventRefreshAtMs = now
        refresh()
    }

    suspend fun dumpUi(maxNodes: Int): String = requireService().dumpUi(maxNodes)

    suspend fun click(selector: PhoneUiSelector): String = requireService().click(selector)

    suspend fun tap(x: Int, y: Int): String = requireService().tap(x, y)

    suspend fun longClick(selector: PhoneUiSelector?, x: Int?, y: Int?, durationMs: Long): String =
        requireService().longClick(selector, x, y, durationMs)

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String =
        requireService().swipe(x1, y1, x2, y2, durationMs)

    suspend fun inputText(text: String, selector: PhoneUiSelector?): String =
        requireService().inputText(text, selector)

    suspend fun globalAction(action: String): String = requireService().globalAction(action)

    private companion object {
        const val TAG = "AccessibilityControl"
        const val PREFS_NAME = "accessibility_persistence"
        const val KEY_WAS_ENABLED = "was_enabled"
        const val KEY_LAST_CONNECTED_AT = "last_connected_at"
        const val KEY_LAST_DROP_PROMPT_AT = "last_drop_prompt_at"
        const val REBIND_WAIT_MS = 8_000L
        const val REBIND_POLL_MS = 300L
        const val EVENT_REFRESH_INTERVAL_MS = 30_000L
        const val CHANNEL_ID = "accessibility_drop"
        const val NOTIFICATION_ID = 0xACCE55
    }
}
