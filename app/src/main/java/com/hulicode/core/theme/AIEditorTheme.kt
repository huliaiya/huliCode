package com.hulicode.core.theme

import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
}

object Radius {
    val xs = 4.dp
    val sm = 8.dp
    val md = 10.dp
    val mdLarge = 12.dp
    val lg = 14.dp
    val xl = 16.dp
    val pill = 999.dp
}

object Brand {
    val Blue = Color(0xFF2563EB)
    val Sky = Color(0xFF38BDF8)
    val IconGray = Color(0xFF64748B)
    val Orange = Color(0xFFF57C00)
}

/** 全局统一语义色彩，解决业务代码私自 hardcode 颜色问题。 */
data class AppSemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val info: Color,
    val onInfo: Color,
    val infoContainer: Color,
    val onInfoContainer: Color,
    val diffAdd: Color,
    val diffAddBg: Color,
    val diffRemove: Color,
    val diffRemoveBg: Color,
    val subtleText: Color,
    val subtleBorder: Color,
    val cardSurface: Color,
    val pageBackground: Color,
    val mutedSurface: Color,
    val capsuleSurface: Color,
    val buttonMutedBg: Color
)

val LocalAppSemanticColors = staticCompositionLocalOf { AppThemePreset.DEFAULT.light.semanticColors }

/** 导航栏不透明度（外观个性化调节，0.4~1，默认 1）。 */
val LocalNavBarAlpha = staticCompositionLocalOf { 1f }

/** 卡片不透明度（外观个性化调节，0.3~1，默认 1）：语义卡面与 surfaceVariant 同步。 */
val LocalCardAlpha = staticCompositionLocalOf { 1f }

/** 卡片圆角 dp（外观个性化调节，0~28，默认 14）。 */
val LocalCardCornerRadiusDp = staticCompositionLocalOf { 14f }

/** 全局液态玻璃开关（默认关）：卡片/导航采样静态背景层 Backdrop 真折射，不录入页面内容。 */
val LocalLiquidGlassGlobal = staticCompositionLocalOf { false }

/** 全局 MIUI 开关（默认关）：卡片/导航/抽屉/分段全局 MIUI 材质，与全局液态玻璃互斥，双开时 MIUI 优先。 */
val LocalMiuiGlobal = staticCompositionLocalOf { false }

/**
 * MIUI A1 默认态 token（照 compose-miuix-ui/miuix Colors.kt light/darkColorScheme
 * 原值，不引依赖）：Material3 ColorScheme 没有 disabled/windowDimming/slider
 * 角色，禁用态此前靠整控件 alpha 0.4~0.5 凑，深浅色都发灰发脏。组件在
 * 全局 MIUI 时读这里取禁用色，非 MIUI 档不读、观感不变。
 */
data class MiuiTokens(
    val disabledPrimary: Color,
    val disabledOnPrimary: Color,
    val disabledPrimaryButton: Color,
    val disabledOnPrimaryButton: Color,
    val disabledSecondary: Color,
    val disabledOnSecondaryVariant: Color,
    val disabledOnSurface: Color,
    val windowDimming: Color
)

val MiuiLightTokens = MiuiTokens(
    disabledPrimary = Color(0xFFC2D9FF), disabledOnPrimary = Color(0xFFF3F8FF),
    disabledPrimaryButton = Color(0xFFC2D9FF), disabledOnPrimaryButton = Color.White,
    disabledSecondary = Color(0xFFF0F0F0), disabledOnSecondaryVariant = Color(0xFFB2B2B2),
    disabledOnSurface = Color(0xFFB2B2B2), windowDimming = Color.Black.copy(alpha = 0.3f)
)

val MiuiDarkTokens = MiuiTokens(
    disabledPrimary = Color(0xFF253E64), disabledOnPrimary = Color(0xFF677993),
    disabledPrimaryButton = Color(0xFF253E64), disabledOnPrimaryButton = Color(0xFF677893),
    disabledSecondary = Color(0xFF3F3F3F), disabledOnSecondaryVariant = Color(0xFF707170),
    disabledOnSurface = Color(0xFF666666), windowDimming = Color.Black.copy(alpha = 0.6f)
)

val LocalMiuiTokens = staticCompositionLocalOf { MiuiLightTokens }

/**
 * 全局 MIUI 是否生效的非组合快照：页面过渡（NavHost transition lambda）
 * 不是 @Composable，读不了 CompositionLocal，主题层每次组合时同步到这里，
 * PageMotion 据此在 MIUI 档换 miuix 同族弹簧。只在主线程写。
 */
