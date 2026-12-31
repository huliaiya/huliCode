package com.hulicode.feature.agent.domain.preferences

import kotlinx.coroutines.flow.Flow

/** agent 运行时的通知与提示音开关；由 settings 侧实现并绑定。 */
interface AgentNotificationPreferences {
    /** 超级岛开关（默认开）：开时实时通知前后台都发，驱动系统岛/焦点通知。 */
    val superIslandEnabled: Flow<Boolean>
    val liveNotificationEnabled: Flow<Boolean>
    val approvalNotificationEnabled: Flow<Boolean>
    val soundEnabled: Flow<Boolean>
    suspend fun isSoundEnabled(): Boolean

    /** 自带小狐狸悬浮窗设置（老设备无系统超级岛时用）。 */
    val floatingWindowSettings: Flow<FloatingWindowSettings>

    /** 拖动结束后记住悬浮窗位置（像素，-1 表示默认位置）。 */
    suspend fun saveFloatingWindowPosition(x: Int, y: Int)
}

/** 小狐狸悬浮窗设置；sizeDp/opacityPercent 由仓储层钳制到合法范围。 */
data class FloatingWindowSettings(
    val enabled: Boolean = true,
    val sizeDp: Int = DEFAULT_SIZE_DP,
    val opacityPercent: Int = DEFAULT_OPACITY_PERCENT,
    val onlyInBackground: Boolean = false,
    /** 贴边收起：拖到屏幕左右边缘后完整小狐狸贴边，点击弹出展开。 */
    val edgeDockEnabled: Boolean = true,
    /** 是否显示状态与会话文案；关闭后只显示小狐狸图标。 */
    val showText: Boolean = true,
    /** 是否显示状态点。 */
    val showStatusDot: Boolean = true,
    /** 信息面板逐项开关（默认全开）：上下文构成。 */
    val showContextInfo: Boolean = true,
    /** 信息面板逐项开关：SSH 连接状态。 */
    val showSshInfo: Boolean = true,
    /** 信息面板逐项开关：远端负载/内存/CPU。 */
    val showRemoteStatsInfo: Boolean = true,
    val positionX: Int = -1,
    val positionY: Int = -1
) {
    companion object {
        const val DEFAULT_SIZE_DP = 56
        const val MIN_SIZE_DP = 44
        const val MAX_SIZE_DP = 80
        const val DEFAULT_OPACITY_PERCENT = 95
        const val MIN_OPACITY_PERCENT = 40
        const val MAX_OPACITY_PERCENT = 100
    }
}
