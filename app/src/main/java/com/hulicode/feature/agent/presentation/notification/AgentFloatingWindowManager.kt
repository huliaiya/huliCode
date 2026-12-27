package com.hulicode.feature.agent.presentation.notification

import android.content.Context
import android.content.Intent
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
 */
@Singleton
class AgentFloatingWindowManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val preferences: AgentNotificationPreferences
) {
    data class FloatingContent(
        val sessionId: String?,
        val sessionTitle: String,
        val statusLabel: String,
        val kind: FloatingStatusKind,
        val runningCount: Int = 1
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val content = MutableStateFlow<FloatingContent?>(null)
    private val foreground = MutableStateFlow(true)
    private var settings = FloatingWindowSettings()
    private var view: FoxFloatingView? = null
    private var params: WindowManager.LayoutParams? = null
    private var transientJob: Job? = null
    private var collapseJob: Job? = null
    private var collapsed = false
    private var dockRight = true
    private var expandedX = -1
    private var expandedY = -1

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { foreground.value = true }
            override fun onStop(owner: LifecycleOwner) { foreground.value = false }
        })
        scope.launch {
            combine(preferences.floatingWindowSettings, content, foreground) { s, c, fg ->
                Triple(s, c, fg)
            }.collect { (s, c, fg) ->
                settings = s
                render(s, c, fg)
            }
        }
    }

    /** 推入运行中会话（取第一个展示，多会话显示数量角标）；空列表撤销。 */
    fun update(running: List<AgentLiveNotificationManager.RunningSession>) {
        // 完成/异常短暂提示期间运行列表变空，不要把提示立刻冲掉。
        if (running.isEmpty() && content.value?.kind in
            setOf(FloatingStatusKind.DONE, FloatingStatusKind.ERROR)
        ) return
        transientJob?.cancel()
        content.value = running.firstOrNull()?.let {
            FloatingContent(it.sessionId, it.title, it.statusLabel, it.kind, running.size)
        }
    }

    /** 完成/异常短暂提示（几秒后自动收起），点击同样跳回会话。 */
    fun showTransient(sessionId: String?, sessionTitle: String, statusLabel: String, kind: FloatingStatusKind) {
        content.value = FloatingContent(sessionId, sessionTitle, statusLabel, kind)
        transientJob?.cancel()
        transientJob = scope.launch {
            delay(4000)
            content.value = null
        }
    }

    private fun render(s: FloatingWindowSettings, c: FloatingContent?, inForeground: Boolean) {
        val show = shouldShowFloatingWindow(
            settings = s,
            hasContent = c != null,
            canDrawOverlays = Settings.canDrawOverlays(context),
            inForeground = inForeground
        )
        if (!show || c == null) {
            collapseJob?.cancel()
            collapsed = false
            removeView()
            return
        }
        if (!s.edgeDockEnabled) {
            collapseJob?.cancel()
            collapsed = false
        }
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        val metrics = context.resources.displayMetrics
        val density = metrics.density
        val sizePx = (s.sizeDp * density).toInt()
        val expandedWidthPx = (floatingWindowExpandedWidthDp(s) * density).toInt()
        val widthPx = if (collapsed) {
            (floatingWindowDockedWidthDp(s) * density).toInt()
        } else expandedWidthPx
        val heightPx = sizePx
        val margin = (12 * density).toInt()
        if (expandedX < 0) {
            expandedX = if (s.positionX >= 0) s.positionX else metrics.widthPixels - expandedWidthPx - margin
            expandedY = if (s.positionY >= 0) s.positionY else (metrics.heightPixels * 0.35f).toInt()
            dockRight = expandedX + expandedWidthPx / 2 >= metrics.widthPixels / 2
        }
        val (clampedX, clampedY) = clampFloatingPosition(
            x = expandedX, y = expandedY,
            viewWidth = expandedWidthPx, viewHeight = heightPx,
            screenWidth = metrics.widthPixels, screenHeight = metrics.heightPixels,
            margin = margin
        )
        expandedX = clampedX
        expandedY = clampedY
        val x = if (collapsed) {
            // 贴边整窗完整在屏内，完整显示小狐狸，不负偏移裁切。
            floatingWindowDockedX(dockRight, widthPx, metrics.widthPixels)
        } else expandedX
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
            }
            configureView(fox, s, c, sizePx, lp)
            runCatching { wm.addView(fox, lp) }
                .onFailure { FileLogger.w(TAG, "悬浮窗添加失败", it) }
            view = fox
            params = lp
            fox.attachDrag(wm, lp)
            scheduleCollapse(s)
        } else {
            params?.let { lp ->
                configureView(existing, s, c, sizePx, lp)
                if (lp.width != widthPx || lp.height != heightPx || lp.x != x || lp.y != y) {
                    lp.width = widthPx
                    lp.height = heightPx
                    lp.x = x
                    lp.y = y
                    runCatching { wm.updateViewLayout(existing, lp) }
                }
            }
            if (s.edgeDockEnabled && !collapsed && collapseJob?.isActive != true) {
                scheduleCollapse(s)
            }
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
        fox.setContent(c, sizePx, s.showText, s.showStatusDot, collapsed, dockRight)
        fox.onTap = {
            if (collapsed) {
                collapsed = false
                render(settings, content.value, foreground.value)
                scheduleCollapse(settings)
            } else {
                openSession(c.sessionId)
            }
        }
        fox.onDragStart = {
            collapseJob?.cancel()
            if (collapsed) {
                collapsed = false
                // 先按展开尺寸重排，拖动坐标以展开位置为基准。
                val density = context.resources.displayMetrics.density
                lp.width = (floatingWindowExpandedWidthDp(s) * density).toInt()
                lp.x = expandedX
                lp.y = expandedY
                fox.setContent(c, sizePx, s.showText, s.showStatusDot, false, dockRight)
                context.getSystemService(WindowManager::class.java)?.let { wm ->
                    runCatching { wm.updateViewLayout(fox, lp) }
                }
            }
        }
        fox.onDragEnd = { x, y ->
            expandedX = x
            expandedY = y
            scope.launch { preferences.saveFloatingWindowPosition(x, y) }
            if (s.edgeDockEnabled) {
                val metrics = context.resources.displayMetrics
                val side = floatingWindowDockSide(
                    x = x,
                    viewWidth = lp.width,
                    screenWidth = metrics.widthPixels,
                    edgeThresholdPx = (48 * metrics.density).toInt()
                )
                if (side != null) {
                    // 一直拖到屏幕边缘松手就立即自动贴边（完整小狐狸），不等定时收起。
                    dockRight = side
                    expandedX = if (side) {
                        metrics.widthPixels - lp.width - (12 * metrics.density).toInt()
                    } else {
                        (12 * metrics.density).toInt()
                    }
                    scope.launch { preferences.saveFloatingWindowPosition(expandedX, expandedY) }
                    collapseJob?.cancel()
                    collapsed = true
                    render(settings, content.value, foreground.value)
                }
            }
        }
    }

    /** 贴边模式下展开几秒后自动收成完整小狐狸贴在最近一侧边缘。 */
    private fun scheduleCollapse(s: FloatingWindowSettings) {
        collapseJob?.cancel()
        if (!s.edgeDockEnabled || collapsed) return
        collapseJob = scope.launch {
            delay(3000)
            if (settings.edgeDockEnabled && content.value != null) {
                val metrics = context.resources.displayMetrics
                val expandedWidthPx =
                    (floatingWindowExpandedWidthDp(settings) * metrics.density).toInt()
                dockRight = expandedX + expandedWidthPx / 2 >= metrics.widthPixels / 2
                expandedX = if (dockRight) {
                    metrics.widthPixels - expandedWidthPx - (12 * metrics.density).toInt()
                } else {
                    (12 * metrics.density).toInt()
                }
                scope.launch { preferences.saveFloatingWindowPosition(expandedX, expandedY) }
                collapsed = true
                render(settings, content.value, foreground.value)
            }
        }
    }

    private fun removeView() {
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

    private companion object { const val TAG = "FloatingWindow" }
}

