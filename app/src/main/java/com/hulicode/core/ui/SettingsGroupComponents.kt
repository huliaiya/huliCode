package com.hulicode.core.ui
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.ThemeIcon
import com.hulicode.core.theme.ThemeIconRole
import com.hulicode.core.theme.semanticColors
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Search
import kotlinx.coroutines.delay

/**
 * 设置页分组组件：浅灰背景 + 白色分组圆角卡片 + 组内缩进分隔线 + 线条图标。
 *
 * 用法：
 * ```
 * SettingsGroupHeader("分组标题")
 * SettingsGroup {
 *     SettingsRow(icon, title, onClick = { ... })
 *     SettingsDivider()
 *     SettingsRow(icon, title, trailing = { AppSwitch(...) })
 * }
 * ```
 */

/** 当前是否浅色模式（据此切换浅灰/主题深色配色）。 */
@Composable
internal fun settingsLightMode(): Boolean =
    MaterialTheme.colorScheme.background.luminance() > 0.5f

/** 可折叠分组标题：点击展开/收起，右侧 chevron 指示状态；[trailing] 插在 chevron 左侧（如添加按钮）。与工具授权页的分组一致。 */
@Composable
internal fun CollapsibleGroupHeader(
    text: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    trailing: (@Composable RowScope.() -> Unit)? = null
) {
    val expandLabel = stringResource(R.string.common_expand)
    val collapseLabel = stringResource(R.string.common_collapse_action)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 无障碍：整行合并为一个按钮节点并报展开/收起状态，
            // 此前裸 clickable 无 role、标题与 chevron 分开读。
            // trailing 可能含独立按钮（如添加），有 trailing 时不合并，
            // 免得把尾随按钮的语义吞进标题节点。
            .semantics(mergeDescendants = trailing == null) {
                role = Role.Button
                stateDescription = if (expanded) collapseLabel else expandLabel
            }
            .clickable(onClick = onToggle)
            .padding(start = Spacing.md, end = Spacing.sm, top = Spacing.sm, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke(this)
        ExpandableChevronIcon(
            expanded = expanded,
            style = ChevronRotationStyle.RIGHT_DOWN,
            size = 16.dp,
            tint = MaterialTheme.semanticColors.subtleText
        )
    }
}

/** 设置页背景：统一使用语义定义的 pageBackground。 */
@Composable
internal fun settingsPageBackground(): Color =
    MaterialTheme.semanticColors.pageBackground

/** 分组小标题：卡片上方灰色小字，左对齐。 */
@Composable
internal fun SettingsGroupHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
        fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = Spacing.md, top = Spacing.lg, bottom = Spacing.sm)
    )
}

/** 白色/深色分组圆角卡片容器：内部按行排布，行间用 [SettingsDivider] 分隔。 */
@Composable
internal fun SettingsGroup(
    modifier: Modifier = Modifier,
    frostedOverlay: Boolean = false,
    // 高卡关折射走磨砂兜底，防采样背景层外整面纯黑（见 GlassBackdrop）。
    refraction: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val corner = globalCardCornerDp(com.hulicode.core.theme.LocalCardCornerRadiusDp.current).dp
    val globalMaterial = com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
        com.hulicode.core.theme.LocalMiuiGlobal.current
    Surface(
        modifier = modifier.fillMaxWidth().then(
            // 全局液态玻璃真折射低 tint / 全局 MIUI 微染柔影，见 globalCardSurface；
            // 此前 tint 默认 0.70 且无 lens，设置卡是白毛玻璃。
            if (globalMaterial) Modifier.globalCardSurface(
                RoundedCornerShape(corner), MaterialTheme.semanticColors.cardSurface,
                frostedOverlay = frostedOverlay,
                refraction = refraction,
                // 长组（如 AI 配置 11 行）与短组同走真折射，不再
                // 因超屏高降成大白磨砂卡与上下卡色差。
                allowTallRefraction = true
            ) else Modifier
        ),
        shape = RoundedCornerShape(corner),
        color = if (globalMaterial) Color.Transparent else MaterialTheme.semanticColors.cardSurface,
        shadowElevation = 0.dp
    ) {
        Column(content = content)
    }
}

/**
 * [SettingsGroup] 的 LazyColumn 版：逐行绘制独立圆角卡片背景，行间距由 LazyColumn 的
 * verticalArrangement 控制。
 *
 * 技能 / 子代理这类列表条目数不可控（项目里可能有上百个），必须走 LazyColumn 逐项虚拟化，
 * 只组合可见行；每行都是四角圆角的独立卡片，视觉与供应商等设置列表一致。
 */
@Composable
internal fun LazyGroupItem(
    modifier: Modifier = Modifier,
    frostedOverlay: Boolean = false,
    content: @Composable () -> Unit
) {
    val corner = RoundedCornerShape(
        globalCardCornerDp(com.hulicode.core.theme.LocalCardCornerRadiusDp.current).dp
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .globalCardSurface(
                corner, MaterialTheme.semanticColors.cardSurface,
                frostedOverlay = frostedOverlay
            )
    ) {
        content()
    }
}

