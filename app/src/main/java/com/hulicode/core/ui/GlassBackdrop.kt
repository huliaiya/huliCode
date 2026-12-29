package com.hulicode.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow

/**
 * 页面背景（底色 + 自定义背景图）的 Backdrop 录入层，由 MainActivity 注入。
 *
 * 按 Kyant0/AndroidLiquidGlass 的配对用法：被折射的背景单独录入
 * （Modifier.layerBackdrop），玻璃控件在内容层用 Modifier.drawBackdrop
 * 采样它。背景层是静态的（不随滚动/流式输出变化），录入成本与页面
 * 内容无关，不重蹈对话页全屏内容录入层每帧离屏重录的卡顿/闪退；
 * 主底部胶囊仍单独采样页面内容（见 LiquidGlassBottomBar）。
 *
 * 弹层（ModalBottomSheet/Dialog 独立窗口）内会把此值清掉：跨窗口采样
 * 主窗口的 GraphicsLayer 坐标与生命周期都不可靠，弹层内玻璃控件改用
 * [liquidGlassSurface] 的同材质兜底（半透明 + 高光描边），不冒充折射。
 */
val LocalGlassBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * 液态玻璃面：有背景 Backdrop 时真采样折射（上游 LiquidButton 配方
 * vibrancy + blur(2dp) + lens(12dp, 24dp)，tint 只做低透明提亮，
 * 不是整块白雾盖住背景）；无 Backdrop（弹层/预览）时退化为半透明
 * 白/黑面 + 渐变高光描边。调用方不要再叠 .background(白雾) 或
 * 大阴影，否则又变回灰胶囊/白覆盖。
 *
 * @param tintAlpha 折射之上的提亮层不透明度，轨道类取低值、滑块取高值。
 * @param lensScale 折射强度倍率，滑块/水滴取 >1，容器取 1。
 */
@Composable
fun Modifier.liquidGlassSurface(
    shape: Shape,
    tintAlpha: Float = 0.25f,
    lensScale: Float = 1f,
    alphaScale: Float = 1f,
    strongRefraction: Boolean = true
): Modifier {
    val backdrop = LocalGlassBackdrop.current
    val light = MaterialTheme.colorScheme.background.luminance() >= 0.5f
    val tint = if (light) Color.White.copy(alpha = tintAlpha * alphaScale)
    else Color.Black.copy(alpha = tintAlpha * alphaScale)
    // alphaScale 是导航透明度：必须作用于整个折射面，只乘 tint 时采样层仍不透明、滑块像没用。
    val surfaceAlpha = if (alphaScale < 1f) Modifier.graphicsLayer { alpha = alphaScale.coerceIn(0.25f, 1f) } else Modifier
    return if (backdrop != null) {
        this.then(surfaceAlpha).then(
        // 性能分级：逐卡/轨道类只做 vibrancy+blur，滑块/水滴才强折射。
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                vibrancy()
                blur(if (strongRefraction) 2f.dp.toPx() else 6f.dp.toPx())
                if (strongRefraction) {
                    lens(12f.dp.toPx() * lensScale, 24f.dp.toPx() * lensScale)
                }
            },
            highlight = {
                if (strongRefraction) Highlight.Default
                else Highlight.Default.copy(alpha = 0.5f)
            },
            shadow = { Shadow(alpha = if (strongRefraction) 0.35f else 0.12f) },
            innerShadow = {
                InnerShadow(radius = 6.dp, alpha = if (strongRefraction) 0.25f else 0.10f)
            },
            onDrawSurface = { drawRect(tint) }
        ))
    } else {
        // 无 Backdrop 兜底（弹层/抽屉内）：高不透明主题面，不透字；
        // 此前深色只给白 15% 左右，下层文字直接透上来。
        clip(shape)
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                    alpha = ((tintAlpha + 0.62f) * alphaScale).coerceIn(0.25f, 0.96f)
                )
            )
            .border(1.dp, navBarGlassBorderBrush(light), shape)
    }
}
