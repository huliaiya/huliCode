package com.hulicode.feature.agent.domain.provider

import java.util.concurrent.ConcurrentHashMap

/**
 * 上下文超限错误识别与限制值提取。
 *
 * 覆盖主流 OpenAI/Anthropic/Gemini 文案，以及 BytePlus Ark（火山方舟）的
 * `Input exceeds the context limit (1048568 tokens). Please shorten the input.`。
 * 注意不要收录 `too many tokens`、`token limit exceeded` 这类可能出现在限流提示里的宽泛短语。
 * 413 只收录带 HTTP/status/error 前缀的写法，避免请求 id 里的数字串误伤。
 */
private val CONTEXT_OVERFLOW_PATTERNS = listOf(
    "context_length_exceeded",
    "context_window_exceeded",
    "maximum context length",
    "maximum context window",
    "context length exceeded",
    "context window exceeded",
    "context limit",
    "context size is",
    "input exceeds the context",
    "input exceeds context",
    "exceeds the context window",
    "exceeds context window",
    "exceeds the maximum allowed input length",
    "maximum allowed input length",
    "exceeds the maximum number of tokens",
    "exceeds the maximum context",
    "input token limit",
    "input tokens exceed",
    "input length exceeds",
    "prompt is too long",
    "input is too long",
    "shorten the input",
    "shorten the conversation",
    "reduce the length of the messages",
    "longer than the model's context",
    // 请求体积超限：切到小窗口/网关限制更严的模型时常见，压缩后重发即可恢复。
    "payload too large",
    "request too large",
    "request entity too large",
    "entity too large",
    "content length too large",
    "too many input tokens",
    "input token count exceeds",
    "http 413",
    "status 413",
    "status code 413",
    "error 413",
    "413 payload",
    "413 request",
    "exceeds the maximum input",
    "maximum input length",
    "input is too large",
    "prompt is too large",
    "prompt too large",
    "request payload size exceeds",
    "payload size exceeds",
    "too many tokens in the prompt",
    "input length and max_tokens exceed"
)

/** 从错误文案中提取上下文限制 token 数，例如 `context limit (1048568 tokens)`。 */
private val CONTEXT_LIMIT_PATTERNS = listOf(
    Regex("""(?:context|input)\s+limit[^0-9]{0,32}([0-9][0-9,]*)""", RegexOption.IGNORE_CASE),
    Regex("""(?:maximum|max)\s+(?:context|input)(?:\s+(?:length|window|tokens?))?[^0-9]{0,32}([0-9][0-9,]*)""", RegexOption.IGNORE_CASE),
    Regex("""maximum\s+number\s+of\s+tokens(?:\s+allowed)?[^0-9]{0,16}([0-9][0-9,]*)""", RegexOption.IGNORE_CASE),
    Regex("""([0-9][0-9,]*)\s*tokens?\s*(?:maximum|limit)""", RegexOption.IGNORE_CASE),
    Regex("""tokens?\s*>\s*([0-9][0-9,]*)""", RegexOption.IGNORE_CASE),
    // 上游双重转义时比较号可能以字面量出现，归一化会先解码；这里再兜底
    // 「100000 maximum」这类只剩上限数字与 maximum 相邻的形态。
    Regex(""">\s*([0-9][0-9,]*)\s*(?:maximum|max|limit)""", RegexOption.IGNORE_CASE)
)

internal fun isContextOverflowError(error: Throwable): Boolean {
    val text = errorTextChain(error)
    if (CONTEXT_OVERFLOW_PATTERNS.any { it in text }) return true
    // OpenAI 兼容网关形态：HTTP 400 + type=invalid_request_error +
    // 「Your input exceeds the context window of this model. Please adjust
    // your input and try again.」invalid_request_error 本身是普通参数错
    // 的通用类型，必须与 context window + exceed/adjust your input 同现
    // 才判超窗，普通 400 参数错误不误判、不无限重试。
    return "invalid_request_error" in text && "context window" in text &&
        ("exceed" in text || "adjust your input" in text)
}

internal fun contextLimitFromOverflowError(error: Throwable): Int? =
    contextLimitFromOverflowText(errorTextChain(error))

/** 从「错误文案」或 stopDetail 中提取真实上下文上限；解析不到返回 null。 */
internal fun contextLimitFromOverflowText(text: String): Int? {
    val normalized = normalizeOverflowText(text)
    for (pattern in CONTEXT_LIMIT_PATTERNS) {
        val raw = pattern.find(normalized)?.groupValues?.getOrNull(1) ?: continue
        val value = raw.replace(",", "").toLongOrNull() ?: continue
        if (value in 1_024L..100_000_000L) return value.toInt()
    }
    return null
}

