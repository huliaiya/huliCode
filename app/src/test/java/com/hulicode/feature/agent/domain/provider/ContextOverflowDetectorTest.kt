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
    fun rateLimitAndUnrelatedErrors_areNotOverflow() {
        assertFalse(isContextOverflowError(IllegalStateException("Rate limit exceeded, please retry after 30 seconds.")))
        assertFalse(isContextOverflowError(IllegalStateException("Throttling error: Too many tokens, please wait before trying again.")))
        assertFalse(isContextOverflowError(IllegalStateException("Token limit exceeded; retry after 30 seconds.")))
        assertFalse(isContextOverflowError(IllegalStateException("You exceeded your current quota")))
        assertFalse(isContextOverflowError(IllegalStateException("Invalid parameter: tools")))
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
