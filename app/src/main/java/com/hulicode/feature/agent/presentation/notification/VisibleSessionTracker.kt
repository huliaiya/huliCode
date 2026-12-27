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
    @Volatile
    var sessionId: String? = null
        private set

    fun update(sessionId: String?) {
        this.sessionId = sessionId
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
        BASE_ID + ((sessionId?.hashCode() ?: 0) and 0x3FFFF)

    private const val BASE_ID = 10000
}
