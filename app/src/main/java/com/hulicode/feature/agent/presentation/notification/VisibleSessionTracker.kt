package com.hulicode.feature.agent.presentation.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hulicode.MainActivity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 用户当前正在看的会话；前台看该会话时不弹它的结果/审批通知。 */
@Singleton
class VisibleSessionTracker @Inject constructor() {
    /**
     * 可见会话流：审批通知被「正在看该会话」抑制后，用户切到别的
     * 会话必须靠它触发重渲染补弹——此前只是普通变量，切会话不触发
     * 任何渲染，审批通知再也弹不出来。
     */
    private val _visibleSessionId = MutableStateFlow<String?>(null)
    val visibleSessionId: StateFlow<String?> = _visibleSessionId

    val sessionId: String? get() = _visibleSessionId.value

    fun update(sessionId: String?) {
        _visibleSessionId.value = sessionId
    }

    fun isVisible(sessionId: String?): Boolean =
        sessionId != null && sessionId == this.sessionId

    /** 通知点击要求打开的会话，UI 消费后清空。 */
    private val _pendingOpenSessionId = MutableStateFlow<String?>(null)
    val pendingOpenSessionId: StateFlow<String?> = _pendingOpenSessionId

    fun requestOpen(sessionId: String?) {
        if (!sessionId.isNullOrBlank()) _pendingOpenSessionId.value = sessionId
    }

    fun consumePendingOpen() {
        _pendingOpenSessionId.value = null
    }

    /** 额度重置通知点击要求打开账号设置（设置页顶部账号入口）。 */
    private val _pendingOpenAccountSettings = MutableStateFlow(false)
    val pendingOpenAccountSettings: StateFlow<Boolean> = _pendingOpenAccountSettings

    fun requestOpenAccountSettings() { _pendingOpenAccountSettings.value = true }
    fun consumePendingOpenAccountSettings() { _pendingOpenAccountSettings.value = false }
}

/** 通知点击直达会话的 Intent 约定。 */
object NotificationSessionIntent {
    const val EXTRA_SESSION_ID = "hulicode_notification_session_id"

    fun pendingIntent(context: Context, sessionId: String?, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (!sessionId.isNullOrBlank()) {
                putExtra(EXTRA_SESSION_ID, sessionId)
                // PendingIntent 等价判断忽略 extras，data 带会话 id 避免串会话。
                data = Uri.Builder().scheme("hulicode").authority("session")
                    .appendPath(sessionId).build()
            }
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** 每会话独立通知 ID，多会话结果通知互不覆盖；掩码够宽降低哈希碰撞串通知概率。 */
    fun notificationId(sessionId: String?): Int =
        BASE_ID + ((sessionId?.hashCode() ?: 0) and 0xFFFFF)

    // 与审批/凭证通知 ID 分块互不重叠（各 0x100000 宽，20 位哈希降低同类碰撞顶掉概率：此前 10000/20000/30000
    // 三个基址加 18 位哈希互相覆盖，不同类通知会互相顶掉。
    private const val BASE_ID = 0x100000
}
