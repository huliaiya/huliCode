package com.hulicode.feature.agent.presentation.notification

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.hulicode.MainActivity
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings
import com.hulicode.feature.agent.domain.run.runCollectorLoop
import com.hulicode.feature.settings.data.repository.ScreenCaptureSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * 自带小狐狸悬浮窗：老手机不支持系统超级岛时，对话运行中退到后台显示，
 * 点击跳回对应会话。Q 版矩阵小狐狸图标 + 状态点 + 状态文案，可拖动并记住位置。
 * 需要悬浮窗权限（SYSTEM_ALERT_WINDOW），未授权时不显示，由设置页引导开启。
 *
 * 运行中内容与完成/异常短暂提示分开保存：提示到期后恢复运行中内容，
 * 不把仍在运行的会话冲掉。addView 失败不假装已显示，按退避重试；
 * 旋转/分屏/密度变化时按比例迁移位置并重排。
 */
@Singleton
class AgentFloatingWindowManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val preferences: AgentNotificationPreferences,
    private val screenCaptureSettings: ScreenCaptureSettingsRepository
) {
    data class FloatingContent(
        val sessionId: String?,
        val sessionTitle: String,
        val statusLabel: String,
        val kind: FloatingStatusKind,
        val runningCount: Int = 1
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + AppCoroutineExceptionHandler())
    private val content = MutableStateFlow<FloatingContent?>(null)
    private val foreground = MutableStateFlow(true)
    private var settings = FloatingWindowSettings()
    private var view: FoxFloatingView? = null
    private var params: WindowManager.LayoutParams? = null

    /** 禁止截屏录屏（默认开启）：与主窗口、插件浮层同口径，开关变化即时改已挂载悬浮窗标志。 */
    @Volatile
    private var screenCaptureBlocked: Boolean =
        ScreenCaptureSettingsRepository.isBlockedSync(context)
    private var transientJob: Job? = null
    private var collapseJob: Job? = null
    private var retryJob: Job? = null
    private var permissionRecheckJob: Job? = null
    private var retryAttempt = 0
    /** 拖动中：渲染不得把窗口拽回旧坐标、不得重排贴边计时打断拖动。 */
    private var dragging = false
    private var collapsed = false
    /** 点小狐狸展开的信息面板（上下文构成/负载）；后台时强制收起，信息件不显示。 */
    private var infoExpanded = false
    private val infoLines: List<String> get() = sharedInfoLines

    /** 收起态是否贴在边缘（定时自动贴边/拖到边缘）；收起态拖到中间停住时为 false。 */
    private var collapsedAtEdge = false
    private var dockRight = true

    /** 无悬浮窗权限时的复查次数（退避用，授权/内容消失后清零）。 */
    private var permissionRecheckAttempt = 0
    private var expandedX = -1
    private var expandedY = -1
    /** 上次见到的持久化位置；与新设置不同即外部写入（appControl/设置页），须采纳。 */
    private var lastPersistedX = Int.MIN_VALUE
    private var lastPersistedY = Int.MIN_VALUE
    /** 拖动期间到达的外部位置写入：松手后采纳，不被拖动保存覆盖。 */
    private var externalPositionPending = false
    private var lastScreenWidth = 0
    private var lastScreenHeight = 0

    /** 运行中内容与短暂提示分槽保存，提示到期恢复运行中内容。 */
    private val contentLock = Any()
    private var runningContent: FloatingContent? = null
    private var transientContent: FloatingContent? = null
    private var transientToken = 0L

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { foreground.value = true }
            override fun onStop(owner: LifecycleOwner) { foreground.value = false }
        })
        // 旋转/分屏/密度变化：按新旧屏幕尺寸比例迁移位置后重排，
        // 否则窗口会停在旧方向坐标甚至屏外，且没有状态变化触发重渲染。
        context.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                scope.launch {
                    val (width, height) = screenSize()
                    if (expandedX >= 0 && lastScreenWidth > 0 && lastScreenHeight > 0 &&
                        (width != lastScreenWidth || height != lastScreenHeight)
                    ) {
                        expandedX = expandedX * width / lastScreenWidth
                        expandedY = expandedY * height / lastScreenHeight
                    }
                    render(settings, content.value, foreground.value)
                }
            }

            override fun onLowMemory() = Unit
        })
        scope.launch {
          runCollectorLoop("悬浮窗截屏标志") {
            screenCaptureSettings.blockedFlow.collect { blocked ->
                screenCaptureBlocked = blocked
                val fox = view
                val lp = params
                if (fox != null && lp != null && applyScreenCaptureFlag(lp)) {
                    val wm = context.getSystemService(WindowManager::class.java)
                    if (wm != null) {
                        runCatching { wm.updateViewLayout(fox, lp) }
                            .onFailure { FileLogger.w(TAG, "悬浮窗截屏标志更新失败", it) }
                    }
                }
            }
          }
        }
        scope.launch {
            runCollectorLoop("悬浮窗渲染") {
                combine(preferences.floatingWindowSettings, content, foreground, infoLinesFlow) { s, c, fg, _ ->
                    Triple(s, c, fg)
                }.collect { (s, c, fg) ->
                    settings = s
                    render(s, c, fg)
                }
            }
        }
    }

    /** 推入运行中会话（取第一个展示，多会话显示数量角标）；空列表撤销运行中内容。 */
    fun update(running: List<AgentLiveNotificationManager.RunningSession>) {
        synchronized(contentLock) {
            runningContent = running.firstOrNull()?.let {
                FloatingContent(it.sessionId, it.title, it.statusLabel, it.kind, running.size)
            }
            publishContentLocked()
        }
    }

    /** 完成/异常短暂提示（几秒后自动收起并恢复运行中内容），点击同样跳回会话。 */
    fun showTransient(sessionId: String?, sessionTitle: String, statusLabel: String, kind: FloatingStatusKind) {
        val token = synchronized(contentLock) {
            transientContent = FloatingContent(sessionId, sessionTitle, statusLabel, kind)
            publishContentLocked()
            ++transientToken
        }
        transientJob?.cancel()
        transientJob = scope.launch {
            delay(4000)
            synchronized(contentLock) {
                // 期间有更新的提示/运行内容时，旧到期任务不许清掉新内容。
                if (token == transientToken) {
                    transientContent = null
                    publishContentLocked()
                }
            }
        }
    }

    private fun publishContentLocked() {
        content.value = transientContent ?: runningContent
    }

    /** 当前屏幕（显示器）尺寸；分屏时悬浮窗坐标仍以整屏为准。 */
    private fun screenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(WindowManager::class.java)
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun render(s: FloatingWindowSettings, c: FloatingContent?, inForeground: Boolean) {
        val canDraw = Settings.canDrawOverlays(context)
        val show = shouldShowFloatingWindow(
            settings = s,
            hasContent = c != null,
            canDrawOverlays = canDraw,
            inForeground = inForeground
        )
        if (!show || c == null) {
            collapseJob?.cancel()
            retryJob?.cancel()
            retryAttempt = 0
            collapsed = false
            removeView()
            // 只是缺悬浮窗权限时周期复查：用户在系统设置里授权后无需等下一次
            // 状态变化就能显示（权限状态不走 Flow，不复查会一直过期）。
            if (!canDraw && s.enabled && c != null && (!s.onlyInBackground || !inForeground)) {
                schedulePermissionRecheck()
            } else {
                permissionRecheckJob?.cancel()
                permissionRecheckAttempt = 0
            }
            return
        }
        permissionRecheckJob?.cancel()
        permissionRecheckAttempt = 0
        if (!s.edgeDockEnabled) {
            collapseJob?.cancel()
            collapsed = false
        }
        val wm = context.getSystemService(WindowManager::class.java)
        if (wm == null) {
            scheduleRetry()
            return
        }
        val (screenWidth, screenHeight) = screenSize()
        lastScreenWidth = screenWidth
        lastScreenHeight = screenHeight
        val density = context.resources.displayMetrics.density
        val sizePx = (s.sizeDp * density).toInt()
        val expandedWidthPx = (floatingWindowExpandedWidthDp(s) * density).toInt()
        val widthPx = if (collapsed) {
            (floatingWindowDockedWidthDp(s) * density).toInt()
        } else expandedWidthPx
        val infoHeightPx = if (infoExpanded && !collapsed && infoLines.isNotEmpty()) ((infoLines.size * 18 + 16) * density).toInt() else 0
        val heightPx = sizePx + infoHeightPx
        val margin = (12 * density).toInt()
        // 外部写入的新位置（appControl set_setting 等）实时采纳：此前只在
        // expandedX<0 时读一次设置，AI 改 positionX/Y 后窗口纹丝不动。
        // 自身拖动/贴边的保存回声与 expanded 相同，采纳为无操作；
        // 旋转迁移只改 expanded、不改持久化值，不会被旧值拽回。
        if (s.positionX != lastPersistedX || s.positionY != lastPersistedY) {
            if (dragging) {
                // 拖动中不拽窗口，但记下外部写入；松手时采纳而非用拖动坐标覆盖它。
                externalPositionPending = true
            } else {
                lastPersistedX = s.positionX
                lastPersistedY = s.positionY
                val targetX = if (s.positionX >= 0) s.positionX
                else screenWidth - expandedWidthPx - margin
                val targetY = if (s.positionY >= 0) s.positionY
                else (screenHeight * 0.35f).toInt()
                // 与当前展开坐标相同 = 自身保存回声，不解贴边、不重排计时；
                // 真外部改位（含写 -1 复位）须解除贴边收起并重排计时，
                // 否则窗口仍贴在旧边缘、回执却报已移动。
                if (targetX != expandedX || targetY != expandedY) {
                    expandedX = targetX
                    expandedY = targetY
                    dockRight = expandedX + expandedWidthPx / 2 >= screenWidth / 2
                    collapsed = false
                    collapseJob?.cancel()
                    collapseJob = null
                }
            }
        }
        if (expandedX < 0) {
            expandedX = screenWidth - expandedWidthPx - margin
            expandedY = (screenHeight * 0.35f).toInt()
            dockRight = expandedX + expandedWidthPx / 2 >= screenWidth / 2
        }
        // 钳制不留内边距：贴边展开态要能与屏幕边缘齐平，不跳回 12dp 内侧。
        val (clampedX, clampedY) = clampFloatingPosition(
            x = expandedX, y = expandedY,
            viewWidth = expandedWidthPx, viewHeight = heightPx,
            screenWidth = screenWidth, screenHeight = screenHeight,
            margin = 0
        )
        expandedX = clampedX
        expandedY = clampedY
        val x = when {
            collapsed && collapsedAtEdge ->
                // 定时自动贴边只动收起态窗口，不改 expandedX/持久化位置，
                // 点击展开仍回到用户放的位置。
                floatingWindowDockedX(dockRight, widthPx, screenWidth)
            collapsed ->
                // 贴边整窗完整在屏内，完整显示小狐狸；收起态拖到中间停在松手处。
                floatingWindowCollapsedX(expandedX, expandedWidthPx, widthPx, screenWidth)
            else -> expandedX
        }
        val y = expandedY
        val existing = view
        if (existing == null) {
            val fox = FoxFloatingView(context)
            val lp = WindowManager.LayoutParams(
                widthPx, heightPx,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    if (screenCaptureBlocked) WindowManager.LayoutParams.FLAG_SECURE else 0,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
            }
            configureView(fox, s, c, sizePx, lp)
            val added = runCatching { wm.addView(fox, lp) }
                .onFailure { FileLogger.w(TAG, "悬浮窗添加失败", it) }
                .isSuccess
            if (!added) {
                // 添加失败不能假装已显示：不保留 view/params，按退避重试，
                // 否则后续渲染都走更新分支、窗口永远不出现。
                view = null
                params = null
                scheduleRetry()
                return
            }
            retryAttempt = 0
            view = fox
            params = lp
            fox.attachDrag(wm, lp)
            scheduleCollapse(s)
        } else {
            params?.let { lp ->
                configureView(existing, s, c, sizePx, lp)
                // 拖动中坐标归手指所有：状态刷新触发的渲染只更新内容/尺寸，
                // 把 lp.x/y 写回展开旧坐标会让窗口在手指下跳回去。
                val targetX = if (dragging) lp.x else x
                val targetY = if (dragging) lp.y else y
                if (lp.width != widthPx || lp.height != heightPx || lp.x != targetX || lp.y != targetY) {
                    lp.width = widthPx
                    lp.height = heightPx
                    lp.x = targetX
                    lp.y = targetY
                    val updated = runCatching { wm.updateViewLayout(existing, lp) }
                        .onFailure { FileLogger.w(TAG, "悬浮窗更新布局失败", it) }
                        .isSuccess
                    if (!updated) {
                        removeView()
                        scheduleRetry()
                        return
                    }
                }
            }
            if (s.edgeDockEnabled && !collapsed && !dragging && collapseJob?.isActive != true) {
                scheduleCollapse(s)
            }
        }
    }

    /** 把当前禁止截屏录屏状态同步进窗口标志；返回标志是否真的变了。 */
    private fun applyScreenCaptureFlag(lp: WindowManager.LayoutParams): Boolean {
        val next = if (screenCaptureBlocked) {
            lp.flags or WindowManager.LayoutParams.FLAG_SECURE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
        }
        if (next == lp.flags) return false
        lp.flags = next
        return true
    }

    private fun scheduleRetry() {
        val delayMs = floatingWindowRetryDelayMs(retryAttempt) ?: return
        retryAttempt++
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            render(settings, content.value, foreground.value)
        }
    }

    private fun schedulePermissionRecheck() {
        if (permissionRecheckJob?.isActive == true) return
        // 退避复查：无权限时每 3 秒无限复查浪费电量。3s → 15s → 60s 封顶，
        // 用户刚去设置授权时仍能较快补上，长期无权限则低频探测。
        val delayMs = when (permissionRecheckAttempt) {
            0 -> 3_000L
            1 -> 15_000L
            else -> 60_000L
        }
        permissionRecheckAttempt++
        permissionRecheckJob = scope.launch {
            delay(delayMs)
            // 先清引用再渲染，否则 render 里的 isActive 判断会以为已有复查在排队。
            permissionRecheckJob = null
            render(settings, content.value, foreground.value)
        }
    }

    private fun configureView(
        fox: FoxFloatingView,
        s: FloatingWindowSettings,
        c: FloatingContent,
        sizePx: Int,
        lp: WindowManager.LayoutParams
    ) {
        fox.alpha = s.opacityPercent / 100f
        fox.setContent(c, sizePx, s.showText, s.showStatusDot, collapsed, dockRight, if (infoExpanded) infoLines else emptyList())
        fox.onTap = {
            if (collapsed) {
                collapsed = false
                collapsedAtEdge = false
                // 贴边小狐狸点击直接展开并打开信息面板（上下文构成/负载），
                // 不用再点第二次；后台信息件不显示，点击跳回会话。
                infoExpanded = infoLines.isNotEmpty()
                render(settings, content.value, foreground.value)
                scheduleCollapse(settings)
            } else if (infoLines.isNotEmpty()) {
                // 点小狐狸先展开/收起信息面板；无信息时保持原行为跳回会话。
                infoExpanded = !infoExpanded
                if (infoExpanded) collapseJob?.cancel() else scheduleCollapse(settings)
                render(settings, content.value, foreground.value)
            } else {
                openSession(content.value?.sessionId)
            }
        }
        fox.onDragCancel = {
            // 手势被系统取消（来电/手势冲突）：恢复拖动前位置，不贴边、不保存。
            dragging = false
            render(settings, content.value, foreground.value)
            if (settings.edgeDockEnabled && !collapsed) scheduleCollapse(settings)
        }
        fox.onDragStart = {
            // 贴边小狐狸长按/拖动不展开：保持收起尺寸拖动，松手贴边；
            // 只有点击（未超拖动阈值）才展开。展开态拖动同样保持展开。
            dragging = true
            collapseJob?.cancel()
        }
        fox.onDragEnd = { x, y ->
            dragging = false
            if (externalPositionPending) {
                // 拖动期间有外部改位（appControl 等）：采纳外部位置，
                // 不保存拖动坐标去覆盖它。
                externalPositionPending = false
                collapsed = false
                render(settings, content.value, foreground.value)
            } else {
            val (screenWidth, _) = screenSize()
            // 收起态拖动：x 是小狐狸窗口坐标，换算回展开态基准（右贴边时展开窗更宽）。
            expandedX = if (collapsed) {
                val density0 = context.resources.displayMetrics.density
                val expandedWidthPx0 =
                    (floatingWindowExpandedWidthDp(settings) * density0).toInt()
                if (x + lp.width / 2 >= screenWidth / 2) {
                    (x + lp.width - expandedWidthPx0).coerceAtLeast(0)
                } else {
                    x
                }
            } else {
                x
            }
            expandedY = y
            val density = context.resources.displayMetrics.density
            val side = floatingWindowDockSide(
                x = x,
                viewWidth = lp.width,
                screenWidth = screenWidth,
                edgeThresholdPx = (48 * density).toInt()
            )
            when (floatingWindowDragEndAction(settings.edgeDockEnabled, side)) {
                FloatingDragEndAction.DOCK_NOW -> {
                    // 一直拖到屏幕边缘松手就立即自动贴边（完整小狐狸），不等定时收起。
                    // 展开态位置与边缘齐平，点击展开时不跳回 12dp 内侧。
                    val dockSide = side!!
                    dockRight = dockSide
                    val expandedWidthPx =
                        (floatingWindowExpandedWidthDp(settings) * density).toInt()
                    expandedX = floatingWindowDockedExpandedX(dockSide, expandedWidthPx, screenWidth)
                    collapseJob?.cancel()
                    collapsed = true
                    collapsedAtEdge = true
                    render(settings, content.value, foreground.value)
                }
                FloatingDragEndAction.SCHEDULE_DOCK -> {
                    if (collapsed) {
                        // 收起态拖到中间松手：保持小狐狸停在松手位置，不展开也不贴边计时。
                        collapsedAtEdge = false
                        render(settings, content.value, foreground.value)
                    } else {
                        // 展开态拖到中间松手：拖动开始时贴边计时已被取消，必须重新排，
                        // 否则状态不变时没有渲染再排计时，窗口永远停在中间不贴边。
                        scheduleCollapse(settings)
                    }
                }
                FloatingDragEndAction.STAY -> Unit
            }
            // 只保存最终位置一次：两次并发保存的落盘顺序不保证，
            // 先发的旧坐标可能后落盘覆盖贴边坐标。
            val finalX = expandedX
            val finalY = expandedY
            // 先记为已见持久化值：保存回声到达时不被误判外部改位而解贴边。
            lastPersistedX = finalX
            lastPersistedY = finalY
            scope.launch { preferences.saveFloatingWindowPosition(finalX, finalY) }
            }
        }
    }

    /** 贴边模式下展开几秒后自动收成完整小狐狸贴在最近一侧边缘。 */
    private fun scheduleCollapse(s: FloatingWindowSettings) {
        collapseJob?.cancel()
        if (!s.edgeDockEnabled || collapsed || dragging || infoExpanded) return
        collapseJob = scope.launch {
            delay(3000)
            if (settings.edgeDockEnabled && content.value != null && !dragging && !infoExpanded) {
                val (screenWidth, _) = screenSize()
                val density = context.resources.displayMetrics.density
                val expandedWidthPx =
                    (floatingWindowExpandedWidthDp(settings) * density).toInt()
                dockRight = expandedX + expandedWidthPx / 2 >= screenWidth / 2
                // 自动贴边不覆盖用户位置：expandedX 与持久化坐标保持用户放的
                // 位置，只把收起态窗口贴到边缘；展开后回到原位。
                collapsed = true
                collapsedAtEdge = true
                render(settings, content.value, foreground.value)
            }
        }
    }

    private fun removeView() {
        dragging = false
        externalPositionPending = false
        val v = view ?: return
        view = null
        params = null
        runCatching { context.getSystemService(WindowManager::class.java)?.removeView(v) }
    }

    private fun openSession(sessionId: String?) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (!sessionId.isNullOrBlank()) {
                putExtra(NotificationSessionIntent.EXTRA_SESSION_ID, sessionId)
                data = Uri.Builder().scheme("hulicode").authority("session")
                    .appendPath(sessionId).build()
            }
        }
        runCatching { context.startActivity(intent) }
    }

    companion object {
        private const val TAG = "FloatingWindow"
        /** 对话页发布的上下文构成/负载行，点小狐狸展开查看；后台强制收起。
         *  走 StateFlow：数据变化实时触发悬浮窗重渲染，不等下一次状态变化。 */
        val infoLinesFlow = MutableStateFlow<List<String>>(emptyList())
        var sharedInfoLines: List<String>
            get() = infoLinesFlow.value
            set(value) { infoLinesFlow.value = value }
    }
}

