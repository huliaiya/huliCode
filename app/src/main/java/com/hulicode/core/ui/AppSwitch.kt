package com.hulicode.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/**
 * 全局统一的精致紧凑型开关组件：
 * - 紧凑尺寸（42.dp × 24.dp），告别 Material 3 默认 Switch 的笨重厚重感；
 * - 纯白微阴影圆形滑块 + 丝滑平移动画；
 * - 浅色模式为品牌蓝 / 柔和浅灰轨道；深色模式为亮蓝 / 暗灰蓝轨道。
 */
@Composable
fun AppSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() }
) {
    val isLight = MaterialTheme.colorScheme.background.luminance() > 0.5f
    // 全局 MIUI 时照 miuix Switch：49x28dp 轨道、20dp 白滑块、4dp 内边距、
    // 21dp 行程；未选轨道 secondary（浅 #E6E6E6 / 深 #505050），选中 primary。
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current

    // 轨道颜色
    val miuiTokens = com.hulicode.core.theme.LocalMiuiTokens.current
    val targetTrackColor = when {
        // A1/A2：MIUI 禁用态照 miuix disabledPrimary/disabledSecondary，
        // 不再整控件 alpha 0.4（滑块也跟着透、深色下发脏）。
        miui && !enabled && checked -> miuiTokens.disabledPrimary
        miui && !enabled -> miuiTokens.disabledSecondary
        checked -> MaterialTheme.colorScheme.primary
        miui -> MaterialTheme.colorScheme.secondary
        isLight -> Color(0xFFE2E8F0)
        else -> Color(0xFF334155)
    }
    val animatedTrackColor by animateColorAsState(
        targetValue = targetTrackColor,
        // miuix TrackColorSpring: dampingRatio 0.99 / stiffness 438.6。
        animationSpec = if (miui) {
            spring(dampingRatio = 0.99f, stiffness = 438.6f)
        } else {
            tween(durationMillis = 200)
        },
        label = "switchTrackColor"
    )

    // 滑块颜色
    val thumbColor = when {
        miui && !enabled && checked -> miuiTokens.disabledOnPrimary
        isLight -> Color.White
        else -> Color(0xFFF8FAFC)
    }

    // 滑块位移：默认轨道宽 42dp/内边距 2dp（2->20dp）；
    // MIUI 轨道宽 49dp/内边距 4dp/行程 21dp（4->25dp，miuix ThumbStart/ThumbTravel）。
    val thumbOffset by animateDpAsState(
        targetValue = when {
            miui && checked -> 25.dp
            miui -> 4.dp
            checked -> 20.dp
            else -> 2.dp
        },
        // miuix ThumbScaleSpring 同族弹性：dampingRatio 0.6 / stiffness 987。
        animationSpec = if (miui) {
            spring(dampingRatio = 0.6f, stiffness = 987f)
        } else {
            spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)
        },
        label = "switchThumbOffset"
    )

    val toggleModifier = if (onCheckedChange != null) {
        Modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            interactionSource = interactionSource,
            indication = null,
            onValueChange = onCheckedChange
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .alpha(if (enabled || miui) 1f else 0.4f)
            .then(toggleModifier)
            .size(width = if (miui) 49.dp else 42.dp, height = if (miui) 28.dp else 24.dp)
            .clip(RoundedCornerShape(if (miui) 14.dp else 12.dp))
            .background(animatedTrackColor),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(20.dp)
                .shadow(elevation = if (miui) 1.dp else 2.dp, shape = CircleShape)
                .background(thumbColor, CircleShape)
        )
    }
}
