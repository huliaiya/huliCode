package com.hulicode.feature.agent.domain.provider

import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class ConversationBlockTest {

    private val notice = "本会话已被拦截，后续请求已自动中止；请清理后新开会话继续"

    private fun httpError(code: Int, body: String) =
        HttpException(Response.error<Any>(code, body.toResponseBody(null)))

    private fun assertBlocked(error: Throwable) {
        assertTrue(isConversationBlocked(error))
        assertFalse(isRetriableConversationError(error))
        assertFalse(error.isKeySwitchFailure(setOf(400)))
        assertFalse(isBadRequestError(error))
    }

    private fun assertRedacted(error: Throwable) {
        assertTrue(error is ConversationBlockedException)
        assertEquals("CONVERSATION_BLOCKED", error.message)
        assertNull(error.cause)
        assertBlocked(error)
    }

    @Test
    fun blocked_http_400_reuses_cached_body_but_redacts_enriched_error() {
        val body = """{"error":{"type":"invalid_request_error","message":"$notice"}}"""
        val http = httpError(400, body)

        assertBlocked(http)
        assertEquals(body, http.extractRawErrorBody())
        val enriched = http.enrichWithHttpErrorBody()
        assertRedacted(enriched)
        assertBlocked(IllegalStateException("wrapped", enriched))
        assertBlocked(IllegalStateException("wrapped", httpError(400, notice)))
    }

    @Test
    fun explicit_notice_wins_over_stream_codes_and_wrapper_messages() {
        val message = "本会话因上游策略限制不能继续。\n后续请求已自动中止；请清理后新开会话继续"
        val stream = StreamApiException("invalid_request_error", message)

        assertBlocked(stream)
        val wrapped = IllegalStateException("HTTP 400 invalid request", stream)
        assertBlocked(wrapped)
        assertRedacted(wrapped.enrichWithHttpErrorBody())
        assertBlocked(IllegalStateException("HTTP 400: $notice"))
        assertBlocked(StreamApiException("permission_denied", notice))
    }

    @Test
    fun ordinary_400_keeps_retry_custom_key_switch_and_history_recovery() {
        val body = """{"error":{"type":"invalid_request_error","message":"Invalid parameter"},"input":"$notice"}"""
        val http = httpError(400, body)

        assertFalse(isConversationBlocked(http))
        assertTrue(isRetriableConversationError(http))
        assertFalse(http.isKeySwitchFailure())
        assertTrue(http.isKeySwitchFailure(setOf(400)))
        assertTrue(isBadRequestError(http))
        val enriched = http.enrichWithHttpErrorBody() as EnrichedHttpException
        assertSame(http, enriched.cause)
        assertEquals("HTTP 400: Invalid parameter", enriched.message)
        assertEquals(body, enriched.upstreamErrorBody)
    }

    @Test
    fun hints_or_unrelated_message_fragments_are_not_a_block() {
        listOf(
            "invalid_request_error",
            "请清理后新开会话继续",
            "本会话建议清理历史，后续请求可以继续",
            "本会话本次请求已被拦截，请修改后重试",
            "后续请求已自动中止"
        ).forEach { message ->
            val stream = StreamApiException("invalid_request_error", message)
            assertFalse(message, isConversationBlocked(stream))
            assertTrue(message, isRetriableConversationError(stream))
            assertTrue(message, isBadRequestError(stream))
            assertSame(stream, stream.enrichWithHttpErrorBody())
        }
        assertFalse(isConversationBlocked(IllegalStateException("本会话", Exception("后续请求已自动中止"))))
        assertFalse(isConversationBlocked(IllegalStateException("HTTP 503: $notice")))
        val forbidden = httpError(403, notice).enrichWithHttpErrorBody()
        assertFalse(isConversationBlocked(IllegalStateException(forbidden)))
        assertTrue(forbidden.isKeySwitchFailure(setOf(403)))
    }

    @Test
    fun blocked_stream_stops_before_key_callback_and_retry() = runTest {
        val blocked = StreamApiException("invalid_request_error", notice)
        var attempts = 0
        val failure = runCatching {
            streamWithStaircaseRetry(
                maxRetries = 2,
                onKeyFailure = { _, _ -> error("unexpected key switch") },
                attemptOnce = {
                    attempts++
                    throw blocked
                }
            )
        }.exceptionOrNull()

        assertSame(blocked, failure)
        assertEquals(1, attempts)
    }
}
