package com.hulicode

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.hulicode.core.theme.AIEditorTheme
import com.hulicode.core.theme.AppThemePreset
import com.hulicode.core.theme.CUSTOM_THEME_PRESET_ID
import com.hulicode.core.theme.CustomThemeColors
import com.hulicode.core.theme.customThemePreset
import com.hulicode.core.theme.ThemeIconSet
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.core.ui.LocalGlassBackdrop
import com.hulicode.core.ui.TouchLockOverlay
import com.hulicode.core.ui.resolveTouchLockTargetBrightness
import com.hulicode.feature.agent.presentation.notification.NotificationSessionIntent
import com.hulicode.feature.agent.presentation.notification.VisibleSessionTracker
import com.hulicode.feature.agreement.presentation.AgreementGate
import com.hulicode.feature.editor.presentation.EditorEditSessionRegistry
import com.hulicode.feature.plugin.presentation.PluginWebViewCache
import com.hulicode.feature.plugin.presentation.PluginOverlayController
import com.hulicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.hulicode.feature.settings.data.repository.AppearanceConfiguration
import com.hulicode.feature.settings.data.repository.ScreenCaptureSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.hulicode.feature.settings.data.repository.FontSettingsRepository
import com.hulicode.feature.settings.data.repository.ThemePackRepository
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.FontSettings
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import java.io.File
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.settings.presentation.component.decodeBackgroundBitmap
import com.hulicode.feature.settings.presentation.component.isAnimatedBackground
import com.hulicode.feature.settings.presentation.component.isVideoBackground
import com.hulicode.feature.starprompt.domain.StarPromptCoordinator
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.hulicode.R
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    /** 用于冷启动时在前台恢复常驻保活通知（App.onCreate 的启动可能被后台 FGS 限制挡掉）。 */
    @Inject
    lateinit var keepaliveSettings: KeepaliveSettingsRepository

    @Inject
    lateinit var themePacks: ThemePackRepository

    @Inject
    lateinit var fontSettingsRepository: FontSettingsRepository

    /** 屏幕常亮开关：只在 App 前台约束屏幕，切后台由系统自动失效。 */
    @Inject
    lateinit var screenOnSettings: ScreenOnSettingsRepository

    /** 禁止截屏录屏开关：默认开启，手动关闭才允许截屏 / 录屏。 */
    @Inject
    lateinit var screenCaptureSettings: ScreenCaptureSettingsRepository

    /** 语言偏好：attachBaseContext 时同步读取以应用 locale，变化时 recreate。 */
    @Inject
    lateinit var languageSettings: com.hulicode.feature.settings.data.repository.LanguageSettingsRepository

    /** App 回到前台时，远程模式下若 SSH 断了触发重连。 */
    @Inject
    lateinit var remoteSshConnection: com.hulicode.feature.execution.domain.RemoteSshConnection

    @Inject
    lateinit var executionModeHolder: com.hulicode.feature.execution.domain.ExecutionModeHolder

    /** 三端（UI/AI Bash/交互终端）git 缺凭据统一弹窗桥：在 AIEditorApp 启动后监听 helper 的文件 IPC 请求。 */
    @Inject
    lateinit var credentialRequestBridge: com.hulicode.feature.credentials.data.CredentialRequestBridge

    @javax.inject.Inject
    lateinit var genericCredentialRequestManager: com.hulicode.feature.credentials.data.GenericCredentialRequestManager

    /** 首次启动引导的进度持久化。 */
    @Inject
    lateinit var onboardingRepository: com.hulicode.feature.onboarding.data.OnboardingRepository

    @Inject
    lateinit var agreementRepository: com.hulicode.feature.agreement.data.AgreementRepository

    @Inject
    lateinit var starPromptCoordinator: StarPromptCoordinator

    @Inject
    lateinit var browserManager: com.hulicode.feature.agent.domain.tool.browser.BrowserManager

    /** 编辑器插件动作的文本修改路由：按发起动作的编辑器会话回写。 */
    @Inject
    lateinit var editorEditSessions: EditorEditSessionRegistry

    @Inject
    lateinit var visibleSessionTracker: VisibleSessionTracker

    private var lastStoppedElapsedMs: Long = 0L
    private val touchLockActiveFlow = MutableStateFlow(false)

    /**
     * 内存压力下暂停动态壁纸并释放壁纸 bitmap：onTrimMemory
     * （RUNNING_LOW 及以上）置 true，回到前台 onResume 清除续播/
     * 重新解码。此前 onTrimMemory 只打日志，视频/动图壁纸在前台
     * 内存告急时仍全速播放、全屏 bitmap 常驻，是 OOM 的直接推手；
     * AIEditorApp.onTrimMemory 已清 WebView/缩略图/LaTeX 等缓存，
     * 唯独壁纸这一份在 Activity 手里没人管。
     */
    private val wallpaperTrimPausedFlow = MutableStateFlow(false)
    private var savedScreenBrightness: Float? = null
    private var currentDarkTheme: Boolean = false

    private companion object {
        const val KEY_TOUCH_LOCK_ACTIVE = "touch_lock_active"
        const val KEY_SAVED_BRIGHTNESS = "touch_lock_saved_brightness"
        const val KEY_PROCESS_INSTANCE_ID = "process_instance_id"
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        visibleSessionTracker.requestOpen(intent.getStringExtra(NotificationSessionIntent.EXTRA_SESSION_ID))
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        // 在 Activity 创建前同步应用用户选择的语言，确保冷启动也生效。
        // Hilt 尚未注入，直接从 SharedPreferences 同步读取。
        val tag = newBase.getSharedPreferences("language_prefs_sync", android.content.Context.MODE_PRIVATE)
            .getString("language_tag", null)
        val context = if (tag.isNullOrBlank()) {
            newBase
        } else {
            val config = android.content.res.Configuration(newBase.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(tag))
            newBase.createConfigurationContext(config)
        }
        super.attachBaseContext(context)
    }

    @Suppress("DEPRECATION") // 全局更新 application resources locale，createConfigurationContext 无法替代
    override fun onCreate(savedInstanceState: Bundle?) {
        com.hulicode.core.util.FileLogger.i(
            "MainActivity",
            "onCreate: restored=${savedInstanceState != null}, mem=${AIEditorApp.collectMemorySummary(this)}"
        )
        // 从冷启动闪屏主题恢复为应用主主题
        setTheme(R.style.Theme_HuliCode)
        // 绘制到系统状态栏/导航栏之下，让应用背景与系统栏融为一体（消除割裂的色块）。
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // 后台崩溃的待展示报告：用户主动打开应用时才展示错误页，不在后台跳回。
        AIEditorApp.takePendingCrashIntent(this)?.let { crashIntent ->
            startActivity(crashIntent)
            finish()
            return
        }
        visibleSessionTracker.requestOpen(intent?.getStringExtra(NotificationSessionIntent.EXTRA_SESSION_ID))

        touchLockActiveFlow.value = savedInstanceState?.getBoolean(KEY_TOUCH_LOCK_ACTIVE) ?: false
        if (savedInstanceState?.containsKey(KEY_SAVED_BRIGHTNESS) == true) {
            savedScreenBrightness = savedInstanceState.getFloat(KEY_SAVED_BRIGHTNESS)
        }

        // 挂载离屏 WebView 隐藏宿主，确保后台/离屏状态下 WebView 也能触发 onAttachedToWindow 完成首帧真实光栅化渲染
        val hiddenHost = android.widget.FrameLayout(this).apply {
            layoutParams = android.view.ViewGroup.LayoutParams(1, 1)
            alpha = 0.001f
            translationX = -10000f
        }
        findViewById<android.view.ViewGroup>(android.R.id.content)?.addView(hiddenHost)
        browserManager.attachHiddenHost(hiddenHost)
        // 监听语言偏好变化，更新 Application/Activity locale 后重建。
        lifecycleScope.launch {
            languageSettings.languageFlow.drop(1).distinctUntilChanged().collect { tag ->
                // 同步更新 Application context 的 Configuration，确保非 Activity 来源的
                // Resources（如 ViewModel 中 context.getString）也能拿到正确 locale。
                val app = applicationContext
                if (tag.isNullOrBlank()) {
                    // 跟随系统：重置为系统默认 Configuration
                    val sysConfig = android.content.res.Configuration(resources.configuration)
                    sysConfig.setLocale(java.util.Locale.getDefault())
                    app.resources.updateConfiguration(sysConfig, app.resources.displayMetrics)
                } else {
                    val config = android.content.res.Configuration(app.resources.configuration)
                    config.setLocale(java.util.Locale.forLanguageTag(tag))
                    app.resources.updateConfiguration(config, app.resources.displayMetrics)
                }
                recreate()
            }
        }
        // 禁止截屏录屏（默认开启）：先按同步镜像在首帧前落标志，避免冷启动先露一帧；
        // 之后监听开关流，手动关闭立即清除、重新开启立即恢复，不用重启。
        if (ScreenCaptureSettingsRepository.isBlockedSync(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Android 13+ 最近任务截图单独开关：与 FLAG_SECURE 同步，
        // 防任务列表缩略图泄漏（FLAG_SECURE 本身也遮，但显式关闭
        // 覆盖厂商对 secure 窗口缩略图处理不一致的情况）。
        fun applyRecentsScreenshot(blocked: Boolean) {
            if (Build.VERSION.SDK_INT >= 33) {
                runCatching { setRecentsScreenshotEnabled(!blocked) }
            }
        }
        applyRecentsScreenshot(ScreenCaptureSettingsRepository.isBlockedSync(this))
        lifecycleScope.launch {
            screenCaptureSettings.blockedFlow.distinctUntilChanged().collect { blocked ->
                if (blocked) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                applyRecentsScreenshot(blocked)
            }
        }
        // 屏幕常亮：窗口标志只在 Activity 可见时约束屏幕，退到后台系统自动放开，无需手动释放；
        // 进入防误触模式期间即便设置开关未开启，也强制维持前台常亮。
        lifecycleScope.launch {
            combine(screenOnSettings.enabledFlow, touchLockActiveFlow) { screenOn, touchLock ->
                screenOn || touchLock
            }.distinctUntilChanged().collect { keepScreenOn ->
                if (keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        // API 30+：全局切到 ADJUST_NOTHING，由 rememberImeBottomInset() 接管键盘内边距。
        // 必须在 Activity 级别统一设置，不能在每个 composable 里各自 save/restore——
        // NavHost 过渡动画期间新旧页面共存，旧页面 dispose 恢复 softInputMode 会触发窗口重布局导致白屏。
        if (Build.VERSION.SDK_INT >= 30) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        val decor = window.decorView
        // 全应用未接系统自动填充（无 contentType/autofillHints），但 Compose 语义
        // autofill 仍会在文本变化时把全文 notifyValueChanged 给 AutofillManager，
        // 聊天长草稿曾把 Binder parcel 撑到 599392 字节超上限崩溃（rc.45 OPPO）。
        // 主窗口整棵关掉 autofill，session 不启动，长文本不再进 Binder。
        decor.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        var appearanceReady = false
        // 已选外观就绪前保留系统启动窗口，避免先绘制默认图标。
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (appearanceReady) decor.viewTreeObserver.removeOnPreDrawListener(this)
                return appearanceReady
            }
        })
        // 外观 flow 异常或永不发射时兜底放行首帧，不能永远停在启动窗口。
        decor.postDelayed({
            if (!appearanceReady) {
                appearanceReady = true
                decor.invalidate()
            }
        }, 3_000L)
        setContent {
            val systemDarkTheme = isSystemInDarkTheme()
            val configuration = LocalConfiguration.current
            val density = LocalDensity.current
            val widthDp = configuration.screenWidthDp
            val screenWidth = with(density) { widthDp.dp.roundToPx() }
            val screenHeight = with(density) { configuration.screenHeightDp.dp.roundToPx() }
            val prepared by produceState<PreparedAppearance?>(null, systemDarkTheme, widthDp) {
                themePacks.appearanceFlow.catch { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    com.hulicode.core.util.FileLogger.w("MainActivity", "Cannot read appearance settings", error)
                    emit(AppearanceConfiguration.Default)
                }.collectLatest { settings ->
                    val dark = when (settings.mode) {
                        AppThemeMode.AUTO -> systemDarkTheme
                        AppThemeMode.DARK -> true
                        AppThemeMode.LIGHT -> false
                    }
                    val previous = value
                    val sameIcons = previous != null && previous.dark == dark && previous.widthDp == widthDp &&
                        previous.settings.selection.packs[ThemePackSlot.ICONS] == settings.selection.packs[ThemePackSlot.ICONS]
                    val sameBackground = previous != null && previous.settings.backgroundPath == settings.backgroundPath &&
                        (previous.settings.backgroundAlpha > 0f) == (settings.backgroundAlpha > 0f)
                    val appearance = withContext(Dispatchers.IO) {
                        PreparedAppearance(
                            settings = settings,
                            dark = dark,
                            widthDp = widthDp,
                            icons = if (sameIcons && previous != null) previous.icons
                            else themePacks.startupIconSet(settings.selection, dark, widthDp),
                            background = if (sameBackground && previous != null) previous.background
                            else themePacks.startupBackground(settings)
                        )
                    }
                    value = appearance
                }
            }
            val appearance = prepared ?: return@setContent
            val wallpaperTrimPaused by wallpaperTrimPausedFlow.collectAsStateWithLifecycle()
            val darkTheme = appearance.dark
            val touchLockActive by touchLockActiveFlow.collectAsStateWithLifecycle()
            val view = LocalView.current
            SideEffect {
                appearanceReady = true
                currentDarkTheme = darkTheme
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = if (touchLockActive) false else !darkTheme
                controller.isAppearanceLightNavigationBars = if (touchLockActive) false else !darkTheme
                // 非防误触时确保系统栏可见，避免全屏/防误触退出后状态栏不恢复。
                if (!touchLockActive) controller.show(WindowInsetsCompat.Type.systemBars())
            }

            var appliedTouchLock by remember { mutableStateOf(false) }
            LaunchedEffect(touchLockActive, view) {
                if (touchLockActive) {
                    appliedTouchLock = true
                    applyTouchLockWindowMode(locked = true, darkTheme = currentDarkTheme, anchorView = view)
                } else if (appliedTouchLock) {
                    appliedTouchLock = false
                    applyTouchLockWindowMode(locked = false, darkTheme = currentDarkTheme, anchorView = view)
                }
            }

            LaunchedEffect(darkTheme) {
                browserManager.setAppDarkTheme(darkTheme)
            }

            val fontSettings by fontSettingsRepository.fontSettingsFlow
                .collectAsStateWithLifecycle(initialValue = FontSettings())
            val appFontFamily = remember(fontSettings.mode, fontSettings.customFontPath) {
                when (fontSettings.mode) {
                    FontMode.SYSTEM -> null
                    FontMode.SANS_SERIF -> FontFamily.SansSerif
                    FontMode.SERIF -> FontFamily.Serif
                    FontMode.MONOSPACE -> FontFamily.Monospace
                    FontMode.CUSTOM -> fontSettings.customFontPath
                        ?.let { File(it) }?.takeIf { it.isFile }
                        ?.let { runCatching { FontFamily(Font(it)) }.getOrNull() }
                }
            }
            // 禁止截屏录屏开关注入主题层：弹层独立窗口（Dialog/BottomSheet/
            // Popup）不继承主窗口 FLAG_SECURE，靠 SecureOverlayWindowEffect
            // 读此值给各自窗口增删标志。初值取同步镜像，避免首帧先放行。
            val initialScreenCaptureBlocked = remember {
                ScreenCaptureSettingsRepository.isBlockedSync(applicationContext)
            }
            val screenCaptureBlocked by screenCaptureSettings.blockedFlow
                .collectAsStateWithLifecycle(initialValue = initialScreenCaptureBlocked)
            AIEditorTheme(
                darkTheme = darkTheme,
                screenCaptureBlocked = screenCaptureBlocked,
                fontFamily = appFontFamily,
                fontScale = fontSettings.fontScale,
                lineHeightScale = fontSettings.lineHeightScale,
                preset = if (appearance.settings.presetId == CUSTOM_THEME_PRESET_ID) {
                    customThemePreset(
                        CustomThemeColors(
                            primary = appearance.settings.customPrimary,
                            secondary = appearance.settings.customSecondary,
                            tertiary = appearance.settings.customTertiary,
                            background = appearance.settings.customBackground
                        )
                    )
                } else {
                    AppThemePreset.findById(appearance.settings.presetId)
                },
                cardAlpha = appearance.settings.cardAlpha,
                navBarAlpha = appearance.settings.navBarAlpha,
                cardCornerRadiusDp = appearance.settings.cardCornerRadiusDp,
                liquidGlassGlobal = appearance.settings.liquidGlassGlobal,
                miuiGlobal = appearance.settings.miuiGlobal,
                popupMenuMaterial = com.hulicode.core.theme.PopupMenuMaterial.fromPersisted(
                    appearance.settings.popupMenuMaterial
                ),
                hasCustomBackground = appearance.settings.backgroundPath != null &&
                    appearance.settings.backgroundAlpha > 0f,
                dynamicColor = appearance.settings.dynamicColor,
                packedColors = appearance.settings.selection.packs[ThemePackSlot.APP]?.spec?.app,
                icons = appearance.icons
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // 背景层在内容之后：底色 + 自定义背景图单独录入 Backdrop，
                    // 页面底色/卡片间隙透明直接露出背景图，玻璃控件（分段/子栏/
                    // 全局液态玻璃卡片）采样这一静态层做真折射（Kyant0 配对用法）。
                    // 此前背景图是盖在内容上的水印层，页面与卡片又叠白雾，
                    // 整页一层白色、间隙也看不到背景。
                    val pageBaseColor = MaterialTheme.colorScheme.background.copy(alpha = 1f)
                    // 壁纸 bitmap 在此层解码并持有：此前只画在 layerBackdrop
                    // 录入 Box 内，解码异步到达后录入层未必重录、页面间隙
                    // 只剩底色，选图 toast/百分比都对但整页纯白（rc.35 真机）。
                    // 现普通 Image 层直接绘制保证可见，录入层单独采样同一
                    // bitmap 供玻璃折射，两条链互不依赖。
                    val bgPath = appearance.settings.backgroundPath
                    val bgStartup = remember(bgPath) { appearance.background }
                    val bgBitmap by produceState<ImageBitmap?>(
                        bgStartup, bgPath, screenWidth, screenHeight, wallpaperTrimPaused
                    ) {
                        if (bgPath == null || wallpaperTrimPaused) {
                            // 内存压力：释放全屏壁纸 bitmap（玻璃录入层随
                            // bgBitmap 变 null 一并重建释放），只剩底色；
                            // 启动小图仍在 appearance 里，恢复时先垫它
                            // 再解码全图，不白屏等待。
                            value = null
                        } else {
                            if (value == null && bgStartup != null) value = bgStartup
                            val fullSize = withContext(Dispatchers.IO) {
                                decodeBackgroundBitmap(
                                    bgPath,
                                    screenWidth.coerceAtLeast(1),
                                    screenHeight.coerceAtLeast(1)
                                )
                            }
                            if (fullSize != null) value = fullSize
                            else com.hulicode.core.util.FileLogger.w(
                                "MainActivity",
                                "Wallpaper decode failed: ${java.io.File(bgPath).name}"
                            )
                        }
                    }
                    val bgAlpha = appearance.settings.backgroundAlpha
                    val bgAlphaState = rememberUpdatedState(bgAlpha)
                    // 切深浅色/换背景图/bitmap 到达/不透明度变化时整层重建
                    // Backdrop，避免旧 GraphicsLayer 残留上一主题底色/背景图。
                    val glassBackdrop = androidx.compose.runtime.key(
                        darkTheme, pageBaseColor, bgPath, bgBitmap
                    ) {
                        rememberLayerBackdrop {
                            drawRect(pageBaseColor)
                            val bmp = bgBitmap
                            val alpha = bgAlphaState.value
                            if (bmp != null && alpha > 0f) {
                                val scale = maxOf(
                                    size.width / bmp.width.coerceAtLeast(1),
                                    size.height / bmp.height.coerceAtLeast(1)
                                )
                                val srcW = (size.width / scale).toInt()
                                    .coerceIn(1, bmp.width)
                                val srcH = (size.height / scale).toInt()
                                    .coerceIn(1, bmp.height)
                                drawImage(
                                    image = bmp,
                                    srcOffset = androidx.compose.ui.unit.IntOffset(
                                        (bmp.width - srcW) / 2,
                                        (bmp.height - srcH) / 2
                                    ),
                                    srcSize = androidx.compose.ui.unit.IntSize(srcW, srcH),
                                    dstSize = androidx.compose.ui.unit.IntSize(
                                        size.width.toInt(), size.height.toInt()
                                    ),
                                    alpha = alpha.coerceIn(0f, 1f)
                                )
                            }
                        }
                    }
                    Box(modifier = Modifier.fillMaxSize()) {
                        // 普通绘制层：底色 + 壁纸 Image 直接画在内容之后，
                        // 不经录入层，页面间隙与半透明卡面下必然透出。
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(pageBaseColor)
                        ) {
                            BackgroundImageOverlay(
                                bitmap = bgBitmap,
                                imagePath = bgPath,
                                imageAlpha = bgAlpha,
                                blurDp = appearance.settings.backgroundBlurDp,
                                trimPaused = wallpaperTrimPaused
                            )
                        }
                        // 录入层：只供玻璃控件采样折射，自身不画内容。
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .drawWithContent {
                                    bgAlphaState.value
                                    drawContent()
                                }
                                .layerBackdrop(glassBackdrop)
                        )
                        CompositionLocalProvider(LocalGlassBackdrop provides glassBackdrop) {
                        AgreementGate(repository = agreementRepository) { agreementAccepted ->
                            AppNavigation(
                                onboardingRepository = onboardingRepository,
                                starPromptCoordinator = starPromptCoordinator,
                                agreementAccepted = agreementAccepted,
                                restoreSavedSession = savedInstanceState?.getLong(KEY_PROCESS_INSTANCE_ID) == AIEditorApp.processInstanceId,
                                touchLockActive = touchLockActive,
                                editorEditSessions = editorEditSessions,
                                visibleSessionTracker = visibleSessionTracker,
                                onEnterTouchLock = { touchLockActiveFlow.value = true }
                            )
                            if (agreementAccepted && !touchLockActive) {
                                // 全局凭据弹窗：覆盖所有页面，命令行 git 缺凭据在任意页面都能弹。
                                com.hulicode.feature.credentials.presentation.component.GlobalCredentialDialogHost(
                                    bridge = credentialRequestBridge,
                                    genericRequestManager = genericCredentialRequestManager
                                )
                                // 自动连接遇到未确认的主机指纹时，全局弹窗让用户确认后重连。
                                com.hulicode.feature.workspace.presentation.remote.SshHostKeyDialogHost(
                                    connection = remoteSshConnection
                                )
                            }
                        }
                        }
                        if (touchLockActive) {
                            TouchLockOverlay(
                                onUnlock = { touchLockActiveFlow.value = false }
                            )
                        }
                    }
                }
            }
        }

        // 用户前台打开 app：清除划掉任务的保活抑制，保活恢复正常。
        TerminalKeepaliveService.clearTaskRemovedSuppression(this)
        // 此时处于前台，启动前台服务一定被允许：若用户曾开启常驻保活，补上通知。
        lifecycleScope.launch {
            if (keepaliveSettings.isEnabled()) {
                TerminalKeepaliveService.enablePersistent(this@MainActivity)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        com.hulicode.core.net.NetworkStatus.updateBackground(false)
        browserManager.setAppForeground(true)
        (applicationContext as? AIEditorApp)?.syncSshKeepalive()
    }

    override fun onResume() {
        super.onResume()
        // 回到前台视为内存压力恢复点：动态壁纸续播、壁纸 bitmap 重新解码。
        wallpaperTrimPausedFlow.value = false
        com.hulicode.core.util.JankLogger.start()
        // 远程模式回到前台时，若 SSH 断了立即触发重连，不等 supervisor 轮询
        val backend = executionModeHolder.currentBackend()
        if (backend.id == com.hulicode.feature.execution.domain.ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID &&
            backend.capabilities.isRemoteEnvironment
        ) {
            lifecycleScope.launch {
                runCatching { remoteSshConnection.tryReconnectIfDisconnected() }
            }
        }
    }

    override fun onStop() {
        com.hulicode.core.util.JankLogger.stop()
        lastStoppedElapsedMs = SystemClock.elapsedRealtime()
        com.hulicode.core.net.NetworkStatus.updateBackground(true)
        browserManager.setAppForeground(false)
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // RUNNING_LOW(10) 以上（含 RUNNING_CRITICAL/UI_HIDDEN/BACKGROUND
        // 等更高档）：暂停视频/动图壁纸并释放全屏壁纸 bitmap 与动图
        // drawable，onResume 时续播/重新解码。RUNNING_MODERATE 不停，
        // 避免轻微压力下壁纸闪烁。
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            wallpaperTrimPausedFlow.value = true
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level in android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            com.hulicode.core.util.FileLogger.i(
                "MainActivity",
                "onTrimMemory: level=$level, mem=${AIEditorApp.collectMemorySummary(this)}"
            )
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        wallpaperTrimPausedFlow.value = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_PROCESS_INSTANCE_ID, AIEditorApp.processInstanceId)
        outState.putBoolean(KEY_TOUCH_LOCK_ACTIVE, touchLockActiveFlow.value)
        savedScreenBrightness?.let { outState.putFloat(KEY_SAVED_BRIGHTNESS, it) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && touchLockActiveFlow.value) {
            applyTouchLockSystemBars(
                locked = true,
                darkTheme = currentDarkTheme,
                anchorView = window.decorView
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (touchLockActiveFlow.value && event.keyCode == KeyEvent.KEYCODE_BACK) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun applyTouchLockWindowMode(
        locked: Boolean,
        darkTheme: Boolean,
        anchorView: View = window.decorView
    ) {
        if (locked) {
            if (savedScreenBrightness == null) {
                savedScreenBrightness = window.attributes.screenBrightness
            }
            val target = resolveTouchLockTargetBrightness(
                savedScreenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            )
            if (window.attributes.screenBrightness != target) {
                window.attributes = window.attributes.apply { screenBrightness = target }
            }
        } else {
            savedScreenBrightness?.let { previous ->
                if (window.attributes.screenBrightness != previous) {
                    window.attributes = window.attributes.apply { screenBrightness = previous }
                }
                savedScreenBrightness = null
            }
        }
        applyTouchLockSystemBars(locked = locked, darkTheme = darkTheme, anchorView = anchorView)
    }

    private fun applyTouchLockSystemBars(
        locked: Boolean,
        darkTheme: Boolean,
        anchorView: View = window.decorView
    ) {
        val controller = WindowCompat.getInsetsController(window, anchorView)
        if (locked) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    override fun onDestroy() {
        val bgDurationMs = if (lastStoppedElapsedMs > 0L) {
            SystemClock.elapsedRealtime() - lastStoppedElapsedMs
        } else {
            -1L
        }
        com.hulicode.core.util.FileLogger.i(
            "MainActivity",
            "onDestroy: finishing=$isFinishing, changingConfigs=$isChangingConfigurations, " +
                "mask=0x${Integer.toHexString(changingConfigurations)}, bgMs=$bgDurationMs, " +
                "mem=${AIEditorApp.collectMemorySummary(this)}"
        )
        browserManager.detachHiddenHost()
        PluginWebViewCache.clear()
        super.onDestroy()
    }

}

/**
 * 全局背景图（内容之后的背景层）。存储值 0~0.2 是滑块百分比的映射，
 * 渲染时按滑块比例（100% = 背景图完全显示）画在底色之上。单独成 composable，拖拽插件弹层时只有这一层跟随矩形重绘，
 * 不带动整棵导航树重组。
 */
private data class PreparedAppearance(
    val settings: AppearanceConfiguration,
    val dark: Boolean,
    val widthDp: Int,
    val icons: ThemeIconSet,
    val background: ImageBitmap?
)

@Composable
private fun BackgroundImageOverlay(
    bitmap: ImageBitmap?,
    imagePath: String? = null,
    imageAlpha: Float,
    blurDp: Float = 0f,
    trimPaused: Boolean = false
) {
    if (imageAlpha <= 0f) return
    val overlayState by PluginOverlayController.state.collectAsStateWithLifecycle()
    if (overlayState.suppressBackground) return
    when {
        // 视频壁纸真播放循环（静音），不是静态帧；帧只供玻璃折射采样。
        // trimPaused（onTrimMemory）时视频暂停、动图停播并释放 drawable，
        // 静态图 bitmap 已在上层置 null 释放，此处自然只剩底色。
        isVideoBackground(imagePath) -> VideoBackgroundOverlay(imagePath!!, imageAlpha, trimPaused)
        isAnimatedBackground(imagePath) ->
            AnimatedBackgroundOverlay(imagePath!!, imageAlpha, bitmap, trimPaused)
        else -> bitmap?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = imageAlpha.coerceIn(0f, 1f),
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (blurDp > 0f) Modifier.blur(blurDp.dp) else Modifier)
                    .then(
                        if (overlayState.bounds.isEmpty()) Modifier
                        else Modifier.backgroundWithOverlayHoles(overlayState.bounds, 1f)
                    )
            )
        }
    }
}

