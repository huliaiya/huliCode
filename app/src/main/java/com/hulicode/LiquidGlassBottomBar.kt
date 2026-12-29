package com.hulicode

/*
 * iOS 液态玻璃底栏：移植自 Kyant0/AndroidLiquidGlass 官方示例 LiquidBottomTabs
 * （https://github.com/Kyant0/AndroidLiquidGlass ，Apache License 2.0），
 * 效果由 Backdrop 库 io.github.kyant0:backdrop 真采样背景实现：
 * 底栏本体 drawBackdrop + vibrancy + blur + lens 折射页面内容；
 * 一层 alpha=0 的着色 tab 内容录入 tabsBackdrop，选中滑块用
 * rememberCombinedBackdrop(页面, tabs) + 带色差的 lens 折射，形成水滴感；
 * 按压/拖动走 DampedDragAnimation 的阻尼弹簧与速度拉伸。
 * 与上游的差异：Capsule 形状换 RoundedCornerShape(50)（1.0.0 无 shapes 依赖）、
 * InteractiveHighlight 的 RuntimeShader 高光换径向渐变（避免依赖库内部 API）、
 * 颜色取 Material 主题、tab 内容为图标+标签并保留无障碍语义。
 */

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.MutatorMutex
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

private val LocalLiquidTabScale = staticCompositionLocalOf { { 1f } }

/** 液态玻璃栏本体高度与上下外边距，内容留距必须与这里保持一致。 */
internal val LiquidGlassBottomBarHeight = 64.dp
internal val LiquidGlassBottomBarVerticalMargin = 10.dp

/**
 * 大字体下栏高随 fontScale 增长（上限 1.6 倍）：固定 64dp 时图标+标签
 * 在大字体下被上下裁切。滑块/隐藏着色层高度都由它派生，保持三者一致。
 */
internal fun liquidGlassBottomBarHeight(fontScale: Float): Dp =
    LiquidGlassBottomBarHeight * fontScale.coerceIn(1f, 1.6f)

/**
 * 悬浮栏占用的底部总高度（含系统导航条与 8dp 间隔）。
 * 页面内容视口按此留距，最后一项/输入框才不会被玻璃栏挡住。
 */
internal fun floatingBottomBarClearance(navigationBarInset: Dp, fontScale: Float = 1f) =
    liquidGlassBottomBarHeight(fontScale) + LiquidGlassBottomBarVerticalMargin * 2 +
        8.dp + navigationBarInset

/**
 * 液态玻璃底栏。[backdrop] 必须是页面内容录入的 LayerBackdrop
 * （调用方在内容层挂 Modifier.layerBackdrop），否则玻璃无背景可折射。
 */
