package com.hulicode

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全屏崩溃错误页：全局未捕获异常处理器捕获崩溃后拉起本页面，
 * 独立 :crash 子进程运行，展示崩溃详情并支持一键复制反馈。
 *
 * 轻量化（防崩溃页二次崩）：纯原生 View 程序化布局，不走 Compose /
 * Material3 / AIEditorTheme / 图标库 / 玻璃顶栏——主进程刚崩（常见
 * OOM/类加载失败）时再拉起整套 UI 运行时，崩溃页本身很容易二次崩、
 * 陷入崩溃循环。堆栈展示截断、报告点击复制时才组装，避免大字符串
 * 布局与重复拷贝；所有入口（建 UI、复制、重启）都兜底，失败也只
 * 退出本页、不再抛给系统。
 */
class CrashActivity : Activity() {

    private var threadName: String = "unknown"
    private var stack: String = ""
    private var screen: String? = null
    private var mode: String? = null
    private var memory: String? = null
    private var blockedMessage: String? = null
    private var logDir: String = "filesDir/logs/"
    private var appVersion: String = "unknown"
    private var device: String = ""
    private var time: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 禁止截屏录屏默认开启：直接读同步镜像 SharedPreferences，
        // 不引用 ScreenCaptureSettingsRepository——那会把 DataStore/
        // Hilt 仓储类链加载进崩溃进程。键名须与该仓储的
        // SYNC_PREFS/SYNC_KEY 保持一致（screen_capture_prefs_sync /
        // screen_capture_blocked，默认 true）。
        runCatching {
            val blocked = getSharedPreferences(
                "screen_capture_prefs_sync", Context.MODE_PRIVATE
            ).getBoolean("screen_capture_blocked", true)
            if (blocked) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        runCatching { readExtras() }
        try {
            setContentView(buildContentView())
        } catch (e: Throwable) {
            // 建 UI 失败也不能二次崩：退到最简文本页，至少能看/能退。
            runCatching { setContentView(buildFallbackView()) }
                .onFailure { exitApp() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        exitApp()
    }

    private fun readExtras() {
        threadName = intent?.getStringExtra(EXTRA_THREAD_NAME) ?: "unknown"
        // 堆栈上游已截断到 50k 字符；此处再封顶防御异常来源的超大 extra。
        stack = (intent?.getStringExtra(EXTRA_STACK) ?: "").take(MAX_STACK_CHARS)
        screen = intent?.getStringExtra(EXTRA_SCREEN)
        mode = intent?.getStringExtra(EXTRA_WORKSPACE_MODE)
        memory = intent?.getStringExtra(EXTRA_MEMORY)
        blockedMessage = intent?.getStringExtra(EXTRA_BLOCKED_MESSAGE)
        logDir = resolveLogDir()
        appVersion = resolveAppVersion()
        device = "${Build.MANUFACTURER} ${Build.MODEL}, " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
    }

    // ---------- UI（纯原生 View，无 Compose/主题/图标依赖） ----------

    private val night: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun textView(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        monospace: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (monospace) typeface = Typeface.MONOSPACE
        includeFontPadding = true
    }

    private fun cardBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14).toFloat()
    }