private fun errorTextChain(error: Throwable): String = normalizeOverflowText(buildString {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6) {
        current.message?.let { append(it).append('\n') }
        if (current is StreamApiException) current.code?.let { append(it).append('\n') }
        // 上游原始 body 可能只挂在 carrier 上、message 被截断：上限数字
        // （如 100000 maximum）常只在 body 里，漏拼就提取不到真实上限。
        if (current is EnrichedHttpException) current.upstreamErrorBody?.let { append(it).append('\n') }
        current = current.cause
        depth++
    }
})

/**
 * 错误文案归一化：小写 + 解码双重转义。
 * 中转网关常把上游 JSON 再转义一层，比较号以字面量 `\u003e` 出现
 * （如 `prompt is too long: 100001 tokens \u003e 100000 maximum`），
 * 不解码则上限提取的 `tokens > N` 形态永远匹配不到，恢复只能按配置
 * 窗口打折猜目标，压完仍超上游 100k 上限、反复 400。
 */
internal fun normalizeOverflowText(text: String): String {
    val decoded = UNICODE_ESCAPE_REGEX.replace(text) { match ->
        val code = match.groupValues[1].toIntOrNull(16)
        if (code != null && code in 0x20..0x7E) code.toChar().toString() else match.value
    }
    return decoded
        .replace("&gt;", ">")
        .replace("&lt;", "<")
        .replace("&amp;", "&")
        .lowercase()
}

private val UNICODE_ESCAPE_REGEX = Regex("""\\+u([0-9a-fA-F]{4})""")

/**
 * 跨轮学习「某渠道下某模型实际上接受的输入上限」。
 *
 * 模型元数据窗口可能远大于中转部署的单请求上限（如元数据 1M、上游
 * 只收 100000 prompt tokens）：此前上限只活在单次超限恢复里，每一轮
 * 都先按大窗口压缩到 136k、撞一次 400、再恢复，用户看到的就是
 * 「压缩完成紧接着请求失败」。这里按 providerId + baseUrl + model
 * 进程内缓存学到的最小上限，发送前预算与手动 /compress 都按它封顶；
 * 不落盘，渠道侧放宽后重启即可重新学，不会被永久钉死。
 */
object ContextLimitLearning {

    /**
     * [explicit] 区分证据强度：错误文案明示数字（explicit）与按预测
     * 输入 85% 推断（inferred）。推断值有效期短得多、不能刷新或
     * 覆盖明示值，防止一次估算偏差把预算长期钉死在小值。
     * [firstLearnedAtMs] 是绝对过期锚点：反复命中刷新 [learnedAtMs]
     * 也不能把同一上限无限续命。
     */
    private data class Learned(
        val limit: Int,
        val learnedAtMs: Long,
        val firstLearnedAtMs: Long,
        val explicit: Boolean
    ) {
        fun isExpired(nowMs: Long): Boolean {
            val ttl = if (explicit) LEARNED_LIMIT_TTL_MS else INFERRED_LIMIT_TTL_MS
            return nowMs - learnedAtMs > ttl ||
                nowMs - firstLearnedAtMs > LEARNED_LIMIT_MAX_AGE_MS
        }
    }

    private val limits = ConcurrentHashMap<String, Learned>()

    fun learnedLimit(
        providerId: String,
        baseUrl: String,
        model: String,
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        val key = key(providerId, baseUrl, model) ?: return null
        val learned = limits[key] ?: return null
        // 学到的上限会过期：渠道放宽、或当初误学偏小（把 max_tokens
        // 上限/单条消息上限误认成上下文上限）时，只降不升会永久把
        // 预算钉死在小值、每轮过度压缩。过期后重新按元数据走，
        // 真超限时再学一次即可。
        if (learned.isExpired(nowMs)) {
            limits.remove(key, learned)
            return null
        }
        return learned.limit
    }

    /**
     * 一次成功请求实测输入已超过学到的上限，证明该上限不成立
     * （误学或渠道已放宽）：立即撤销，不等过期。成功量未超过上限
     * 时不调整——那只证明上限不小于本次量级，真实上限仍可能是它。
     */
    fun observeSuccess(
        providerId: String,
        baseUrl: String,
        model: String,
        inputTokens: Int
    ) {
        if (inputTokens <= 0) return
        val key = key(providerId, baseUrl, model) ?: return
        val learned = limits[key] ?: return
        if (inputTokens > learned.limit) limits.remove(key, learned)
    }

    /** 记录一次超限失败里明示的上限；解析不到返回 null 且不学习。 */
    fun observe(
        providerId: String,
        baseUrl: String,
        model: String,
        error: Throwable?,
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        if (error == null || !isContextOverflowError(error)) return null
        val limit = contextLimitFromOverflowError(error) ?: return null
        return observeLimit(providerId, baseUrl, model, limit, explicit = true, nowMs = nowMs)
    }

