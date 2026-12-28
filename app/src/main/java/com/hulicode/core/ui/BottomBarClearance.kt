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
 */
val LocalBottomBarClearance = compositionLocalOf<Dp> { 0.dp }