/**
 * 分组内单行：左侧线条图标 + 标题，右侧可选尾随组件（右箭头/开关/值）。
 *
 * @param icon 左侧图标，null 则标题与无图标行对齐。
 * @param trailing 右侧尾随内容（如 [com.hulicode.core.ui.AppSwitch]、chevron）。
 * @param onClick null 表示无点击行为（如开关行）；非 null 时行尾自动显示右箭头。
 */
@Composable
internal fun SettingsRow(
    icon: ImageVector? = null,
    title: String,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    iconKey: String? = null
) {
    // 搜索跳转聚焦：标题命中时滚入可视区并做一次高亮闪烁，提示用户具体设置在哪。
    val focusTitle = LocalSettingsFocusTitle.current
    val focused = focusTitle != null && title == focusTitle
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val highlight = remember { Animatable(0f) }
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        delay(80)
        runCatching { bringIntoViewRequester.bringIntoView() }
        highlight.snapTo(1f)
        highlight.animateTo(0f, tween(durationMillis = 1800))
    }
    val highlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f * highlight.value)
    val baseModifier = modifier
        .fillMaxWidth()
        .bringIntoViewRequester(bringIntoViewRequester)
        .background(highlightColor)
        .let {
            if (onClick != null && enabled) {
                // 无障碍：可点击行报 Button role；无 trailing 时合并
                // 标题/副标题为一个节点（此前标题、副标题、箭头分开
                // 读且行本身无 role）。有 trailing 时不合并，开关/
                // 按钮等尾随控件保留各自语义节点。
                it.semantics(mergeDescendants = trailing == null) { role = Role.Button }
                    .clickable { onClick() }
            } else it
        }
        .padding(horizontal = Spacing.lg, vertical = 11.dp)
    Row(
        modifier = baseModifier.alpha(if (enabled) 1f else 0.5f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
            val tint = if (miui) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
            val iconModifier = Modifier.size(if (miui) 17.dp else 16.dp)
            if (miui) {
                val palette = listOf(Color(0xFF3482FF), Color(0xFF34C759), Color(0xFFFF9500),
                    Color(0xFFAF52DE), Color(0xFFFF3B30), Color(0xFF5AC8FA), Color(0xFFFFCC00))
                MiuiSettingsIconTile(palette[(title.hashCode() and Int.MAX_VALUE) % palette.size]) {
                    if (iconKey != null) ThemeIcon(key = iconKey, imageVector = icon,
                        contentDescription = null, tint = tint, modifier = iconModifier)
                    else Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = iconModifier)
                }
                Spacer(Modifier.width(Spacing.md))
            } else {
            if (iconKey != null) {
                ThemeIcon(
                    key = iconKey,
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = iconModifier
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = iconModifier
                )
            }
            Spacer(Modifier.width(Spacing.md))
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        trailing?.invoke(this)
        if (onClick != null && enabled) {
            Spacer(Modifier.width(Spacing.xs))
            Icon(
                imageVector = FeatherIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** 分组内行间分隔线：左右两端均缩进对齐行内容，末行不显示。 */
@Composable
internal fun SettingsDivider() {
    // 玻璃卡上分隔线只做弱提示，实线会与卡片高光叠成横线；MIUI 保留 miuix 分隔线。
    val glass = com.hulicode.core.theme.LocalLiquidGlassGlobal.current
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = Spacing.lg),
        thickness = 0.5.dp,
        color = MaterialTheme.semanticColors.subtleBorder.copy(
            alpha = if (glass) 0.08f else 0.45f
        )
    )
}

/** iOS 风格搜索框：浅灰胶囊背景、无边框，与设置页分组风格一致。
 *  [trailing] 为可选尾部控件（如清除按钮）。 */
@Composable
internal fun ModelSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.semanticColors.capsuleSurface,
    placeholderColor: Color = MaterialTheme.semanticColors.subtleText,
    iconKey: String? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    // 全局液态玻璃/全局 MIUI 时搜索框走 globalCardSurface（弹层内磨砂档，
    // 页面内真折射 / miuix 纯色面），不再恒浅灰实心胶囊。
    val globalMaterial = com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
        com.hulicode.core.theme.LocalMiuiGlobal.current
    Surface(
        modifier = modifier.fillMaxWidth().then(
            if (globalMaterial) Modifier.globalCardSurface(
                RoundedCornerShape(50), containerColor, frostedOverlay = true
            ) else Modifier
        ),
        shape = RoundedCornerShape(50),
        color = if (globalMaterial) Color.Transparent else containerColor
    ) {
        Row(
            // 行高固定：尾部控件（清除按钮的 IconButton 自带 48dp 最小触摸目标）比正文行高更高，
            // 若由内容撑高，有无尾部控件时高度不一致，输入后整条搜索框会突然变高。
            modifier = Modifier
                .heightIn(min = 40.dp)
                .padding(horizontal = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (iconKey != null) {
                ThemeIcon(
                    key = iconKey,
                    imageVector = FeatherIcons.Search,
                    contentDescription = null,
                    tint = placeholderColor,
                    modifier = Modifier.size(18.dp),
                    role = ThemeIconRole.MUTED
                )
            } else {
                Icon(
                    imageVector = FeatherIcons.Search,
                    contentDescription = null,
                    tint = placeholderColor,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.width(Spacing.sm))
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = placeholderColor,
                        maxLines = 1
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    singleLine = true,
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            trailing?.invoke()
        }
    }
}
