package com.hulicode.feature.agent.presentation.notification

/**
 * 系统超级岛的纯逻辑：品牌识别、各品牌系统岛通道选择、拼小米焦点通知参数。
 *
 * 已去掉应用内自绘岛，只走手机自带系统岛；同一条 ongoing 实时通知按品牌
 * 附加系统 extras，系统不支持/未授权时降级为普通 ongoing 通知：
 * - 小米/Redmi/POCO（HyperOS）：`miui.focus.param` 焦点通知/超级岛；
 * - OPPO/一加/真我（ColorOS/OxygenOS/realme UI）：流体云在 ColorOS 16 起
 *   接入 Android 16 Live Updates（promoted ongoing + ProgressStyle），
 *   旧系统流体云需厂商白名单/意图表意接入，无公开 extras 可写；
 * - vivo/iQOO（OriginOS）：`notification.superx.*` 原子岛/原子通知 extras
 *   （本地通知扩展，场景与模板受 vivo 白名单管控，未获批时系统忽略）；
 * - 其他品牌：不做专门适配，降级普通 ongoing 通知 + 小狐狸悬浮窗。
 * Android 16 Live Updates 仅作为上述三家（尤其 OPPO 流体云）的底层通道保留。
 */

/** 系统岛品牌通道。 */
internal enum class SuperIslandBrand {
    XIAOMI, OPPO, VIVO, OTHER
}

/** 按 MANUFACTURER/BRAND 识别系统岛品牌通道（大小写不敏感）。 */
internal fun superIslandBrand(manufacturer: String?, brand: String?): SuperIslandBrand {
    val names = listOfNotNull(manufacturer, brand).map { it.lowercase() }
    fun any(vararg keys: String) = names.any { name -> keys.any { name.contains(it) } }
    return when {
        any("xiaomi", "redmi", "poco") -> SuperIslandBrand.XIAOMI
        any("oppo", "oneplus", "realme") -> SuperIslandBrand.OPPO
        any("vivo", "iqoo") -> SuperIslandBrand.VIVO
        else -> SuperIslandBrand.OTHER
    }
}

/** 小米系设备（小米 / Redmi / POCO）：焦点通知与超级岛只在这类设备上存在。 */
internal fun isXiaomiDevice(manufacturer: String?, brand: String?): Boolean =
    superIslandBrand(manufacturer, brand) == SuperIslandBrand.XIAOMI

/**
 * 实时通知是否该发：
 * - 超级岛开且品牌有系统岛通道：前后台都发（系统岛靠它）；
 * - 超级岛开但品牌无岛（OTHER）：前台不挂 ongoing 通知打扰，只在后台发普通通知；
 * - 只开实时通知：仅后台。
 */
internal fun shouldShowLiveNotification(
    hasRunning: Boolean,
    superIslandEnabled: Boolean,
    liveNotificationEnabled: Boolean,
    inForeground: Boolean,
    brand: SuperIslandBrand = SuperIslandBrand.OTHER
): Boolean {
    if (!hasRunning) return false
    if (inForeground) return superIslandEnabled && brand != SuperIslandBrand.OTHER
    return superIslandEnabled || liveNotificationEnabled
}

/** 品牌 extras/提升通道是否该附加：关超级岛必须连品牌 extras 一起关，只留普通通知。 */
internal fun shouldAttachIslandExtras(
    superIslandEnabled: Boolean,
    brand: SuperIslandBrand
): Boolean = superIslandEnabled && brand != SuperIslandBrand.OTHER

/**
 * 下一个岛序号：进程重启后内存序号归零会让系统把更新当旧包丢弃（序号回退），
 * 故取持久化值与当前秒级时间戳的较大者再加一，保证跨进程单调递增。
 */
internal fun nextIslandSequence(persisted: Long, nowEpochSeconds: Long): Long =
    maxOf(persisted, nowEpochSeconds) + 1

/** 小米焦点通知存续时长（分钟）；长任务靠管理器在到期前周期刷新续期。 */
internal const val XIAOMI_FOCUS_TIMEOUT_MINUTES = 120

/** 岛/审批通知周期刷新间隔：须明显小于小米 timeout 与通知 setTimeoutAfter。 */
internal const val NOTIFICATION_REFRESH_INTERVAL_MS = 25 * 60 * 1000L

/**
 * 通知自动过期时长：进程被杀后 ongoing/审批通知不再永久残留；
 * 进程存活时周期刷新会不断续期，长任务不消失。
 */
internal const val NOTIFICATION_TIMEOUT_AFTER_MS = 40 * 60 * 1000L

/** 状态栏芯片/流体云胶囊短文本：只留状态主干并截断，避免超宽被系统丢弃。 */
internal fun shortCriticalText(title: String): String =
    title.substringBefore(" · ").trim().take(12).ifBlank { title.take(12) }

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
    return """{"param_v2":{"protocol":1,"business":"ai_agent","enableFloat":false,"islandFirstFloat":false,"updatable":true,"reopen":"reopen","timeout":$XIAOMI_FOCUS_TIMEOUT_MINUTES,"filterWhenNoPermission":false,"sequence":$sequence,"ticker":"$s","tickerPic":"$XIAOMI_FOCUS_PIC_KEY","aodTitle":"$s","aodPic":"$XIAOMI_FOCUS_PIC_KEY","param_island":{"islandProperty":1,"bigIslandArea":{"imageTextInfoLeft":{"type":1,"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"},"textInfo":{"title":"$s","content":"$t","useHighLight":false}},"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"}},"smallIslandArea":{"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"}}},"baseInfo":{"type":2,"title":"$s","content":"$t"}}}"""
}

/** vivo 原子岛 extras 键（OriginOS `notification.superx.*` 本地通知扩展）。 */
internal object VivoSuperxKeys {
    const val OPERATION = "notification.superx.operation"
    const val SHOW_NOTIFY = "notification.superx.showNotify"
    const val TEMPLATE = "notification.superx.template"
    const val SCENE = "notification.superx.scene"
    const val CLICK_RESP = "notification.superx.clickResp"
    const val BASE_INFOS = "notification.superx.baseInfos"
    const val BASE_ICON = "notification.superx.baseInfos.icon"
    const val BASE_TITLE = "notification.superx.baseInfos.title"
    const val BASE_CONTENT = "notification.superx.baseInfos.content"
    const val CHANGE_RECORD = "notification.superx.changeRecord"

    /** 大卡模板：1 强调信息。 */
    const val TEMPLATE_HIGHLIGHT = 1

    /** 场景：会议（已文档化的场景值里与「进行中的任务」最接近）。 */
    const val SCENE_MEETING = "MEETING"
}

/** 系统岛生命周期操作：0 创建、1 更新、2 结束（vivo extras）。 */
internal fun superIslandOperation(isFirstShow: Boolean, isEnding: Boolean): Int = when {
    isEnding -> 2
    isFirstShow -> 0
    else -> 1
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
