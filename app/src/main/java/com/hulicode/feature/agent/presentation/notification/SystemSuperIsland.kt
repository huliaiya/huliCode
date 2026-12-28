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
 * 故取持久化值、本进程已发出的最大值与当前秒级时间戳的较大者再加一，
 * 保证跨进程单调递增。持久化用 apply 异步落盘（息屏脱敏在主线程构建，
 * 同步 commit 有 ANR 风险）；apply 丢失时同秒重启最多丢一包，下次渲染恢复。
 */
internal fun nextIslandSequence(
    persisted: Long,
    nowEpochSeconds: Long,
    lastIssued: Long = 0L
): Long = maxOf(persisted, nowEpochSeconds, lastIssued) + 1

/**
 * 通知渠道是否被用户单独关掉（重要性 IMPORTANCE_NONE=0）。
 * 应用级 areNotificationsEnabled 查不到渠道级关闭：渠道关掉时 notify 被系统
 * 静默丢弃，调用方必须先查渠道，否则会误以为已提醒。
 * importance 为 null 表示渠道不存在（低版本/未创建），按未拦截处理。
 */
internal fun notificationChannelBlocked(importance: Int?): Boolean = importance == 0

/**
 * 审批渠道是否被降到无声档（重要性低于 IMPORTANCE_DEFAULT=3，如 LOW/MIN）：
 * 通知只进通知栏不弹窗不响铃。此时仍要发出（至少可见），但不能标记为
 * 「已提醒」，用户把渠道调回来后要能重新弹窗提醒。
 */
internal fun approvalChannelSilent(importance: Int?): Boolean =
    importance != null && importance in 1 until 3

/** vivo 结束操作发出后延迟撤销是否该执行：代次未被新一轮上岛/结束取代且岛未重新显示。 */
internal fun shouldCancelEndingNotification(
    scheduledGeneration: Long,
    currentGeneration: Long,
    islandShowing: Boolean
): Boolean = scheduledGeneration == currentGeneration && !islandShowing

/**
 * 岛 extras（小米 param / vivo baseInfos / 状态栏短文本）里能放的文案：
 * VISIBILITY_PRIVATE + publicVersion 只脱敏通知正文，厂商 extras 不受其管辖，
 * 锁屏/AOD 会直接展示 extras 里的会话名与状态细节（文件名/命令等）。
 * 锁屏时 extras 一律换成脱敏公开文案，解锁后重渲染恢复。
 */
internal fun islandExtrasText(
    locked: Boolean,
    title: String,
    sessionTitle: String,
    publicTitle: String
): Pair<String, String> =
    if (locked) publicTitle to publicTitle else title to sessionTitle

/** 小米焦点通知存续时长（分钟）；长任务靠管理器在到期前周期刷新续期。 */
internal const val XIAOMI_FOCUS_TIMEOUT_MINUTES = 120

/** 岛/审批通知周期刷新间隔：须明显小于小米 timeout 与通知 setTimeoutAfter。 */
internal const val NOTIFICATION_REFRESH_INTERVAL_MS = 25 * 60 * 1000L

/**
 * 通知自动过期时长：进程被杀后 ongoing/审批通知不再永久残留；
 * 进程存活时周期刷新会不断续期，长任务不消失。
 */
internal const val NOTIFICATION_TIMEOUT_AFTER_MS = 40 * 60 * 1000L

/**
 * 通知权限/渠道被关时的复查间隔：权限状态不走 Flow，用户在系统设置里
 * 重新打开后（尤其从通知栏快捷设置改渠道）没有状态变化触发重渲染，
 * 任务/审批仍在时周期复查，恢复后立即补发。
 */
internal const val NOTIFICATION_PERMISSION_RECHECK_MS = 30_000L

/** 状态栏芯片/流体云胶囊短文本：只留状态主干并截断，避免超宽被系统丢弃。 */
internal fun shortCriticalText(title: String): String =
    truncateGraphemes(title.substringBefore(" · ").trim(), 12)
        .ifBlank { truncateGraphemes(title, 12) }

/** 按字素簇截断（emoji 代理对/ZWJ 序列/组合符不切坏），最多 [maxClusters] 簇。 */
internal fun truncateGraphemes(text: String, maxClusters: Int): String {
    if (maxClusters <= 0) return ""
    val iterator = java.text.BreakIterator.getCharacterInstance()
    iterator.setText(text)
    var end = iterator.first()
    var count = 0
    while (count < maxClusters) {
        val next = iterator.next()
        if (next == java.text.BreakIterator.DONE) return text
        end = next
        count++
    }
    return text.substring(0, end)
}

internal const val XIAOMI_FOCUS_PARAM_KEY = "miui.focus.param"
internal const val XIAOMI_FOCUS_PICS_KEY = "miui.focus.pics"
internal const val XIAOMI_FOCUS_PIC_KEY = "miui.focus.pic_super_island"

/**
 * 拼小米焦点通知/超级岛参数（param_v2）。status 是当前状态文案
 * （思考/调用工具/写文件/MCP/压缩/等审批，带细节），sessionTitle 是会话名。
 * 更新时不自动展开（enableFloat=false），同一通知 id 反复 notify 即更新岛内容。
 */
