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