/**
 * 小狐狸悬浮窗视图：深色胶囊底 + Q 版矩阵小狐狸图标（透明背景位图资源）
 * + 状态点（思考绿、工具蓝、审批黄、压缩紫、完成绿、异常红）+ 状态文案。
 */
internal class FoxFloatingView(context: Context) : View(context) {
    var onTap: (() -> Unit)? = null
    var onDragStart: (() -> Unit)? = null
    var onDragEnd: ((Int, Int) -> Unit)? = null

    private var content: AgentFloatingWindowManager.FloatingContent? = null
    private var iconSizePx: Int = 0
    private var showText: Boolean = true
    private var showStatusDot: Boolean = true
    private var collapsed: Boolean = false
    private var dockRight: Boolean = true
    private val foxBitmap by lazy { FoxIconBitmap.load(context) }
    private val foxPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun setContent(
        c: AgentFloatingWindowManager.FloatingContent,
        iconSizePx: Int,
        showText: Boolean = true,
        showStatusDot: Boolean = true,
        collapsed: Boolean = false,
        dockRight: Boolean = true
    ) {
        content = c
        this.iconSizePx = iconSizePx
        this.showText = showText
        this.showStatusDot = showStatusDot
        this.collapsed = collapsed
        this.dockRight = dockRight
        contentDescription = c.statusLabel
        invalidate()
    }

