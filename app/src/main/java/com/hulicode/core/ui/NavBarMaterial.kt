package com.hulicode.core.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * 全站导航类控件（主胶囊 / 子导航栏 / 分段控件 / 悬浮选择栏 / 浏览器底栏 /
 * 编辑器快捷栏分组 tab / 文件与终端 tab）的统一材质口径，与外观设置的
 * 导航栏风格一一对应，三种风格缺一不可：
 *
 * - DEFAULT：实心卡片面 + 中性灰 pill，选中文字/图标主题色；
 * - MIUI：照 compose-miuix-ui/miuix——容器 surfaceContainer 纯色面、
 *   选中中性灰 pill（TabRow selected=surfaceContainer / 轨道 surface 的
 *   明度差分层）+ 选中加粗深色字、未选中 40% 透明度（NavigationBar
 *   UnselectedAlpha=0.4），不用主题色微染；
 * - LIQUID_GLASS：低透明提亮面 + 渐变高光描边 + 选中水滴 pill
 *   （比轨道更亮的半透明白，不是黑灰块；禁止外阴影透底形成灰矩形）。
 *
 * 主底部导航栏采样页面内容折射（LiquidGlassBottomBar）；页面内子栏/
 * 分段控件采样静态背景层折射（GlassBackdrop），两者都不录入自身所在
 * 内容层，无反馈环。弹层内无 Backdrop 时用本文件颜色兜底。
 * 所有导航控件都从这里取色，禁止再各处复制 FAFAFA/121212 等色值。
 */

/**
 * 抽屉玻璃档容器不透明度（唯一口径）：左抽屉（ModalDrawerSheet 容器）、
 * 大屏侧栏、右抽屉（EndModalDrawer 底 + ProjectToolsDrawerSheet 容器）
 * 全部经 [drawerContainerColor] 取此值，面层再叠 liquidGlassSurface
 * tint（0.55~0.80）保可读；MIUI/默认档为 1 全不透明。各处注释只引用
 * 本常量名，不再各写一份数字/口径，避免注释与实现矛盾。
 */
const val DRAWER_GLASS_ALPHA: Float = 0.92f

@Composable
fun navBarIsLight(): Boolean = MaterialTheme.colorScheme.background.luminance() >= 0.5f

/** 全局开关强制导航材质：全局 MIUI 优先于全局液态玻璃（互斥兜底），其余跟随风格设置。 */
@Composable
fun effectiveNavBarStyle(style: FloatingTabBarStyle): FloatingTabBarStyle = when {
    com.hulicode.core.theme.LocalMiuiGlobal.current -> FloatingTabBarStyle.MIUI
    com.hulicode.core.theme.LocalLiquidGlassGlobal.current -> FloatingTabBarStyle.LIQUID_GLASS
    else -> style
}

/** 导航容器面色：液态玻璃半透明白雾，MIUI surfaceContainer 纯色面，默认用调用方底色。 */
@Composable
fun navBarContainerColor(style: FloatingTabBarStyle, defaultColor: Color): Color {
    val light = navBarIsLight()
    val navAlpha = com.hulicode.core.theme.LocalNavBarAlpha.current
    val effectiveStyle = effectiveNavBarStyle(style)
    val base = when (effectiveStyle) {
        FloatingTabBarStyle.LIQUID_GLASS ->
            // 只做低透明提亮，背景图要透出来；0.55 白雾会整块发白。
            if (light) Color.White.copy(alpha = 0.55f)
            else Color.Black.copy(alpha = 0.60f)
        // miuix NavigationBar 容器色 = surfaceContainer（浅色白 / 深色 #242424）。
        FloatingTabBarStyle.MIUI -> MaterialTheme.colorScheme.surfaceContainer
        FloatingTabBarStyle.DEFAULT -> defaultColor
    }
    return if (navAlpha >= 1f) base else base.copy(alpha = base.alpha * navAlpha)
}

/** 选中 pill 底色：默认中性灰，MIUI 中性灰（miuix secondaryContainer），液态玻璃水滴低透明。 */
@Composable
fun navBarPillColor(style: FloatingTabBarStyle, selected: Boolean): Color {
    if (!selected) return Color.Transparent
    val light = navBarIsLight()
    val effectiveStyle = effectiveNavBarStyle(style)
    return when (effectiveStyle) {
        // miuix TabRow 选中面与轨道只差一档明度（surfaceContainer vs surface），
        // 胶囊容器已是 surfaceContainer，pill 取 secondaryContainer
        // （浅 #F0F0F0 / 深 #434343）做同款一档差，不再主题色 24% 浅底。
        FloatingTabBarStyle.MIUI -> MaterialTheme.colorScheme.secondaryContainer
        FloatingTabBarStyle.LIQUID_GLASS ->
            // 水滴滑块比轨道亮：浅色半透明白，深色白提亮。
            // 此前浅色黑 10% 叠白轨道就是截图里的大灰胶囊。
            if (light) Color.White.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.24f)
        FloatingTabBarStyle.DEFAULT -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    }
}

