package com.hulicode.core.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/**
 * 全站 AlertDialog 中央入口：替代裸用 Material3 [AlertDialog]。
 *
 * AlertDialog 是独立窗口，不继承主窗口 FLAG_SECURE；裸用时开启
 * 「禁止截屏录屏」也拍得到弹窗内容（凭据批准框的 host/用户名/
 * maskedSecret 等）。本入口在弹窗窗口内统一调用
 * [SecureOverlayWindowEffect] 跟随开关增删标志，调用方无需再各自
 * 接入；scripts/check-secure-overlays.mjs 对裸用弹层组件的文件
 * 报错，走本入口即转绿。
 *
 * 容器面色强制全不透明（默认 [opaqueOverlayColor]，调用方传的
 * containerColor 只取色相、alpha 钳为 1），避免玻璃主题下半透明
 * surface 透出下层文字。文案、按钮与 dismiss 行为与 Material3
 * 原样一致，参数为其子集加 icon/shape 与各 contentColor。
 */
@Composable
fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = Color.Unspecified,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties()
) {
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    val effectiveContainerColor = if (containerColor == Color.Unspecified) {
        // MIUI：miuix surfaceContainer 纯色面，与底栏弹层一致。
        if (miui) androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 1f)
        else opaqueOverlayColor()
    } else {
        containerColor.copy(alpha = 1f)
    }
    val effectiveShape = if (miui && shape == AlertDialogDefaults.shape) {
        androidx.compose.foundation.shape.RoundedCornerShape(16.dp)
    } else shape
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            // 确认按钮槽恒在弹窗窗口内组合（哪怕调用方传空按钮），
            // 在此落 FLAG_SECURE，保证每个弹窗窗口都跟随截屏开关。
            SecureOverlayWindowEffect()
            confirmButton()
        },
        modifier = modifier,
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = text,
        shape = effectiveShape,
        containerColor = effectiveContainerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = if (miui) 0.dp else tonalElevation,
        properties = properties
    )
}
