package com.hulicode.feature.agent.presentation.notification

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
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 工作期间的系统超级岛 / 实时通知（纯系统适配，无应用内自绘岛）。
 *
 * 同一条 ongoing 通知按品牌附加系统岛 extras，不支持/未授权自动降级：
 * - 小米 HyperOS：`miui.focus.param` 焦点通知/超级岛；
 * - OPPO/一加/真我 ColorOS 流体云：走 Android 16 Live Updates
 *   （promoted ongoing + ProgressStyle + 短文本芯片），ColorOS 16 起流体云
 *   已接入该标准通道；旧系统需厂商白名单，无公开 extras；
 * - vivo/iQOO OriginOS：`notification.superx.*` 原子岛 extras（白名单管控）；
 * - 其余品牌不做专门适配：后台普通 ongoing 通知 + 小狐狸悬浮窗，前台不挂通知。
 *
 * 超级岛开关开且品牌有岛时前后台都发；关超级岛连品牌 extras 一起关，
 * 只开「实时通知」时仅后台展示普通通知。两者都关或任务结束立即撤销。
 * 多会话聚合为一条通知，状态切换节流由上游完成。
 *
 * 渲染全部经 [renderMutex] 串行且在锁内读最新会话列表，避免旧渲染在
 * dismiss/关开关之后完成把通知「复活」。长任务靠周期刷新续期小米
 * timeout 与通知过期时间；进程被杀后通知在过期后自动消失不残留。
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
        const val TAG = "LiveNotification"
        const val CHANNEL_ID = "agent_live_v2"
        const val NOTIFICATION_ID = 1002
        const val SEQ_PREFS = "super_island_seq"
        const val SEQ_KEY = "sequence"
        /** vivo 结束操作发出后延迟 cancel，给系统处理胶囊收起的时间。 */
        const val ENDING_CANCEL_DELAY_MS = 2_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = MutableStateFlow<List<RunningSession>>(emptyList())
    private val renderMutex = Mutex()
    /** 上一次是否已上岛（决定 vivo extras 用创建还是更新、结束时要不要发结束操作）。 */
    private var islandShowing = false
    private var lastTitle: String? = null
    private var lastSessionTitle: String? = null
    private var lastSessionId: String? = null
    private var refreshJob: Job? = null
    private var endingCancelJob: Job? = null
    private var warnedNotificationsDisabled = false

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                scope.launch { render() }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope.launch { render() }
            }
        })
        // 节流由上游（RunNotifier 的 500ms debounce）完成，这里直接渲染。
        // 初始空列表的渲染会清掉上一进程被杀时残留的通知。
        scope.launch {
            sessions.collect { render() }
        }
    }

    /** 推入当前运行中的会话列表；空列表等价于撤销。 */
    fun update(running: List<RunningSession>) {
        sessions.value = running
    }

    /** 开关变化后按当前运行态重渲染（开→立即上岛，关→撤销或降级普通通知）。 */
    fun refresh() {
        scope.launch { render() }
    }

    /** 立即撤销（开关关闭、任务全部结束等）。 */
    fun dismiss() {
        sessions.value = emptyList()
        scope.launch { render() }
    }

    private suspend fun render() = renderMutex.withLock {
        // 锁内读最新状态：排队期间已 dismiss/切换开关时，旧渲染不会复活通知。
        val running = sessions.value
        val manager = NotificationManagerCompat.from(context)
        val brand = superIslandBrand(Build.MANUFACTURER, Build.BRAND)
        val superIslandEnabled = settings.superIslandEnabled.first()
        val show = shouldShowLiveNotification(
            hasRunning = running.isNotEmpty(),
            superIslandEnabled = superIslandEnabled,
            liveNotificationEnabled = settings.liveNotificationEnabled.first(),
            inForeground = inForeground(),
            brand = brand
        )
        if (!show) {
            hide(manager, brand)
            return@withLock
        }
        if (!manager.areNotificationsEnabled()) {
            // 超级岛默认开但通知权限未授予时系统静默丢弃，至少留一条日志便于排查；
            // 设置页超级岛专页会引导开启。只警告一次避免高频刷屏。
            if (!warnedNotificationsDisabled) {
                warnedNotificationsDisabled = true
                FileLogger.w(TAG, "通知权限未开启，超级岛/实时通知无法显示")
            }
            return@withLock
        }
        warnedNotificationsDisabled = false
        endingCancelJob?.cancel()
        endingCancelJob = null
        val attachExtras = shouldAttachIslandExtras(superIslandEnabled, brand)
        if (islandShowing && !attachExtras && brand == SuperIslandBrand.VIVO) {
            // 关超级岛但实时通知还开着：先发 vivo 结束操作收胶囊，再发普通通知替换，
            // 否则只去掉 extras 胶囊可能残留到系统超时。
            notifyEnding(manager, brand)
        }
        val first = running.first()
        val title = if (running.size == 1) {
            first.statusLabel
        } else {
            context.getString(R.string.notification_agent_live_title_multi, running.size)
        }
        val body = if (running.size == 1) {
            first.title
        } else {
            running.joinToString("\n") { "${it.title} · ${it.statusLabel}" }
        }
        // 点击目标会话必须在构建通知时就传入，不能构建后才更新字段（否则点击滞后一拍）。
        val notification = buildNotification(
            title = title,
            sessionTitle = first.title,
            body = body,
            sessionId = first.sessionId,
            ending = false,
            attachExtras = attachExtras,
            brand = brand
        )
        islandShowing = attachExtras
        lastTitle = title
        lastSessionTitle = first.title
        lastSessionId = first.sessionId
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { FileLogger.w(TAG, "实时通知发送失败", it) }
        scheduleRefresh()
    }

    private fun hide(manager: NotificationManagerCompat, brand: SuperIslandBrand) {
        refreshJob?.cancel()
        refreshJob = null
        if (islandShowing && brand == SuperIslandBrand.VIVO) {
            // vivo 岛需要显式结束操作；发完延迟 cancel，立即 cancel 系统可能
            // 来不及处理结束操作，胶囊残留。期间新任务上岛会取消这次延迟撤销。
            islandShowing = false
            notifyEnding(manager, brand)
            endingCancelJob?.cancel()
            endingCancelJob = scope.launch {
                delay(ENDING_CANCEL_DELAY_MS)
                renderMutex.withLock {
                    if (sessions.value.isEmpty()) manager.cancel(NOTIFICATION_ID)
                }
            }
            return
        }
        islandShowing = false
        manager.cancel(NOTIFICATION_ID)
    }

    private fun notifyEnding(manager: NotificationManagerCompat, brand: SuperIslandBrand) {
        runCatching {
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(
                    title = lastTitle.orEmpty(),
                    sessionTitle = lastSessionTitle.orEmpty(),
                    body = lastSessionTitle.orEmpty(),
                    sessionId = lastSessionId,
                    ending = true,
                    attachExtras = true,
                    brand = brand
                )
            )
        }.onFailure { FileLogger.w(TAG, "超级岛结束通知发送失败", it) }
    }

    /**
     * 长任务续期：状态不变时上游不会再推更新，小米岛 timeout（120 分钟）与
     * 通知 setTimeoutAfter 到期都会让岛消失；周期重渲染续期两者。
     */
    private fun scheduleRefresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(NOTIFICATION_REFRESH_INTERVAL_MS)
            if (sessions.value.isNotEmpty()) render()
        }
    }

    /** 跨进程单调递增的岛序号，持久化避免进程重启后序号回退被系统当旧包丢弃。 */
    private fun nextSequence(): Long {
        val prefs = context.getSharedPreferences(SEQ_PREFS, Context.MODE_PRIVATE)
        val next = nextIslandSequence(
            persisted = prefs.getLong(SEQ_KEY, 0L),
            nowEpochSeconds = System.currentTimeMillis() / 1000
        )
        prefs.edit().putLong(SEQ_KEY, next).apply()
        return next
    }

    private fun buildNotification(
        title: String,
        sessionTitle: String,
        body: String,
        sessionId: String?,
        ending: Boolean,
        attachExtras: Boolean,
        brand: SuperIslandBrand
    ): android.app.Notification {
        val openAppIntent = NotificationSessionIntent.pendingIntent(context, sessionId, NOTIFICATION_ID)
        val operation = superIslandOperation(isFirstShow = !islandShowing, isEnding = ending)
        val seq = nextSequence()
        val icon = FoxIconBitmap.loadForNotification(context)?.let { Icon.createWithBitmap(it) }
            ?: Icon.createWithResource(context, R.drawable.ic_fox)
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_super_island)
            .setContentTitle(context.getString(R.string.notification_public_title))
            .build()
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
            // 锁屏只显示脱敏的公开版本，会话名/状态细节不泄露。
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setColor(Color.rgb(249, 115, 22))
            .setShowWhen(true)
            // 进程被杀后自动过期不残留；存活时周期刷新续期。
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_AFTER_MS)
        if (attachExtras) {
            // Android 16 Live Updates：三家底层通道（OPPO 流体云 ColorOS 16+ 依赖它）。
            // 关超级岛或其他品牌不请求提升，只发普通 ongoing 通知。
            builder.setRequestPromotedOngoing(true)
                .setShortCriticalText(shortCriticalText(title))
                .setStyle(
                    NotificationCompat.ProgressStyle()
                        .setProgressSegments(
                            listOf(NotificationCompat.ProgressStyle.Segment(100).setColor(Color.rgb(249, 115, 22)))
                        )
                        .setProgressIndeterminate(true)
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
                // OPPO 靠上面的 Live Updates 通道上岛。
                SuperIslandBrand.OPPO, SuperIslandBrand.OTHER -> Unit
            }
        }
        val notification = builder.build()
        if (attachExtras && brand == SuperIslandBrand.XIAOMI && !ending) {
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
