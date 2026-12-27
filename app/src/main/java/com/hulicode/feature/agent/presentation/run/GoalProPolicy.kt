package com.hulicode.feature.agent.presentation.run

/**
 * 目标 Pro 模式的纯判定逻辑：哪些错误可自动重试、退避多久、预算是否将耗尽。
 *
 * Pro 模式开启后，目标运行遇到的绝大多数错误（网络/超时/限流/服务端/断流/工具失败/
 * 循环打断/压缩失败）都自动重试；只有重试也解决不了、必须用户介入的错误才停下提示：
 * API Key 失效、需要登录授权、权限被拒。余额/额度不足不再停：余额可能恢复、
 * 公益站额度可能刷新，退避后继续重试（403 余额优先于普通 403 权限拒绝）。
 */
internal object GoalProPolicy {

    /** 第 [retryCount] 次重试前的退避毫秒数：5/15/30/60 秒封顶。 */
    fun backoffMs(retryCount: Int): Long = when {
        retryCount <= 1 -> 5_000L
        retryCount == 2 -> 15_000L
        retryCount == 3 -> 30_000L
        else -> 60_000L
    }

    /** 从错误文本里解析 Retry-After（秒），没有则返回 null。 */
    fun retryAfterMs(error: String?): Long? {
        if (error.isNullOrBlank()) return null
        val match = RETRY_AFTER_REGEX.find(error) ?: return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return null
        return (seconds * 1_000L).coerceIn(1_000L, 300_000L)
    }

    /** 本次重试实际等待：限流时优先看 Retry-After，否则指数退避。 */
    fun delayMs(retryCount: Int, error: String?): Long =
        retryAfterMs(error) ?: backoffMs(retryCount)

    /**
     * 错误是否属于「重试解决不了、必须用户介入」：Key 失效、登录授权、权限拒绝。
     * 其余一律可重试（包括未知错误——Pro 模式宁可多试，不轻易停）。
     *
     * 余额/额度不足可重试：403 且文案为 insufficient_balance 等时，余额证据
     * 优先于普通 403/forbidden 的不可重试判定，退避后继续（见 [delayMs]，
     * Retry-After 优先）。但 Key 失效/登录授权类硬错误仍停，不被余额文案掩盖。
     */
    fun isNonRetryable(error: String?, reasonCode: String?): Boolean {
        val text = "${reasonCode.orEmpty()} ${error.orEmpty()}".lowercase()
        if (text.isBlank()) return false
        if (HARD_NON_RETRYABLE_MARKERS.any { it in text }) return true
        if (BALANCE_MARKERS.any { it in text }) return false
        return PERMISSION_NON_RETRYABLE_MARKERS.any { it in text }
    }

    /** 预算使用率达到 90%（但未耗尽）时提前提示。 */
    fun budgetNearlyExhausted(usedTurns: Int, maxTurns: Int, usedTokens: Long, maxTokens: Long): Boolean {
        if (maxTurns > 0 && usedTurns < maxTurns && usedTurns * 10 >= maxTurns * 9) return true
        if (maxTokens > 0 && usedTokens < maxTokens && usedTokens * 10 >= maxTokens * 9) return true
        return false
    }

    /** 连续同类错误换策略的提示语（拼进重试提示，不清除上下文）。 */
    fun strategyHint(retryCount: Int): String = when {
        retryCount <= 1 -> "直接继续推进，不要重复已经完成的工作。"
        retryCount == 2 -> "换一种方法推进：先检查上一步失败的原因，避开同样的操作。"
        retryCount == 3 -> "降低思考强度、拆小步骤，先完成最小可验证的一步再继续。"
        else -> "先压缩/整理当前上下文要点，再从未完成处继续；仍失败就换工具或换路径，不要原样重试。"
    }

    private val RETRY_AFTER_REGEX = Regex("""(?i)retry[- ]?after["']?\s*[:=]\s*(\d+)""")

    // 硬错误：Key 失效/登录授权，文案里即使同时出现余额词也仍须用户介入。
    private val HARD_NON_RETRYABLE_MARKERS = listOf(
        "invalid api key", "invalid_api_key", "incorrect api key", "api key invalid",
        "unauthorized", "authentication failed", "auth failed", "http 401", "status 401",
        "login required", "需要登录", "请先登录", "授权失效", "key 已失效", "密钥无效"
    )

    // 余额/额度不足：可重试，优先于下方普通 403 权限拒绝判定。
    private val BALANCE_MARKERS = listOf(
        "insufficient account balance", "insufficient balance", "insufficient_balance",
        "insufficient_quota", "insufficient quota", "insufficient funds",
        "insufficient credit", "credit balance", "quota exceeded", "quota_exceeded",
        "billing_error", "余额不足", "余额不够", "额度不足", "额度已用完", "欠费"
    )

    // 普通权限拒绝（无余额证据的 403）：重试解决不了，停下提示。
    private val PERMISSION_NON_RETRYABLE_MARKERS = listOf(
        "permission denied", "forbidden", "http 403", "status 403"
    )
}
