package com.hulicode.feature.agent.presentation.notification

import com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings

/** 悬浮窗状态种类，决定状态点颜色。 */
enum class FloatingStatusKind { THINKING, TOOL, APPROVAL, COMPACTING, DONE, ERROR }

/** 悬浮窗是否该显示：开关开、有运行中任务（或完成/异常短暂提示）、有悬浮窗权限，且满足前后台设置。 */
internal fun shouldShowFloatingWindow(
    settings: FloatingWindowSettings,
    hasContent: Boolean,
    canDrawOverlays: Boolean,
    inForeground: Boolean
): Boolean {
    if (!settings.enabled || !hasContent || !canDrawOverlays) return false
    return !settings.onlyInBackground || !inForeground
}

/** 把悬浮窗位置钳制在屏幕内（留边距），返回钳制后的 x/y。 */
internal fun clampFloatingPosition(
    x: Int,
    y: Int,
    viewWidth: Int,
    viewHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
    margin: Int
): Pair<Int, Int> {
    val maxX = (screenWidth - viewWidth - margin).coerceAtLeast(margin)
    val maxY = (screenHeight - viewHeight - margin).coerceAtLeast(margin)
    return x.coerceIn(margin, maxX) to y.coerceIn(margin, maxY)
}

/** 悬浮窗展开宽度（dp）：显示文案时图标 + 文案区，否则只显示图标。 */
internal fun floatingWindowExpandedWidthDp(settings: FloatingWindowSettings): Int =
    if (settings.showText) settings.sizeDp + 132 else settings.sizeDp

/** 贴边收起后的小条宽度（dp）。 */
internal const val FLOATING_WINDOW_DOCKED_WIDTH_DP = 22

/** 拖动结束位置是否贴近左右边缘；返回 true 表示贴右边缘，false 贴左，null 不贴边。 */
internal fun floatingWindowDockSide(
    x: Int,
    viewWidth: Int,
    screenWidth: Int,
    edgeThresholdPx: Int
): Boolean? = when {
    x <= edgeThresholdPx -> false
    x + viewWidth >= screenWidth - edgeThresholdPx -> true
    else -> null
}
