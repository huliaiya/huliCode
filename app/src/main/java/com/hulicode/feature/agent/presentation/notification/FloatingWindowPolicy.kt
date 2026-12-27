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

/**
 * 贴边收起后的宽度（dp）：与图标同宽，完整显示小狐狸，
 * 不做半隐藏、不被屏幕裁掉一半。
 */
internal fun floatingWindowDockedWidthDp(settings: FloatingWindowSettings): Int =
    settings.sizeDp

/**
 * 贴边状态的窗口 x：整窗完整落在屏内贴住左右边缘（可留小内边距），
 * 保证 x >= 0 且 x + 宽度 <= 屏幕宽度，狐狸图标不被裁切。
 */
internal fun floatingWindowDockedX(
    dockRight: Boolean,
    dockedWidthPx: Int,
    screenWidth: Int,
    edgeInsetPx: Int = 0
): Int {
    val maxX = (screenWidth - dockedWidthPx).coerceAtLeast(0)
    val inset = edgeInsetPx.coerceIn(0, maxX)
    return if (dockRight) maxX - inset else inset
}

/**
 * 贴边后展开态的 x：与屏幕边缘齐平（不留 12dp 内边距），
 * 否则松手/点击展开时会从真贴边位置跳回内侧。
 */
internal fun floatingWindowDockedExpandedX(
    dockRight: Boolean,
    expandedWidthPx: Int,
    screenWidth: Int
): Int = if (dockRight) (screenWidth - expandedWidthPx).coerceAtLeast(0) else 0

/** addView 失败后的重试退避（毫秒）；超过上限放弃，等下一次状态变化再试。 */
internal fun floatingWindowRetryDelayMs(attempt: Int): Long? = when (attempt) {
    0 -> 500L
    1 -> 1_500L
    2 -> 4_000L
    else -> null
}

/** 拖动松手后的动作。 */
internal enum class FloatingDragEndAction {
    /** 已拖到边缘：立即贴边收起。 */
    DOCK_NOW,

    /** 停在中间：重新排贴边计时，到时收向最近一侧（拖动开始时计时已被取消，不重排就永远停中间）。 */
    SCHEDULE_DOCK,

    /** 未开贴边收起：停在松手位置。 */
    STAY
}

internal fun floatingWindowDragEndAction(
    edgeDockEnabled: Boolean,
    dockSide: Boolean?
): FloatingDragEndAction = when {
    !edgeDockEnabled -> FloatingDragEndAction.STAY
    dockSide != null -> FloatingDragEndAction.DOCK_NOW
    else -> FloatingDragEndAction.SCHEDULE_DOCK
}

/** 拖动结束位置是否贴近或越过左右边缘；返回 true 表示贴右边缘，false 贴左，null 不贴边。 */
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

/**
 * 收起态窗口 x：由展开态坐标换算（右半屏右对齐、左半屏左对齐）。
 * 贴边时与 [floatingWindowDockedX] 一致；收起态拖到中间松手则停在松手处，
 * 不被渲染拽回边缘。拖动不展开、点击才展开靠此换算保持位置连续。
 */
internal fun floatingWindowCollapsedX(
    expandedX: Int,
    expandedWidthPx: Int,
    dockedWidthPx: Int,
    screenWidth: Int
): Int {
    val raw = if (expandedX + expandedWidthPx / 2 >= screenWidth / 2) {
        expandedX + expandedWidthPx - dockedWidthPx
    } else {
        expandedX
    }
    return raw.coerceIn(0, (screenWidth - dockedWidthPx).coerceAtLeast(0))
}
