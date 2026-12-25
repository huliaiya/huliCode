package com.hulicode.feature.agent.domain.provider

import retrofit2.HttpException
import java.io.IOException

/**
 * Anthropic 400：回传的历史 thinking 块签名校验失败。
 *
 * [fromMessageId] 是报错消息在会话历史中的 id。上游把索引打码（如 `***.***.content.0`）
 * 或换了文案时无法定位，此时为 null，调用方应清空全部历史的 thinking 快照。
 */
class ThinkingSignatureInvalidException(
    val fromMessageId: String?,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

private val THINKING_SIGNATURE_MARKERS = listOf(
    "Invalid `signature` in `thinking` block",
    "Invalid signature in thinking block"
)

private val MESSAGE_POSITION = Regex("""messages\.(\d+)\.content\.(\d+)""")

/**
 * 从 400 响应体解析要清理的起始消息 id；不是签名错误时返回 null。
 * 识别只看文案，位置解析失败不影响降级（fromMessageId 为 null 表示清理全部）。
 */
internal fun thinkingSignatureError(
    body: String,
    sourceIds: List<String>,
    cause: Throwable? = null
): ThinkingSignatureInvalidException? {
    if (THINKING_SIGNATURE_MARKERS.none { body.contains(it) }) return null
    val messageIndex = MESSAGE_POSITION.find(body)?.groupValues?.get(1)?.toIntOrNull()
    return ThinkingSignatureInvalidException(
        fromMessageId = messageIndex?.let { sourceIds.getOrNull(it) },
        message = "thinking 块签名校验失败（400）",
        cause = cause
    )
}

/**
 * 可尝试历史恢复的 400/无效请求错误识别（跨模型回传旧快照是最常见根因）。
 * 覆盖 StreamApiException 的结构化 code、HttpException 状态码与常见错误文案。
 */
internal fun isBadRequestError(error: Throwable): Boolean {
    if (isConversationBlocked(error)) return false
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6) {
        if (current is StreamApiException && current.code in BAD_REQUEST_CODES) return true
        if (current is HttpException && current.code() == 400) return true
        val text = (current.message ?: "").lowercase()
        if (BAD_REQUEST_TEXT.any { it in text }) return true
        current = current.cause
        depth++
    }
    return false
}

private val BAD_REQUEST_CODES = setOf("invalid_request_error", "invalid_request", "invalid_argument", "bad_request")

private val BAD_REQUEST_TEXT = listOf("http 400", "status 400", "status code 400", "error 400", "bad request", "invalid request")

/**
 * 判断一次 HTTP 失败是否为 thinking 签名错误。
 * 用 peekBody 读错误体，不消费原始 body，后续错误日志仍能取到内容。
 */
internal fun Throwable.asThinkingSignatureInvalid(sourceIds: List<String>): ThinkingSignatureInvalidException? {
    if (this !is HttpException || code() != 400) return null
    // extractRawErrorBody 会把原文缓存给后续 enrich/日志复用，这里消费 body 不影响诊断。
    val body = extractRawErrorBody() ?: return null
    return thinkingSignatureError(body, sourceIds, this)
}