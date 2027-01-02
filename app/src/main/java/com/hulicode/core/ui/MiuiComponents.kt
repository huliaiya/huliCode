package com.hulicode.core.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.OverscrollConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hulicode.core.theme.LocalMiuiGlobal
import com.hulicode.core.theme.LocalMiuiTokens
import kotlin.math.pow

/** MIUI squircle（超椭圆 n≈4）形状，照 miuix 连续圆角观感自绘，不引依赖。 */
fun miuiSquircle(cornerFraction: Float = 0.32f): Shape = GenericShape { size, _ ->
    val r = minOf(size.width, size.height) * cornerFraction
    val n = 4f
    fun pt(cx: Float, cy: Float, sx: Float, sy: Float, t: Double): Offset {
        val c = kotlin.math.cos(t); val s = kotlin.math.sin(t)
        val x = cx + sx * r * kotlin.math.sign(c) * kotlin.math.abs(c).pow(2.0 / n).toFloat()
        val y = cy + sy * r * kotlin.math.sign(s) * kotlin.math.abs(s).pow(2.0 / n).toFloat()
        return Offset(x, y)
    }
    val corners = listOf(
        Triple(size.width - r, r, 1f to -1f), Triple(size.width - r, size.height - r, 1f to 1f),
        Triple(r, size.height - r, -1f to 1f), Triple(r, r, -1f to -1f)
    )
    corners.forEachIndexed { i, (cx, cy, sign) ->
        val start = -Math.PI / 2 + i * Math.PI / 2
        for (k in 0..16) {
            val p = pt(cx, cy, sign.first, sign.second, start + k / 16.0 * Math.PI / 2)
            if (i == 0 && k == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
        }
    }
    close()
}

/** MIUI 按压压暗 indication：关涟漪，按下叠 8% 黑（深色叠白）。 */
class MiuiPressIndication(private val dark: Boolean) :
    androidx.compose.foundation.Indication {
    @Composable
    override fun rememberUpdatedInstance(interactionSource: MutableInteractionSource):
        androidx.compose.foundation.IndicationInstance {
        var pressed by remember { mutableStateOf(false) }
        LaunchedEffect(interactionSource) {
            interactionSource.interactions.collect {
                pressed = it is PressInteraction.Press
            }
        }
        val color = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.08f)
        return remember(pressed) {
            object : androidx.compose.foundation.IndicationInstance {
                override fun androidx.compose.ui.graphics.drawscope.ContentDrawScope.drawIndication() {
                    drawContent()
                    if (pressed) drawRect(color)
                }
            }
        }
    }
}

/** 全局 MIUI 时注入按压压暗 + overscroll 拉伸辉光配置；非 MIUI 原样。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MiuiGlobalEffects(dark: Boolean, content: @Composable () -> Unit) {
    if (!LocalMiuiGlobal.current) { content(); return }
    CompositionLocalProvider(
        LocalIndication provides MiuiPressIndication(dark),
        LocalOverscrollConfiguration provides OverscrollConfiguration(
            glowColor = MaterialTheme.colorScheme.primary,
            drawPadding = PaddingValues(0.dp)
        ),
        content = content
    )
}

enum class AppButtonStyle { PRIMARY, SECONDARY, TEXT }

/** 按钮三式：主（蓝实色）/次（浅灰面）/文字。MIUI 档 squircle+压暗，非 MIUI 同形圆角。 */
@Composable
fun AppButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: AppButtonStyle = AppButtonStyle.PRIMARY,
    enabled: Boolean = true,
    shape: Shape? = null, colors: Any? = null, border: Any? = null,
    elevation: Any? = null, contentPadding: PaddingValues? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit
) {
    val miui = LocalMiuiGlobal.current
    val tokens = LocalMiuiTokens.current
    val cs = MaterialTheme.colorScheme
    val bg = when {
        !enabled && style == AppButtonStyle.PRIMARY -> if (miui) tokens.disabledPrimaryButton else cs.primary.copy(alpha = 0.4f)
        !enabled -> if (miui) tokens.disabledSecondary else cs.surfaceVariant.copy(alpha = 0.5f)
        style == AppButtonStyle.PRIMARY -> cs.primary
        style == AppButtonStyle.SECONDARY -> if (miui) cs.surfaceVariant else cs.secondaryContainer
        else -> Color.Transparent
    }
    val fg = when {
        !enabled && style == AppButtonStyle.PRIMARY -> if (miui) tokens.disabledOnPrimaryButton else cs.onPrimary.copy(alpha = 0.6f)
        !enabled -> if (miui) tokens.disabledOnSurface else cs.onSurface.copy(alpha = 0.4f)
        style == AppButtonStyle.PRIMARY -> cs.onPrimary
        style == AppButtonStyle.SECONDARY -> cs.onSurface
        else -> cs.primary
    }
    val shape = if (miui) miuiSquircle(0.5f) else androidx.compose.foundation.shape.RoundedCornerShape(16.dp)
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier.clip(shape).background(bg)
            .indication(interaction, if (miui) LocalIndication.current else null)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = { androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides fg) { content() } }
    )
}

@Composable
fun AppPrimaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape? = null, colors: Any? = null, border: Any? = null, elevation: Any? = null,
    contentPadding: PaddingValues? = null, interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit) =
    AppButton(onClick, modifier, AppButtonStyle.PRIMARY, enabled, shape, colors, border, elevation, contentPadding, interactionSource, content)

@Composable
fun AppSecondaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape? = null, colors: Any? = null, border: Any? = null, elevation: Any? = null,
    contentPadding: PaddingValues? = null, interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit) =
    AppButton(onClick, modifier, AppButtonStyle.SECONDARY, enabled, shape, colors, border, elevation, contentPadding, interactionSource, content)

