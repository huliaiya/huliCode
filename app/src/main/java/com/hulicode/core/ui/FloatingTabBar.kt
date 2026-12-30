package com.hulicode.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.Radius
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** 底部悬浮 tab 栏的单个 tab 项：图标 + 文案。 */
data class FloatingTabItem(
    val icon: ImageVector,
    val label: String
)

/** 页面内子导航栏风格，与外观设置里的主导航栏风格一一对应。 */
enum class FloatingTabBarStyle { DEFAULT, LIQUID_GLASS, MIUI }

/**
 * 子导航栏当前风格，由 AppNavigation 按外观设置注入；
 * 未注入时按默认风格渲染，不冒充用户选的液态玻璃。
 */
val LocalFloatingTabBarStyle = compositionLocalOf { FloatingTabBarStyle.DEFAULT }

/**
 * 子导航胶囊宽度：每项约 96dp（2 项 200dp、3 项 296dp），
 * 小屏至少留 16dp 两侧边距，不贴边拉满。
 */
internal fun floatingSubTabBarWidth(screenWidth: Dp, itemCount: Int): Dp =
    // 极窄容器（分屏/小窗 <32dp）时可用宽钳到 0，宽度绝不为负。
    minOf(
        (itemCount.coerceAtLeast(1) * 96 + 8).dp,
        (screenWidth - 32.dp).coerceAtLeast(0.dp)
    )

/**
 * 默认 / MIUI 风格子导航栏：与主导航栏同款悬浮居中胶囊
 * （白雾面 + 柔和阴影，选中整格 pill；默认灰色 pill，
 * MIUI 主题色浅底 pill + 加粗标签；点击无涟漪灰黑覆盖，只做按压缩放）。
 * 总高与液态玻璃版一致（60dp），各页面原有底部留距不用改。
 * 不自垫 navigationBarsPadding：调用方均已在 Scaffold padding 或
 * 设置页 bottomBarClearance 内，重复垫会把胶囊再抬高一个导航条高度，
 * 且与 FloatingTabBarClearance（不含 inset）不一致、内容会被胶囊挡。
 */
