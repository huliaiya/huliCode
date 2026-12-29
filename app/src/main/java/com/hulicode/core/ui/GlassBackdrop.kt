package com.hulicode.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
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
    // Kyant lens 只支持 CornerBasedShape，非此类 shape 传入会在绘制期抛
    // UnsupportedOperationException（rc.9 抽屉 RectangleShape 真机崩溃）。
    // RectangleShape 归一为 0 圆角（轮廓不变、保留 lens）；其他非
    // CornerBasedShape（如 GenericShape）保留原轮廓、降级为无 lens。
    val lensSupported = shape is CornerBasedShape || shape == RectangleShape
    val backdropShape = if (shape == RectangleShape) RoundedCornerShape(0.dp) else shape
    return if (backdrop != null) {
        this.then(surfaceAlpha).then(
        // 卡片/轨道类同样真折射：此前弱档只 blur(6dp) 无 lens，叠高 tint
        // 就是白毛玻璃（rc.8 首页/对话/设置卡片）；现照 Kyant0 卡片配方
        // vibrancy + blur(2dp) + lens，强度略低于滑块水滴。
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { backdropShape },
            effects = {
                vibrancy()
                blur(2f.dp.toPx())
                if (lensSupported) {
                    lens(
                        (if (strongRefraction) 12f else 10f).dp.toPx() * lensScale,
                        (if (strongRefraction) 24f else 20f).dp.toPx() * lensScale
                    )
                }
            },
            highlight = {
                if (strongRefraction) Highlight.Default
                else Highlight.Default.copy(alpha = 0.85f)
            },
            shadow = { Shadow(alpha = if (strongRefraction) 0.35f else 0.20f) },
            innerShadow = {
                InnerShadow(radius = 6.dp, alpha = if (strongRefraction) 0.25f else 0.18f)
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

/**
 * 全局卡片面：全局液态玻璃开时采样背景真折射（低 tint，卡片透明度滑块
 * 只在 0.06~0.26 间调提亮，不再默认 0.70 白雾）；全局 MIUI 开时照
 * compose-miuix-ui/miuix 的 Card 配方（CardDefaults.CornerRadius=16dp、
 * defaultColors=surfaceContainer 纯色面、squircleSurface 无描边无主题色
 * 微染，靠页面灰底与白卡的明度差分层）；两者都关时用调用方默认卡面色。
 * 此前 MIUI 卡面叠 primary 7% 微染 + primary 18% 描边 + 3dp 阴影 +
 * 至少 20dp 圆角，是凭印象的「主题色卡片」，与 HyperOS 中性面不符。
 * 两开关互斥（仓库层保证），异常双开时 MIUI 优先，与主题层一致。
 */
@Composable
fun Modifier.globalCardSurface(shape: Shape, defaultColor: Color): Modifier {
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    val glass = com.hulicode.core.theme.LocalLiquidGlassGlobal.current
    return when {
        miui -> shadow(
            // miuix Card 无外阴影；只留 1dp 极淡影在自定义背景图上分层。
            elevation = 1.dp,
            shape = shape,
            ambientColor = Color.Black.copy(alpha = 0.05f),
            spotColor = Color.Black.copy(alpha = 0.05f)
        ).clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 1f))
        glass -> liquidGlassSurface(
            shape,
            tintAlpha = 0.06f + 0.20f * com.hulicode.core.theme.LocalCardAlpha.current,
            strongRefraction = false
        )
        else -> clip(shape).background(defaultColor)
    }
}

/** 全局 MIUI 时卡片圆角照 miuix CardDefaults.CornerRadius 固定 16dp，其余用调用方圆角。 */
@Composable
fun globalCardCornerDp(defaultDp: Float): Float =
    if (com.hulicode.core.theme.LocalMiuiGlobal.current) 16f else defaultDp