@Composable
fun AppTextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape? = null, colors: Any? = null, border: Any? = null, elevation: Any? = null,
    contentPadding: PaddingValues? = null, interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit) =
    AppButton(onClick, modifier, AppButtonStyle.TEXT, enabled, shape, colors, border, elevation, contentPadding, interactionSource, content)

/** 自绘 Checkbox：MIUI squircle 蓝底白勾，未选灰边。 */
@Composable
fun AppCheckbox(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true, colors: Any? = null, interactionSource: MutableInteractionSource? = null) {
    val cs = MaterialTheme.colorScheme
    val tokens = LocalMiuiTokens.current
    val miui = LocalMiuiGlobal.current
    Canvas(modifier.size(22.dp)
        .semantics { role = Role.Checkbox; stateDescription = if (checked) "checked" else "unchecked" }
        .then(if (onCheckedChange != null) Modifier.clickable(enabled = enabled) { onCheckedChange(!checked) } else Modifier)) {
        val r = if (miui) size.minDimension * 0.32f else size.minDimension * 0.2f
        if (checked) {
            drawRoundRect(if (enabled) cs.primary else tokens.disabledPrimary, cornerRadius = CornerRadius(r))
            val p = Path().apply {
                moveTo(size.width * 0.24f, size.height * 0.52f)
                lineTo(size.width * 0.43f, size.height * 0.70f)
                lineTo(size.width * 0.76f, size.height * 0.30f)
            }
            drawPath(p, Color.White, style = Stroke(width = size.minDimension * 0.11f,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round))
        } else {
            drawRoundRect(if (enabled) cs.outline else tokens.disabledOnSurface,
                cornerRadius = CornerRadius(r), style = Stroke(width = 1.6.dp.toPx()))
        }
    }
}

/** 自绘 Slider：MIUI 粗轨蓝填充+白圆 thumb 带影。 */
@Composable
fun AppSlider(value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0, onValueChangeFinished: (() -> Unit)? = null, colors: Any? = null, interactionSource: MutableInteractionSource? = null) {
    val cs = MaterialTheme.colorScheme
    var widthPx by remember { mutableFloatStateOf(1f) }
    val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 0 } ?: 1f
    fun emit(x: Float) {
        var v = valueRange.start + (x / widthPx).coerceIn(0f, 1f) * span
        if (steps > 0) { val step = span / (steps + 1); v = valueRange.start + kotlin.math.round((v - valueRange.start) / step) * step }
        onValueChange(v.coerceIn(valueRange.start, valueRange.endInclusive))
    }
    Canvas(modifier.fillMaxWidth().height(28.dp)
        .semantics { role = Role.Slider }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            detectTapGestures { emit(it.x); onValueChangeFinished?.invoke() }
        }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            detectHorizontalDragGestures(onDragEnd = { onValueChangeFinished?.invoke() }) { change, _ -> emit(change.position.x) }
        }) {
        widthPx = size.width
        val frac = ((value - valueRange.start) / span).coerceIn(0f, 1f)
        val cy = size.height / 2; val trackH = 6.dp.toPx()
        drawRoundRect(cs.surfaceVariant, Offset(0f, cy - trackH / 2), Size(size.width, trackH), CornerRadius(trackH / 2))
        drawRoundRect(if (enabled) cs.primary else cs.primary.copy(alpha = 0.4f),
            Offset(0f, cy - trackH / 2), Size(size.width * frac, trackH), CornerRadius(trackH / 2))
        val cx = (size.width * frac).coerceIn(11.dp.toPx(), size.width - 11.dp.toPx())
        drawCircle(Color.Black.copy(alpha = 0.15f), 11.dp.toPx(), Offset(cx, cy + 1.dp.toPx()))
        drawCircle(Color.White, 11.dp.toPx(), Offset(cx, cy))
    }
}

/** 自绘 Chip：选中蓝浅底蓝字，未选灰面。 */
@Composable
fun AppChip(selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, colors: Any? = null, border: Any? = null, shape: Shape? = null,
    leadingIcon: (@Composable () -> Unit)? = null, label: @Composable () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = if (LocalMiuiGlobal.current) miuiSquircle(0.5f)
        else androidx.compose.foundation.shape.RoundedCornerShape(50)
    Box(modifier.clip(shape)
        .background(if (selected) cs.primary.copy(alpha = 0.14f) else cs.surfaceVariant)
        .then(if (selected) Modifier.border(1.dp, cs.primary.copy(alpha = 0.5f), shape) else Modifier)
        .clickable(enabled = enabled, onClick = onClick)
        .semantics { role = Role.Tab; stateDescription = if (selected) "selected" else "unselected" }
        .padding(horizontal = 14.dp, vertical = 8.dp)) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides if (selected) cs.primary else cs.onSurfaceVariant) { Row(verticalAlignment = Alignment.CenterVertically) { leadingIcon?.invoke(); label() } }
    }
}

/** 顶栏大标题折叠：滚动比例 0..1 时 32sp 大标题缩到 18sp 居中标题。 */
@Composable
fun MiuiCollapsingTitle(title: String, collapseFraction: Float, modifier: Modifier = Modifier) {
    val f = collapseFraction.coerceIn(0f, 1f)
    Text(title, modifier = modifier.padding(horizontal = 16.dp, vertical = (12 - 6 * f).dp),
        fontSize = (32 - 14 * f).sp, fontWeight = if (f > 0.5f) FontWeight.SemiBold else FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
}

/** 设置行彩色图标底块：MIUI squircle 彩底白图标容器。 */
@Composable
fun MiuiSettingsIconTile(color: Color, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.size(30.dp).clip(miuiSquircle(0.34f)).background(color),
        contentAlignment = Alignment.Center) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides Color.White) { content() }
    }
}
