package com.hulicode.core.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.unit.IntOffset

/**
 * 整页切换的过渡规范（Material「shared axis X」）：两个页面**同向**横移，前进时一起向左推、
 * 返回时一起向右退，配合错开的淡出/淡入。顶层路由（NavHost）与设置页内部分区共用同一份，
 * 免得两处各写一套参数、动画节奏不一致。
 *
 * 为什么是同向小位移而不是 iOS 那种「新页盖住旧页 / 旧页抽走露出下层」：
 * `AnimatedContent` 里**入场内容恒被放在最上层**（同 zIndex 时 target 最后放置），而
 * navigation-compose 的 NavHost 不暴露 `targetContentZIndex`，返回时没法把被弹出的页面盖在上面。
 * 同向平移不依赖 z 序，任何方向都不会出现「该露出的页面被遮住」。
 *
 * 淡出比淡入快且淡入延后一点，两页几乎不同时可见，避免重叠期两层内容混色发糊。
 */
const val PAGE_MOTION_MS = 260

private const val PAGE_FADE_IN_MS = 200
private const val PAGE_FADE_IN_DELAY_MS = 60
private const val PAGE_FADE_OUT_MS = 90

/** 横移幅度占容器宽度的比例。整屏位移在大屏上像「甩」页，取四分之一足够表达方向。 */
private const val PAGE_SLIDE_FRACTION = 0.25f

private val PageSlideSpec = tween<IntOffset>(
    durationMillis = PAGE_MOTION_MS,
    easing = FastOutSlowInEasing
)

/**
 * A4 动效：全局 MIUI 时页面横移换 miuix 同族弹簧（dampingRatio 0.99 /
 * stiffness 438.6，与开关轨道/分段滑块同一套），近临界阻尼、无过冲；
 * 非 MIUI 档保持原 tween。transition lambda 非组合，读主题层快照。
 */
private fun pageSlideSpec() =
    if (com.hulicode.core.theme.MiuiGlobalState.enabled) {
        spring<IntOffset>(dampingRatio = 0.99f, stiffness = 438.6f)
    } else {
        PageSlideSpec
    }

/**
 * 入场页过渡：[forward] 为 true（进入下一层）时从右侧滑入，false（返回上一层）时从左侧滑入。
 */
fun pageEnter(forward: Boolean): EnterTransition =
    slideInHorizontally(pageSlideSpec()) { width ->
        val offset = (width * PAGE_SLIDE_FRACTION).toInt()
        if (forward) offset else -offset
    } + fadeIn(tween(PAGE_FADE_IN_MS, delayMillis = PAGE_FADE_IN_DELAY_MS))

/** 退场页过渡：与 [pageEnter] 同向，前进时向左退出、返回时向右退出。 */
fun pageExit(forward: Boolean): ExitTransition =
    slideOutHorizontally(pageSlideSpec()) { width ->
        val offset = (width * PAGE_SLIDE_FRACTION).toInt()
        if (forward) -offset else offset
    } + fadeOut(tween(PAGE_FADE_OUT_MS))