/** 选中文字/图标色：默认/液态玻璃主题色；MIUI 照 miuix NavigationBarItem
 * 选中 onSurfaceContainer 全不透明 + 加粗（主题色只留给开关/滑块/按钮）。 */
@Composable
fun navBarSelectedContentColor(): Color =
    if (effectiveNavBarStyle(LocalFloatingTabBarStyle.current) == FloatingTabBarStyle.MIUI) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.primary
    }

/** 液态玻璃高光描边渐变：上亮下暗，模拟玻璃边缘反光。 */
fun navBarGlassBorderBrush(light: Boolean): Brush = Brush.verticalGradient(
    if (light) {
        listOf(
            Color.White.copy(alpha = 0.55f),
            Color.White.copy(alpha = 0.16f),
            Color.Black.copy(alpha = 0.05f)
        )
    } else {
        listOf(
            Color.White.copy(alpha = 0.28f),
            Color.White.copy(alpha = 0.07f),
            Color.Black.copy(alpha = 0.20f)
        )
    }
)

/**
 * 导航容器描边：液态玻璃 1dp 高光渐变，MIUI 主题色浅描边，
 * 默认 subtle 描边。必须在 clip 之后、background 之后调用。
 */
@Composable
fun Modifier.navBarBorder(style: FloatingTabBarStyle, shape: Shape): Modifier {
    val light = navBarIsLight()
    val effectiveStyle = effectiveNavBarStyle(style)
    return when (effectiveStyle) {
        FloatingTabBarStyle.LIQUID_GLASS -> border(0.75.dp, navBarGlassBorderBrush(light), shape)
        // miuix 导航/分段容器无描边，靠明度差分层；描边会成一圈线。
        FloatingTabBarStyle.MIUI -> this
        FloatingTabBarStyle.DEFAULT -> border(
            0.5.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            shape
        )
    }
}

/** 选中 pill 描边：仅液态玻璃加高光描边，其余风格无描边。 */
@Composable
fun Modifier.navBarPillBorder(style: FloatingTabBarStyle, shape: Shape, selected: Boolean): Modifier {
    if (!selected || effectiveNavBarStyle(style) != FloatingTabBarStyle.LIQUID_GLASS) return this
    return border(0.75.dp, navBarGlassBorderBrush(navBarIsLight()), shape)
}

private fun Color.compositeOver(background: Color): Color {
    val a = alpha + background.alpha * (1f - alpha)
    if (a == 0f) return Color.Transparent
    return Color(
        red = (red * alpha + background.red * background.alpha * (1f - alpha)) / a,
        green = (green * alpha + background.green * background.alpha * (1f - alpha)) / a,
        blue = (blue * alpha + background.blue * background.alpha * (1f - alpha)) / a,
        alpha = a
    )
}

/**
 * 整宽栏（浏览器顶/底栏、编辑器 tab/顶栏、终端 tab、设置顶栏）容器色：
 * 栏下是网页/代码/终端文字，液态玻璃的 0.28 低透明面会透字重叠，
 * 整宽栏一律高不透明磨砂（主题色微染），只保留风格辨识不做真透。
 * 导航透明度滑杆仍乘算（用户主动调透除外，默认不透字）。
 */
@Composable
fun navBarBarContainerColor(style: FloatingTabBarStyle, defaultColor: Color): Color {
    val light = navBarIsLight()
    val navAlpha = com.hulicode.core.theme.LocalNavBarAlpha.current
    val base = when (effectiveNavBarStyle(style)) {
        FloatingTabBarStyle.LIQUID_GLASS ->
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f)
        FloatingTabBarStyle.MIUI -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 1f)
        FloatingTabBarStyle.DEFAULT -> defaultColor.copy(alpha = maxOf(defaultColor.alpha, 0.94f))
    }
    // 整宽栏下是代码/网页文字，默认高不透明；用户主动拖导航透明度时
    // 整段行程都要有效，此前下限 0.88 让滑杆大半程对顶栏无效。
    // 下限收到 0.55（滑杆最低 0.4 仍留可读底），不再假装生效。
    return base.copy(alpha = maxOf(base.alpha * navAlpha, 0.55f))
}

/** 顶栏容器色：跟随三风格（全局液态玻璃强制玻璃档），整宽栏高不透明口径。 */
@Composable
fun topBarContainerColor(): Color =
    navBarBarContainerColor(LocalFloatingTabBarStyle.current, MaterialTheme.colorScheme.surface)

/**
 * 抽屉容器色：高不透明、非全不透明。玻璃/自定义背景下
 * alpha=[DRAWER_GLASS_ALPHA] 磨砂（透出背景图但不透下层文字），
 * 还须叠抽屉面层 tint 才保可读（左抽屉 ChatDrawer、右抽屉
 * EndModalDrawer 同一面层口径）；MIUI/默认档 alpha=1 全不透明。
 * 抽屉盖在对话内容上，低透明底会与下层文字重叠（P0）。
 */