internal fun xiaomiFocusParam(
    status: String,
    sessionTitle: String,
    sequence: Long,
    highlight: Boolean = false,
    colorHex: String = "#F97316"
): String {
    // param 上限 3072 字节且文案在 ticker/aod/大岛/baseInfo 重复出现，
    // 按显示宽度截断（全角 2 单位）保证不超限被系统整包丢弃。
    val s = jsonEscape(truncateIslandText(status, 40))
    val t = jsonEscape(truncateIslandText(sessionTitle, 40))
    val color = colorHex.takeIf { it.matches(Regex("#[0-9A-Fa-f]{6}")) } ?: "#F97316"
    return """{"param_v2":{"protocol":1,"business":"ai_agent","enableFloat":false,"islandFirstFloat":false,"updatable":true,"reopen":"reopen","timeout":$XIAOMI_FOCUS_TIMEOUT_MINUTES,"filterWhenNoPermission":false,"sequence":$sequence,"ticker":"$s","tickerPic":"$XIAOMI_FOCUS_PIC_KEY","aodTitle":"$s","aodPic":"$XIAOMI_FOCUS_PIC_KEY","param_island":{"islandProperty":1,"highlightColor":"$color","bigIslandArea":{"imageTextInfoLeft":{"type":1,"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"},"textInfo":{"title":"$s","content":"$t","showHighlightColor":$highlight}},"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"}},"smallIslandArea":{"picInfo":{"type":1,"pic":"$XIAOMI_FOCUS_PIC_KEY"}}},"baseInfo":{"type":2,"title":"$s","content":"$t","colorTitle":"$color"}}}"""
}

/** 小米结束岛参数：cancel=true 触发系统移除焦点通知/超级岛。 */
internal fun xiaomiFocusCancelParam(sequence: Long): String =
    """{"param_v2":{"protocol":1,"business":"ai_agent","updatable":true,"reopen":"reopen","cancel":true,"sequence":$sequence}}"""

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

/**
 * vivo 原子岛更新频率上限：同一活动最多每 10 秒更新一次，超限更新被系统
 * 直接丢弃（阿里云 EMAS vivo 原子岛文档 Limitations）。上游状态每 500ms
 * 采样一次，不节流的话绝大多数更新（含等待审批）会被丢且不再补发，
 * 故 vivo 通道必须合并到 10 秒一发、 trailing 发送最新状态。
 */
internal const val VIVO_MIN_UPDATE_INTERVAL_MS = 10_000L

/** vivo 单个活动最长显示 8 小时、2 小时无更新被系统清除；到期前重创建续命。 */
internal const val VIVO_RECREATE_AFTER_MS = 7 * 60 * 60 * 1000L

/** 距下一次可发送 vivo 更新还需等待的毫秒数；从未发送或已满间隔为 0。 */
internal fun vivoUpdateDelayMs(lastSentAtMs: Long, nowMs: Long): Long =
    if (lastSentAtMs <= 0L) 0L
    else (VIVO_MIN_UPDATE_INTERVAL_MS - (nowMs - lastSentAtMs)).coerceAtLeast(0L)

/** vivo 岛已显示够久需用创建操作（operation=0）重建，避免 8 小时上限被清除。 */
internal fun vivoShouldRecreate(createdAtMs: Long, nowMs: Long): Boolean =
    createdAtMs > 0L && nowMs - createdAtMs >= VIVO_RECREATE_AFTER_MS

/**
 * vivo `changeRecord` 是 int 型更新序号（系统丢弃序号更小的更新），
 * 必须 putInt 写入：此前 putLong 类型不符，系统按类型取值会拿不到序号。
 * 岛序号以秒级时间戳为底、Int 范围内单调，钳制防溢出回退。
 */
internal fun vivoChangeRecord(sequence: Long): Int =
    sequence.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

/**
 * 岛文案按显示宽度截断：全角字符按 2 单位计（与 vivo 标题 40 单位、
 * 正文 100 单位的计数口径一致），避免胶囊/大卡超宽被系统整段丢弃。
 */
internal fun truncateIslandText(text: String, maxUnits: Int): String {
    if (maxUnits <= 0) return ""
    var units = 0
    val out = StringBuilder()
    // 按字素簇走：逐 Char 会把 emoji 代理对/ZWJ 序列切成乱码半截。
    val iterator = java.text.BreakIterator.getCharacterInstance()
    iterator.setText(text)
    var start = iterator.first()
    while (true) {
        val end = iterator.next()
        if (end == java.text.BreakIterator.DONE) break
        val cluster = text.substring(start, end)
        val width = if (cluster.any { it.code > 0xFF }) 2 else 1
        if (units + width > maxUnits) break
        units += width
        out.append(cluster)
        start = end
    }
    return out.toString().trimEnd()
}

/** 多会话上岛优先级：等待审批最先，其次异常/压缩/工具，思考最后。 */
internal fun islandKindPriority(kind: FloatingStatusKind): Int = when (kind) {
    FloatingStatusKind.APPROVAL -> 0
    FloatingStatusKind.ERROR -> 1
    FloatingStatusKind.COMPACTING -> 2
    FloatingStatusKind.TOOL -> 3
    FloatingStatusKind.THINKING -> 4
    FloatingStatusKind.DONE -> 5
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
