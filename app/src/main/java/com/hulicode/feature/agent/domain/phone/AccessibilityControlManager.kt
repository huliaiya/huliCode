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
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
 * 应用无法自行开启无障碍（系统强制用户手动授权），这里只检测与引导，不绕过系统授权。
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

    @Volatile
    private var service: PhoneControlAccessibilityService? = null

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
        prefs.edit()
            .putBoolean(KEY_WAS_ENABLED, true)
            .putLong(KEY_LAST_CONNECTED_AT, System.currentTimeMillis())
            .apply()
        FileLogger.i(TAG, "无障碍服务已连接")
        refresh()
    }

    fun detach(service: PhoneControlAccessibilityService) {
        if (this.service === service) this.service = null
        FileLogger.w(TAG, "无障碍服务已断开（开关状态以系统设置为准）")
        refresh()
    }

    /**
     * 重新检测状态并更新 [status]/[enabled]；检测到掉线（曾经开启、现在开关已关）
     * 且不在提醒冷却期内时，发一次恢复通知。开机/更新后由广播接收器调用同一入口。
     */
    fun refresh() {
        val enabledInSettings = isServiceEnabled()
        if (enabledInSettings) {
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
        if (dropped) maybeNotifyDropped()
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

    private fun requireService(): PhoneControlAccessibilityService {
        service?.let { return it }
        refresh()
        return service ?: throw IllegalStateException(
            context.getString(
                if (_status.value.state == AccessibilityState.ENABLED_NOT_CONNECTED) {
                    R.string.tool_phone_control_rebinding
                } else {
                    R.string.tool_phone_control_not_ready
                }
            )
        )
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
        const val CHANNEL_ID = "accessibility_drop"
        const val NOTIFICATION_ID = 0xACCE55
    }
}