/**
 * 小狐狸悬浮窗视图：深色胶囊底 + Q 版矩阵小狐狸图标（透明背景位图资源）
 * + 状态点（思考绿、工具蓝、审批黄、压缩紫、完成绿、异常红）+ 状态文案。
 */
internal class FoxFloatingView(context: Context) : View(context) {
    var onTap: (() -> Unit)? = null
    var onDragStart: (() -> Unit)? = null
    var onDragEnd: ((Int, Int) -> Unit)? = null
    var onDragCancel: (() -> Unit)? = null

    private var content: AgentFloatingWindowManager.FloatingContent? = null
    private var iconSizePx: Int = 0
    private var showText: Boolean = true
    private var showStatusDot: Boolean = true
    private var collapsed: Boolean = false
    private var dockRight: Boolean = true
    private var infoLines: List<String> = emptyList()
    private val foxBitmap by lazy { FoxIconBitmap.load(context) }
    private val foxPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 24, 24, 28) }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
    }
    private var ellipsizeCacheKey: String? = null
    private var ellipsizeCacheValue: Pair<String, String>? = null

    fun setContent(
        c: AgentFloatingWindowManager.FloatingContent,
        iconSizePx: Int,
        showText: Boolean = true,
        showStatusDot: Boolean = true,
        collapsed: Boolean = false,
        dockRight: Boolean = true,
        infoLines: List<String> = emptyList()
    ) {
        // 内容没变不重绘：上游高频推状态时避免无谓 invalidate。
        if (content == c && this.iconSizePx == iconSizePx && this.showText == showText &&
            this.showStatusDot == showStatusDot && this.collapsed == collapsed &&
            this.dockRight == dockRight && this.infoLines == infoLines
        ) return
        content = c
        this.iconSizePx = iconSizePx
        this.showText = showText
        this.showStatusDot = showStatusDot
        this.collapsed = collapsed
        this.dockRight = dockRight
        this.infoLines = infoLines
        contentDescription = c.statusLabel
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap?.invoke()
        return true
    }

    fun attachDrag(wm: WindowManager, lp: WindowManager.LayoutParams) {
        // 拖动阈值用系统 touch slop（dp 换算），不用写死像素。
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false

        fun rawX(event: MotionEvent, pointerIndex: Int): Float =
            event.rawX + (event.getX(pointerIndex) - event.getX(0))
        fun rawY(event: MotionEvent, pointerIndex: Int): Float =
            event.rawY + (event.getY(pointerIndex) - event.getY(0))

        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    downX = event.rawX; downY = event.rawY
                    startX = lp.x; startY = lp.y; moved = false
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二根手指落下：切换跟踪手指并重置基准，避免坐标跳变。
                    val index = event.actionIndex
                    activePointerId = event.getPointerId(index)
                    downX = rawX(event, index); downY = rawY(event, index)
                    startX = lp.x; startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val index = event.findPointerIndex(activePointerId)
                    if (index < 0) return@setOnTouchListener true
                    val dx = rawX(event, index) - downX
                    val dy = rawY(event, index) - downY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        onDragStart?.invoke()
                        startX = lp.x
                        startY = lp.y
                        downX = rawX(event, index)
                        downY = rawY(event, index)
                    } else if (moved) {
                        // 拖动全程钳制在屏内：一直往边缘拖只会贴到边缘，
                        // 窗口不越界、小狐狸不被屏幕裁掉；松手后按边缘吸附贴边。
                        val metrics = resources.displayMetrics
                        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            wm.maximumWindowMetrics.bounds
                        } else null
                        val (clampedX, clampedY) = clampFloatingPosition(
                            x = startX + dx.toInt(), y = startY + dy.toInt(),
                            viewWidth = lp.width, viewHeight = lp.height,
                            screenWidth = bounds?.width() ?: metrics.widthPixels,
                            screenHeight = bounds?.height() ?: metrics.heightPixels,
                            margin = 0
                        )
                        if (lp.x != clampedX || lp.y != clampedY) {
                            lp.x = clampedX
                            lp.y = clampedY
                            runCatching { wm.updateViewLayout(this, lp) }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == activePointerId) {
                        // 跟踪的手指抬起：切到剩余手指并重置基准，不跳变、不误判松手。
                        val remaining = (0 until event.pointerCount)
                            .firstOrNull { it != event.actionIndex }
                        if (remaining != null) {
                            activePointerId = event.getPointerId(remaining)
                            downX = rawX(event, remaining); downY = rawY(event, remaining)
                            startX = lp.x; startY = lp.y
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    // 取消不是松手：不走 onDragEnd（会贴边并保存取消瞬间坐标）。
                    if (moved) onDragCancel?.invoke()
                    moved = false
                    true
                }
                MotionEvent.ACTION_UP -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (moved) onDragEnd?.invoke(lp.x, lp.y) else performClick()
                    moved = false
                    true
                }
                else -> false
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = content ?: return
        val h = height.toFloat()
        val w = width.toFloat()
        val density = resources.displayMetrics.density
        val capsuleH = iconSizePx.toFloat().coerceIn(1f, h)
        // 胶囊底（信息面板展开时胶囊只占顶部，面板在下方不透字）
        canvas.drawRoundRect(RectF(0f, 0f, w, capsuleH), capsuleH / 2, capsuleH / 2, bgPaint)
        if (infoLines.isNotEmpty() && h > capsuleH) {
            canvas.drawRoundRect(RectF(0f, capsuleH + 4 * density, w, h), 12 * density, 12 * density, bgPaint)
            subPaint.textSize = 11 * density
            infoLines.forEachIndexed { i, line ->
                canvas.drawText(ellipsize(line, subPaint, w - 20 * density), 10 * density, capsuleH + (22 + i * 18) * density, subPaint)
            }
        }
        foxBitmap?.let { bitmap ->
            val inset = capsuleH * 0.03f
            // 贴边与展开都完整绘制小狐狸，不负偏移、不半隐藏。
            val foxRect = RectF(inset, inset, capsuleH - inset, capsuleH - inset)
            canvas.drawBitmap(bitmap, null, foxRect, foxPaint)
        }
        if (showStatusDot) {
            dotPaint.color = when (c.kind) {
                FloatingStatusKind.THINKING, FloatingStatusKind.DONE -> Color.rgb(74, 222, 128)
                FloatingStatusKind.TOOL -> Color.rgb(96, 165, 250)
                FloatingStatusKind.APPROVAL -> Color.rgb(250, 204, 21)
                FloatingStatusKind.COMPACTING -> Color.rgb(192, 132, 252)
                FloatingStatusKind.ERROR -> Color.rgb(248, 113, 113)
            }
            canvas.drawCircle(capsuleH * 0.82f, capsuleH * 0.22f, capsuleH * 0.09f, dotPaint)
        }
        if (!collapsed && showText) {
            val textX = capsuleH + 4 * density
            titlePaint.textSize = 13 * density
            subPaint.textSize = 11 * density
            val maxTextW = w - textX - 10 * density
            val status = if (c.runningCount > 1) {
                context.getString(R.string.floating_window_running_count, c.runningCount)
            } else c.statusLabel
            val cacheKey = "$status|${c.sessionTitle}|${maxTextW.toInt()}|${density}"
            val (statusText, titleText) = if (cacheKey == ellipsizeCacheKey) {
                ellipsizeCacheValue!!
            } else {
                (ellipsize(status, titlePaint, maxTextW) to
                    ellipsize(c.sessionTitle, subPaint, maxTextW)).also {
                    ellipsizeCacheKey = cacheKey
                    ellipsizeCacheValue = it
                }
            }
            canvas.drawText(statusText, textX, capsuleH * 0.44f, titlePaint)
            canvas.drawText(titleText, textX, capsuleH * 0.72f, subPaint)
        }
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0) return ""
        if (paint.measureText(text) <= maxWidth) return text
        // 只在字素簇边界截断：按 Char 二分会把 emoji 代理对/ZWJ 序列切坏。
        val boundaries = mutableListOf<Int>()
        val iterator = java.text.BreakIterator.getCharacterInstance()
        iterator.setText(text)
        var boundary = iterator.first()
        while (boundary != java.text.BreakIterator.DONE) {
            boundaries += boundary
            boundary = iterator.next()
        }
        var low = 0
        var high = boundaries.size - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (paint.measureText(text.substring(0, boundaries[mid]) + "…") <= maxWidth) low = mid
            else high = mid - 1
        }
        return text.substring(0, boundaries[low]) + "…"
    }
}
