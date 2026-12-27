package com.hulicode.core.util

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat

/**
 * 超级岛相关系统权限状态的单一判定：设置专页与 appControl 工具共用，
 * 避免两处各写一份、渠道 ID 或判定口径漂移。
 */
object SuperIslandPermissions {

    /** 实时通知渠道 ID，与 AgentLiveNotificationManager.CHANNEL_ID 一致。 */
    const val LIVE_CHANNEL_ID = "agent_live_v2"

    /** 通知是否真能发：应用级开关开且实时通知渠道没被单独关掉。 */
    fun notificationsGranted(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(LIVE_CHANNEL_ID)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        return true
    }

    /** OPPO 流体云 / Android 16 实时更新的提升通知权限（低版本恒 false）。 */
    fun canPostPromotedNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 36 && runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.canPostPromotedNotifications() ?: false
        }.getOrDefault(false)
}
