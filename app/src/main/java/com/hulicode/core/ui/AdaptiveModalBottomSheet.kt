package com.hulicode.core.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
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
    // 容器面色：Unspecified 表示调用方未指定，走下方默认（全不透明）。
    // 调用方显式传值（含 alpha）原样生效，不再被全局材质覆盖——
    // 此前玻璃档把凭据弹层传的 alpha=1f 覆盖成半透明面透字。
    containerColor: Color = Color.Unspecified,
    // Unspecified 时按最终容器色推导，口径与此前 contentColorFor 一致。
    contentColor: Color = Color.Unspecified,
    tonalElevation: Dp = BottomSheetDefaults.Elevation,
    scrimColor: Color = BottomSheetDefaults.ScrimColor,
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    contentWindowInsets: @Composable () -> WindowInsets = { BottomSheetDefaults.windowInsets },
    properties: ModalBottomSheetProperties = ModalBottomSheetDefaults.properties,
    sheetGesturesEnabled: Boolean = true,
    dialogMaxWidth: Dp = 560.dp,
    alwaysBottom: Boolean = false,
    // 全局材质弹层：默认开启，全站底部弹层（模型选择、终端设置等
    // 84 处调用）统一跟随——全局液态玻璃时容器走全不透明磨砂面 +
    // 高光描边（独立窗口跨窗口采样主窗口 Backdrop 不可靠，不冒充
    // 真折射；0.92 档仍透下层文字，故默认面 alpha 恒 1，玻璃感靠
    // 高光描边与色阶，不靠半透明）；全局 MIUI 时 miuix
    // surfaceContainer 纯色面。调用方显式传 containerColor 时以
    // 调用方为准（含 alpha），全局材质只补高光描边。确需例外才传
    // false 关掉全局材质跟随。
    globalMaterialSheet: Boolean = true,
    // 凭据/敏感内容弹层（凭证编辑、OAuth、备份目标、自定义请求头、
    // SSH 主机密钥等）：容器 alpha 强制 1，无论调用方传的面色多透
    // 都不透下层文字；高光描边保留。
    sensitiveContent: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val miuiGlobal = com.hulicode.core.theme.LocalMiuiGlobal.current
    val glassGlobal = com.hulicode.core.theme.LocalLiquidGlassGlobal.current &&
        !miuiGlobal
    val baseContainerColor = when {
        // 全透明面色视为未指定：settingsPageBackground() 在全局液态玻璃/
        // 自定义壁纸时 alpha=0（页面透背景靠它），被当弹层容器色传入时
        // 整面全透明、下层对话文字直接透进弹层与模型行重叠（换模型弹层
        // 实测）。有意半透明（alpha>0）仍按调用方原样生效。
        // 显式面色只取色相、alpha 钳 1：surface 玻璃档 alpha=0.97、
        // cardSurface 低至 0.20，原样生效会透下层文字（供应商测试详情/
        // 原始输出弹层实测），与 AppAlertDialog 同口径恒不透明。
        containerColor != Color.Unspecified && containerColor.alpha > 0f ->
            containerColor.copy(alpha = 1f)
        globalMaterialSheet && miuiGlobal ->
            MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 1f)
        // 默认全不透明不透字；玻璃折射感由下方高光描边保留。
        globalMaterialSheet && glassGlobal -> opaqueOverlayColor()
        else -> opaqueOverlayColor()
    }
    val effectiveContainerColor = if (sensitiveContent) {
        baseContainerColor.copy(alpha = 1f)
    } else {
        baseContainerColor
    }
    val effectiveContentColor = if (contentColor != Color.Unspecified) {
        contentColor
    } else {
        contentColorFor(effectiveContainerColor.copy(alpha = 1f))
    }
    // 高光描边只画在弹层容器外缘一层：此前画在内层 Column 上，
    // 顶弧落在拖拽手柄下方、侧边线与 sheet 外框并行，成双框观感。
    val compactSheet = alwaysBottom || isCompactWidth()
    val glassBorderModifier = if (globalMaterialSheet && glassGlobal) {
        Modifier.border(
            0.75.dp,
            navBarGlassBorderBrush(
                MaterialTheme.colorScheme.background.luminance() >= 0.5f
            ),
            if (compactSheet) shape else RoundedCornerShape(
                maxOf(16f, com.hulicode.core.theme.LocalCardCornerRadiusDp.current).dp
            )
        )
    } else {
        Modifier
    }
    if (compactSheet) {
        val flingFix = rememberSheetFlingFix(sheetState)
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            modifier = modifier.then(glassBorderModifier),
            sheetState = sheetState,
            // MIUI 顶角固定 16dp（miuix），不吃卡片圆角滑块。
            shape = if (miuiGlobal && shape == BottomSheetDefaults.ExpandedShape) {
                RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            } else shape,
            containerColor = effectiveContainerColor,
            contentColor = effectiveContentColor,
            tonalElevation = 0.dp,
            scrimColor = scrimColor,
            dragHandle = dragHandle,
            contentWindowInsets = contentWindowInsets,
            properties = properties,
            sheetGesturesEnabled = sheetGesturesEnabled
        ) {
            // 底栏是独立窗口，主窗口 FLAG_SECURE 不传播：跟随开关给本窗口增删。
            SecureOverlayWindowEffect()
            // 独立窗口内清掉背景 Backdrop：跨窗口采样主窗口 GraphicsLayer
            // 不可靠，弹层内玻璃控件走同材质兜底（见 GlassBackdrop）。
            CompositionLocalProvider(LocalGlassBackdrop provides null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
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
            // 宽屏 Dialog 分支同样是独立窗口，标志口径与贴底分支一致。
            SecureOverlayWindowEffect()
            Surface(
                modifier = modifier
                    .widthIn(min = 280.dp, max = dialogMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xl)
                    .then(glassBorderModifier)
                    .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.85f).dp),
                // 弹窗圆角跟随卡片圆角设置（下限 16dp 保弹层辨识）。
                shape = RoundedCornerShape(
                    if (miuiGlobal) 16.dp
                    else maxOf(12f, com.hulicode.core.theme.LocalCardCornerRadiusDp.current).dp
                ),
                color = effectiveContainerColor,
                contentColor = effectiveContentColor,
                tonalElevation = tonalElevation
            ) {
                CompositionLocalProvider(LocalGlassBackdrop provides null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            // 宽屏 Dialog 分支此前忽略 contentWindowInsets，
                            // 表单底栏会被键盘盖住下半；与贴底分支同口径避让。
                            .imePadding()
                            .padding(top = Spacing.md)
                    ) {
                        content()
                    }
                }
            }
        }
    }
}
