package com.hulicode.feature.agent.domain.workflow

/**
 * 按会话的压缩失败退避：模型摘要失败、无收益或转本地兜底后，自动压缩在冷却期内
 * 不再重复调用摘要模型（改走本地兜底或直接发送），避免每发一条消息就白跑一轮
 * 摘要并刷屏报「压缩失败」。
 *
 * 冷却时长随连续失败次数指数增长（1→2→4→8→16→30 分钟封顶）；历史明显增长
 * （新增内容足够多、值得重新摘要）或固定开销明显下降（关了工具/MCP、换大窗口
 * 模型）时提前解除。模型摘要成功即清零。手动 /compress 不受冷却限制，由调用方
 * 以 manual 标记绕过本判定。
 *
 * 状态只存内存：进程重启后重新计数即可，历史原文始终在库里，不靠退避状态保数据。
 */
internal class CompactionBackoff {

    private data class State(
        val failures: Int,
        val cooldownUntilMs: Long,
        val historyTokens: Int,
        val fixedTokens: Int
    )

    private val states = object : LinkedHashMap<String, State>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>): Boolean =
            size > MAX_TRACKED_SESSIONS
    }

    /**
     * 当前是否处于冷却期。无会话 id 时无法按会话追踪，直接放行（上层仍有单轮
     * 失败上限兜底）。历史增长或固定开销下降达到门槛时视为局面已变，解除冷却。
     */
    @Synchronized
    fun isCoolingDown(sessionId: String?, nowMs: Long, historyTokens: Int, fixedTokens: Int): Boolean {
        if (sessionId.isNullOrBlank()) return false
        val state = states[sessionId] ?: return false
        if (nowMs >= state.cooldownUntilMs) return false
        val growthThreshold = maxOf(MIN_HISTORY_GROWTH_TOKENS, state.historyTokens / 4)
        if (historyTokens >= state.historyTokens + growthThreshold) return false
        val fixedDropThreshold = maxOf(MIN_FIXED_DROP_TOKENS, state.fixedTokens / 10)
        if (state.fixedTokens > 0 && fixedTokens <= state.fixedTokens - fixedDropThreshold) return false
        return true
    }

    /** 记录一次失败并延长冷却，返回连续失败次数。冷却期内重复失败不叠加（调用方应避免重复记录）。 */
    @Synchronized
    fun recordFailure(sessionId: String?, nowMs: Long, historyTokens: Int, fixedTokens: Int): Int {
        if (sessionId.isNullOrBlank()) return 0
        val failures = (states[sessionId]?.failures ?: 0) + 1
        states[sessionId] = State(
            failures = failures,
            cooldownUntilMs = nowMs + cooldownMs(failures),
            historyTokens = historyTokens,
            fixedTokens = fixedTokens
        )
        return failures
    }

    /** 模型摘要成功：清掉该会话的失败计数与冷却。 */
    @Synchronized
    fun recordSuccess(sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        states.remove(sessionId)
    }

    @Synchronized
    fun failures(sessionId: String?): Int =
        if (sessionId.isNullOrBlank()) 0 else states[sessionId]?.failures ?: 0

    companion object {
        const val BASE_COOLDOWN_MS = 60_000L
        const val MAX_COOLDOWN_MS = 30 * 60_000L
        const val MIN_HISTORY_GROWTH_TOKENS = 2_000
        const val MIN_FIXED_DROP_TOKENS = 1_000
        private const val MAX_TRACKED_SESSIONS = 64

        /** 第 [failures] 次连续失败后的冷却时长：指数增长并封顶。 */
        fun cooldownMs(failures: Int): Long {
            if (failures <= 0) return 0L
            val shift = (failures - 1).coerceAtMost(10)
            return (BASE_COOLDOWN_MS shl shift).coerceAtMost(MAX_COOLDOWN_MS)
        }
    }
}
