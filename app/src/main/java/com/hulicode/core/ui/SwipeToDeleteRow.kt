package com.hulicode.core.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import com.hulicode.core.ui.AppCheckbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import compose.icons.FeatherIcons
import compose.icons.feathericons.Trash2
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 全项目统一的左滑删除行容器：底层红色删除按钮固定在右端，随左滑露出（带缩放/透明度渐变），
 * 表层内容整体左滑，滑开时点击表层收回。
 *
 * 手势与动画参数全项目保持一致（露出宽度 -112dp、按钮宽度 104dp、回弹弹簧参数），改这里即全局生效。
 *
 * 性能约定（长列表必需）：滑块位置 [Animatable] 只在 `offset {}` / `graphicsLayer {}` 里读取，
 * 绝不能在组合期读 `offsetX.value`——否则手指每移动一帧都会让整行重组，并反复增删删除按钮子树，
 * 列表一长就明显掉帧。
 *
 * @param onDelete 点按删除按钮后触发（先收回再回调）。是否弹二次确认由调用方决定。
 * @param onClick 表层未滑开时的点击回调；null 表示整行不可点击。
 * @param deleteEnabled false 时删除按钮可露出但点击无效（如未下载完成的镜像不可删）。
 * @param selectionMode 多选模式：不渲染滑动手势与删除按钮，整行点击改为勾选，行首加勾选框。
 * @param selected 多选模式下该行是否勾选。
 * @param onToggleSelect 多选模式下整行点击 / 勾选框点击的回调。
 * @param selectable false 时该行在多选模式下不可勾选（勾选框置灰，如不可编辑的提示词片段）。
 * @param transparentForeground true 时表层不刷不透明卡面色，改由 [foregroundModifier]
 *   提供卡面（如全局液态玻璃 globalCardSurface，连接与同步的连接卡）；玻璃随表层
 *   一起左滑露出红钮，未滑开时红钮 alpha 为 0 不会透出。默认 false 保持原不透明前景。
 * @param foregroundModifier 追加到表层行上的修饰符（卡面材质/圆角裁剪），仅普通模式生效。
 * @param onSecondaryAction 非空时删除钮左侧再露一个次级动作钮（如会话置顶/取消置顶），
 *   两钮各 72dp、露出宽度随之加宽；null 时保持原单删除钮形态与参数不变。
 * @param secondaryLabel 次级动作钮文案（onSecondaryAction 非空时必填）。
 * @param secondaryIcon 次级动作钮图标；null 时只显示文案。
 * @param content 表层行内容；背景由本组件提供，内边距由调用方内容自带（与既有各页用法一致）。
 */
