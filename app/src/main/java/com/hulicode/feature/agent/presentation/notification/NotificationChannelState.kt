package com.hulicode.feature.agent.presentation.notification

import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * 通知渠道当前重要性（API 26+）；低版本无渠道概念、渠道未创建时返回 null。
 * 应用级通知开关开着时渠道仍可能被用户单独关掉/降为无声，
 * 发通知前必须查渠道，否则 notify 被系统静默丢弃还误以为已提醒。
 */
internal fun notificationChannelImportance(context: Context, channelId: String): Int? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
    return context.getSystemService(NotificationManager::class.java)
        ?.getNotificationChannel(channelId)?.importance
}
