package com.hulicode.feature.agent.presentation.notification

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
 * 点击跳回对应会话。橙色狐狸脸（矢量绘制）+ 状态点 + 状态文案，可拖动并记住位置。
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
            removeView()
            return
        }
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        val density = context.resources.displayMetrics.density
        val sizePx = (s.sizeDp * density).toInt()
        val widthPx = sizePx + (132 * density).toInt()
        val heightPx = sizePx
        val existing = view
        if (existing == null) {
            val fox = FoxFloatingView(context).apply {
                alpha = s.opacityPercent / 100f
                setContent(c, sizePx)
                onTap = { openSession(c.sessionId) }
                onDragEnd = { x, y -> scope.launch { preferences.saveFloatingWindowPosition(x, y) } }
            }
            val metrics = context.resources.displayMetrics
            val margin = (12 * density).toInt()
            val defaultX = metrics.widthPixels - widthPx - margin
            val defaultY = (metrics.heightPixels * 0.35f).toInt()
            val (x, y) = clampFloatingPosition(
                x = if (s.positionX >= 0) s.positionX else defaultX,
                y = if (s.positionY >= 0) s.positionY else defaultY,
                viewWidth = widthPx, viewHeight = heightPx,
                screenWidth = metrics.widthPixels, screenHeight = metrics.heightPixels,
                margin = margin
            )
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
            runCatching { wm.addView(fox, lp) }
                .onFailure { FileLogger.w(TAG, "悬浮窗添加失败", it) }
            view = fox
            params = lp
            fox.attachDrag(wm, lp)
        } else {
            existing.alpha = s.opacityPercent / 100f
            existing.setContent(c, sizePx)
            existing.onTap = { openSession(c.sessionId) }
            params?.let { lp ->
                if (lp.width != widthPx || lp.height != heightPx) {
                    lp.width = widthPx
                    lp.height = heightPx
                    runCatching { wm.updateViewLayout(existing, lp) }
                }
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
 * 小狐狸悬浮窗视图：深色胶囊底 + 橙色狐狸脸（耳朵/脸颊/眼睛/鼻子矢量绘制）
 * + 状态点（思考绿、工具蓝、审批黄、压缩紫、完成绿、异常红）+ 状态文案。
 */
internal class FoxFloatingView(context: Context) : View(context) {
    var onTap: (() -> Unit)? = null
    var onDragEnd: ((Int, Int) -> Unit)? = null

    private var content: AgentFloatingWindowManager.FloatingContent? = null
    private var iconSizePx: Int = 0

    fun setContent(c: AgentFloatingWindowManager.FloatingContent, iconSizePx: Int) {
        content = c
        this.iconSizePx = iconSizePx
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
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(this, lp) }
                    }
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
        drawFox(canvas, h)
        // 状态点
        val dotColor = when (c.kind) {
            FloatingStatusKind.THINKING, FloatingStatusKind.DONE -> Color.rgb(74, 222, 128)
            FloatingStatusKind.TOOL -> Color.rgb(96, 165, 250)
            FloatingStatusKind.APPROVAL -> Color.rgb(250, 204, 21)
            FloatingStatusKind.COMPACTING -> Color.rgb(192, 132, 252)
            FloatingStatusKind.ERROR -> Color.rgb(248, 113, 113)
        }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dotColor }
        canvas.drawCircle(h * 0.82f, h * 0.22f, h * 0.09f, dot)
        // 状态文案（两行：状态 + 会话名）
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

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    /** 橙色狐狸脸：两只尖耳、脸、白色脸颊与下巴、眼睛、鼻子。 */
    private fun drawFox(canvas: Canvas, size: Float) {
        val cx = size / 2
        val orange = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(249, 115, 22) }
        val darkOrange = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(194, 65, 12) }
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(31, 24, 20) }
        // 耳朵
        val earL = Path().apply {
            moveTo(cx - size * 0.34f, size * 0.38f)
            lineTo(cx - size * 0.30f, size * 0.08f)
            lineTo(cx - size * 0.08f, size * 0.26f)
            close()
        }
        val earR = Path().apply {
            moveTo(cx + size * 0.34f, size * 0.38f)
            lineTo(cx + size * 0.30f, size * 0.08f)
            lineTo(cx + size * 0.08f, size * 0.26f)
            close()
        }
        canvas.drawPath(earL, orange)
        canvas.drawPath(earR, orange)
        val innerL = Path().apply {
            moveTo(cx - size * 0.27f, size * 0.33f)
            lineTo(cx - size * 0.25f, size * 0.17f)
            lineTo(cx - size * 0.13f, size * 0.27f)
            close()
        }
        val innerR = Path().apply {
            moveTo(cx + size * 0.27f, size * 0.33f)
            lineTo(cx + size * 0.25f, size * 0.17f)
            lineTo(cx + size * 0.13f, size * 0.27f)
            close()
        }
        canvas.drawPath(innerL, darkOrange)
        canvas.drawPath(innerR, darkOrange)
        // 脸
        canvas.drawOval(
            RectF(cx - size * 0.36f, size * 0.22f, cx + size * 0.36f, size * 0.92f), orange
        )
        // 白色脸颊/下巴
        val cheek = Path().apply {
            moveTo(cx - size * 0.34f, size * 0.52f)
            quadTo(cx - size * 0.10f, size * 0.62f, cx, size * 0.90f)
            quadTo(cx + size * 0.10f, size * 0.62f, cx + size * 0.34f, size * 0.52f)
            quadTo(cx + size * 0.30f, size * 0.86f, cx, size * 0.92f)
            quadTo(cx - size * 0.30f, size * 0.86f, cx - size * 0.34f, size * 0.52f)
            close()
        }
        canvas.drawPath(cheek, white)
        // 眼睛
        canvas.drawCircle(cx - size * 0.16f, size * 0.50f, size * 0.045f, black)
        canvas.drawCircle(cx + size * 0.16f, size * 0.50f, size * 0.045f, black)
        // 鼻子
        val nose = Path().apply {
            moveTo(cx - size * 0.07f, size * 0.70f)
            lineTo(cx + size * 0.07f, size * 0.70f)
            lineTo(cx, size * 0.79f)
            close()
        }
        canvas.drawPath(nose, black)
    }
}