@Composable
internal fun LiquidGlassBottomBar(
    current: MainTab?,
    chatRunning: Boolean,
    backdrop: Backdrop,
    onSelect: (MainTab) -> Unit
) {
    // 深浅色跟随应用主题（用户可强制深/浅），不能看系统：与其它页面同一判定。
    val isLightTheme = MaterialTheme.colorScheme.background.luminance() >= 0.5f
    val accentColor = MaterialTheme.colorScheme.primary
    // 只做低透明提亮，折射的背景要透出来；0.55 白雾会整块发白。
    // 导航透明度对液态主栏生效（此前滑杆只影响默认/MIUI 胶囊）。
    val navAlpha = com.hulicode.core.theme.LocalNavBarAlpha.current
    val containerColor =
        if (isLightTheme) Color.White.copy(0.14f * navAlpha)
        else Color.Black.copy(0.32f * navAlpha)
    val contentColor = MaterialTheme.colorScheme.onSurface
    val barHeight = liquidGlassBottomBarHeight(LocalDensity.current.fontScale)
    val sliderHeight = barHeight - 8.dp
    val tabsCount = MainTab.entries.size
    val selectedIndex = MainTab.entries.indexOf(current).coerceAtLeast(0)
    val latestSelected by rememberUpdatedState(selectedIndex)
    val latestOnSelect by rememberUpdatedState(onSelect)

    val tabsBackdrop = rememberLayerBackdrop()

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(vertical = LiquidGlassBottomBarVerticalMargin),
        contentAlignment = Alignment.Center
    ) {
        // 与默认/MIUI 同宽的居中窄胶囊，不再贴近屏幕两侧。
        BoxWithConstraints(
            modifier = Modifier.width(floatingNavBarWidth(maxWidth)),
            contentAlignment = Alignment.CenterStart
        ) {
            val density = LocalDensity.current
            val tabWidth = with(density) {
                (constraints.maxWidth.toFloat() - 8f.dp.toPx()) / tabsCount
            }

            // 旋转/分屏后宽度变化：拖动闭包与派生偏移都必须读最新宽度，
            // remember 里捕获首帧 tabWidth/maxWidth 会让拖动比例与滑块位置过期。
            val latestTabWidth by rememberUpdatedState(tabWidth)
            val latestMaxWidth by rememberUpdatedState(constraints.maxWidth)
            val offsetAnimation = remember { Animatable(0f) }
            val panelOffset by remember(density) {
                derivedStateOf {
                    val fraction = (offsetAnimation.value / latestMaxWidth)
                        .fastCoerceIn(-1f, 1f)
                    with(density) {
                        4f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                    }
                }
            }

            val isLtrState = rememberUpdatedState(
                LocalLayoutDirection.current == LayoutDirection.Ltr
            )
            val isLtr by isLtrState
            val animationScope = rememberCoroutineScope()
            var currentIndex by remember { mutableIntStateOf(selectedIndex) }
            val dampedDragAnimation = remember(animationScope) {
                DampedDragAnimation(
                    animationScope = animationScope,
                    initialValue = selectedIndex.toFloat(),
                    valueRange = 0f..(tabsCount - 1).toFloat(),
                    visibilityThreshold = 0.001f,
                    initialScale = 1f,
                    pressedScale = 78f / 56f, // 与 sliderHeight 同比例放大，见 barHeight 派生
                    onDragStarted = {},
                    onDragStopped = {
                        val targetIndex = targetValue.fastRoundToInt()
                            .fastCoerceIn(0, tabsCount - 1)
                        currentIndex = targetIndex
                        animateToValue(targetIndex.toFloat())
                        animationScope.launch {
                            offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                        }
                    },
                    onDrag = { _, dragAmount ->
                        updateValue(
                            (targetValue + dragAmount.x / latestTabWidth * if (isLtr) 1f else -1f)
                                .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                        )
                        animationScope.launch {
                            offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                        }
                    }
                )
            }
            // 外部选中变化（点击/程序跳转）同步到滑块；拖动落点才回调 onSelect，
            // 且与外部已选相同不重复回调，避免触发重选动作。
            LaunchedEffect(selectedIndex) {
                if (currentIndex != selectedIndex) currentIndex = selectedIndex
            }
            LaunchedEffect(dampedDragAnimation) {
                snapshotFlow { currentIndex }
                    .drop(1)
                    .collectLatest { index ->
                        dampedDragAnimation.animateToValue(index.toFloat())
                        if (index != latestSelected) {
                            latestOnSelect(MainTab.entries[index])
                        }
                    }
            }

            val interactiveHighlight = remember(animationScope) {
                InteractiveHighlight(
                    animationScope = animationScope,
                    position = { size, offset ->
                        Offset(
                            if (isLtr) {
                                (dampedDragAnimation.value + 0.5f) * latestTabWidth + panelOffset
                            } else {
                                size.width -
                                    (dampedDragAnimation.value + 0.5f) * latestTabWidth + panelOffset
                            },
                            size.height / 2f
                        )
                    }
                )
            }

            val tabContent: @Composable RowScope.() -> Unit = {
                MainTab.entries.forEach { tab ->
                    LiquidTab(
                        selected = tab == current,
                        onClick = { onSelect(tab) }
                    ) {
                        TabIcon(
                            tab,
                            chatRunning,
                            size = 23,
                            decorative = true,
                            tint = if (tab == current) accentColor else contentColor
                        )
                        Text(
                            stringResource(tab.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (tab == current) FontWeight.SemiBold
                            else FontWeight.Normal,
                            color = if (tab == current) accentColor else contentColor,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // 底栏本体：真采样页面背景，vibrancy + blur + lens 折射。
            // 流光必须常驻：此前本体没挂 highlight/shadow/innerShadow，边缘高光
            // 只在按压选中滑块时才出现（滑块那层 alpha=pressProgress），加上
            // lens 被削到 12dp，滚动时折射流光时有时无。现照 Kyant 卡片配方
            // 给本体常驻 Highlight + 内阴影并恢复 lens 强度，tint 仍低透明
            // 不回白胶囊；常驻参数不随帧变化，静止时不额外重绘。
            Row(
                Modifier
                    .graphicsLayer { translationX = panelOffset; alpha = navAlpha.coerceIn(0.4f, 1f) }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { androidx.compose.foundation.shape.RoundedCornerShape(50) },
                        effects = {
                            vibrancy()
                            blur(2f.dp.toPx())
                            lens(18f.dp.toPx(), 24f.dp.toPx())
                        },
                        highlight = { Highlight.Default.copy(alpha = 0.9f) },
                        shadow = { Shadow(alpha = 0.25f) },
                        innerShadow = { InnerShadow(radius = 8.dp, alpha = 0.2f) },
                        layerBlock = {
                            val progress = dampedDragAnimation.pressProgress
                            val scale = lerp(1f, 1f + 16f.dp.toPx() / size.width, progress)
                            scaleX = scale
                            scaleY = scale
                        },
                        onDrawSurface = { drawRect(containerColor) }
                    )
                    // 按压流光手势挂整栏（Initial pass 只观察不吞点击）：
                    // 此前只挂选中滑块那一格，点其他 tab 没有流光跟随。
                    .then(interactiveHighlight.gestureModifier)
                    .then(interactiveHighlight.modifier)
                    .height(barHeight)
                    .fillMaxWidth()
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = tabContent
            )

            // 隐藏着色层：tab 内容染成主题色录入 tabsBackdrop，供滑块折射采样，
            // 这是上游水滴里能看到彩色图标折射的关键一层。
            CompositionLocalProvider(
                LocalLiquidTabScale provides {
                    lerp(1f, 1.2f, dampedDragAnimation.pressProgress)
                }
            ) {
                Row(
                    Modifier
                        .clearAndSetSemantics {}
                        .alpha(0f)
                        .layerBackdrop(tabsBackdrop)
                        .graphicsLayer { translationX = panelOffset }
                        .drawBackdrop(
                            backdrop = backdrop,
                            shape = {
                                androidx.compose.foundation.shape.RoundedCornerShape(50)
                            },
                            effects = {
                                // 静止也保留一半折射：全靠 pressProgress 时
                                // 不按压就没有水滴流光，观感时有时无。
                                val progress = 0.5f + 0.5f * dampedDragAnimation.pressProgress
                                vibrancy()
                                blur(2f.dp.toPx())
                                lens(
                                    12f.dp.toPx() * progress,
                                    24f.dp.toPx() * progress
                                )
                            },
                            highlight = {
                                val progress = 0.5f + 0.5f * dampedDragAnimation.pressProgress
                                Highlight.Default.copy(alpha = progress)
                            },
                            onDrawSurface = { drawRect(containerColor) }
                        )
                        .then(interactiveHighlight.modifier)
                        .height(sliderHeight)
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .graphicsLayer(colorFilter = ColorFilter.tint(accentColor)),
                    verticalAlignment = Alignment.CenterVertically,
                    content = tabContent
                )
            }

            // 选中滑块（水滴）：合并采样页面 + 着色 tab 层，带色差 lens。
            Box(
                Modifier
                    .padding(horizontal = 4.dp)
                    .graphicsLayer {
                        translationX =
                            if (isLtr) dampedDragAnimation.value * tabWidth + panelOffset
                            else size.width -
                                (dampedDragAnimation.value + 1f) * tabWidth + panelOffset
                    }
                    .then(dampedDragAnimation.modifier)
                    .drawBackdrop(
                        backdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop),
                        shape = { androidx.compose.foundation.shape.RoundedCornerShape(50) },
                        effects = {
                            // 色差 lens 静止保留四成：选中水滴边缘常驻流光，
                            // 按压/拖动再涨满；此前静止为 0 只剩白 pill。
                            val progress = 0.4f + 0.6f * dampedDragAnimation.pressProgress
                            lens(
                                10f.dp.toPx() * progress,
                                14f.dp.toPx() * progress,
                                chromaticAberration = true
                            )
                        },
                        highlight = {
                            val progress = 0.55f + 0.45f * dampedDragAnimation.pressProgress
                            Highlight.Default.copy(alpha = progress)
                        },
                        shadow = {
                            val progress = 0.3f + 0.7f * dampedDragAnimation.pressProgress
                            Shadow(alpha = progress)
                        },
                        innerShadow = {
                            val progress = 0.4f + 0.6f * dampedDragAnimation.pressProgress
                            InnerShadow(
                                radius = 8.dp * progress,
                                alpha = progress
                            )
                        },
                        layerBlock = {
                            scaleX = dampedDragAnimation.scaleX
                            scaleY = dampedDragAnimation.scaleY
                            val velocity = dampedDragAnimation.velocity / 10f
                            scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                            scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                        },
                        onDrawSurface = {
                            val progress = dampedDragAnimation.pressProgress
                            drawRect(
                                if (isLightTheme) Color.White.copy(0.35f * navAlpha)
                                else Color.White.copy(0.1f * navAlpha),
                                alpha = 1f - progress
                            )
                            drawRect(Color.Black.copy(alpha = 0.03f * progress))
                        }
                    )
                    .height(sliderHeight)
                    .fillMaxWidth(1f / tabsCount)
            )
        }
    }
}

@Composable
private fun RowScope.LiquidTab(
    selected: Boolean,
    onClick: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    val scale = LocalLiquidTabScale.current
    Column(
        Modifier
            .semantics(mergeDescendants = true) { this.selected = selected }
            .clickable(
                interactionSource = null,
                indication = null,
                role = Role.Tab,
                onClick = onClick
            )
            .fillMaxHeight()
            .weight(1f)
            .graphicsLayer {
                val s = scale()
                scaleX = s
                scaleY = s
            },
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content
    )
}

/** 上游 DampedDragAnimation 移植：阻尼弹簧值 + 速度/按压/缩放动画。 */
private class DampedDragAnimation(
    private val animationScope: CoroutineScope,
    val initialValue: Float,
    val valueRange: ClosedRange<Float>,
    val visibilityThreshold: Float,
    val initialScale: Float,
    val pressedScale: Float,
    val onDragStarted: DampedDragAnimation.(position: Offset) -> Unit,
    val onDragStopped: DampedDragAnimation.() -> Unit,
    val onDrag: DampedDragAnimation.(size: IntSize, dragAmount: Offset) -> Unit
) {
    private val valueAnimationSpec = spring(1f, 1000f, visibilityThreshold)
    private val velocityAnimationSpec = spring(0.5f, 300f, visibilityThreshold * 10f)
    private val pressProgressAnimationSpec = spring(1f, 1000f, 0.001f)
    private val scaleXAnimationSpec = spring(0.6f, 250f, 0.001f)
    private val scaleYAnimationSpec = spring(0.7f, 250f, 0.001f)

    private val valueAnimation = Animatable(initialValue, visibilityThreshold)
    private val velocityAnimation = Animatable(0f, 5f)
    private val pressProgressAnimation = Animatable(0f, 0.001f)
    private val scaleXAnimation = Animatable(initialScale, 0.001f)
    private val scaleYAnimation = Animatable(initialScale, 0.001f)

    private val mutatorMutex = MutatorMutex()
    private val velocityTracker = VelocityTracker()

    val value: Float get() = valueAnimation.value
    val targetValue: Float get() = valueAnimation.targetValue
    val pressProgress: Float get() = pressProgressAnimation.value
    val scaleX: Float get() = scaleXAnimation.value
    val scaleY: Float get() = scaleYAnimation.value
    val velocity: Float get() = velocityAnimation.value

    val modifier: Modifier = Modifier.pointerInput(Unit) {
        inspectDragGestures(
            onDragStart = { down ->
                onDragStarted(down.position)
                press()
            },
            onDragEnd = {
                onDragStopped()
                release()
            },
            onDragCancel = {
                onDragStopped()
                release()
            }
        ) { change, dragAmount ->
            onDrag(size, dragAmount)
        }
    }

    fun press() {
        velocityTracker.resetTracking()
        animationScope.launch {
            launch { pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(pressedScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(pressedScale, scaleYAnimationSpec) }
        }
    }

    fun release() {
        animationScope.launch {
            withFrameNanos {}
            if (value != targetValue) {
                val threshold = (valueRange.endInclusive - valueRange.start) * 0.025f
                snapshotFlow { valueAnimation.value }
                    .filter { abs(it - valueAnimation.targetValue) < threshold }
                    .first()
            }
            launch { pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec) }
            launch { scaleXAnimation.animateTo(initialScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(initialScale, scaleYAnimationSpec) }
        }
    }

    fun updateValue(value: Float) {
        val targetValue = value.coerceIn(valueRange)
        animationScope.launch {
            launch {
                valueAnimation.animateTo(targetValue, valueAnimationSpec) {
                    updateVelocity()
                }
            }
        }
    }

    fun animateToValue(value: Float) {
        animationScope.launch {
            mutatorMutex.mutate {
                press()
                val targetValue = value.coerceIn(valueRange)
                launch { valueAnimation.animateTo(targetValue, valueAnimationSpec) }
                if (velocity != 0f) {
                    launch { velocityAnimation.animateTo(0f, velocityAnimationSpec) }
                }
                release()
            }
        }
    }

    private fun updateVelocity() {
        velocityTracker.addPosition(
            System.currentTimeMillis(),
            Offset(value, 0f)
        )
        val targetVelocity = velocityTracker.calculateVelocity().x /
            (valueRange.endInclusive - valueRange.start)
        animationScope.launch {
            velocityAnimation.animateTo(targetVelocity, velocityAnimationSpec)
        }
    }
}

/** 上游 InteractiveHighlight 移植：按压处柔光跟随（径向渐变版）。 */
private class InteractiveHighlight(
    val animationScope: CoroutineScope,
    val position: (size: Size, offset: Offset) -> Offset = { _, offset -> offset }
) {
    private val pressProgressAnimationSpec = spring(0.5f, 300f, 0.001f)
    private val positionAnimationSpec =
        spring(0.5f, 300f, Offset.VisibilityThreshold)

    private val pressProgressAnimation = Animatable(0f, 0.001f)
    private val positionAnimation =
        Animatable(Offset.Zero, Offset.VectorConverter, Offset.VisibilityThreshold)

    private var startPosition = Offset.Zero

    val modifier: Modifier = Modifier.drawWithContent {
        // 静止保留三成柔光停在选中 tab 上（position 读滑块动画值，
        // 切 tab 时流光随水滴滑动），按压涨满；此前静止为 0，
        // 流光只在按压瞬间出现。读动画值在绘制阶段，静止不重绘。
        val progress = 0.35f + 0.65f * pressProgressAnimation.value
        if (progress > 0f) {
            val center = position(size, positionAnimation.value)
            val radius = size.minDimension * 1.5f
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.22f * progress),
                        Color.White.copy(alpha = 0f)
                    ),
                    center = Offset(
                        center.x.fastCoerceIn(0f, size.width),
                        center.y.fastCoerceIn(0f, size.height)
                    ),
                    radius = radius
                ),
                blendMode = BlendMode.Plus
            )
        }
        drawContent()
    }

    val gestureModifier: Modifier = Modifier.pointerInput(animationScope) {
        inspectDragGestures(
            onDragStart = { down ->
                startPosition = down.position
                animationScope.launch {
                    launch {
                        pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec)
                    }
                    launch { positionAnimation.snapTo(startPosition) }
                }
            },
            onDragEnd = {
                animationScope.launch {
                    launch {
                        pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec)
                    }
                    launch {
                        positionAnimation.animateTo(startPosition, positionAnimationSpec)
                    }
                }
            },
            onDragCancel = {
                animationScope.launch {
                    launch {
                        pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec)
                    }
                    launch {
                        positionAnimation.animateTo(startPosition, positionAnimationSpec)
                    }
                }
            }
        ) { change, _ ->
            animationScope.launch { positionAnimation.snapTo(change.position) }
        }
    }
}

