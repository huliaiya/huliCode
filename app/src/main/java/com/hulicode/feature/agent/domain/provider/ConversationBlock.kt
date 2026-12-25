package com.hulicode.feature.agent.domain.provider

import retrofit2.HttpException

internal class ConversationBlockedException : IllegalStateException("CONVERSATION_BLOCKED")

private val STOPPED_FOLLOW_UP_REQUESTS = Regex("""后续请求\s*已被?自动[中终]止""")
private val HTTP_STATUS_PREFIX = Regex("""^\s*HTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE)

private fun hasBlockNotice(raw: String?): Boolean {
    if (raw == null) return false
    val text = if (raw.startsWith('{')) {
        if ("本会话" !in raw && "\\u" !in raw) return false
        extractHttpErrorDetail(raw)
    } else raw
    val start = text.indexOf("本会话")
    if (start < 0 || STOPPED_FOLLOW_UP_REQUESTS.find(text, start) == null) return false
    val status = HTTP_STATUS_PREFIX.find(text)?.groupValues?.get(1)
    return status == null || status == "400"
}

internal fun isConversationBlocked(error: Throwable): Boolean {
    var current: Throwable? = error
    var depth = 0
    var noticeFound = false
    while (current != null && depth < 6) {
        when (current) {
            is ConversationBlockedException -> return true
            is HttpException -> return current.code() == 400 &&
                (noticeFound || hasBlockNotice(current.message) || hasBlockNotice(current.extractRawErrorBody()))
            is EnrichedHttpException -> return current.statusCode == 400 &&
                (noticeFound || hasBlockNotice(current.message) || hasBlockNotice(current.upstreamErrorBody))
        }
        // 包装异常可能复制上游文案，仍以 cause 链中的实际 HTTP 状态为准。
        noticeFound = noticeFound || hasBlockNotice(current.message)
        current = current.cause
        depth++
    }
    return noticeFound
}
