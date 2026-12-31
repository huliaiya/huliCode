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

    @Test
    fun learnedLimit_explicitLargerValueCorrectsMislearnedSmall() {
        ContextLimitLearning.clear()
        try {
            val t0 = 1_000_000L
            val small = IllegalStateException(
                "prompt is too long: 30000 tokens > 20000 maximum"
            )
            assertEquals(
                20_000,
                ContextLimitLearning.observe("p1", "https://example.com/v1", "m", small, t0)
            )
            // 后来明示真实大上限：必须纠正误学小值，而不是只刷新小值时效。
            val large = IllegalStateException(
                "prompt is too long: 150000 tokens > 100000 maximum"
            )
            assertEquals(
                100_000,
                ContextLimitLearning.observe("p1", "https://example.com/v1", "m", large, t0 + 60_000)
            )
            assertEquals(
                100_000,
                ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "m", t0 + 60_000)
            )
            // 渠道再收紧时明示小值仍能压回来。
            assertEquals(
                20_000,
                ContextLimitLearning.observe("p1", "https://example.com/v1", "m", small, t0 + 120_000)
            )
        } finally {
            ContextLimitLearning.clear()
        }
    }

    @Test
    fun learnedLimit_expiresAndSuccessOverLimitRevokes() {
        ContextLimitLearning.clear()
        try {
            val t0 = 1_000_000L
            val error = IllegalStateException(
                "prompt is too long: 150000 tokens > 100000 maximum"
            )
            ContextLimitLearning.observe("p1", "https://example.com/v1", "m", error, t0)
            // 成功量未超过上限不撤销；超过即证明误学/已放宽，立即撤销。
            ContextLimitLearning.observeSuccess("p1", "https://example.com/v1", "m", 100_000)
            assertEquals(
                100_000,
                ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "m", t0)
            )
            ContextLimitLearning.observeSuccess("p1", "https://example.com/v1", "m", 100_001)
            assertNull(ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "m", t0))

            // 明示值 30 分钟后过期，不永久钉死。
            ContextLimitLearning.observe("p1", "https://example.com/v1", "m", error, t0)
            assertEquals(
                100_000,
                ContextLimitLearning.learnedLimit(
                    "p1", "https://example.com/v1", "m", t0 + 29 * 60_000L
                )
            )
            assertNull(
                ContextLimitLearning.learnedLimit(
                    "p1", "https://example.com/v1", "m", t0 + 31 * 60_000L
                )
            )
        } finally {
            ContextLimitLearning.clear()
        }
    }

    @Test
    fun learnedLimit_repeatedHitsCannotRenewForever() {
        ContextLimitLearning.clear()
        try {
            val t0 = 1_000_000L
            val error = IllegalStateException(
                "prompt is too long: 150000 tokens > 100000 maximum"
            )
            // 每 20 分钟命中一次刷新 TTL，但绝对存活上限 2 小时到点仍过期。
            var now = t0
            repeat(7) {
                ContextLimitLearning.observe("p1", "https://example.com/v1", "m", error, now)
                now += 20 * 60_000L
            }
            assertNull(
                ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "m", now)
            )
        } finally {
            ContextLimitLearning.clear()
        }
    }

    @Test
    fun inferredLimit_shortLivedAndDoesNotOverrideExplicit() {
        ContextLimitLearning.clear()
        try {
            val t0 = 1_000_000L
            // 推断值 5 分钟过期。
            assertEquals(
                85_000,
                ContextLimitLearning.observeInferred(
                    "p1", "https://example.com/v1", "m", 100_000, t0
                )
            )
            assertNull(
                ContextLimitLearning.learnedLimit(
                    "p1", "https://example.com/v1", "m", t0 + 6 * 60_000L
                )
            )

            // 重复推断不续命：4 分钟时再推断，6 分钟仍过期。
            ContextLimitLearning.observeInferred("p1", "https://example.com/v1", "m", 100_000, t0)
            ContextLimitLearning.observeInferred(
                "p1", "https://example.com/v1", "m", 100_000, t0 + 4 * 60_000L
            )
            assertNull(
                ContextLimitLearning.learnedLimit(
                    "p1", "https://example.com/v1", "m", t0 + 6 * 60_000L
                )
            )

            // 推断不能覆盖/压低明示值。
            val explicit = IllegalStateException(
                "prompt is too long: 150000 tokens > 100000 maximum"
            )
            ContextLimitLearning.observe("p1", "https://example.com/v1", "m", explicit, t0)
            assertEquals(
                100_000,
                ContextLimitLearning.observeInferred(
                    "p1", "https://example.com/v1", "m", 50_000, t0 + 60_000
                )
            )
        } finally {
            ContextLimitLearning.clear()
        }
    }

    @Test
    fun learnedLimit_belowFloorNotLearnedAcrossRounds() {
        ContextLimitLearning.clear()
        try {
            val t0 = 1_000_000L
            // 8192 多半是输出上限误解析：返回给本次恢复参考，但不跨轮学习。
            val error = IllegalStateException(
                "prompt is too long: 9000 tokens > 8192 maximum"
            )
            assertEquals(
                8_192,
                ContextLimitLearning.observe("p1", "https://example.com/v1", "m", error, t0)
            )
            assertNull(ContextLimitLearning.learnedLimit("p1", "https://example.com/v1", "m", t0))
        } finally {
            ContextLimitLearning.clear()
        }
    }
}