object MiuiGlobalState {
    @Volatile
    var enabled: Boolean = false
}

/** 弹出菜单材质（默认玻璃）：全站下拉/弹出菜单统一走 AppDropdownMenu。 */
val LocalPopupMenuMaterial = staticCompositionLocalOf { PopupMenuMaterial.GLASS }

/**
 * 禁止截屏录屏开关（默认开）：MainActivity 由开关流注入。主窗口标志
 * 不传播到 Dialog/BottomSheet/Popup 独立窗口，弹层靠
 * core.ui.SecureOverlayWindowEffect 读此值给自己的窗口增删
 * FLAG_SECURE。默认 true 是 fail-safe：未注入的宿主（预览/子进程页）
 * 弹层一律按禁止截屏处理。
 */
val LocalScreenCaptureBlocked = staticCompositionLocalOf { true }

val MaterialTheme.semanticColors: AppSemanticColors
    @Composable
    @ReadOnlyComposable
    get() = LocalAppSemanticColors.current

/** Git 模块统一 8 色泳道调色板 */
object GitLanePalette {
    val colors = listOf(
        Color(0xFF2563EB), // 1. 经典蓝
        Color(0xFF16A34A), // 2. 翠绿
        Color(0xFFF59E0B), // 3. 琥珀
        Color(0xFF8B5CF6), // 4. 优雅紫
        Color(0xFF06B6D4), // 5. 青蓝
        Color(0xFFEF4444), // 6. 珊瑚红
        Color(0xFFEC4899), // 7. 亮粉
        Color(0xFFEAB308)  // 8. 柠檬金
    )
}

/** Git 状态徽章统一色彩映射 */
object GitStatusColors {
    val Added = Color(0xFF16A34A)
    val Modified = Color(0xFFD97706)
    val Deleted = Color(0xFFDC2626)
    val Renamed = Color(0xFF2563EB)
    val Untracked = Color(0xFF94A3B8)
    val Conflict = Color(0xFF9333EA)
    val TypeChanged = Color(0xFF0891B2)
    val Default = Color(0xFF64748B)
}

/** 日志级别统一色彩映射 */
object LogLevelColors {
    val Verbose = Color(0xFF94A3B8)
    val Debug = Color(0xFF3B82F6)
    val Info = Color(0xFF22C55E)
    val Warn = Color(0xFFF59E0B)
    val Error = Color(0xFFEF4444)
    val None = Color(0xFF64748B)
}

/** Token / 统计图表统一调色板 */
object TokenStatsPalette {
    val Input = Color(0xFF3B82F6)
    val Output = Color(0xFFF59E0B)
    val Cache = Color(0xFF8B5CF6)
    val Error = Color(0xFFEF4444)
    val Cancelled = Color(0xFF94A3B8)
    val Progress = Color(0xFF22C55E)
}

/** 存储空间页各占用分类的色标（堆叠条与行前色点共用）。 */
object StorageUsagePalette {
    val Chat = Color(0xFF3B82F6)
    val Container = Color(0xFF8B5CF6)
    val ContainerImages = Color(0xFFA78BFA)
    val Workspaces = Color(0xFF22C55E)
    val AiConfig = Color(0xFF14B8A6)
    val Checkpoints = Color(0xFFF59E0B)
    val Logs = Color(0xFFF97316)
    val Caches = Color(0xFF94A3B8)
    val OtherData = Color(0xFFCBD5E1)
    val UpdatePackages = Color(0xFF0EA5E9)
    val Apk = Color(0xFF64748B)
}

private val AppTypography = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = bodyLarge.copy(lineHeight = 24.sp),
        bodyMedium = bodyMedium.copy(lineHeight = 21.sp),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.sp)
    )
}

/**
 * MIUI A3 字阶（照 miuix TextStyles.kt defaultTextStyles 原值映射到 M3 角色）：
 * title1 32/title2 24/title3 20/title4 18、headline1 17/headline2 16、
 * main/paragraph/button 17、body1 16/body2 14、footnote1 13/footnote2 11。
 * M3 titleLarge/labelLarge 全站当顶栏/分段字用，照 title1/button 的 32/17
 * 会撑爆顶栏与分段，故 titleLarge 取 title4 18、labelLarge 取 subtitle
 * 14 Bold 档（分段选中本就 Bold），其余逐档对齐。只在全局 MIUI 时生效。
 */
