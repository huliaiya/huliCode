package com.hulicode.core.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalLayoutDirection
import kotlin.math.roundToInt
import com.hulicode.core.theme.semanticColors

/**
 * 分段控件：材质与选中态跟随外观设置的导航栏风格
 * （[LocalFloatingTabBarStyle]），与主导航 / 子导航保持一致，三风格齐全：
 * - DEFAULT：中性灰轨道 + 白色（深色下为抬起灰）滑块 + 主题色选中字；
 * - MIUI：照 miuix TabRow——高 42dp、圆角 12dp（非胶囊）、轨道 surface、
 *   选中 surfaceContainer 白面 + onBackground 加粗字，未选中 60% 灰字；
 * - LIQUID_GLASS：轨道/滑块采样背景层真折射（GlassBackdrop，
 *   上游 LiquidButton 的 vibrancy+blur+lens 配方），滑块是比轨道亮的
 *   水滴而不是灰胶囊；弹层内无 Backdrop 时半透明白面兜底。
 *
 * 轨道与滑块均为胶囊圆角；滑块禁止外阴影——半透明滑块下方的阴影会
 * 透底成一块偏移的灰矩形（侧栏「会话 / 文件」曾因此看起来错位盖字）。
 * 滑块位移按分段 fraction 动画再乘当前段宽，容器宽度变化（抽屉动画 /
 * 旋转 / 分屏）时不从旧宽度位置追赶错位。
 *
 * 长按后可左右拖动滑块滑动切换（与主导航水滴同手感，三风格含全局
 * 液态玻璃开启时一致），拖动中实时切到最近段、松手吸附；普通点击不变。
 *
 * [enabled] == false 时锁定当前选中段：整体置灰且不可点击（用于创建后
 * 不可更改的选项，如容器的本地/远程模式），滑块仍停留在选中位置。
 */
