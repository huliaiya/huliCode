package com.hulicode.core.ui

import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/**
 * 全站导航类控件（主胶囊 / 子导航栏 / 分段控件 / 悬浮选择栏 / 浏览器底栏 /
 * 编辑器快捷栏分组 tab / 文件与终端 tab）的统一材质口径，与外观设置的
 * 导航栏风格一一对应，三种风格缺一不可：
 *
 * - DEFAULT：实心卡片面 + 中性灰 pill，选中文字/图标主题色；
 * - MIUI：卡片面带主题色微染 + 主题色浅底 pill + 选中加粗；
 * - LIQUID_GLASS：低透明提亮面 + 渐变高光描边 + 选中水滴 pill
 *   （比轨道更亮的半透明白，不是黑灰块；禁止外阴影透底形成灰矩形）。
 *
 * 主底部导航栏采样页面内容折射（LiquidGlassBottomBar）；页面内子栏/
 * 分段控件采样静态背景层折射（GlassBackdrop），两者都不录入自身所在
 * 内容层，无反馈环。弹层内无 Backdrop 时用本文件颜色兜底。
 * 所有导航控件都从这里取色，禁止再各处复制 FAFAFA/121212 等色值。
 */

@Composable
fun navBarIsLight(): Boolean = MaterialTheme.colorScheme.background.luminance() >= 0.5f

/** 全局液态玻璃开启时所有导航控件强制液态玻璃材质。 */
@Composable
fun effectiveNavBarStyle(style: FloatingTabBarStyle): FloatingTabBarStyle =
    if (com.hulicode.core.theme.LocalLiquidGlassGlobal.current) {
        FloatingTabBarStyle.LIQUID_GLASS
    } else style

/** 导航容器面色：液态玻璃半透明白雾，MIUI 主题色微染，默认用调用方底色。 */
@Composable
fun navBarContainerColor(style: FloatingTabBarStyle, defaultColor: Color): Color {
    val light = navBarIsLight()
    val navAlpha = com.hulicode.core.theme.LocalNavBarAlpha.current
    val effectiveStyle = effectiveNavBarStyle(style)
    val base = when (effectiveStyle) {
        FloatingTabBarStyle.LIQUID_GLASS ->
            // 只做低透明提亮，背景图要透出来；0.55 白雾会整块发白。
            if (light) Color.White.copy(alpha = 0.28f)
            else Color.Black.copy(alpha = 0.32f)
        FloatingTabBarStyle.MIUI ->
            MaterialTheme.colorScheme.primary.copy(alpha = if (light) 0.05f else 0.10f)
                .compositeOver(defaultColor)
        FloatingTabBarStyle.DEFAULT -> defaultColor
    }
    return if (navAlpha >= 1f) base else base.copy(alpha = base.alpha * navAlpha)
}

/** 选中 pill 底色：默认中性灰，MIUI 主题色浅底，液态玻璃水滴低透明。 */
@Composable
fun navBarPillColor(style: FloatingTabBarStyle, selected: Boolean): Color {
    if (!selected) return Color.Transparent
    val light = navBarIsLight()
    val effectiveStyle = effectiveNavBarStyle(style)
    return when (effectiveStyle) {
        FloatingTabBarStyle.MIUI -> MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
        FloatingTabBarStyle.LIQUID_GLASS ->
            // 水滴滑块比轨道亮：浅色半透明白，深色白提亮。
            // 此前浅色黑 10% 叠白轨道就是截图里的大灰胶囊。
            if (light) Color.White.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.20f)
        FloatingTabBarStyle.DEFAULT -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    }
}

/** 选中文字/图标色：三风格统一主题色（与主胶囊一致）。 */
@Composable
fun navBarSelectedContentColor(): Color = MaterialTheme.colorScheme.primary

/** 液态玻璃高光描边渐变：上亮下暗，模拟玻璃边缘反光。 */
fun navBarGlassBorderBrush(light: Boolean): Brush = Brush.verticalGradient(
    if (light) {
        listOf(
            Color.White.copy(alpha = 0.85f),
            Color.White.copy(alpha = 0.25f),
            Color.Black.copy(alpha = 0.10f)
        )
    } else {
        listOf(
            Color.White.copy(alpha = 0.38f),
            Color.White.copy(alpha = 0.10f),
            Color.Black.copy(alpha = 0.35f)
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
        FloatingTabBarStyle.LIQUID_GLASS -> border(1.dp, navBarGlassBorderBrush(light), shape)
        FloatingTabBarStyle.MIUI -> border(
            0.5.dp,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
            shape
        )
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
    if (!selected || (style != FloatingTabBarStyle.LIQUID_GLASS &&
            !com.hulicode.core.theme.LocalLiquidGlassGlobal.current)) return this
    return border(1.dp, navBarGlassBorderBrush(navBarIsLight()), shape)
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
