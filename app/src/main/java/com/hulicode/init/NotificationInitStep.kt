package com.hulicode.init

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.hulicode.AIEditorApp
import com.hulicode.R

/** 创建应用全部通知渠道。 */
class NotificationInitStep : AppInitStep {
    override fun execute(app: AIEditorApp) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = app.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                "terminal_service",
                app.getString(R.string.notification_channel_terminal_service),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = app.getString(R.string.notification_channel_terminal_service_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            notificationManager.createNotificationChannel(channel)

            // Agent 完成通知：需要弹窗+声音，区别于 terminal_service 的静默常驻通知。
            val agentChannel = NotificationChannel(
                "agent_complete",
                app.getString(R.string.notification_channel_agent_complete),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = app.getString(R.string.notification_channel_agent_complete_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            notificationManager.createNotificationChannel(agentChannel)

            // AI 工作期间的实时通知（Android 16 Live Updates / OPPO 流体云）：
            // 渠道重要性必须高于 LOW，OPPO ColorOS 才会把 promoted 通知转成流体云胶囊；
            // 旧渠道 agent_live 是 LOW 且重要性创建后不可改，故换新渠道 id。
            // 渠道本身静音无振动，只借重要性上岛，不打扰用户。
            val liveChannel = NotificationChannel(
                "agent_live_v2",
                app.getString(R.string.notification_channel_agent_live),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = app.getString(R.string.notification_channel_agent_live_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            notificationManager.deleteNotificationChannel("agent_live")
            notificationManager.createNotificationChannel(liveChannel)

            // 授权审批通知：AI 在后台阻塞等待授权/提问/计划审批时弹出，需要弹窗+声音。
            val approvalChannel = NotificationChannel(
                "agent_approval",
                app.getString(R.string.notification_channel_agent_approval),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = app.getString(R.string.notification_channel_agent_approval_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            notificationManager.createNotificationChannel(approvalChannel)

            // 插件通知：由插件进程通过 host.notify 发起，默认优先级，可单独关闭。
            val pluginChannel = NotificationChannel(
                "plugin_events",
                app.getString(R.string.notification_channel_plugin_events),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = app.getString(R.string.notification_channel_plugin_events_desc)
                setShowBadge(true)
                // 插件通知内容由插件决定，锁屏默认脱敏不外露正文。
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            notificationManager.createNotificationChannel(pluginChannel)

            // 公益站额度重置通知：开关默认关，用户在账号设置里开启后，
            // 每日北京时间午夜额度（次数+token）重置时弹一条，可单独关闭。
            val quotaResetChannel = NotificationChannel(
                "huli_quota_reset",
                app.getString(R.string.notification_channel_huli_quota_reset),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description =
                    app.getString(R.string.notification_channel_huli_quota_reset_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            notificationManager.createNotificationChannel(quotaResetChannel)
        }
    }
}