@Composable
fun SegmentedTabs(
    selected: Int,
    labels: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selectedContentColor: Color = Color.Unspecified
) {
    val style = effectiveNavBarStyle(LocalFloatingTabBarStyle.current)
    val safeSelected = selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
    val miui = style == FloatingTabBarStyle.MIUI
    // miuix TabRowColors：轨道 surface、选中面 surfaceContainer，只差一档明度。
    val trackColor = if (miui) {
        // MIUI 轨道同乘导航透明度（此前恒不透明、滑杆无效）。
        (if (navBarIsLight()) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainer).let {
            it.copy(alpha = it.alpha * com.hulicode.core.theme.LocalNavBarAlpha.current)
        }
    } else {
        navBarContainerColor(style, MaterialTheme.semanticColors.mutedSurface)
    }
    val thumbColor = when (style) {
        FloatingTabBarStyle.DEFAULT ->
            if (navBarIsLight()) MaterialTheme.semanticColors.cardSurface
            else MaterialTheme.semanticColors.capsuleSurface
        FloatingTabBarStyle.MIUI ->
            (if (navBarIsLight()) MaterialTheme.colorScheme.surfaceContainer
            else MaterialTheme.colorScheme.secondaryContainer).let {
                it.copy(alpha = it.alpha * com.hulicode.core.theme.LocalNavBarAlpha.current)
            }
        else -> navBarPillColor(style, selected = true)
    }
    val resolvedSelectedColor = when {
        selectedContentColor.isSpecified -> selectedContentColor
        else -> navBarSelectedContentColor()
    }
    // miuix TabRowCornerRadius=12dp、contour 圆角 8dp；其余风格胶囊。
    val trackShape = if (miui) RoundedCornerShape(12.dp) else RoundedCornerShape(50)
    // miuix contour 圆角 8dp（轨道 12dp、内边距 3dp 时几何内圆角约 9dp，
    // 取官方 8dp 与 TabRow 配方一致）。
    val thumbShape = if (miui) RoundedCornerShape(8.dp) else RoundedCornerShape(50)

    val liquid = style == FloatingTabBarStyle.LIQUID_GLASS
    val navAlpha = com.hulicode.core.theme.LocalNavBarAlpha.current
    val latestSelected by rememberUpdatedState(safeSelected)
    val latestOnSelect by rememberUpdatedState(onSelect)
    var dragFraction by remember { mutableFloatStateOf(Float.NaN) }
    val isDragging = !dragFraction.isNaN()
    // RTL 下 Row 从右往左排，offset/拖动 x 仍以左为原点：逻辑序号与
    // 视觉位置互为镜像，不换算滑块会停在对面段、拖动方向也反。
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun handleDrag(positionX: Float, trackWidthPx: Int) {
        if (labels.size <= 1 || trackWidthPx <= 0) return
        val visualFraction = (positionX / (trackWidthPx.toFloat() / labels.size) - 0.5f)
            .coerceIn(0f, labels.lastIndex.toFloat())
        val fraction = if (isRtl) labels.lastIndex - visualFraction else visualFraction
        dragFraction = fraction
        val target = fraction.roundToInt().coerceIn(0, labels.lastIndex)
        if (target != latestSelected) latestOnSelect(target)
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            // 大字体：高度随 fontScale 放大（上限 1.6），固定 42dp 会裁字/压触控区。
            .height(42.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f))
            .then(
                if (liquid) Modifier.liquidGlassSurface(
                    trackShape, tintAlpha = 0.18f, alphaScale = navAlpha,
                    strongRefraction = false, highlightAlphaScale = 0.6f
                )
                else Modifier.clip(trackShape).background(trackColor)
                    .navBarBorder(style, trackShape)
            )
            .padding(3.dp)
            .subNavLongPressDrag(
                enabled = enabled && labels.size > 1,
                key = labels,
                onDragStart = { position, size -> handleDrag(position.x, size.width) },
                onDrag = { position, size -> handleDrag(position.x, size.width) },
                onDragEnd = { dragFraction = Float.NaN },
                onDragCancel = { dragFraction = Float.NaN }
            )
            .alpha(if (enabled) 1f else 0.55f)
    ) {
        val segmentWidth = if (labels.isEmpty()) maxWidth else maxWidth / labels.size
        val thumbFraction by animateFloatAsState(
            targetValue = if (isDragging) dragFraction else safeSelected.toFloat(),
            animationSpec = if (isDragging) {
                tween(0)
            } else if (miui) {
                // A4：MIUI 滑块照 miuix 同族弹簧（TrackColorSpring
                // dampingRatio 0.99 / stiffness 438.6），近临界阻尼无过冲。
                spring(dampingRatio = 0.99f, stiffness = 438.6f)
            } else {
                spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)
            },
            label = "segmented-thumb"
        )
        if (labels.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .offset(
                        x = segmentWidth *
                            if (isRtl) (labels.lastIndex - thumbFraction) else thumbFraction
                    )
                    .width(segmentWidth)
                    .fillMaxHeight()
                    .graphicsLayer {
                        // 与主导航水滴拖动一致的微放大，松手恢复。
                        scaleX = if (isDragging) 1.05f else 1f
                        scaleY = if (isDragging) 0.98f else 1f
                    }
                    .then(
                        if (liquid) {
                            // 父轨道 graphicsLayer 已乘 navAlpha，滑块不再乘（防三叠）。
                            Modifier.liquidGlassSurface(
                                thumbShape, tintAlpha = 0.38f, lensScale = 1.4f,
                                highlightAlphaScale = 0.55f
                            )
                        } else {
                            Modifier.clip(thumbShape).background(thumbColor)
                                .navBarPillBorder(style, thumbShape, selected = true)
                        }
                    )
            )
        }
        Row(modifier = Modifier.fillMaxSize().selectableGroup()) {
            labels.forEachIndexed { index, label ->
                val isSelected = safeSelected == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(thumbShape)
                        .then(
                            if (enabled) {
                                // 无障碍：分段是 Tab 语义并报选中状态，
                                // 此前裸 clickable 读屏分不清当前段。
                                Modifier.selectable(
                                    selected = isSelected,
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Tab
                                ) { onSelect(index) }
                            } else {
                                Modifier
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = when {
                            isSelected && style == FloatingTabBarStyle.MIUI -> FontWeight.Bold
                            isSelected -> FontWeight.SemiBold
                            else -> FontWeight.Normal
                        },
                        color = if (isSelected) {
                            resolvedSelectedColor
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