@Composable
fun drawerContainerColor(): Color {
    // 玻璃/自定义背景下抽屉走高不透明磨砂（透出背景图但不透下层文字），
    // 此前一律实心与液态玻璃全站不一致、侧栏像贴上去的白板。
    if (com.hulicode.core.theme.LocalMiuiGlobal.current) {
        // 全局 MIUI 抽屉：有自定义背景图时（页面底透明）卡面 alpha 0.86，
        // 壁纸明确透出；无背景图维持纯色面。此前恒 0.96 再叠抽屉面层
        // 合成近实心，壁纸等于没设。
        return MaterialTheme.colorScheme.surfaceContainer.copy(
            alpha = if (MaterialTheme.colorScheme.background.alpha < 1f) 0.86f else 1f
        )
    }
    val glass = com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
        MaterialTheme.colorScheme.background.alpha < 1f
    // 0.78 时下层对话文字透过抽屉与会话列表重叠（真机截图）；抬到
    // DRAWER_GLASS_ALPHA 高不透明磨砂，折射只在抽屉面层做。
    return MaterialTheme.colorScheme.surfaceContainerHigh.copy(
        alpha = if (glass) DRAWER_GLASS_ALPHA else 1f
    )
}

/** 弹层（Dialog/BottomSheet/默认菜单）兜底面色：永远不透明，不透字。 */
@Composable
fun opaqueOverlayColor(): Color =
    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 1f)

/**
 * 子导航栏 / 分段控件长按拖动滑动切换，与主导航水滴拖动同一手感：
 * 长按住后左右拖，滑块跟手、松手吸附最近一项；普通点击不受影响。
 *
 * 必须走 Initial pass 抢先观察：此前子栏把
 * detectDragGesturesAfterLongPress 挂在容器上（Main pass），子项
 * clickable 先消费按下/长按，拖动根本触发不了（Git 等子栏长按滑不动，
 * 主导航滑块在最上层 + Initial pass 所以能滑）。这里长按成立前不消费
 * 任何事件（点击照常），长按成立后才消费后续移动/抬起，子项点击随之
 * 取消，不会拖完又误触一项。长按前抬起或移动超 touchSlop 直接放弃，
 * 不拦截页面滚动与点击。
 *
 * [onDragStart]/[onDrag] 的坐标相对挂本修饰符的布局（调用方 padding
 * 之后挂，坐标即内容区），[IntSize] 为该布局尺寸，供按项宽换算位置。
 */
fun Modifier.subNavLongPressDrag(
    enabled: Boolean = true,
    key: Any? = Unit,
    onDragStart: (position: Offset, size: IntSize) -> Unit = { _, _ -> },
    onDrag: (position: Offset, size: IntSize) -> Unit,
    onDragEnd: () -> Unit = {},
    onDragCancel: () -> Unit = {}
): Modifier = pointerInput(enabled, key) {
    if (!enabled) return@pointerInput
    awaitEachGesture {
        // requireUnconsumed=true：祖先已在 Initial pass 消费的按下
        // （如抽屉/弹层手势）不再抢；子项 clickable 在 Main pass，
        // Initial 阶段尚未消费，长按拖动照常成立。
        val down = awaitFirstDown(
            requireUnconsumed = true,
            pass = PointerEventPass.Initial
        )
        var lastPosition = down.position
        var longPressed = false
        try {
            withTimeout(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    // 第二指落下（双指滚动/缩放等）放弃长按，不抢手势。
                    if (event.changes.any { it.id != down.id && it.pressed }) {
                        return@withTimeout
                    }
                    val change = event.changes.firstOrNull { it.id == down.id }
                        ?: return@withTimeout
                    if (change.changedToUpIgnoreConsumed()) return@withTimeout
                    if ((change.position - down.position).getDistance() >
                        viewConfiguration.touchSlop
                    ) {
                        return@withTimeout
                    }
                    lastPosition = change.position
                }
            }
        } catch (e: PointerEventTimeoutCancellationException) {
            longPressed = true
        }
        if (!longPressed) return@awaitEachGesture
        onDragStart(lastPosition, size)
        var cancelled = false
        var completed = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                // 拖动中第二指落下按取消处理：继续跟第一指会在换指/
                // 双指操作时让滑块跳变，且松手吸附目标不可预测。
                if (event.changes.any { it.id != down.id && it.pressed }) {
                    cancelled = true
                    break
                }
                val change = event.changes.firstOrNull { it.id == down.id }
                if (change == null) {
                    cancelled = true
                    break
                }
                // Initial pass 消费移动/抬起：子项 clickable 的抬起
                // 已被消费不会误触点击，父级滚动也拿不到后续移动，
                // 拖动期间不滚页面；长按成立前不消费，点击/滚动照常。
                change.consume()
                if (change.changedToUpIgnoreConsumed()) break
                if (!change.pressed) {
                    cancelled = true
                    break
                }
                onDrag(change.position, size)
            }
            completed = true
        } finally {
            // pointerInput 因 key/enabled 变化或控件离场被取消时，
            // 此前 onDragCancel 永不回调，调用方 dragFraction 卡在
            // 非 NaN，滑块冻在拖动位置且 isDragging 恒真。取消路径
            // 也必须通知收尾（状态写在取消中仍可执行）。
            if (!completed || cancelled) onDragCancel() else onDragEnd()
        }
    }
}
