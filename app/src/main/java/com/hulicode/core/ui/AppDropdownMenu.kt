package com.hulicode.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBoxScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.LocalPopupMenuMaterial
import com.hulicode.core.theme.PopupMenuMaterial

/**
 * 全站弹出菜单统一入口，禁止再直接用 Material3 DropdownMenu /
 * ExposedDropdownMenu：材质由外观主题「弹出菜单材质」决定。
 *
 * - 玻璃（默认）：半透明毛玻璃面 + 1dp 渐变高光描边 + 大圆角。
 *   菜单在独立 Popup 窗口，跨窗口采样主窗口 Backdrop 做真折射/模糊
 *   不可靠（坐标与生命周期），所以用全不透明主题磨砂面：
 *   下层文字不会透上来与菜单文字重叠（0.88 纯白面在对话顶栏菜单
 *   截图里仍透字，且不跟主题色；全局玻璃曾把 surfaceContainer
 *   压到 0.5 更甚）。
 * - 默认：Material3 形状/阴影，但面色强制不透明兜底（主题
 *   surfaceContainerHigh），不吃全局玻璃的半透明容器色。
 */
@Composable
fun AppDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    if (!miui && LocalPopupMenuMaterial.current == PopupMenuMaterial.GLASS) {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            shape = RoundedCornerShape(16.dp),
            containerColor = popupMenuGlassColor(),
            tonalElevation = 0.dp,
            shadowElevation = 4.dp,
            border = BorderStroke(0.75.dp, navBarGlassBorderBrush(popupMenuIsLight())),
            // Popup 独立窗口不继承主窗口 FLAG_SECURE，跟随开关增删。
            content = {
                SecureOverlayWindowEffect()
                // Popup 独立窗口：清掉主窗口 Backdrop，菜单内玻璃控件走磨砂兜底。
                OverlayGlassContent { content() }
            }
        )
    } else {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            // MIUI：miuix surfaceContainer 纯色面 + 16dp 圆角，与底栏弹层一致。
            shape = RoundedCornerShape(if (miui) 16.dp else 4.dp),
            containerColor = if (miui) {
                MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 1f)
            } else opaqueOverlayColor(),
            tonalElevation = 0.dp,
            shadowElevation = if (miui) 2.dp else 8.dp,
            content = {
                SecureOverlayWindowEffect()
                OverlayGlassContent { content() }
            }
        )
    }
}

/** Exposed 版（带输入框锚点的下拉），材质口径与 [AppDropdownMenu] 一致。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExposedDropdownMenuBoxScope.AppExposedDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    if (!miui && LocalPopupMenuMaterial.current == PopupMenuMaterial.GLASS) {
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            shape = RoundedCornerShape(16.dp),
            containerColor = popupMenuGlassColor(),
            tonalElevation = 0.dp,
            shadowElevation = 4.dp,
            border = BorderStroke(0.75.dp, navBarGlassBorderBrush(popupMenuIsLight())),
            // Popup 独立窗口不继承主窗口 FLAG_SECURE，跟随开关增删。
            content = {
                SecureOverlayWindowEffect()
                // Popup 独立窗口：清掉主窗口 Backdrop，菜单内玻璃控件走磨砂兜底。
                OverlayGlassContent { content() }
            }
        )
    } else {
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            containerColor = opaqueOverlayColor(),
            tonalElevation = 0.dp,
            // Popup 独立窗口不继承主窗口 FLAG_SECURE，跟随开关增删。
            content = {
                SecureOverlayWindowEffect()
                // Popup 独立窗口：清掉主窗口 Backdrop，菜单内玻璃控件走磨砂兜底。
                OverlayGlassContent { content() }
            }
        )
    }
}

@Composable
private fun popupMenuIsLight(): Boolean =
    MaterialTheme.colorScheme.background.luminance() >= 0.5f

/**
 * 玻璃菜单面色：跟主题色的 surfaceContainerHigh 磨砂面，全不透明。
 * 不再用纯白（不跟主题色、0.88 仍透下层对话文字）；alpha 强制抬回，
 * 不吃全局液态玻璃对容器色的任何压低。
 */
@Composable
private fun popupMenuGlassColor(): Color =
    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 1f)
