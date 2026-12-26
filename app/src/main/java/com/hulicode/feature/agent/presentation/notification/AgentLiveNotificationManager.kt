package com.hulicode.feature.agent.presentation.notification

import android.app.PendingIntent
import android.content.Context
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
 * AI 工作期间的系统超级岛 / 实时通知（纯系统适配，无应用内自绘岛）。
 *
 * 同一条 ongoing 通知按品牌附加系统岛 extras，不支持/未授权自动降级：
 * - 小米 HyperOS：`miui.focus.param` 焦点通知/超级岛；
 * - OPPO/一加/真我 ColorOS 流体云、三星 One UI Now Bar、荣耀灵动胶囊：
 *   走 Android 16 Live Updates（promoted ongoing + ProgressStyle + 短文本芯片），
 *   ColorOS 16 起流体云已接入该标准通道；旧系统需厂商白名单，无公开 extras；
 * - vivo/iQOO OriginOS：`notification.superx.*` 原子岛 extras（白名单管控）；
 * - 华为实况窗：`notification.live.*` extras（需开通实况窗权益）；
 * - 其余设备：Live Updates 通用兜底，再不行普通 ongoing 通知。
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
        val statusLabel: String,
        val kind: FloatingStatusKind = FloatingStatusKind.THINKING
    )

    private companion object {
        const val CHANNEL_ID = "agent_live_v2"
        const val NOTIFICATION_ID = 1002
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = MutableStateFlow<List<RunningSession>>(emptyList())
    private var sequence = 0L
    /** 上一次是否已上岛（决定 vivo/华为 extras 用创建还是更新、结束时要不要发结束操作）。 */
    private var islandShowing = false
    private var lastTitle: String? = null
    private var lastSessionTitle: String? = null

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
            // vivo/华为岛需要显式结束操作，否则胶囊可能残留到系统超时。
            if (islandShowing) {
                islandShowing = false
                runCatching {
                    manager.notify(
                        NOTIFICATION_ID,
                        buildNotification(
                            title = lastTitle.orEmpty(),
                            sessionTitle = lastSessionTitle.orEmpty(),
                            body = lastSessionTitle.orEmpty(),
                            ending = true
                        )
                    )
                }
            }
            manager.cancel(NOTIFICATION_ID)
            return
        }
        val title = if (running.size == 1) {
            running.first().statusLabel
        } else {
            context.getString(R.string.notification_agent_live_title_multi, running.size)
        }
        val body = running.joinToString("\n") { "${it.title} · ${it.statusLabel}" }
        val notification = buildNotification(
            title = title,
            sessionTitle = running.first().title,
            body = if (running.size == 1) running.first().title else body,
            ending = false
        )
        islandShowing = true
        sessionIdForIntent = running.first().sessionId
        lastTitle = title
        lastSessionTitle = running.first().title
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private var sessionIdForIntent: String? = null

    private fun buildNotification(
        title: String,
        sessionTitle: String,
        body: String,
        ending: Boolean
    ): android.app.Notification {
        val openAppIntent = NotificationSessionIntent.pendingIntent(context, sessionIdForIntent, 1002)
        val brand = superIslandBrand(Build.MANUFACTURER, Build.BRAND)
        val operation = superIslandOperation(isFirstShow = !islandShowing, isEnding = ending)
        val seq = ++sequence
        val icon = FoxIconBitmap.load(context)?.let { Icon.createWithBitmap(it) }
            ?: Icon.createWithResource(context, R.drawable.ic_fox)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_super_island)
            .setLargeIcon(icon)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openAppIntent)
            .setOngoing(!ending)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            // OPPO 流体云对低优先级/静默通知不转胶囊：用默认优先级，
            // 静音靠渠道无声无振动实现，不再 setSilent 降级。
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setColor(Color.rgb(249, 115, 22))
            .setShowWhen(true)
            // Android 16 Live Updates：OPPO 流体云（ColorOS 16+）、三星 Now Bar、
            // 荣耀/其他品牌通用通道。请求提升为状态栏芯片/锁屏突出展示，
            // 短文本是芯片文案（状态主干，不带文件名等细节），进度为不确定态。
            .setRequestPromotedOngoing(true)
            .setShortCriticalText(shortCriticalText(title))
            .setStyle(
                NotificationCompat.ProgressStyle()
                    .setProgressSegments(
                        listOf(NotificationCompat.ProgressStyle.Segment(100).setColor(Color.rgb(249, 115, 22)))
                    )
                    .setProgressIndeterminate(true)
                    .setTrackerIcon(icon)
            )
        when (brand) {
            SuperIslandBrand.XIAOMI -> {
                // 小米 HyperOS 焦点通知/超级岛：图片包走 addExtras，param 必须 build 后写入 extras。
                val pics = Bundle().apply { putParcelable(XIAOMI_FOCUS_PIC_KEY, icon) }
                builder.addExtras(Bundle().apply { putBundle(XIAOMI_FOCUS_PICS_KEY, pics) })
            }
            SuperIslandBrand.VIVO -> {
                // vivo/iQOO OriginOS 原子岛：notification.superx.* 本地通知扩展。
                val baseInfo = Bundle().apply {
                    putParcelable(VivoSuperxKeys.BASE_ICON, icon)
                    putCharSequence(VivoSuperxKeys.BASE_TITLE, title.take(60))
                    putCharSequence(VivoSuperxKeys.BASE_CONTENT, sessionTitle.take(60))
                }
                builder.addExtras(Bundle().apply {
                    putInt(VivoSuperxKeys.OPERATION, operation)
                    putBoolean(VivoSuperxKeys.SHOW_NOTIFY, true)
                    putInt(VivoSuperxKeys.TEMPLATE, VivoSuperxKeys.TEMPLATE_HIGHLIGHT)
                    putString(VivoSuperxKeys.SCENE, VivoSuperxKeys.SCENE_MEETING)
                    putParcelable(VivoSuperxKeys.CLICK_RESP, openAppIntent)
                    putBundle(VivoSuperxKeys.BASE_INFOS, baseInfo)
                    putLong(VivoSuperxKeys.CHANGE_RECORD, seq)
                })
            }
            SuperIslandBrand.HUAWEI -> {
                // 华为实况窗：notification.live.* extras，胶囊为图标+文本类型。
                val feature = Bundle().apply {
                    putInt(HuaweiLiveKeys.FEATURE_EXTEND_TYPE, 2)
                    putString(HuaweiLiveKeys.FEATURE_EXTEND_TEXT, title.take(60))
                }
                val capsule = Bundle().apply {
                    putInt(HuaweiLiveKeys.CAPSULE_STATUS, if (ending) -1 else 1)
                    putInt(HuaweiLiveKeys.CAPSULE_TYPE, 1)
                    putParcelable(HuaweiLiveKeys.CAPSULE_ICON, icon)
                    putInt(HuaweiLiveKeys.CAPSULE_BG_COLOR, Color.BLACK)
                    putString(HuaweiLiveKeys.CAPSULE_TITLE, title.take(60))
                    putString(HuaweiLiveKeys.CAPSULE_CONTENT, sessionTitle.take(60))
                }
                builder.addExtras(Bundle().apply {
                    putInt(HuaweiLiveKeys.OPERATION, operation)
                    putString(HuaweiLiveKeys.EVENT, HuaweiLiveKeys.EVENT_TIMER)
                    putInt(HuaweiLiveKeys.TYPE, HuaweiLiveKeys.TYPE_HIGHLIGHT_TEXT)
                    putCharSequence(HuaweiLiveKeys.TITLE_OVERLAY, title.take(128))
                    putCharSequence(HuaweiLiveKeys.CONTENT_OVERLAY, sessionTitle.take(128))
                    putBundle(HuaweiLiveKeys.FEATURE, feature)
                    putBundle(HuaweiLiveKeys.CAPSULE, capsule)
                    putInt(HuaweiLiveKeys.VERSION, seq.toInt())
                })
            }
            // OPPO/荣耀/三星/其他：无公开品牌 extras，靠上面的 Live Updates 通道上岛。
            SuperIslandBrand.OPPO, SuperIslandBrand.HONOR,
            SuperIslandBrand.SAMSUNG, SuperIslandBrand.OTHER -> Unit
        }
        val notification = builder.build()
        if (brand == SuperIslandBrand.XIAOMI && !ending) {
            notification.extras.putString(
                XIAOMI_FOCUS_PARAM_KEY,
                xiaomiFocusParam(status = title, sessionTitle = sessionTitle, sequence = seq)
            )
        }
        return notification
    }

    private fun inForeground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}
