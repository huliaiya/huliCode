package com.hulicode.feature.agent.presentation.notification

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.run.runCollectorLoop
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler())
    private val sessions = MutableStateFlow<List<RunningSession>>(emptyList())
    private val renderMutex = Mutex()
    /** 上一次是否已上岛（决定 vivo extras 用创建还是更新、结束时要不要发结束操作）。息屏广播线程也要读，故 volatile。 */
    @Volatile
    private var islandShowing = false

    /** 普通实时通知是否已发出（去重用）：islandShowing 只在附 extras 时为真，
     * 拿它做去重条件会让普通通知每次渲染都重复 notify。 */
    @Volatile
    private var notificationShowing = false
    @Volatile
    private var lastTitle: String? = null
    @Volatile
    private var lastSessionTitle: String? = null
    @Volatile
    private var lastSessionId: String? = null
    private var refreshJob: Job? = null
    private var endingCancelJob: Job? = null
    /** vivo 节流：上次成功发送时刻/创建时刻/待 trailing 发送任务/已发载荷指纹。 */
    private var lastVivoSentAtMs = 0L
    private var vivoCreatedAtMs = 0L
    private var vivoTrailingJob: Job? = null
    private var lastPayloadKey: String? = null
    private var lastKind: FloatingStatusKind = FloatingStatusKind.THINKING
    /** vivo 结束撤销代次：新一轮上岛/结束都会递增，旧延迟撤销不得误撤新通知。 */
    private var endingGeneration = 0L
    /** 本进程已发出的最大岛序号，配合同步落盘保证序号不回退。 */
    private var lastIssuedSequence = 0L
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
        // 锁屏/解锁时重渲染：extras 文案随锁状态脱敏/恢复（见 islandExtrasText），
        // 只在构建时查一次锁状态的话，息屏上锁后岛上仍挂着会话名。
        // 息屏瞬间先同步发一版脱敏通知关掉窗口期：异步 render 要排
        // renderMutex + 读设置流，这段时间锁屏/AOD 上仍是未脱敏文案。
        runCatching {
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(receiverContext: Context, intent: Intent) {
                        if (intent.action == Intent.ACTION_SCREEN_OFF) {
                            redactImmediately()
                        }
                        scope.launch { render() }
                    }
                },
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
            )
        }.onFailure { FileLogger.w(TAG, "锁屏状态监听注册失败", it) }
        // 节流由上游（RunNotifier 的 500ms debounce）完成，这里直接渲染。
        // 初始空列表的渲染会清掉上一进程被杀时残留的通知。
        scope.launch {
            runCollectorLoop("实时通知渲染") { sessions.collect { render() } }
        }
    }

    /** 推入当前运行中的会话列表；空列表等价于撤销。 */
    fun update(running: List<RunningSession>) {
        sessions.value = running
    }

    /**
     * 开关变化后按当前运行态重渲染（开→立即上岛，关→撤销或降级普通通知）。
     * 开关关闭只隐藏、绝不清空运行列表：上游按状态去重推列表，状态不变时
     * 不会重推，清空后重新打开开关岛就再也恢复不了。
     */
    fun refresh() {
        scope.launch { render() }
    }

    private suspend fun render(force: Boolean = false): Unit = renderMutex.withLock {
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
        if (!manager.areNotificationsEnabled() ||
            notificationChannelBlocked(notificationChannelImportance(context, CHANNEL_ID))
        ) {
            // 超级岛默认开但通知权限未授予、或实时通知渠道被单独关掉时系统
            // 静默丢弃，至少留一条日志便于排查；设置页超级岛专页会引导开启。
            // 只警告一次避免高频刷屏。岛实际没在显示，islandShowing 必须清掉，
            // 否则权限恢复后 vivo 会把首次上岛当更新发。权限状态不走 Flow，
            // 任务还在时周期复查，用户重新打开后立即补上岛。
            if (!warnedNotificationsDisabled) {
                warnedNotificationsDisabled = true
                FileLogger.w(TAG, "通知权限/实时通知渠道未开启，超级岛/实时通知无法显示")
            }
            islandShowing = false
            notificationShowing = false
            schedulePermissionRecheck()
            return@withLock
        }
        warnedNotificationsDisabled = false
        endingCancelJob?.cancel()
        endingCancelJob = null
        endingGeneration++
        val attachExtras = shouldAttachIslandExtras(superIslandEnabled, brand)
        if (islandShowing && !attachExtras && brand == SuperIslandBrand.VIVO) {
            // 关超级岛但实时通知还开着：先发 vivo 结束操作收胶囊，再发普通通知替换，
            // 否则只去掉 extras 胶囊可能残留到系统超时。结束操作同样受 10 秒
            // 更新上限约束：间隔内发会被系统丢弃、胶囊残留，故等满间隔再
            // trailing 重渲染（期间岛保持显示，与系统约束一致）。
            val delayMs = vivoUpdateDelayMs(lastVivoSentAtMs, System.currentTimeMillis())
            if (delayMs > 0) {
                vivoTrailingJob?.cancel()
                vivoTrailingJob = scope.launch {
                    delay(delayMs)
                    render()
                }
                return@withLock
            }
            notifyEnding(manager, brand)
            lastVivoSentAtMs = System.currentTimeMillis()
            vivoCreatedAtMs = 0L
        }
        // 多会话时等待审批的会话优先上岛并作为点击目标，不能被先开始的思考会话盖住。
        val first = running.minByOrNull { islandKindPriority(it.kind) } ?: running.first()
        val title = if (running.size == 1) {
            first.statusLabel
        } else {
            context.getString(R.string.notification_agent_live_title_multi, running.size) +
                " · " + first.statusLabel
        }
        val body = if (running.size == 1) {
            first.title
        } else {
            running.joinToString("\n") { "${it.title} · ${it.statusLabel}" }
        }
        // 相同载荷不重复 notify：上游 500ms 采样会反复推同一状态，
        // 重复发包浪费 Binder 且 vivo 超限更新会被系统丢弃。周期续期走 force。
        val payloadKey = listOf(
            brand.name, attachExtras, title, body, first.sessionId, first.kind.name,
            isKeyguardLocked() || !isScreenInteractive()
        ).joinToString("|")
        if (!force && notificationShowing && payloadKey == lastPayloadKey) {
            return@withLock
        }
        // vivo 每 10 秒最多更新一次、超限直接丢弃：间隔内合并，trailing 发最新状态，
        // 保证等待审批等关键状态最终送达而不是被丢。从未发送过（lastVivoSentAtMs=0）
        // 不受限；结束操作刚发完就重新上岛同样受限——只看 islandShowing 会绕过
        // 节流，创建包被系统丢弃后岛再也不出现。
        if (brand == SuperIslandBrand.VIVO && attachExtras && !force) {
            val delayMs = vivoUpdateDelayMs(lastVivoSentAtMs, System.currentTimeMillis())
            if (delayMs > 0) {
                vivoTrailingJob?.cancel()
                vivoTrailingJob = scope.launch {
                    delay(delayMs)
                    render()
                }
                return@withLock
            }
        }
        // 点击目标会话必须在构建通知时就传入，不能构建后才更新字段（否则点击滞后一拍）。
        val notification = buildNotification(
            title = title,
            sessionTitle = first.title,
            body = body,
            sessionId = first.sessionId,
            ending = false,
            attachExtras = attachExtras,
            brand = brand,
            kind = first.kind
        )
        val sent = runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { FileLogger.w(TAG, "实时通知发送失败", it) }
            .isSuccess
        if (sent) {
            // 发送失败不能假装已上岛：否则 vivo 下一次把创建当更新发、
            // 结束时还对不存在的胶囊发结束操作。
            islandShowing = attachExtras
            notificationShowing = true
            lastPayloadKey = payloadKey
            lastKind = first.kind
            if (brand == SuperIslandBrand.VIVO && attachExtras) {
                val now = System.currentTimeMillis()
                if (vivoCreatedAtMs == 0L || vivoShouldRecreate(vivoCreatedAtMs, now)) {
                    vivoCreatedAtMs = now
                }
                lastVivoSentAtMs = now
            }
            lastTitle = title
            lastSessionTitle = first.title
            lastSessionId = first.sessionId
            scheduleRefresh()
        } else {
            islandShowing = false
            notificationShowing = false
            schedulePermissionRecheck()
        }
    }

    private fun hide(manager: NotificationManagerCompat, brand: SuperIslandBrand) {
        refreshJob?.cancel()
        refreshJob = null
        vivoTrailingJob?.cancel()
        vivoTrailingJob = null
        lastPayloadKey = null
        notificationShowing = false
        if (brand == SuperIslandBrand.VIVO && (islandShowing || endingCancelJob?.isActive == true)) {
            // vivo 岛需要显式结束操作；发完延迟 cancel，立即 cancel 系统可能
            // 来不及处理结束操作，胶囊残留。延迟撤销的执行条件是「岛没重新
            // 显示」，不能看 sessions 是否为空：前台关超级岛时任务还在跑、
            // 列表非空，按列表判断结束通知永远撤不掉、残留在通知栏。
            // 期间重新上岛会递增代次并取消任务，旧撤销不会误撤新通知；
            // 重复 hide 时结束操作已在途，不立即 cancel 截断它。
            // 结束操作同样受 10 秒更新上限约束：间隔内发会被丢弃、胶囊残留，
            // 故等满间隔再发结束操作，之后延迟 cancel 给系统收起时间。
            val wasShowing = islandShowing
            islandShowing = false
            val generation = ++endingGeneration
            endingCancelJob?.cancel()
            endingCancelJob = scope.launch {
                delay(vivoUpdateDelayMs(lastVivoSentAtMs, System.currentTimeMillis()))
                renderMutex.withLock {
                    if (!shouldCancelEndingNotification(generation, endingGeneration, islandShowing)) {
                        return@withLock
                    }
                    if (wasShowing) {
                        notifyEnding(manager, brand)
                        lastVivoSentAtMs = System.currentTimeMillis()
                        vivoCreatedAtMs = 0L
                    }
                }
                delay(ENDING_CANCEL_DELAY_MS)
                renderMutex.withLock {
                    if (shouldCancelEndingNotification(generation, endingGeneration, islandShowing)) {
                        manager.cancel(NOTIFICATION_ID)
                    }
                }
            }
            return
        }
        endingGeneration++
        if (brand == SuperIslandBrand.XIAOMI && islandShowing) {
            // 小米先发 cancel=true 参数收岛，再 cancel 通知，双保险防胶囊残留。
            notifyEnding(manager, brand)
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
                    brand = brand,
                    kind = lastKind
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
            if (sessions.value.isNotEmpty()) render(force = true)
        }
    }

    /** 通知权限/渠道被关或发送失败时周期复查，恢复后补发（任务结束则停）。 */
    private fun schedulePermissionRecheck() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(NOTIFICATION_PERMISSION_RECHECK_MS)
            if (sessions.value.isNotEmpty()) render()
        }
    }

    /**
     * 跨进程单调递增的岛序号，持久化避免进程重启后序号回退被系统当旧包丢弃。
     * 用 apply 异步落盘：息屏脱敏在主线程广播里同步构建通知，commit 同步
     * 写盘有 ANR 风险。序号以秒级时间戳为底，apply 丢失时同秒重启最多
     * 与上一包相同被系统丢弃一次，下一次渲染（解锁/状态变化）即恢复，
     * 代价远小于主线程同步 IO。
     */
    private fun nextSequence(): Long {
        val prefs = context.getSharedPreferences(SEQ_PREFS, Context.MODE_PRIVATE)
        val next = nextIslandSequence(
            persisted = prefs.getLong(SEQ_KEY, 0L),
            nowEpochSeconds = System.currentTimeMillis() / 1000,
            lastIssued = lastIssuedSequence
        )
        lastIssuedSequence = next
        prefs.edit().putLong(SEQ_KEY, next).apply()
        return next
    }

    /**
     * 息屏瞬间同步补发脱敏版（广播线程内完成，不等异步 render 排队）。
     * 拿不到 renderMutex 时放弃同步版：排队中的 render 构建时会因
     * 屏幕已灭走脱敏文案，窗口只剩当前这一版的存续时间。
     */
    private fun redactImmediately() {
        if (!islandShowing) return
        val title = lastTitle ?: return
        if (!renderMutex.tryLock()) return
        try {
            val brand = superIslandBrand(Build.MANUFACTURER, Build.BRAND)
            // vivo 间隔内发送会被系统丢弃：脱敏包仍先发（普通通知层立即
            // 脱敏），同时排 trailing 重渲染在间隔满后补发 extras 脱敏版，
            // 否则锁屏胶囊会一直挂未脱敏文案。lastVivoSentAtMs 只记 vivo，
            // 其它品牌更新它会污染后续 vivo 节流判断。
            val vivoDelayMs = if (brand == SuperIslandBrand.VIVO) {
                vivoUpdateDelayMs(lastVivoSentAtMs, System.currentTimeMillis())
            } else {
                0L
            }
            runCatching {
                NotificationManagerCompat.from(context).notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = title,
                        sessionTitle = lastSessionTitle.orEmpty(),
                        body = lastSessionTitle.orEmpty(),
                        sessionId = lastSessionId,
                        ending = false,
                        attachExtras = true,
                        brand = brand,
                        forceRedacted = true,
                        kind = lastKind,
                        cachedIconOnly = true
                    )
                )
                if (brand == SuperIslandBrand.VIVO) {
                    lastVivoSentAtMs = System.currentTimeMillis()
                }
                lastPayloadKey = null
            }.onFailure { FileLogger.w(TAG, "息屏脱敏通知发送失败", it) }
            if (vivoDelayMs > 0) {
                vivoTrailingJob?.cancel()
                vivoTrailingJob = scope.launch {
                    delay(VIVO_MIN_UPDATE_INTERVAL_MS)
                    render()
                }
            }
        } finally {
            renderMutex.unlock()
        }
    }

    private fun buildNotification(
        title: String,
        sessionTitle: String,
        body: String,
        sessionId: String?,
        ending: Boolean,
        attachExtras: Boolean,
        brand: SuperIslandBrand,
        forceRedacted: Boolean = false,
        kind: FloatingStatusKind = FloatingStatusKind.THINKING,
        /** 主线程同步构建时只用缓存图标，不做资产读+位图解码。 */
        cachedIconOnly: Boolean = false
    ): android.app.Notification {
        val openAppIntent = NotificationSessionIntent.pendingIntent(context, sessionId, NOTIFICATION_ID)
        val nowMs = System.currentTimeMillis()
        val operation = superIslandOperation(
            isFirstShow = !islandShowing ||
                (brand == SuperIslandBrand.VIVO && vivoShouldRecreate(vivoCreatedAtMs, nowMs)),
            isEnding = ending
        )
        val kindColor = when (kind) {
            FloatingStatusKind.APPROVAL -> Color.rgb(250, 204, 21)
            FloatingStatusKind.ERROR -> Color.rgb(248, 113, 113)
            FloatingStatusKind.COMPACTING -> Color.rgb(192, 132, 252)
            FloatingStatusKind.TOOL -> Color.rgb(96, 165, 250)
            FloatingStatusKind.DONE -> Color.rgb(74, 222, 128)
            FloatingStatusKind.THINKING -> Color.rgb(249, 115, 22)
        }
        val seq = nextSequence()
        val iconBitmap = if (cachedIconOnly) {
            FoxIconBitmap.cachedForNotification()
        } else {
            FoxIconBitmap.loadForNotification(context)
        }
        val icon = iconBitmap?.let { Icon.createWithBitmap(it) }
            ?: Icon.createWithResource(context, R.drawable.ic_fox)
        val publicTitle = context.getString(R.string.notification_public_title)
        // 厂商 extras/短文本不受 VISIBILITY_PRIVATE 脱敏管辖，锁屏时换脱敏文案，
        // 否则会话名与状态细节（文件名/命令）会直接出现在锁屏胶囊/AOD 上。
        val (extrasTitle, extrasSessionTitle) = islandExtrasText(
            // 屏幕已灭但 keyguard 还没上锁（锁屏延迟）同样脱敏：
            // 这段时间 AOD/锁屏胶囊已经在显示，不能等 isKeyguardLocked。
            locked = forceRedacted || isKeyguardLocked() || !isScreenInteractive(),
            title = title,
            sessionTitle = sessionTitle,
            publicTitle = publicTitle
        )
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_super_island)
            .setContentTitle(publicTitle)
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
            .setColor(kindColor)
            .setShowWhen(true)
            // 进程被杀后自动过期不残留；存活时周期刷新续期。
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_AFTER_MS)
        if (attachExtras) {
            // Android 16 Live Updates：三家底层通道（OPPO 流体云 ColorOS 16+ 依赖它）。
            // 关超级岛或其他品牌不请求提升，只发普通 ongoing 通知。
            builder.setRequestPromotedOngoing(true)
                .setShortCriticalText(shortCriticalText(extrasTitle))
                .setStyle(
                    NotificationCompat.ProgressStyle()
                        .setProgressSegments(
                            listOf(NotificationCompat.ProgressStyle.Segment(100).setColor(kindColor))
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
                        putCharSequence(VivoSuperxKeys.BASE_TITLE, truncateIslandText(extrasTitle, 40))
                        putCharSequence(VivoSuperxKeys.BASE_CONTENT, truncateIslandText(extrasSessionTitle, 60))
                    }
                    builder.addExtras(Bundle().apply {
                        putInt(VivoSuperxKeys.OPERATION, operation)
                        putBoolean(VivoSuperxKeys.SHOW_NOTIFY, true)
                        putInt(VivoSuperxKeys.TEMPLATE, VivoSuperxKeys.TEMPLATE_HIGHLIGHT)
                        putString(VivoSuperxKeys.SCENE, VivoSuperxKeys.SCENE_MEETING)
                        putParcelable(VivoSuperxKeys.CLICK_RESP, openAppIntent)
                        putBundle(VivoSuperxKeys.BASE_INFOS, baseInfo)
                        putInt(VivoSuperxKeys.CHANGE_RECORD, vivoChangeRecord(seq))
                    })
                }
                // OPPO 靠上面的 Live Updates 通道上岛。
                SuperIslandBrand.OPPO, SuperIslandBrand.OTHER -> Unit
            }
        }
        val notification = builder.build()
        if (attachExtras && brand == SuperIslandBrand.XIAOMI) {
            notification.extras.putString(
                XIAOMI_FOCUS_PARAM_KEY,
                if (ending) {
                    xiaomiFocusCancelParam(seq)
                } else {
                    xiaomiFocusParam(
                        status = extrasTitle,
                        sessionTitle = extrasSessionTitle,
                        sequence = seq,
                        highlight = kind == FloatingStatusKind.APPROVAL ||
                            kind == FloatingStatusKind.ERROR,
                        colorHex = "#%06X".format(kindColor and 0xFFFFFF)
                    )
                }
            )
        }
        return notification
    }

    private fun inForeground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun isKeyguardLocked(): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun isScreenInteractive(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isInteractive != false
}