/** 上游 DragGestureInspector 移植：Initial pass 抢先观察拖拽，不吞点击。 */
private suspend fun PointerInputScope.inspectDragGestures(
    onDragStart: (down: PointerInputChange) -> Unit = {},
    onDragEnd: (change: PointerInputChange) -> Unit = {},
    onDragCancel: () -> Unit = {},
    onDrag: (change: PointerInputChange, dragAmount: Offset) -> Unit
) {
    awaitEachGesture {
        val initialDown = awaitFirstDown(false, PointerEventPass.Initial)
        val down = awaitFirstDown(false)
        val drag = initialDown

        onDragStart(down)
        onDrag(drag, Offset.Zero)
        val upEvent = drag(
            pointerId = drag.id,
            onDrag = { onDrag(it, it.positionChange()) }
        )
        if (upEvent == null) {
            onDragCancel()
        } else {
            onDragEnd(upEvent)
        }
    }
}

private suspend inline fun AwaitPointerEventScope.drag(
    pointerId: PointerId,
    onDrag: (PointerInputChange) -> Unit
): PointerInputChange? {
    val isPointerUp =
        currentEvent.changes.fastFirstOrNull { it.id == pointerId }?.pressed != true
    if (isPointerUp) return null
    var pointer = pointerId
    while (true) {
        val change = awaitDragOrUp(pointer) ?: return null
        if (change.isConsumed) return null
        if (change.changedToUpIgnoreConsumed()) return change
        onDrag(change)
        pointer = change.id
    }
}

private suspend inline fun AwaitPointerEventScope.awaitDragOrUp(
    pointerId: PointerId
): PointerInputChange? {
    var pointer = pointerId
    while (true) {
        val event = awaitPointerEvent()
        val dragEvent =
            event.changes.fastFirstOrNull { it.id == pointer } ?: return null
        if (dragEvent.changedToUpIgnoreConsumed()) {
            val otherDown = event.changes.fastFirstOrNull { it.pressed }
            if (otherDown == null) return dragEvent
            pointer = otherDown.id
        } else {
            val hasDragged = dragEvent.previousPosition != dragEvent.position
            if (hasDragged) return dragEvent
        }
    }
}