    private fun buildContentView(): LinearLayout {
        val bg = if (night) Color.rgb(0x12, 0x12, 0x12) else Color.WHITE
        val fg = if (night) Color.rgb(0xE6, 0xE6, 0xE6) else Color.rgb(0x1A, 0x1A, 0x1A)
        val secondary = if (night) Color.rgb(0xA8, 0xA8, 0xA8) else Color.rgb(0x5F, 0x5F, 0x5F)
        val card = if (night) Color.rgb(0x1E, 0x1E, 0x1E) else Color.rgb(0xF5, 0xF5, 0xF5)
        val banner = if (night) Color.rgb(0x3A, 0x22, 0x22) else Color.rgb(0xFD, 0xE8, 0xE8)
        val pad = dp(16)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, dp(24))
        }

        // 顶部提示条
        val bannerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(banner)
            setPadding(pad, dp(12), pad, dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        bannerBox.addView(
            textView(
                getString(
                    if (blockedMessage != null) R.string.crash_blocked_title
                    else R.string.crash_banner_title
                ), 15f, fg, bold = true
            )
        )
        bannerBox.addView(
            textView(
                if (blockedMessage != null) {
                    getString(R.string.crash_blocked_message) + "\n" + blockedMessage
                } else {
                    getString(R.string.crash_message)
                }, 13f, secondary
            ).apply { setPadding(0, dp(6), 0, 0) }
        )
        content.addView(bannerBox)

        // 环境与运行状态
        content.addView(
            textView(getString(R.string.crash_section_environment), 13f, secondary)
                .apply { setPadding(dp(4), 0, 0, dp(8)) }
        )
        val envBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(card)
            setPadding(pad, dp(6), pad, dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        fun envRow(labelRes: Int, value: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(8))
            }
            row.addView(
                textView(getString(labelRes), 14f, secondary).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            )
            row.addView(
                textView(value, 14f, fg).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
            )
            envBox.addView(row)
        }
        envRow(R.string.crash_field_workspace_mode, modeName(mode))
        envRow(R.string.crash_field_screen, screenName(screen))
        envRow(R.string.crash_field_thread, threadName)
        memory?.let { envRow(R.string.crash_field_memory, it) }
        envRow(R.string.crash_field_version, appVersion)
        envRow(R.string.crash_field_device, device)
        envRow(R.string.crash_field_time, time)
        content.addView(envBox)

        // 异常调用栈：展示截断防大文本布局卡死/OOM，复制仍是全文。
        content.addView(
            textView(getString(R.string.crash_section_stack), 13f, secondary)
                .apply { setPadding(dp(4), 0, 0, dp(8)) }
        )
        val shownStack = if (stack.length > MAX_SHOWN_STACK_CHARS) {
            stack.take(MAX_SHOWN_STACK_CHARS) + "\n...[truncated]"
        } else {
            stack
        }
        content.addView(
            textView(shownStack, 11.5f, fg, monospace = true).apply {
                background = cardBackground(card)
                setPadding(pad, dp(12), pad, dp(12))
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
        )
        content.addView(
            textView(getString(R.string.crash_log_hint, logDir), 11.5f, secondary)
                .apply { setPadding(dp(4), 0, dp(4), 0) }
        )

        val scroll = ScrollView(this).apply {
            addView(content)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        // 底部操作：复制 / 重启（数据库阻断时只给退出，重启只会再撞阻断）
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, dp(8), pad, dp(16))
        }
        bottom.addView(
            Button(this).apply {
                text = getString(R.string.crash_copy)
                setOnClickListener { copyReport() }
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = dp(12) }
            }
        )
        bottom.addView(
            Button(this).apply {
                text = getString(
                    if (blockedMessage != null) R.string.crash_exit else R.string.crash_restart
                )
                setOnClickListener { if (blockedMessage != null) exitApp() else restartApp() }
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
        )

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(
                textView(getString(R.string.crash_title), 17f, fg, bold = true)
                    .apply { setPadding(pad, dp(16), pad, dp(8)) }
            )
            addView(scroll)
            addView(bottom)
        }
    }

    /** 最简兜底页：只剩标题、堆栈开头与退出，任何一步失败都不再抛。 */
    private fun buildFallbackView(): TextView = TextView(this).apply {
        text = runCatching {
            getString(R.string.crash_title) + "\n\n" + stack.take(2_000)
        }.getOrDefault("Crash")
        textSize = 13f
        setPadding(dp(16), dp(16), dp(16), dp(16))
        setTextIsSelectable(true)
        setOnClickListener { exitApp() }
    }

    // ---------- 操作（全部兜底，失败不二次崩） ----------

    private fun copyReport() {
        // 报告点击时才组装，不在 onCreate 预先复制一份大堆栈常驻内存。
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return
            cm.setPrimaryClip(ClipData.newPlainText("crash", buildReport()))
        }.onSuccess {
            runCatching {
                Toast.makeText(this, R.string.crash_copied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun restartApp() {
        // 用户主动点击重启：清除崩溃标记与计数，允许主进程尝试冷启动。
        // AIEditorApp 类在 :crash 进程已作为 Application 加载，引用无额外代价。
        runCatching { AIEditorApp.resetCrashState(applicationContext) }
        val launched = runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            )
        }.isSuccess
        if (launched) finish() else exitApp()
    }

    private fun exitApp() {
        runCatching { finish() }
        Process.killProcess(Process.myPid())
    }

    // ---------- 报告与字段解析 ----------

    private fun resolveAppVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).let { info ->
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName ?: "unknown"} ($code)"
        }
    }.getOrDefault("unknown")

    /** 组装可复制的崩溃报告：页面、模式、版本、设备、时间、线程、内存、堆栈、日志位置。 */
    private fun buildReport(): String = buildString {
        appendLine(getString(R.string.crash_report_title))
        appendLine(getString(R.string.crash_report_screen, screenName(screen)))
        appendLine(getString(R.string.crash_report_mode, modeName(mode)))
        appendLine(getString(R.string.crash_report_time, time))
        appendLine(getString(R.string.crash_report_version, appVersion))
        appendLine(getString(R.string.crash_report_device, device))
        appendLine(getString(R.string.crash_report_thread, threadName))
        if (memory != null) appendLine(getString(R.string.crash_report_memory, memory))
        appendLine()
        appendLine(stack)
        appendLine()
        appendLine(getString(R.string.crash_report_log, logDir))
    }

    private fun modeName(mode: String?): String = when (mode) {
        "LOCAL_PROOT" -> getString(R.string.crash_mode_local)
        "REMOTE_SSH" -> getString(R.string.crash_mode_remote)
        null -> getString(R.string.crash_mode_unknown)
        else -> mode
    }

    private fun screenName(route: String?): String = when (route) {
        "chat" -> getString(R.string.crash_screen_chat)
        "settings" -> getString(R.string.crash_screen_settings)
        "terminal" -> getString(R.string.crash_screen_terminal)
        "git" -> getString(R.string.crash_screen_git)
        null -> getString(R.string.crash_screen_unknown)
        else -> route
    }

    private fun resolveLogDir(): String =
        runCatching { getExternalFilesDir(null)?.absolutePath }.getOrDefault(null)
            ?.let { "$it/logs/" } ?: "filesDir/logs/"

    companion object {
        const val EXTRA_THREAD_NAME = "thread_name"
        const val EXTRA_STACK = "stack"
        const val EXTRA_SCREEN = "screen"
        const val EXTRA_WORKSPACE_MODE = "workspace_mode"
        const val EXTRA_MEMORY = "memory"
        const val EXTRA_BLOCKED_MESSAGE = "blocked_message"

        /** 与 AIEditorApp.MAX_CRASH_STACK_CHARS 同口径的防御封顶。 */
        private const val MAX_STACK_CHARS = 50_000

        /** 页面展示封顶（复制仍全文）：大文本单 TextView 布局是二次崩主因之一。 */
        private const val MAX_SHOWN_STACK_CHARS = 12_000
    }
}