    /**
     * 超限文案没明示上限数字时（如「input exceeds the context window of
     * this model」）按本次预测输入推断：真实上限必小于实际输入，取预测
     * 的 85% 作为保守上限跨轮学习，避免每轮按元数据大窗口再撞一次 400。
     * 后续成功请求若超过该值，observeSuccess 会立即撤销误学；
     * 推断值短有效期且重复推断不续命，估算偏差不会长期钉死。
     */
    fun observeInferred(
        providerId: String,
        baseUrl: String,
        model: String,
        predictedInputTokens: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        if (predictedInputTokens < MIN_LEARNABLE_LIMIT) return null
        val inferred = (predictedInputTokens * 0.85).toInt()
        if (inferred < MIN_LEARNABLE_LIMIT) return null
        return observeLimit(providerId, baseUrl, model, inferred, explicit = false, nowMs = nowMs)
    }

    fun observeText(
        providerId: String,
        baseUrl: String,
        model: String,
        text: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        val limit = text?.let { contextLimitFromOverflowText(it) } ?: return null
        return observeLimit(providerId, baseUrl, model, limit, explicit = true, nowMs = nowMs)
    }

    private fun observeLimit(
        providerId: String,
        baseUrl: String,
        model: String,
        limit: Int,
        explicit: Boolean,
        nowMs: Long
    ): Int? {
        val key = key(providerId, baseUrl, model) ?: return null
        // 过小的数字多半是误解析（输出上限、单消息上限等），只供本次
        // 恢复参考、不跨轮学习，避免把预算钉死在几千 token。
        if (limit < MIN_LEARNABLE_LIMIT) return limit
        val candidate = Learned(limit, nowMs, nowMs, explicit)
        val stored = limits.merge(key, candidate) { old, new ->
            when {
                // 旧值已过期：新证据直接取代，重新计时。
                old.isExpired(nowMs) -> new
                // 推断证据弱于明示值：不覆盖、不续命明示上限。
                !new.explicit && old.explicit -> old
                // 重复推断只许压低、不刷新 learnedAt/firstLearned：
                // 否则每轮推断都续命，误学推断值永不过期。
                !new.explicit -> old.copy(limit = minOf(old.limit, new.limit))
                // 明示值以最新一次为准，包括比旧值大：此前更大明示值
                // 只刷新旧小值的时效，误学小上限被反复续命、永不过期，
                // 且真实大上限永远学不进来。渠道收紧时下一次超限
                // 明示小值会再压回来。
                new.limit > old.limit -> new
                // 明示同值/更小：覆盖并刷新，但保留 firstLearned 锚点，
                // 绝对过期到点仍强制重新学习。
                else -> new.copy(firstLearnedAtMs = old.firstLearnedAtMs)
            }
        }
        while (limits.size > MAX_ENTRIES) {
            val victim = limits.entries.minByOrNull { it.value.learnedAtMs }?.key ?: break
            limits.remove(victim)
        }
        return stored?.limit
    }

    /** 测试用：清掉全部学习结果。 */
    fun clear() = limits.clear()

    private fun key(providerId: String, baseUrl: String, model: String): String? {
        val owner = providerId.trim()
        val endpoint = baseUrl.trim().trimEnd('/').let { raw ->
            val schemeEnd = raw.indexOf("://")
            if (schemeEnd < 0) raw else {
                val rest = raw.substring(schemeEnd + 3)
                val pathStart = rest.indexOf('/')
                val host = if (pathStart < 0) rest else rest.substring(0, pathStart)
                val path = if (pathStart < 0) "" else rest.substring(pathStart)
                raw.substring(0, schemeEnd).lowercase() + "://" + host.lowercase() + path
            }
        }
        val name = model.trim()
        if ((owner.isBlank() && endpoint.isBlank()) || name.isBlank()) return null
        return "$owner\n$endpoint\n$name"
    }

    private const val MAX_ENTRIES = 256

    /** 明示上限的有效期：过期重新学习，防误学/渠道变更后永久钉死。 */
    private const val LEARNED_LIMIT_TTL_MS = 30 * 60 * 1000L

    /** 推断上限的有效期：证据弱，短效防估算偏差钉死预算。 */
    private const val INFERRED_LIMIT_TTL_MS = 5 * 60 * 1000L

    /** 同一上限的绝对最长存活：反复命中刷新也不能无限续命。 */
    private const val LEARNED_LIMIT_MAX_AGE_MS = 2 * 60 * 60 * 1000L

    /**
     * 低于此值的「上限」不跨轮学习（多半误解析了输出/单消息上限，
     * 常见输出上限就在 16k 以内）；只返回给本次恢复参考。
     */
    private const val MIN_LEARNABLE_LIMIT = 16_384
}