/** 视频动态壁纸：TextureView + MediaPlayer 静音循环，后台/省电/内存压力暂停。 */
@Composable
private fun VideoBackgroundOverlay(path: String, imageAlpha: Float, trimPaused: Boolean = false) {
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var resumed by remember { mutableStateOf(true) }
    var powerSave by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> resumed = true
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(path) {
        val pm = context.getSystemService(android.content.Context.POWER_SERVICE)
            as? android.os.PowerManager
        while (true) {
            powerSave = pm?.isPowerSaveMode == true
            kotlinx.coroutines.delay(5000)
        }
    }
    val shouldPlay = resumed && !powerSave && !trimPaused
    androidx.compose.runtime.key(path) {
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { ctx ->
            android.view.TextureView(ctx).apply {
                isOpaque = false
                alpha = imageAlpha.coerceIn(0f, 1f)
                val player = android.media.MediaPlayer()
                tag = player
                surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: android.graphics.SurfaceTexture, w: Int, h: Int
                    ) {
                        try {
                            player.setSurface(android.view.Surface(surface))
                            player.setDataSource(path)
                            player.isLooping = true
                            player.setVolume(0f, 0f)
                            player.setOnVideoSizeChangedListener { _, vw, vh ->
                                if (vw > 0 && vh > 0 && width > 0 && height > 0) {
                                    val scale = maxOf(
                                        width.toFloat() / vw, height.toFloat() / vh
                                    )
                                    val matrix = android.graphics.Matrix()
                                    matrix.setScale(
                                        vw * scale / width, vh * scale / height,
                                        width / 2f, height / 2f
                                    )
                                    setTransform(matrix)
                                }
                            }
                            player.setOnPreparedListener { runCatching { if (shouldPlay) it.start() } }
                            player.setOnErrorListener { _, _, _ -> true }
                            player.prepareAsync()
                        } catch (e: Exception) {
                            com.hulicode.core.util.FileLogger.w(
                                "BackgroundImage",
                                "video wallpaper failed: ${e.javaClass.simpleName}: ${e.message}"
                            )
                        }
                    }
                    override fun onSurfaceTextureSizeChanged(
                        surface: android.graphics.SurfaceTexture, w: Int, h: Int
                    ) = Unit
                    override fun onSurfaceTextureDestroyed(
                        surface: android.graphics.SurfaceTexture
                    ): Boolean {
                        runCatching { player.stop() }
                        runCatching { player.release() }
                        return true
                    }
                    override fun onSurfaceTextureUpdated(
                        surface: android.graphics.SurfaceTexture
                    ) = Unit
                }
            }
        },
        update = { view ->
            view.alpha = imageAlpha.coerceIn(0f, 1f)
            val player = view.tag as? android.media.MediaPlayer
            if (player != null) {
                runCatching {
                    if (shouldPlay && !player.isPlaying) player.start()
                    else if (!shouldPlay && player.isPlaying) player.pause()
                }
            }
        },
        onRelease = { view ->
            val player = view.tag as? android.media.MediaPlayer
            runCatching { player?.setOnPreparedListener(null) }
            runCatching { player?.stop() }
            runCatching { player?.release() }
            view.tag = null
        },
        modifier = Modifier.fillMaxSize()
    )
    }
}