private val MiuiTypography = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontSize = 32.sp, letterSpacing = 0.sp),
        displayMedium = displayMedium.copy(fontSize = 24.sp, letterSpacing = 0.sp),
        displaySmall = displaySmall.copy(fontSize = 20.sp, letterSpacing = 0.sp),
        headlineLarge = headlineLarge.copy(fontSize = 32.sp, letterSpacing = 0.sp),
        headlineMedium = headlineMedium.copy(fontSize = 24.sp, letterSpacing = 0.sp),
        headlineSmall = headlineSmall.copy(fontSize = 20.sp, letterSpacing = 0.sp),
        titleLarge = titleLarge.copy(fontSize = 18.sp, letterSpacing = 0.sp),
        titleMedium = titleMedium.copy(fontSize = 17.sp, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontSize = 16.sp, letterSpacing = 0.sp),
        bodyLarge = bodyLarge.copy(fontSize = 17.sp, lineHeight = 24.sp, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        labelMedium = labelMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp),
        labelSmall = labelSmall.copy(fontSize = 11.sp, letterSpacing = 0.sp)
    )
}

/** MIUI A3 形状（miuix Card/Button/TextField 圆角恒 16dp、TabRow 12dp/contour 8dp）。 */
private val MiuiShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

private fun appTypography(
    fontFamily: FontFamily?,
    fontScale: Float,
    lineHeightScale: Float,
    miui: Boolean = false
): Typography =
    (if (miui) MiuiTypography else AppTypography).run {
        fun TextStyle.scaled(): TextStyle = copy(
            fontFamily = fontFamily ?: this.fontFamily,
            fontSize = if (fontSize.isSp) (fontSize.value * fontScale).sp else fontSize,
            lineHeight = if (lineHeight.isSp) (lineHeight.value * fontScale * lineHeightScale).sp else lineHeight
        )
        copy(
            displayLarge = displayLarge.scaled(), displayMedium = displayMedium.scaled(),
            displaySmall = displaySmall.scaled(), headlineLarge = headlineLarge.scaled(),
            headlineMedium = headlineMedium.scaled(), headlineSmall = headlineSmall.scaled(),
            titleLarge = titleLarge.scaled(), titleMedium = titleMedium.scaled(),
            titleSmall = titleSmall.scaled(), bodyLarge = bodyLarge.scaled(),
            bodyMedium = bodyMedium.scaled(), bodySmall = bodySmall.scaled(),
            labelLarge = labelLarge.scaled(), labelMedium = labelMedium.scaled(),
            labelSmall = labelSmall.scaled()
        )
    }

/**
 * @param preset 用户选定的配色主题。
 * @param dynamicColor 是否启用系统莫奈取色；低于 Android 12 时自动回退到 [preset]。
 */
