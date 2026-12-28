package com.hulicode.core.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 悬浮主导航胶囊占用的底部高度（含系统导航条），由 AppNavigation 注入。
 *
 * 页面视口铺到屏幕最底部，内容从胶囊后方滑出；各滚动列表把这段高度
 * 加进自己的底部内容内边距，滚到底时最后一项仍能滑到胶囊上方完整露出。
 * 主导航隐藏（对话详情、自带子导航栏的页面、键盘弹起）时为 0。
 * 禁止经 NavGraphBuilder 参数传这个值：NavHost graph 只建一次，
 * 参数会被冻结在首帧（冷启动为 0.dp），必须在页面内读本 Local。
 */
val LocalBottomBarClearance = compositionLocalOf<Dp> { 0.dp }

/**
 * 自带子导航栏页面（主导航隐藏）的底部留距：子胶囊高 54dp 随 fontScale
 * 放大到 1.3 倍（70.2dp）+ 底部边距 6dp + 间隔，固定 70dp 在大字体下
 * 会被子栏吃穿，统一按 84dp 留。
 */
val FloatingTabBarClearance: Dp = 84.dp

/** 子导航留距（大字体版）：子胶囊高随 fontScale 放大，固定 84dp 在 1.6 倍字体下不够。 */
fun floatingTabBarClearance(fontScale: Float): Dp =
    54.dp * fontScale.coerceIn(1f, 1.6f) + 30.dp
