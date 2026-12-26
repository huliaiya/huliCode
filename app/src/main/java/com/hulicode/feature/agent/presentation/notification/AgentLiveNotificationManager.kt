package com.hulicode.feature.agent.presentation.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.MainActivity
import com.hulicode.R
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 工作期间的系统超级岛 / 实时通知。
 *
 * 同一条 ongoing 通知同时喂三条系统通道，系统不支持哪条就自动降级：
 * - Android 16 Live Updates：promoted ongoing + ProgressStyle + 状态栏短文本芯片；
 * - 小米 HyperOS：`miui.focus.param` 焦点通知/超级岛 extras；
 * - 其余设备：普通 ongoing 通知（通知栏/锁屏可见），应用内自绘岛兜底。
 *
 * 超级岛开关开时前后台都发（系统岛在前台也要显示）；只开「实时通知」时
 * 维持旧行为，仅后台展示。两者都关或任务结束立即撤销。
 * 多会话聚合为一条通知，状态切换节流由上游完成。
 */
@Singleton
class AgentLiveNotificationManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: AgentNotificationPreferences
) {
    /** 一个运行中的会话在通知里的展示信息。 */
    data class RunningSession(
        val sessionId: String,
        val title: String,
        val statusLabel: String
    )

    private companion object {
        const val CHANNEL_ID = "agent_live"
        const val NOTIFICATION_ID = 1002
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = MutableStateFlow<List<RunningSession>>(emptyList())
    private var sequence = 0L

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // 回前台：超级岛开着要继续显示系统岛，只开实时通知则由 render 撤销。
                scope.launch { render(sessions.value) }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope.launch { render(sessions.value) }
            }
        })
        // 节流由上游（AIAgentViewModel 的 500ms debounce）完成，这里直接渲染。
        scope.launch {
            sessions.collect { render(it) }
        }
    }

    /** 推入当前运行中的会话列表；空列表等价于撤销。 */
    fun update(running: List<RunningSession>) {
        sessions.value = running
    }

    /** 开关变化后按当前运行态重渲染（开→立即上岛，关→撤销）。 */
    fun refresh() {
        scope.launch { render(sessions.value) }
    }

    /** 立即撤销（开关关闭、任务全部结束等）。 */
    fun dismiss() {
        sessions.value = emptyList()
        scope.launch { render(emptyList()) }
    }

    private suspend fun render(running: List<RunningSession>) {
        val manager = NotificationManagerCompat.from(context)
        val show = shouldShowLiveNotification(
            hasRunning = running.isNotEmpty(),
            superIslandEnabled = settings.superIslandEnabled.first(),
            liveNotificationEnabled = settings.liveNotificationEnabled.first(),
            inForeground = inForeground()
        )
        if (!show) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (running.size == 1) {
            running.first().statusLabel
        } else {
            context.getString(R.string.notification_agent_live_title_multi, running.size)
        }
        val body = running.joinToString("\n") { "${it.title} · ${it.statusLabel}" }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_super_island)
            .setContentTitle(title)
            .setContentText(if (running.size == 1) running.first().title else body)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            // Android 16 Live Updates：请求提升为状态栏芯片/锁屏突出展示，
            // 短文本是芯片文案（状态主干，不带文件名等细节），进度为不确定态。
            .setRequestPromotedOngoing(true)
            .setShortCriticalText(title.substringBefore(" · ").take(16))
            .setStyle(
                NotificationCompat.ProgressStyle()
                    .setProgressSegments(
                        listOf(NotificationCompat.ProgressStyle.Segment(100).setColor(Color.rgb(74, 222, 128)))
                    )
                    .setProgressIndeterminate(true)
            )
        // 小米 HyperOS 焦点通知/超级岛：图片包走 addExtras，param 必须 build 后写入 extras。
        val xiaomi = isXiaomiDevice(Build.MANUFACTURER, Build.BRAND)
        if (xiaomi) {
            val pics = Bundle().apply {
                putParcelable(
                    XIAOMI_FOCUS_PIC_KEY,
                    Icon.createWithResource(context, R.drawable.ic_super_island)
                )
            }
            builder.addExtras(Bundle().apply { putBundle(XIAOMI_FOCUS_PICS_KEY, pics) })
        }
        val notification = builder.build()
        if (xiaomi) {
            notification.extras.putString(
                XIAOMI_FOCUS_PARAM_KEY,
                xiaomiFocusParam(
                    status = title,
                    sessionTitle = running.first().title,
                    sequence = ++sequence
                )
            )
        }
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun inForeground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}