/** 动图壁纸：AnimatedImageDrawable 真动画，后台/内存压力停、前台续。 */
@Composable
private fun AnimatedBackgroundOverlay(
    path: String,
    imageAlpha: Float,
    fallback: ImageBitmap?,
    trimPaused: Boolean = false
) {
    if (Build.VERSION.SDK_INT < 28) {
        fallback?.let {
            Image(
                bitmap = it, contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = imageAlpha.coerceIn(0f, 1f),
                modifier = Modifier.fillMaxSize()
            )
        }
        return
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    // resumed 必须是 Compose 状态：此前 update 里现读 lifecycle 状态，
    // 退后台本身不触发重组、update 不跑，动图实际停不下来。
    var resumed by remember { mutableStateOf(true) }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> resumed = true
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val shouldPlay = resumed && !trimPaused
    fun loadAnimated(view: android.widget.ImageView) {
        try {
            val drawable = android.graphics.ImageDecoder.decodeDrawable(
                android.graphics.ImageDecoder.createSource(java.io.File(path))
            ) { decoder, info, _ ->
                val maxSide = 1920
                if (info.size.width > maxSide || info.size.height > maxSide) {
                    val scale = maxSide.toFloat() / maxOf(info.size.width, info.size.height)
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1)
                    )
                }
            }
            view.setImageDrawable(drawable)
            if (shouldPlay) {
                (drawable as? android.graphics.drawable.AnimatedImageDrawable)?.start()
            }
        } catch (e: OutOfMemoryError) {
            // 大动图 OOM 不闪退，保留空背景
        } catch (e: Exception) {
            com.hulicode.core.util.FileLogger.w(
                "BackgroundImage",
                "animated wallpaper failed: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }
    androidx.compose.runtime.key(path) {
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { ctx ->
            android.widget.ImageView(ctx).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                alpha = imageAlpha.coerceIn(0f, 1f)
                if (!trimPaused) loadAnimated(this)
            }
        },
        update = { view ->
            view.alpha = imageAlpha.coerceIn(0f, 1f)
            if (trimPaused) {
                // 内存压力：停播并释放 drawable 的帧缓存，恢复时重解码。
                runCatching {
                    (view.drawable as? android.graphics.drawable.AnimatedImageDrawable)?.stop()
                }
                if (view.drawable != null) view.setImageDrawable(null)
            } else if (view.drawable == null) {
                loadAnimated(view)
            } else {
                val animated = view.drawable as? android.graphics.drawable.AnimatedImageDrawable
                if (animated != null) {
                    if (shouldPlay && !animated.isRunning) animated.start()
                    else if (!shouldPlay && animated.isRunning) animated.stop()
                }
            }
        },
        onRelease = { view ->
            runCatching { (view.drawable as? android.graphics.drawable.AnimatedImageDrawable)?.stop() }
            view.setImageDrawable(null)
        },
        modifier = Modifier.fillMaxSize()
    )
    }
}

/**
 * 画背景图时在插件弹层区域挖洞：弹层矩形内不绘制背景图，其余区域保持原样。
 * 洞的坐标来自 WebView 的窗口位置与页面上报的 CSS 像素矩形。
 */
private fun Modifier.backgroundWithOverlayHoles(
    bounds: List<PluginOverlayController.Bounds>,
    imageAlpha: Float
): Modifier = this
    .graphicsLayer {
        alpha = imageAlpha
        if (bounds.isNotEmpty()) compositingStrategy = CompositingStrategy.Offscreen
    }
    .drawWithContent {
        drawContent()
        bounds.forEach { bound ->
            val path = Path().apply {
                addRoundRect(
                    RoundRect(
                        rect = Rect(bound.left, bound.top, bound.right, bound.bottom),
                        topLeft = CornerRadius(bound.topRadius),
                        topRight = CornerRadius(bound.topRadius),
                        bottomRight = CornerRadius(bound.bottomRadius),
                        bottomLeft = CornerRadius(bound.bottomRadius)
                    )
                )
            }
            drawPath(path, Color.Transparent, blendMode = BlendMode.Clear)
        }
    }
