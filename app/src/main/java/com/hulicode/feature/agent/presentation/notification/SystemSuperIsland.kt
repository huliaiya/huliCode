package com.hulicode.feature.agent.presentation.notification

/**
 * 系统超级岛的纯逻辑：判断设备是否可能走系统岛、拼小米焦点通知
 * （HyperOS 超级岛）参数。Android 16 Live Updates 走
 * [androidx.core.app.NotificationCompat] 的 promoted ongoing + ProgressStyle，
 * 在 [AgentLiveNotificationManager] 里组装；小米走通知 extras 里的
 * `miui.focus.param`（param_v2）+ `miui.focus.pics` 图片包。
 */

/** 小米系设备（小米 / Redmi / POCO）：焦点通知与超级岛只在这类设备上存在。 */
internal fun isXiaomiDevice(manufacturer: String?, brand: String?): Boolean {
    val names = listOfNotNull(manufacturer, brand).map { it.lowercase() }
    return names.any { it.contains("xiaomi") || it.contains("redmi") || it.contains("poco") }
}

/**
 * 系统岛大概率能显示时，应用内自绘岛就不再重复显示：
 * - 小米系 + 通知权限开：焦点通知/超级岛接管；
 * - Android 16+ 且系统允许 promoted 通知：Live Updates 状态栏芯片接管。
 * 其余情况（无通知权限、旧系统非小米）回退应用内岛。
 */
internal fun systemSuperIslandLikely(
    sdkInt: Int,
    manufacturer: String?,
    brand: String?,
    notificationsEnabled: Boolean,
    canPostPromoted: Boolean
): Boolean {
    if (!notificationsEnabled) return false
    if (isXiaomiDevice(manufacturer, brand)) return true
    return sdkInt >= 36 && canPostPromoted
}

/** 实时通知是否该发：超级岛开时前后台都发（系统岛靠它），只开实时通知时维持旧行为（仅后台）。 */
internal fun shouldShowLiveNotification(
    hasRunning: Boolean,
    superIslandEnabled: Boolean,
    liveNotificationEnabled: Boolean,
    inForeground: Boolean
): Boolean {
    if (!hasRunning) return false
    if (superIslandEnabled) return true
    return liveNotificationEnabled && !inForeground
}

internal const val XIAOMI_FOCUS_PARAM_KEY = "miui.focus.param"
internal const val XIAOMI_FOCUS_PICS_KEY = "miui.focus.pics"
internal const val XIAOMI_FOCUS_PIC_KEY = "miui.focus.pic_super_island"

/**
 * 拼小米焦点通知/超级岛参数（param_v2）。status 是当前状态文案
 * （思考/调用工具/写文件/MCP/压缩/等审批，带细节），sessionTitle 是会话名。
 * 更新时不自动展开（enableFloat=false），同一通知 id 反复 notify 即更新岛内容。
 */
internal fun xiaomiFocusParam(status: String, sessionTitle: String, sequence: Long): String {
    val s = jsonEscape(status.take(60))
    val t = jsonEscape(sessionTitle.take(60))
    return """{"param_v2":{"protocol":1,"business":"ai_agent","enableFloat":false,"islandFirstFloat":false,"updatable":true,"reopen":"reopen","timeout":120,"filterWhenNoPermission":false,"sequence":$sequence,"ticker":"$s","tickerPic":"$XIAOMI_FOCUS_PIC_KEY","aodTitle":"$s","aodPic":"$XIAOMI_FOCUS_PIC_KEY","param_island":{"islandProperty":1,"bigIslandArea":{"imageTextInfoLeft":{"type":1,"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"},"textInfo":{"title":"$s","content":"$t","useHighLight":false}},"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"}},"smallIslandArea":{"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"}}},"baseInfo":{"type":2,"title":"$s","content":"$t"}}}"""
}

private fun jsonEscape(value: String): String = buildString(value.length + 8) {
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }
}