@Composable
fun AIEditorTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    preset: AppThemePreset = AppThemePreset.DEFAULT,
    dynamicColor: Boolean = false,
    packedColors: ThemePackApp? = null,
    icons: ThemeIconSet = ThemeIconSet(),
    fontFamily: FontFamily? = null,
    fontScale: Float = 1f,
    lineHeightScale: Float = 1f,
    cardAlpha: Float = 1f,
    navBarAlpha: Float = 1f,
    cardCornerRadiusDp: Float = 14f,
    liquidGlassGlobal: Boolean = false,
    miuiGlobal: Boolean = false,
    popupMenuMaterial: PopupMenuMaterial = PopupMenuMaterial.GLASS,
    screenCaptureBlocked: Boolean = true,
    hasCustomBackground: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val themeColors = remember(darkTheme, preset, dynamicColor, packedColors, context) {
        if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dynamicScheme =
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            deriveDynamicThemeColors(dynamicScheme, darkTheme)
        } else if (packedColors != null) {
            deriveThemeColors((if (darkTheme) packedColors.dark else packedColors.light).toSeed(), darkTheme)
        } else if (darkTheme) {
            preset.dark
        } else {
            preset.light
        }
    }

    // 卡片透明度：语义卡面色统一乘不透明度，全站用 cardSurface/muted/capsule 的卡片同步生效。
    // 有自定义背景图或开全局液态玻璃时，页面底色必须透明：背景图在内容
    // 之后的背景层，卡片间隙直接露出背景图，不再整页盖一层白色。
    // RGB 保留，luminance 深浅判定不受 alpha 影响。
    // 互斥兜底：存储层已保证二选一，主题包等异常双开时 MIUI 优先，玻璃不生效。
    val effectiveGlass = liquidGlassGlobal && !miuiGlobal
    MiuiGlobalState.enabled = miuiGlobal
    // MIUI 页面底不能跟着卡面不透明：此前 miuiGlobal 直接关掉
    // pageTransparent，background/pageBackground 刷成 #F7F7F7/黑实心，
    // 盖住内容之后的自定义背景图层，设置页等用 settingsPageBackground
    // 的页面背景图整页消失。有自定义背景图时页面底透明、卡片间隙
    // 露出背景图；无背景图时仍是 miuix 灰底/黑底。
    // 但只透页面底还不够（rc.30 真机仍报背景图失效）：设置/首页/文件页
    // 卡片占满绝大部分视口，间隙只有 8dp + 分组标题，MIUI 卡面又恒
    // alpha=1 且完全不吃卡片透明度滑块，背景图（默认不透明度 15%）
    // 只剩间隙里若有若无的细条，等于整页被纯色卡面盖住。故 MIUI +
    // 有自定义背景图时卡面 alpha 改吃滑块并钳在 0.82~0.94：上限留
    // 6% 让背景图在卡面下也 faint 透出、整页能确认背景图还在，下限
    // 保纯色面可读不透字；无背景图时卡面仍恒 1 纯色，灰底/黑底不变。
    val pageTransparent = effectiveGlass || hasCustomBackground
    // 有壁纸时卡面映射 0.38~0.68：此前钳 0.82~0.94，壁纸在卡面下只透
    // 6%~18% 再乘背景不透明度，整页像没设壁纸（多轮真机反馈）。
    // MIUI 是实色面设计：有壁纸时卡面此前映射 0.38~0.68，白卡整片
    // 半透、壁纸与下层文字透上来，很多地方白得透明看不清（真机）。
    // 抬到 0.80~0.94：滑块仍单调，壁纸在间隙全露、卡面下 faint 透出，
    // 正文对比保住。globalCardSurface 同口径。
    val miuiCardAlpha = if (hasCustomBackground) {
        0.80f + 0.14f * ((cardAlpha.coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
    } else 1f
    val semanticColors = remember(themeColors, cardAlpha, effectiveGlass, pageTransparent, miuiGlobal, hasCustomBackground, darkTheme) {
        // 全局液态玻璃卡面只留低透明提亮（折射采样在 GlassBackdrop），
        // 此前 0.55 白面叠水印背景就是整页白雾；与卡片透明度取更透一档。
        // 玻璃卡面 alpha 必须随滑块单调变化：此前 maxOf(cardAlpha*0.68, 0.86)
        // 因 cardAlpha<=1 恒等于 0.86，滑块全程无效。现线性映射到
        // 0.20（滑块 70% 透明）~0.68（默认不透明），折射层另有 tint 提亮。
        val a = if (miuiGlobal) miuiCardAlpha else if (effectiveGlass) {
            0.20f + 0.48f * ((cardAlpha.coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
        } else if (hasCustomBackground) {
            // 默认档与 MIUI 同口径映射 0.38~0.68，壁纸在卡面下明确
            // 透出、卡面仍保正文可读；滑块全程单调有效。
            0.38f + 0.30f * ((cardAlpha.coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
        } else cardAlpha.coerceIn(0.3f, 1f)
        if (miuiGlobal) {
            // 全局 MIUI 照 compose-miuix-ui/miuix 的 light/darkColorScheme 中性面：
            // 浅色页面灰底 #F7F7F7（miuix surface）+ 白卡（surfaceContainer），
            // 深色页面黑底（miuix surface）+ #242424 卡（surfaceContainer）。
            // 此前只在卡面叠主题色微染，底色/卡面仍是原主题色阶，看着不像 HyperOS。
            val page = if (darkTheme) Color.Black else Color(0xFFF7F7F7)
            val card = if (darkTheme) Color(0xFF242424) else Color.White
            val muted = if (darkTheme) Color(0xFF434343) else Color(0xFFF0F0F0)
            themeColors.semanticColors.copy(
                cardSurface = card.copy(alpha = a),
                mutedSurface = muted.copy(alpha = a),
                capsuleSurface = card.copy(alpha = a),
                buttonMutedBg = muted.copy(alpha = a),
                subtleBorder = if (darkTheme) Color(0xFF393939) else Color(0xFFE0E0E0),
                pageBackground = if (pageTransparent) page.copy(alpha = 0f) else page
            )
        } else {
            themeColors.semanticColors.copy(
                cardSurface = themeColors.semanticColors.cardSurface.copy(alpha = a),
                mutedSurface = themeColors.semanticColors.mutedSurface.copy(alpha = a),
                capsuleSurface = themeColors.semanticColors.capsuleSurface.copy(alpha = a),
                buttonMutedBg = themeColors.semanticColors.buttonMutedBg.copy(alpha = a),
                pageBackground = if (pageTransparent) {
                    themeColors.semanticColors.pageBackground.copy(alpha = 0f)
                } else themeColors.semanticColors.pageBackground
            )
        }
    }
    // 卡片透明度扩大覆盖：语义卡面（上）+ surfaceVariant（chip/次级卡面）同步；
    // 但弹层容器（Dialog=surfaceContainerHigh、BottomSheet=surfaceContainerLow、
    // 默认菜单=surfaceContainer）一律 alpha 兜底近不透明；抽屉不走这里的
    // surfaceContainerLow 默认值，统一经 drawerContainerColor 取
    // surfaceContainerHigh + DRAWER_GLASS_ALPHA（玻璃档）/1（其余档），
    // 此前全局玻璃把整套 surface* 压到 0.5，弹层/菜单/抽屉下层文字透上来重叠。
    // 页面透背景只靠 background/pageBackground 透明 + 卡面低 alpha，不再牺牲弹层可读性。
    val cardA = if (miuiGlobal) miuiCardAlpha else if (effectiveGlass) {
        0.20f + 0.48f * ((cardAlpha.coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
    } else if (hasCustomBackground) {
        0.38f + 0.30f * ((cardAlpha.coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
    } else cardAlpha.coerceIn(0.3f, 1f)
    val colorScheme = remember(themeColors, effectiveGlass, pageTransparent, cardA, miuiGlobal, hasCustomBackground, darkTheme) {
        val baseScheme = if (miuiGlobal) {
            // miuix light/darkColorScheme 原色值（Colors.kt）：primary 浅 #3482FF /
            // 深 #277AF7，secondary 浅 #E6E6E6 / 深 #505050（开关未选轨道），
            // secondaryContainer 浅 #F0F0F0 / 深 #434343，outline 浅 #D9D9D9 /
            // 深 #404040，dividerLine 浅 #E0E0E0 / 深 #393939。
            // 当前 Material3 ColorScheme 无 onSurfaceContainer 参数，容器内容色
            // 由 onSurface 承担（深色 90% 白、浅色黑，与 miuix 原值一致）。
            if (darkTheme) {
                themeColors.colorScheme.copy(
                    primary = Color(0xFF277AF7), onPrimary = Color.White,
                    // A1：primaryContainer/tertiaryContainer/error 照 miuix 原值，
                    // 此前自创深蓝容器与 HyperOS 浅蓝选中面不一致。
                    primaryContainer = Color(0xFF338FE4), onPrimaryContainer = Color.White,
                    tertiary = Color(0xFF277AF7), tertiaryContainer = Color(0xFF2B3B54),
                    onTertiaryContainer = Color(0xFF4788FF),
                    error = Color(0xFFF12522), onError = Color.White,
                    errorContainer = Color(0xFF2E0603), onErrorContainer = Color(0xFFFFDAD6),
                    secondary = Color(0xFF505050), onSecondary = Color.White,
                    secondaryContainer = Color(0xFF434343),
                    onSecondaryContainer = Color(0xE6FFFFFF),
                    background = Color.Black, onBackground = Color(0xE6FFFFFF),
                    surface = Color(0xFF242424), onSurface = Color(0xE6FFFFFF),
                    surfaceVariant = Color(0xFF242424),
                    onSurfaceVariant = Color(0xB3FFFFFF), // 摘要字 70% 白，50% 在半透卡面上白得透明
                    surfaceContainerLowest = Color(0xFF1A1A1A),
                    surfaceContainerLow = Color(0xFF242424),
                    surfaceContainer = Color(0xFF242424),
                    surfaceContainerHigh = Color(0xFF292929),
                    surfaceContainerHighest = Color(0xFF2D2D2D),
                    outline = Color(0xFF404040), outlineVariant = Color(0xFF393939)
                )
            } else {
                themeColors.colorScheme.copy(
                    primary = Color(0xFF3482FF), onPrimary = Color.White,
                    primaryContainer = Color(0xFF5D9BFF), onPrimaryContainer = Color.White,
                    tertiary = Color(0xFF3482FF), tertiaryContainer = Color(0xFFEAF2FF),
                    onTertiaryContainer = Color(0xFF3482FF),
                    error = Color(0xFFE94634), onError = Color.White,
                    errorContainer = Color(0xFFFDF6F4), onErrorContainer = Color(0xFF410002),
                    // secondary 浅灰面配黑字：此前 onSecondary 白字压 #E6E6E6
                    // 几乎看不见；onSecondaryContainer 此前未覆盖、继承主题
                    // 色阶，与 secondaryContainer 中性灰不配对，一并定版。
                    secondary = Color(0xFFE6E6E6), onSecondary = Color.Black,
                    secondaryContainer = Color(0xFFF0F0F0),
                    onSecondaryContainer = Color.Black,
                    background = Color(0xFFF7F7F7), onBackground = Color.Black,
                    surface = Color.White, onSurface = Color.Black,
                    surfaceVariant = Color(0xFFF0F0F0),
                    onSurfaceVariant = Color(0xB3000000),
                    surfaceContainerLowest = Color.White,
                    surfaceContainerLow = Color.White,
                    surfaceContainer = Color.White,
                    surfaceContainerHigh = Color(0xFFF0F0F0),
                    surfaceContainerHighest = Color(0xFFE8E8E8),
                    outline = Color(0xFFD9D9D9), outlineVariant = Color(0xFFE0E0E0)
                )
            }
        } else {
            themeColors.colorScheme
        }
        baseScheme.copy(
            background = if (pageTransparent) {
                baseScheme.background.copy(alpha = 0f)
            } else baseScheme.background,
            // surface 直用作卡面/面板时跟卡面映射，不再恒实心盖壁纸；
            // 弹层容器走 surfaceContainer* 恒不透明，不受影响。
            surface = baseScheme.surface.copy(
                alpha = if (miuiGlobal) miuiCardAlpha
                else if (effectiveGlass || hasCustomBackground) {
                    0.38f + 0.30f * ((cardAlpha.coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
                } else cardAlpha.coerceIn(0.3f, 1f)
            ),
            surfaceVariant = baseScheme.surfaceVariant.copy(alpha = cardA),
            // BottomSheet/Dialog/菜单容器全不透明，0.94 仍透下层文字与边框线。
            surfaceContainerLowest = baseScheme.surfaceContainerLowest.copy(alpha = 1f),
            surfaceContainerLow = baseScheme.surfaceContainerLow.copy(alpha = 1f),
            surfaceContainer = baseScheme.surfaceContainer.copy(alpha = 1f),
            surfaceContainerHigh = baseScheme.surfaceContainerHigh.copy(alpha = 1f),
            surfaceContainerHighest = baseScheme.surfaceContainerHighest.copy(alpha = 1f)
        )
    }
    CompositionLocalProvider(
        LocalAppSemanticColors provides semanticColors,
        LocalThemeIcons provides icons,
        LocalNavBarAlpha provides navBarAlpha.coerceIn(0.4f, 1f),
        LocalCardAlpha provides cardAlpha.coerceIn(0.3f, 1f),
        LocalCardCornerRadiusDp provides cardCornerRadiusDp.coerceIn(0f, 28f),
        LocalLiquidGlassGlobal provides effectiveGlass,
        LocalMiuiGlobal provides miuiGlobal,
        LocalMiuiTokens provides if (darkTheme) MiuiDarkTokens else MiuiLightTokens,
        LocalPopupMenuMaterial provides popupMenuMaterial,
        LocalScreenCaptureBlocked provides screenCaptureBlocked
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = remember(fontFamily, fontScale, lineHeightScale, miuiGlobal) {
                // MIUI 档默认 MiSans：小米系系统默认字体即 MiSans，SansSerif 解析到它；
                // 非小米回退系统无衬线，用户自选字体优先不覆盖。
                val effectiveFont = fontFamily ?: if (miuiGlobal) FontFamily.SansSerif else null
                if (effectiveFont == null && fontScale == 1f && lineHeightScale == 1f) {
                    AppTypography
                } else {
                    appTypography(effectiveFont, fontScale, lineHeightScale, miuiGlobal)
                }
            },
            shapes = if (miuiGlobal) MiuiShapes else Shapes(),
            content = { com.hulicode.core.ui.MiuiGlobalEffects(darkTheme) { content() } }
        )
    }
}