@Composable
private fun StyledFloatingTabBar(
    style: FloatingTabBarStyle,
    selected: Int,
    items: List<FloatingTabItem>,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit
) {
    val miui = style == FloatingTabBarStyle.MIUI
    val capsuleHeight = 54.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
    val latestSelected by rememberUpdatedState(selected)
    val latestOnSelect by rememberUpdatedState(onSelect)
    var dragFraction by remember { mutableFloatStateOf(Float.NaN) }
    val isDragging = !dragFraction.isNaN()
    val thumbFraction by animateFloatAsState(
        targetValue = if (isDragging) {
            dragFraction
        } else {
            selected.coerceIn(0, (items.size - 1).coerceAtLeast(0)).toFloat()
        },
        animationSpec = if (isDragging) {
            tween(0)
        } else {
            spring(dampingRatio = 0.76f, stiffness = 380f)
        },
        label = "subtab-thumb"
    )
    // RTL 镜像：Row 右起排，offset/拖动 x 左起算，逻辑序号需镜像换算
    // （与 SegmentedTabs 同口径），否则滑块停对面段、拖动反向。
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun handleDrag(positionX: Float, trackWidthPx: Int) {
        if (items.size <= 1 || trackWidthPx <= 0) return
        val visualFraction = (positionX / (trackWidthPx.toFloat() / items.size) - 0.5f)
            .coerceIn(0f, items.lastIndex.toFloat())
        val fraction = if (isRtl) items.lastIndex - visualFraction else visualFraction
        dragFraction = fraction
        val target = fraction.roundToInt().coerceIn(0, items.lastIndex)
        if (target != latestSelected) latestOnSelect(target)
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        val capsuleWidth = floatingSubTabBarWidth(maxWidth, items.size)
        val itemWidth = if (items.isEmpty()) {
            0.dp
        } else {
            ((capsuleWidth - 8.dp) / items.size).coerceAtLeast(0.dp)
        }
        Box(
            modifier = Modifier
                .padding(bottom = 6.dp)
                .width(capsuleWidth)
                .height(capsuleHeight)
                .shadow(
                    // miuix NavigationBarDefaults.ShadowElevation=1dp；14dp 浓影是
                    // 悬浮胶囊凭印象加的，MIUI 档收回 1dp 淡影。
                    elevation = if (miui) 1.dp else 6.dp,
                    shape = RoundedCornerShape(50),
                    ambientColor = Color.Black.copy(alpha = if (miui) 0.08f else 0.10f),
                    spotColor = Color.Black.copy(alpha = if (miui) 0.08f else 0.10f)
                )
                .clip(RoundedCornerShape(50))
                .background(navBarContainerColor(style, MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)))
                .navBarBorder(style, RoundedCornerShape(50))
                .padding(4.dp)
                .subNavLongPressDrag(
                    enabled = items.size > 1,
                    key = items,
                    onDragStart = { position, size -> handleDrag(position.x, size.width) },
                    onDrag = { position, size -> handleDrag(position.x, size.width) },
                    onDragEnd = { dragFraction = Float.NaN },
                    onDragCancel = { dragFraction = Float.NaN }
                )
        ) {
            // 滑动滑块（此前每项各自 pill 背景，长按拖动时无跟手水滴）：
            // 与液态玻璃版同款跟手 + 松手弹簧吸附，材质仍走本风格 pill 色。
            if (items.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .offset(x = itemWidth * if (isRtl) (items.lastIndex - thumbFraction) else thumbFraction)
                        .width(itemWidth)
                        .fillMaxHeight()
                        .graphicsLayer {
                            scaleX = if (isDragging) 1.05f else 1f
                            scaleY = if (isDragging) 0.98f else 1f
                        }
                        .clip(RoundedCornerShape(50))
                        .background(navBarPillColor(style, selected = true))
                        .navBarPillBorder(style, RoundedCornerShape(50), selected = true)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .selectableGroup(),
                verticalAlignment = Alignment.CenterVertically
            ) {
            items.forEachIndexed { index, item ->
                val isSelected = index == selected
                val interaction = remember(index) { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val pressScale by animateFloatAsState(
                    targetValue = if (pressed) 0.92f else 1f,
                    label = "subtab-press"
                )
                // miuix NavigationBarItem：选中 onSurfaceContainer 全不透明，
                // 未选中同色 40% 透明度（UnselectedAlpha=0.4），非主题色。
                val contentColor = when {
                    miui && isSelected -> MaterialTheme.colorScheme.onSurface
                    miui -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    isSelected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .graphicsLayer {
                            scaleX = pressScale
                            scaleY = pressScale
                        }
                        .clip(RoundedCornerShape(50))
                        .selectable(
                            selected = isSelected,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab
                        ) { onSelect(index) }
                        .semantics(mergeDescendants = true) {}
                        .padding(vertical = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically)
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = contentColor
                    )
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = when {
                            isSelected && miui -> FontWeight.Bold
                            isSelected -> FontWeight.SemiBold
                            else -> FontWeight.Normal
                        },
                        color = contentColor,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
            }
        }
    }
}

/**
 * 底部悬浮液态玻璃 Tab 栏（PagerState 联动版）：
 * - 滑动页面主体时，底栏指示器 100% 毫秒级跟手同步平移；
 * - 长按底栏左右拖拽时，上方页面 1:1 同步平滑滑动，松手弹簧吸附；
 * - 点击 Tab 项平滑滚动至对应页面。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun FloatingTabBar(
    pagerState: PagerState,
    items: List<FloatingTabItem>,
    maskColor: Color,
    modifier: Modifier = Modifier,
    isScrolling: Boolean = false
) {
    val coroutineScope = rememberCoroutineScope()
    // 子导航栏跟随外观设置的导航栏风格：三者均为悬浮胶囊，材质见 NavBarMaterial。
    val tabBarStyle = effectiveNavBarStyle(LocalFloatingTabBarStyle.current)
    if (tabBarStyle != FloatingTabBarStyle.LIQUID_GLASS) {
        StyledFloatingTabBar(
            style = tabBarStyle,
            selected = pagerState.currentPage,
            items = items,
            modifier = modifier
        ) { index ->
            coroutineScope.launch {
                pagerState.animateScrollToPage(
                    page = index,
                    animationSpec = spring(dampingRatio = 0.78f, stiffness = 380f)
                )
            }
        }
        return
    }

    val contentAlpha by animateFloatAsState(
        targetValue = if (isScrolling) 0.72f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "tabbar-content-alpha"
    )

    // 容器与滑块采样静态背景层真折射（GlassBackdrop）；此前只是
    // 0.55 白雾面 + 黑 10% 灰 pill，看起来根本不是液态玻璃。

    val tabBounds = remember { mutableStateMapOf<Int, Rect>() }
    val density = LocalDensity.current

    // 计算 Pager 连续位置（支持页面滑动与底栏双向插值）
    val continuousPosition by remember {
        derivedStateOf {
            (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, items.lastIndex.toFloat())
        }
    }

    val floorIndex = continuousPosition.toInt().coerceIn(0, items.lastIndex)
    val ceilIndex = (floorIndex + 1).coerceIn(0, items.lastIndex)
    val fraction = continuousPosition - floorIndex

    val floorBounds = tabBounds[floorIndex]
    val ceilBounds = tabBounds[ceilIndex]

    val indicatorX = if (floorBounds != null && ceilBounds != null) {
        floorBounds.left + (ceilBounds.left - floorBounds.left) * fraction
    } else {
        tabBounds[pagerState.currentPage]?.left ?: 0f
    }

    // 果冻拉伸：在位移时根据 offsetFraction 产生平滑微拉伸
    val stretchScaleX = 1f + 0.14f * (1f - abs(fraction - 0.5f) * 2f)

    val capsuleHeight = 54.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
    // 不再垫 maskColor 渐变遮罩：胶囊悬在内容上，背景从两侧/下方透出，
    // 与主导航悬浮胶囊一致（maskColor 参数保留兼容调用方，不再使用）。
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Box(
            modifier = Modifier
                .padding(bottom = 6.dp)
                .width(floatingSubTabBarWidth(maxWidth, items.size))
                .height(capsuleHeight)
                .graphicsLayer { alpha = contentAlpha }
                .liquidGlassSurface(RoundedCornerShape(50), tintAlpha = 0.22f, alphaScale = com.hulicode.core.theme.LocalNavBarAlpha.current, strongRefraction = false, highlightAlphaScale = 0.6f)
                .padding(4.dp)
                // 长按拖动走 Initial pass 共享手势（subNavLongPressDrag）：
                // 此前 detectDragGesturesAfterLongPress 挂容器 Main pass，
                // 被子项 clickable 吞掉，Git 等子栏长按根本滑不动。
                .subNavLongPressDrag(
                    enabled = items.size > 1,
                    key = items,
                    onDragStart = { position, _ ->
                        val x = position.x
                        val tabWidth = tabBounds.values.firstOrNull()?.width ?: 0f
                        if (tabWidth > 0f && items.size > 1) {
                            val minX = tabBounds.values.minOfOrNull { it.left } ?: 0f
                            val maxX = (tabBounds.values.maxOfOrNull { it.right } ?: tabWidth) - tabWidth
                            val totalDistance = (maxX - minX).coerceAtLeast(1f)
                            val boundedX = (x - tabWidth / 2f).coerceIn(minX, maxX)
                            val progress = (boundedX - minX) / totalDistance
                            val targetPageFloat = (progress * items.lastIndex).coerceIn(0f, items.lastIndex.toFloat())
                            coroutineScope.launch {
                                val page = targetPageFloat.roundToInt().coerceIn(0, items.lastIndex)
                                val offsetFraction = (targetPageFloat - page).coerceIn(-0.5f, 0.5f)
                                pagerState.scrollToPage(page, offsetFraction)
                            }
                        }
                    },
                    onDrag = { position, _ ->
                        val x = position.x
                        val tabWidth = tabBounds.values.firstOrNull()?.width ?: 0f
                        if (tabWidth > 0f && items.size > 1) {
                            val minX = tabBounds.values.minOfOrNull { it.left } ?: 0f
                            val maxX = (tabBounds.values.maxOfOrNull { it.right } ?: tabWidth) - tabWidth
                            val totalDistance = (maxX - minX).coerceAtLeast(1f)
                            val boundedX = (x - tabWidth / 2f).coerceIn(minX, maxX)
                            val progress = (boundedX - minX) / totalDistance
                            val targetPageFloat = (progress * items.lastIndex).coerceIn(0f, items.lastIndex.toFloat())

                            coroutineScope.launch {
                                val page = targetPageFloat.roundToInt().coerceIn(0, items.lastIndex)
                                val offsetFraction = (targetPageFloat - page).coerceIn(-0.5f, 0.5f)
                                pagerState.scrollToPage(page, offsetFraction)
                            }
                        }
                    },
                    onDragEnd = {
                        coroutineScope.launch {
                            val targetPage = (pagerState.currentPage + pagerState.currentPageOffsetFraction).roundToInt()
                            pagerState.animateScrollToPage(
                                page = targetPage.coerceIn(0, items.lastIndex),
                                animationSpec = spring(dampingRatio = 0.78f, stiffness = 380f)
                            )
                        }
                    },
                    onDragCancel = {
                        coroutineScope.launch {
                            val targetPage = (pagerState.currentPage + pagerState.currentPageOffsetFraction).roundToInt()
                            pagerState.animateScrollToPage(
                                page = targetPage.coerceIn(0, items.lastIndex),
                                animationSpec = spring(dampingRatio = 0.78f, stiffness = 380f)
                            )
                        }
                    }
                )
        ) {
            val tabWidth = tabBounds.values.firstOrNull()?.width ?: 0f

            if (tabWidth > 0f) {
                val indicatorWidthDp = with(density) { tabWidth.toDp() }
                // 滑块高度与 tab 实测高度一致（此前固定 44dp，内容约 53dp，
                // 大字体下差距更大，滑块与图标/标签不对齐）。
                val indicatorHeightDp = with(density) {
                    (tabBounds.values.firstOrNull()?.height ?: 44f).toDp()
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset { IntOffset(indicatorX.roundToInt(), 0) }
                        .graphicsLayer {
                            scaleX = stretchScaleX
                            scaleY = (2f - stretchScaleX).coerceIn(0.94f, 1f)
                        }
                        .width(indicatorWidthDp)
                        .height(indicatorHeightDp)
                        .liquidGlassSurface(
                            RoundedCornerShape(Radius.pill),
                            tintAlpha = 0.38f,
                            lensScale = 1.4f,
                            alphaScale = com.hulicode.core.theme.LocalNavBarAlpha.current,
                            highlightAlphaScale = 0.6f
                        )
                )
            }

            Row(
                modifier = Modifier.fillMaxHeight().selectableGroup()
            ) {
                items.forEachIndexed { index, item ->
                    val isSelected = index == pagerState.currentPage
                    val interactionSource = remember(index) { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()

                    val tabScale by animateFloatAsState(
                        targetValue = if (isPressed) 0.94f else 1f,
                        animationSpec = spring(stiffness = Spring.StiffnessMedium),
                        label = "tab-press-scale"
                    )

                    val fgColor by animateColorAsState(
                        targetValue = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        label = "tab-fg-color"
                    )

                    val iconScale by animateFloatAsState(
                        targetValue = if (isSelected) 1.08f else 1f,
                        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
                        label = "tab-icon-scale"
                    )

                    Column(
                        modifier = Modifier
                            .onGloballyPositioned { tabBounds[index] = it.boundsInParent() }
                            .weight(1f)
                            .fillMaxHeight()
                            .graphicsLayer {
                                scaleX = tabScale
                                scaleY = tabScale
                            }
                            .clip(RoundedCornerShape(16.dp))
                            // 无障碍：Tab 语义+选中状态（此前裸 clickable）。
                            .selectable(
                                selected = isSelected,
                                interactionSource = interactionSource,
                                indication = null,
                                role = Role.Tab,
                                onClick = {
                                    coroutineScope.launch {
                                        pagerState.animateScrollToPage(
                                            page = index,
                                            animationSpec = spring(dampingRatio = 0.78f, stiffness = 380f)
                                        )
                                    }
                                }
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = null,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                },
                            tint = fgColor
                        )
                        Spacer(Modifier.height(1.dp))
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = fgColor,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * 底部悬浮液态玻璃 Tab 栏（基础选中索引版）：
 * 用于非 Pager 页面的向后兼容。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun FloatingTabBar(
    selected: Int,
    onSelect: (Int) -> Unit,
    items: List<FloatingTabItem>,
    maskColor: Color,
    modifier: Modifier = Modifier,
    isScrolling: Boolean = false
) {
    val tabBarStyle = effectiveNavBarStyle(LocalFloatingTabBarStyle.current)
    if (tabBarStyle != FloatingTabBarStyle.LIQUID_GLASS) {
        StyledFloatingTabBar(
            style = tabBarStyle,
            selected = selected,
            items = items,
            modifier = modifier,
            onSelect = onSelect
        )
        return
    }
    val contentAlpha by animateFloatAsState(
        targetValue = if (isScrolling) 0.72f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "tabbar-content-alpha"
    )

    // 容器与滑块采样静态背景层真折射（GlassBackdrop）；此前只是
    // 0.55 白雾面 + 黑 10% 灰 pill，看起来根本不是液态玻璃。

    val tabBounds = remember { mutableStateMapOf<Int, Rect>() }
    val currentSelected by rememberUpdatedState(selected)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val density = LocalDensity.current

    var dragX by remember { mutableFloatStateOf(Float.NaN) }
    val isDragging = !dragX.isNaN()

    val indicatorTarget = if (isDragging) dragX else tabBounds[selected]?.left ?: 0f

    val indicatorX by animateFloatAsState(
        targetValue = indicatorTarget,
        animationSpec = if (isDragging) tween(0) else spring(
            dampingRatio = 0.76f,
            stiffness = 380f
        ),
        label = "indicator-x"
    )

    val stretchScale = remember { Animatable(1f) }
    LaunchedEffect(selected) {
        stretchScale.snapTo(1.10f)
        stretchScale.animateTo(
            targetValue = 1f,
            animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow)
        )
    }

    val capsuleHeight = 54.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
    // 不再垫 maskColor 渐变遮罩：胶囊悬在内容上，背景从两侧/下方透出，
    // 与主导航悬浮胶囊一致（maskColor 参数保留兼容调用方，不再使用）。
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Box(
            modifier = Modifier
                .padding(bottom = 6.dp)
                .width(floatingSubTabBarWidth(maxWidth, items.size))
                .height(capsuleHeight)
                .graphicsLayer { alpha = contentAlpha }
                .liquidGlassSurface(RoundedCornerShape(50), tintAlpha = 0.22f, alphaScale = com.hulicode.core.theme.LocalNavBarAlpha.current, strongRefraction = false, highlightAlphaScale = 0.6f)
                .padding(4.dp)
                // 同 Pager 版：Initial pass 共享长按拖动手势，子项
                // clickable 吞不掉，水滴跟手、拖过最近项即切换。
                .subNavLongPressDrag(
                    enabled = items.size > 1,
                    key = items,
                    onDragStart = { start, _ ->
                        val tabWidth = tabBounds.values.firstOrNull()?.width ?: 0f
                        if (tabWidth > 0f) {
                            val minX = tabBounds.values.minOfOrNull { it.left } ?: 0f
                            val maxX = (tabBounds.values.maxOfOrNull { it.right } ?: tabWidth) - tabWidth
                            dragX = (start.x - tabWidth / 2f).coerceIn(minX, maxX)
                        }
                        val target = items.indices.minByOrNull {
                            abs((tabBounds[it]?.center?.x ?: start.x) - start.x)
                        }
                        if (target != null && target != currentSelected) latestOnSelect(target)
                    },
                    onDrag = { position, _ ->
                        val x = position.x
                        val tabWidth = tabBounds.values.firstOrNull()?.width ?: 0f
                        if (tabWidth > 0f) {
                            val minX = tabBounds.values.minOfOrNull { it.left } ?: 0f
                            val maxX = (tabBounds.values.maxOfOrNull { it.right } ?: tabWidth) - tabWidth
                            dragX = (x - tabWidth / 2f).coerceIn(minX, maxX)
                        }
                        val target = items.indices.minByOrNull { abs((tabBounds[it]?.center?.x ?: x) - x) }
                        if (target != null && target != currentSelected) latestOnSelect(target)
                    },
                    onDragEnd = { dragX = Float.NaN },
                    onDragCancel = { dragX = Float.NaN }
                )
        ) {
            val tabWidth = tabBounds.values.firstOrNull()?.width ?: 0f

            if (tabWidth > 0f) {
                val indicatorWidthDp = with(density) { tabWidth.toDp() }
                // 滑块高度与 tab 实测高度一致（此前固定 44dp，内容约 53dp，
                // 大字体下差距更大，滑块与图标/标签不对齐）。
                val indicatorHeightDp = with(density) {
                    (tabBounds.values.firstOrNull()?.height ?: 44f).toDp()
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset { IntOffset(indicatorX.roundToInt(), 0) }
                        .graphicsLayer {
                            scaleX = if (isDragging) 1.05f else stretchScale.value
                            scaleY = if (isDragging) 0.98f else (2f - stretchScale.value).coerceIn(0.95f, 1f)
                        }
                        .width(indicatorWidthDp)
                        .height(indicatorHeightDp)
                        .liquidGlassSurface(
                            RoundedCornerShape(Radius.pill),
                            tintAlpha = 0.38f,
                            lensScale = 1.4f,
                            alphaScale = com.hulicode.core.theme.LocalNavBarAlpha.current,
                            highlightAlphaScale = 0.6f
                        )
                )
            }

            Row(
                modifier = Modifier.fillMaxHeight().selectableGroup()
            ) {
                items.forEachIndexed { index, item ->
                    val isSelected = index == selected
                    val interactionSource = remember(index) { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()

                    val tabScale by animateFloatAsState(
                        targetValue = if (isPressed) 0.94f else 1f,
                        animationSpec = spring(stiffness = Spring.StiffnessMedium),
                        label = "tab-press-scale"
                    )

                    val fgColor by animateColorAsState(
                        targetValue = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        label = "tab-fg-color"
                    )

                    val iconScale by animateFloatAsState(
                        targetValue = if (isSelected) 1.08f else 1f,
                        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
                        label = "tab-icon-scale"
                    )

                    Column(
                        modifier = Modifier
                            .onGloballyPositioned { tabBounds[index] = it.boundsInParent() }
                            .weight(1f)
                            .fillMaxHeight()
                            .graphicsLayer {
                                scaleX = tabScale
                                scaleY = tabScale
                            }
                            .clip(RoundedCornerShape(16.dp))
                            .selectable(
                                selected = isSelected,
                                interactionSource = interactionSource,
                                indication = null,
                                role = Role.Tab,
                                onClick = { onSelect(index) }
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = null,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                },
                            tint = fgColor
                        )
                        Spacer(Modifier.height(1.dp))
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = fgColor,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
