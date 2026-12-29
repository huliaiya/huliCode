package com.hulicode.core.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetDefaults
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.hulicode.core.theme.Spacing

/**
 * 修复 Material3 ModalBottomSheet 已知 bug（issuetracker 486562294）：
 * 内容接近全屏高度且有可滚动区域时，快速上滑 fling 到内容边界，未消费的向上速度会传给
 * sheet 的拖拽状态，导致 sheet 反复「向下拖动再弹回」振荡。
 *
 * 挂到可滚动内容外层：sheet 已完全展开时吞掉惯性动画每帧的剩余竖向位移与向上的剩余速度，
 * 避免驱动 sheet 的 AnchoredDraggableState；仅在子滚动消费后拦截，保留内容惯性和手指拖动。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberSheetFlingFix(sheetState: SheetState): NestedScrollConnection =
    remember(sheetState) {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset =
                if (source == NestedScrollSource.SideEffect &&
                    (sheetState.currentValue == SheetValue.Expanded || sheetState.targetValue == SheetValue.Expanded)
                ) {
                    // 惯性每帧的剩余位移也会驱动底栏；只拦截结束速度无法阻止边界处的往返振荡。
                    Offset(0f, available.y)
                } else {
                    Offset.Zero
                }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                if ((sheetState.currentValue == SheetValue.Expanded || sheetState.targetValue == SheetValue.Expanded) && available.y < 0f) {
                    available
                } else {
                    Velocity.Zero
                }
        }
    }

/**
 * 自适应模态底栏/弹窗：
 * - 紧凑屏幕（手机竖屏、窄分屏等，< 600dp）：呈现为标准贴底 [ModalBottomSheet]，保留下拉手势与拖拽手柄，
 *   并内置 [rememberSheetFlingFix] 杜绝快速滑动到边界时的抽搐振荡；
 * - 宽屏/平板（>= 600dp）：默认呈现为居中模态 [Dialog]；[alwaysBottom] 为真时仍使用贴底样式。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdaptiveModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    shape: Shape = BottomSheetDefaults.ExpandedShape,
    // 弹层默认面色不透明兜底：不吃全局玻璃半透明 surface，避免透字。
    containerColor: Color = opaqueOverlayColor(),
    contentColor: Color = contentColorFor(containerColor),
    tonalElevation: Dp = BottomSheetDefaults.Elevation,
    scrimColor: Color = BottomSheetDefaults.ScrimColor,
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    contentWindowInsets: @Composable () -> WindowInsets = { BottomSheetDefaults.windowInsets },
    properties: ModalBottomSheetProperties = ModalBottomSheetDefaults.properties,
    sheetGesturesEnabled: Boolean = true,
    dialogMaxWidth: Dp = 560.dp,
    alwaysBottom: Boolean = false,
    // 全局材质弹层：默认开启，全站底部弹层（模型选择、终端设置等
    // 85 处调用）统一跟随——全局液态玻璃时容器走与弹出菜单玻璃一致
    // 的高不透明主题磨砂面（0.94）+ 高光描边，独立窗口跨窗口采样
    // 主窗口 Backdrop 不可靠，不冒充真折射，下层文字不透上来；
    // 全局 MIUI 时 miuix surfaceContainer 纯色面。都关时原样，
    // 调用方自带 containerColor 只在都关时生效。确需例外才传 false。
    globalMaterialSheet: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val miuiGlobal = com.hulicode.core.theme.LocalMiuiGlobal.current
    val glassGlobal = com.hulicode.core.theme.LocalLiquidGlassGlobal.current &&
        !miuiGlobal
    val effectiveContainerColor = when {
        !globalMaterialSheet -> containerColor
        miuiGlobal -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 1f)
        glassGlobal -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
        else -> containerColor
    }
    if (alwaysBottom || isCompactWidth()) {
        val flingFix = rememberSheetFlingFix(sheetState)
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            sheetState = sheetState,
            shape = shape,
            containerColor = effectiveContainerColor.copy(
                alpha = maxOf(effectiveContainerColor.alpha, if (globalMaterialSheet && glassGlobal) 0.94f else 0.96f)
            ),
            contentColor = contentColor,
            tonalElevation = tonalElevation,
            scrimColor = scrimColor,
            dragHandle = dragHandle,
            contentWindowInsets = contentWindowInsets,
            properties = properties,
            sheetGesturesEnabled = sheetGesturesEnabled
        ) {
            // 独立窗口内清掉背景 Backdrop：跨窗口采样主窗口 GraphicsLayer
            // 不可靠，弹层内玻璃控件走同材质兜底（见 GlassBackdrop）。
            CompositionLocalProvider(LocalGlassBackdrop provides null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (globalMaterialSheet && glassGlobal) Modifier.border(
                                1.dp,
                                navBarGlassBorderBrush(
                                    MaterialTheme.colorScheme.background.luminance() >= 0.5f
                                ),
                                shape
                            ) else Modifier
                        )
                        .nestedScroll(flingFix)
                ) {
                    content()
                }
            }
        }
    } else {
        Dialog(
            onDismissRequest = onDismissRequest,
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = modifier
                    .widthIn(min = 280.dp, max = dialogMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xl)
                    .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.85f).dp),
                // 弹窗圆角跟随卡片圆角设置（下限 16dp 保弹层辨识）。
                shape = RoundedCornerShape(
                    maxOf(16f, com.hulicode.core.theme.LocalCardCornerRadiusDp.current).dp
                ),
                color = effectiveContainerColor.copy(
                    alpha = maxOf(effectiveContainerColor.alpha, if (globalMaterialSheet && glassGlobal) 0.94f else 0.96f)
                ),
                contentColor = contentColor,
                tonalElevation = tonalElevation
            ) {
                CompositionLocalProvider(LocalGlassBackdrop provides null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (globalMaterialSheet && glassGlobal) Modifier.border(
                                1.dp,
                                navBarGlassBorderBrush(
                                    MaterialTheme.colorScheme.background.luminance() >= 0.5f
                                ),
                                RoundedCornerShape(
                                    maxOf(16f, com.hulicode.core.theme.LocalCardCornerRadiusDp.current).dp
                                )
                                ) else Modifier
                            )
                            .padding(top = Spacing.md)
                ) {
                        content()
                    }
                }
            }
        }
    }
}
