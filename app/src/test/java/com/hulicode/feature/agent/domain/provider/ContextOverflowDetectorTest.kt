package com.hulicode.feature.agent.domain.provider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextOverflowDetectorTest {

    @Test
    fun bytePlusArkInputExceedsContextLimit_isOverflowAndParsesLimit() {
        val error = IllegalStateException(
            "HTTP 400: Input exceeds the context limit (1048568 tokens). Please shorten the input. " +
                "Request id: 0217978094762376585bd5ca73f585e03433a4e796b3314a6ff56"
        )

        assertTrue(isContextOverflowError(error))
        assertEquals(1_048_568, contextLimitFromOverflowError(error))
    }

    @Test
    fun commonProviderWording_isOverflow() {
        assertTrue(isContextOverflowError(IllegalStateException("context limit exceeded")))
        assertTrue(isContextOverflowError(IllegalStateException("Request is over the context limit")))
        assertTrue(isContextOverflowError(IllegalStateException("Your input exceeds the context window of this model.")))
        assertTrue(isContextOverflowError(StreamApiException("context_window_exceeded", "Input too large")))
        assertTrue(isContextOverflowError(IllegalStateException("prompt is too long: 210000 tokens > 200000 maximum")))
        assertTrue(isContextOverflowError(IllegalStateException("This model's maximum context length is 128000 tokens.")))
    }

    @Test
    fun payloadTooLargeWording_isOverflow() {
        assertTrue(isContextOverflowError(IllegalStateException("HTTP 413 Payload Too Large")))
        assertTrue(isContextOverflowError(IllegalStateException("413 Request Entity Too Large")))
        assertTrue(isContextOverflowError(IllegalStateException("Request too large: 300000 tokens > 200000 maximum")))
        assertTrue(isContextOverflowError(IllegalStateException("error 413: content length too large")))
        assertEquals(
            200_000,
            contextLimitFromOverflowError(IllegalStateException("Request too large: 300000 tokens > 200000 maximum"))
        )
    }

    @Test
    fun rateLimitAndUnrelatedErrors_areNotOverflow() {
        assertFalse(isContextOverflowError(IllegalStateException("Rate limit exceeded, please retry after 30 seconds.")))
        assertFalse(isContextOverflowError(IllegalStateException("Throttling error: Too many tokens, please wait before trying again.")))
        assertFalse(isContextOverflowError(IllegalStateException("Token limit exceeded; retry after 30 seconds.")))
        assertFalse(isContextOverflowError(IllegalStateException("You exceeded your current quota")))
        assertFalse(isContextOverflowError(IllegalStateException("Invalid parameter: tools")))
        // 请求 id 里恰好含 413 数字串不能误判为体积超限。
        assertFalse(isContextOverflowError(IllegalStateException("HTTP 429 rate limited, request id: abc413def")))
        assertFalse(isContextOverflowError(IllegalStateException("Image file too large, max 20MB")))
    }

    @Test
    fun escapedComparison_isOverflowAndParsesLimitAndLearns() {
        // 中转双重转义：比较号以字面量出现，此前上限提取不到，
        // 恢复按配置窗口打折压完仍超 100k 反复 400。
        val error = IllegalStateException(
            "HTTP 400: upstream 400: {\"code\":11115,\"msg\":" +
                "\"prompt is too long: 100001 tokens \\u003e 100000 maximum\"," +
                "\"extError\":{\"code\":\"context_length_exceeded\"}} (type=server_error)"
        )
        assertTrue(isContextOverflowError(error))
        assertEquals(100_000, contextLimitFromOverflowError(error))

        ContextLimitLearning.clear()
        try {
            assertEquals(
                100_000,
                ContextLimitLearning.observe("p1", "https://Example.com/v1/", "bu-model", error)
            )
            assertEquals(
                100_000,
                ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "bu-model")
            )
            // 换渠道/模型不串
            assertNull(ContextLimitLearning.learnedLimit("p1", "https://other.example/v1", "bu-model"))
            assertNull(ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "other"))
        } finally {
            ContextLimitLearning.clear()
        }
    }

    @Test
    fun invalidRequestErrorContextWindow_isOverflowAndLearnsInferredLimit() {
        val error = IllegalStateException(
            "HTTP 400: Your input exceeds the context window of this model. " +
                "Please adjust your input and try again. " +
                "(type=invalid_request_error) · HTTP 400 Bad Request"
        )
        assertTrue(isContextOverflowError(error))
        // 文案没明示上限数字：按预测输入 85% 推断学习。
        assertNull(contextLimitFromOverflowError(error))
        ContextLimitLearning.clear()
        try {
            assertEquals(
                170_000,
                ContextLimitLearning.observeInferred(
                    "p1", "https://example.com/v1", "m", 200_000
                )
            )
            assertEquals(
                170_000,
                ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "m")
            )
        } finally {
            ContextLimitLearning.clear()
        }
        // 普通 invalid_request_error 参数错不误判超窗。
        assertFalse(
            isContextOverflowError(
                IllegalStateException(
                    "HTTP 400: Invalid parameter: temperature (type=invalid_request_error)"
                )
            )
        )
    }

    @Test
    fun contextLimitParsing_supportsCommaAndComparisonWording() {
        assertEquals(
            128_000,
            contextLimitFromOverflowError(IllegalStateException("This model's maximum context length is 128,000 tokens."))
        )
        assertEquals(
            200_000,
            contextLimitFromOverflowError(IllegalStateException("prompt is too long: 210000 tokens > 200000 maximum"))
        )
        assertNull(contextLimitFromOverflowError(IllegalStateException("context_window_exceeded")))
    }
}