    fun attachDrag(wm: WindowManager, lp: WindowManager.LayoutParams) {
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = lp.x; startY = lp.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX; val dy = event.rawY - downY
                    if (!moved && (abs(dx) > 8 || abs(dy) > 8)) {
                        moved = true
                        onDragStart?.invoke()
                        startX = lp.x
                        startY = lp.y
                        downX = event.rawX
                        downY = event.rawY
                    } else if (moved) {
                        // 拖动全程钳制在屏内：一直往边缘拖只会贴到边缘，
                        // 窗口不越界、小狐狸不被屏幕裁掉；松手后按边缘吸附贴边。
                        val metrics = resources.displayMetrics
                        val (clampedX, clampedY) = clampFloatingPosition(
                            x = startX + dx.toInt(), y = startY + dy.toInt(),
                            viewWidth = lp.width, viewHeight = lp.height,
                            screenWidth = metrics.widthPixels,
                            screenHeight = metrics.heightPixels,
                            margin = 0
                        )
                        lp.x = clampedX
                        lp.y = clampedY
                        runCatching { wm.updateViewLayout(this, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (moved) onDragEnd?.invoke(lp.x, lp.y)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) onDragEnd?.invoke(lp.x, lp.y) else onTap?.invoke()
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
        // 胶囊底
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 24, 24, 28) }
        canvas.drawRoundRect(RectF(0f, 0f, w, h), h / 2, h / 2, bg)
        foxBitmap?.let { bitmap ->
            val inset = h * 0.03f
            // 贴边与展开都完整绘制小狐狸，不负偏移、不半隐藏。
            val foxRect = RectF(inset, inset, h - inset, h - inset)
            canvas.drawBitmap(bitmap, null, foxRect, foxPaint)
        }
        if (showStatusDot) {
            val dotColor = when (c.kind) {
                FloatingStatusKind.THINKING, FloatingStatusKind.DONE -> Color.rgb(74, 222, 128)
                FloatingStatusKind.TOOL -> Color.rgb(96, 165, 250)
                FloatingStatusKind.APPROVAL -> Color.rgb(250, 204, 21)
                FloatingStatusKind.COMPACTING -> Color.rgb(192, 132, 252)
                FloatingStatusKind.ERROR -> Color.rgb(248, 113, 113)
            }
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dotColor }
            canvas.drawCircle(h * 0.82f, h * 0.22f, h * 0.09f, dot)
        }
        if (!collapsed && showText) {
            val textX = h + 4 * density
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 13 * density
                isFakeBoldText = true
            }
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(200, 255, 255, 255)
                textSize = 11 * density
            }
            val maxTextW = w - textX - 10 * density
            val status = if (c.runningCount > 1) {
                context.getString(R.string.floating_window_running_count, c.runningCount)
            } else c.statusLabel
            canvas.drawText(ellipsize(status, titlePaint, maxTextW), textX, h * 0.44f, titlePaint)
            canvas.drawText(ellipsize(c.sessionTitle, subPaint, maxTextW), textX, h * 0.72f, subPaint)
        }
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }
}