@Composable
fun SwipeToDeleteRow(
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    deleteEnabled: Boolean = true,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onToggleSelect: () -> Unit = {},
    selectable: Boolean = true,
    transparentForeground: Boolean = false,
    foregroundModifier: Modifier = Modifier,
    onSecondaryAction: (() -> Unit)? = null,
    secondaryLabel: String? = null,
    secondaryIcon: ImageVector? = null,
    content: @Composable () -> Unit
) {
    // 左滑前景跟随卡面 alpha：未滑开时红钮 alpha=0 不透出（见下方
    // progress 渐显），此前强制 alpha=1 把整组玻璃/MIUI/壁纸盖成实心
    // 方角块、卡片透明度滑块对左滑行完全无效。
    val rowBackground = MaterialTheme.semanticColors.cardSurface

    // 多选模式：行首勾选框 + 整行可点即勾选，滑动手势与红色删除按钮整体不参与组合。
    if (selectionMode) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .background(rowBackground)
                // 无障碍：整行是 Checkbox 语义（报勾选状态），内层
                // Checkbox 改纯展示免重复节点；此前裸 clickable
                // 不报勾选状态，读屏分不清选没选。
                .toggleable(
                    value = selected,
                    enabled = selectable,
                    role = Role.Checkbox,
                    onValueChange = { onToggleSelect() }
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                AppCheckbox(
                    checked = selected,
                    onCheckedChange = null,
                    enabled = selectable,
                    colors = CheckboxDefaults.colors(
                        checkedColor = MaterialTheme.colorScheme.primary,
                        uncheckedColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    modifier = Modifier.padding(start = Spacing.lg)
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                content()
            }
        }
        return
    }
    val density = LocalDensity.current
    // 双钮（次级动作 + 删除）各 72dp + 间隔，露出更宽；单钮保持原 -112dp。
    val dualAction = onSecondaryAction != null
    val revealPx = remember(density, dualAction) {
        with(density) { (if (dualAction) -160.dp else -112.dp).toPx() }
    }
    val buttonWidth = if (dualAction) 72.dp else 104.dp
    val offsetX = remember { Animatable(0f) }
    val coroutineScope = rememberCoroutineScope()
    // 不可删除时按钮呈灰色，与可删状态区分
    val buttonBg = if (deleteEnabled) Color(0xFFEF4444) else Color(0xFF9CA3AF)

    Box(modifier = modifier.fillMaxWidth()) {
        // 底层删除按钮：宽度固定，露出程度/缩放/透明度全部在 graphicsLayer 里按动画值现算。
        Row(
            modifier = Modifier
                .matchParentSize()
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onSecondaryAction != null) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(buttonWidth)
                        .graphicsLayer {
                            val progress = (offsetX.value / revealPx).coerceIn(0f, 1f)
                            alpha = (progress * 1.2f).coerceIn(0f, 1f)
                            scaleX = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
                            scaleY = (0.7f + 0.3f * progress).coerceIn(0f, 1f)
                        }
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.primary)
                        .semantics(mergeDescendants = true) { role = Role.Button }
                        .clickable {
                            coroutineScope.launch {
                                offsetX.animateTo(0f)
                                onSecondaryAction()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier.requiredWidth(buttonWidth),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        if (secondaryIcon != null) {
                            Icon(
                                imageVector = secondaryIcon,
                                contentDescription = secondaryLabel,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.size(4.dp))
                        }
                        Text(
                            text = secondaryLabel.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            ),
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(buttonWidth)
                    .graphicsLayer {
                        // offsetX 与 revealPx 同为负值，比值即露出进度。
                        val progress = (offsetX.value / revealPx).coerceIn(0f, 1f)
                        alpha = (progress * 1.2f).coerceIn(0f, 1f)
                        scaleX = (0.4f + 0.6f * progress).coerceIn(0f, 1f)
                        scaleY = (0.7f + 0.3f * progress).coerceIn(0f, 1f)
                    }
                    .clip(RoundedCornerShape(10.dp))
                    .background(buttonBg)
                    .semantics(mergeDescendants = true) { role = Role.Button }
                    .clickable(enabled = deleteEnabled) {
                        coroutineScope.launch {
                            offsetX.animateTo(0f)
                            onDelete()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (dualAction) {
                    Column(
                        modifier = Modifier.requiredWidth(buttonWidth),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Trash2,
                            contentDescription = stringResource(R.string.common_delete),
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = stringResource(R.string.common_delete),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            ),
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.requiredWidth(104.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Trash2,
                            contentDescription = stringResource(R.string.common_delete),
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.common_delete),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp
                            ),
                            color = Color.White
                        )
                    }
                }
            }
        }

        // 表层分组行：手势回弹与滑动展开；滑开状态下点击先收回、不触发 onClick，
        // 内容自带点击（如会话行 combinedClickable）时靠上层拦截层收回、不误选。
        val dragModifier = Modifier.pointerInput(revealPx) {
            detectHorizontalDragGestures(
                onDragStart = {
                    coroutineScope.launch { offsetX.stop() }
                },
                onDragEnd = {
                    coroutineScope.launch {
                        if (offsetX.value < revealPx / 2) {
                            offsetX.animateTo(
                                targetValue = revealPx,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioLowBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                        } else {
                            offsetX.animateTo(
                                targetValue = 0f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMedium
                                )
                            )
                        }
                    }
                },
                onDragCancel = {
                    coroutineScope.launch {
                        offsetX.animateTo(0f)
                    }
                },
                onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    coroutineScope.launch {
                        val newOffset = (offsetX.value + dragAmount).coerceIn(revealPx * 1.15f, 0f)
                        offsetX.snapTo(newOffset)
                    }
                }
            )
        }
        // 只在开/关翻转时重组（derivedStateOf），滑动帧内不读动画值进组合。
        val isOpen by remember(revealPx) {
            derivedStateOf { offsetX.value < revealPx / 2 }
        }
        Box(
            modifier = Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(foregroundModifier)
                    .then(
                        if (transparentForeground) Modifier
                        else Modifier.background(rowBackground)
                    )
                    .then(dragModifier)
                    .then(
                        if (onClick != null) {
                            // 内容可能含独立控件，只补 Button role 不合并。
                            Modifier.semantics { role = Role.Button }.clickable {
                                if (offsetX.value < -10f) {
                                    coroutineScope.launch {
                                        offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                } else {
                                    onClick()
                                }
                            }
                        } else {
                            Modifier
                        }
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                content()
            }
            if (isOpen) {
                // 滑开拦截层：点按收回、右滑收回，盖住内容自带点击/长按防误触。
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .then(dragModifier)
                        .clickable {
                            coroutineScope.launch {
                                offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                            }
                        }
                )
            }
        }
    }
}
