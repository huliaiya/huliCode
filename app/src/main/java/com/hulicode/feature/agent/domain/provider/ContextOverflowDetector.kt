package com.hulicode.feature.agent.domain.provider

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
    Regex("""tokens?\s*>\s*([0-9][0-9,]*)""", RegexOption.IGNORE_CASE)
)

internal fun isContextOverflowError(error: Throwable): Boolean {
    val text = errorTextChain(error)
    return CONTEXT_OVERFLOW_PATTERNS.any { it in text }
}

internal fun contextLimitFromOverflowError(error: Throwable): Int? =
    contextLimitFromOverflowText(errorTextChain(error))

/** 从「错误文案」或 stopDetail 中提取真实上下文上限；解析不到返回 null。 */
internal fun contextLimitFromOverflowText(text: String): Int? {
    val normalized = text.lowercase()
    for (pattern in CONTEXT_LIMIT_PATTERNS) {
        val raw = pattern.find(normalized)?.groupValues?.getOrNull(1) ?: continue
        val value = raw.replace(",", "").toLongOrNull() ?: continue
        if (value in 1_024L..100_000_000L) return value.toInt()
    }
    return null
}

private fun errorTextChain(error: Throwable): String = buildString {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6) {
        current.message?.let { append(it).append('\n') }
        if (current is StreamApiException) current.code?.let { append(it).append('\n') }
        current = current.cause
        depth++
    }
}.lowercase()
