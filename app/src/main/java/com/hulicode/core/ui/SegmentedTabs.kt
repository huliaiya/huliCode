package com.hulicode.core.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.semanticColors

/**
 * 分段控件：材质与选中态跟随外观设置的导航栏风格
 * （[LocalFloatingTabBarStyle]），与主导航 / 子导航保持一致：
 * - DEFAULT：中性灰轨道 + 白色（深色下为抬起灰）滑块 + 深色选中字；
 * - MIUI：选中滑块主题色浅底，选中标签主题色加粗；
 * - LIQUID_GLASS：轨道半透明白雾面、滑块灰色 pill（与 FloatingTabBar
 *   液态玻璃同参数），选中标签主题色。
 *
 * 选中时滑块弹性滑到对应一段；侧边栏顶部与 MCP 编辑弹窗共用同一份，
 * 切换手感保持一致。[selectedContentColor] 显式传入时优先于风格色。
 *
 * [enabled] == false 时锁定当前选中段：整体置灰且不可点击（用于创建后不可更改的选项，
 * 如容器的本地/远程模式），滑块仍停留在选中位置以展示当前值。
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
    val style = LocalFloatingTabBarStyle.current
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val trackColor = when (style) {
        FloatingTabBarStyle.LIQUID_GLASS ->
            if (dark) Color(0xFF121212).copy(alpha = 0.55f)
            else Color(0xFFFAFAFA).copy(alpha = 0.55f)
        else -> MaterialTheme.semanticColors.mutedSurface
    }
    val thumbColor = when (style) {
        FloatingTabBarStyle.MIUI -> MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        FloatingTabBarStyle.LIQUID_GLASS ->
            if (dark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.10f)
        FloatingTabBarStyle.DEFAULT ->
            if (dark) MaterialTheme.semanticColors.capsuleSurface
            else MaterialTheme.semanticColors.cardSurface
    }
    val resolvedSelectedColor = when {
        selectedContentColor.isSpecified -> selectedContentColor
        style == FloatingTabBarStyle.DEFAULT -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.primary
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(trackColor)
            .padding(3.dp)
            .alpha(if (enabled) 1f else 0.55f)
    ) {
        val thumbWidth = maxWidth / labels.size
        // 选中滑块位移：临界阻尼弹簧（不过冲），切换时滑块顺滑到位，不是硬切。
        val thumbOffset by animateDpAsState(
            targetValue = thumbWidth * selected,
            animationSpec = spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow),
            label = "segmented-thumb"
        )
        Surface(
            modifier = Modifier
                .offset(x = thumbOffset)
                .width(thumbWidth)
                .fillMaxHeight(),
            shape = RoundedCornerShape(9.dp),
            color = thumbColor,
            shadowElevation = 2.dp,
            content = {}
        )
        Row(modifier = Modifier.fillMaxSize()) {
            labels.forEachIndexed { index, label ->
                val isSelected = selected == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(9.dp))
                        // 禁用点击波纹：选中滑块位移已是反馈，ripple 残留的深色阴影反而扎眼。
                        // 锁定时完全去掉 clickable（含无障碍点击语义），再叠整体置灰。
                        .then(
                            if (enabled) {
                                Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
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
                        color = if (isSelected) resolvedSelectedColor else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
