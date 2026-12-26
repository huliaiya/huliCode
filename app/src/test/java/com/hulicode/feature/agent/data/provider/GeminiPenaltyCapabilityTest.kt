package com.hulicode.feature.agent.data.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiPenaltyCapabilityTest {
    @Test
    fun legacyAndEarlyGeminiSupportPenalty() {
        assertTrue(supportsGeminiRepetitionPenalty("gemini-1.5-flash"))
        assertTrue(supportsGeminiRepetitionPenalty("gemini-2.0-flash"))
        assertTrue(supportsGeminiRepetitionPenalty("gemini-2.5-flash"))
        assertTrue(supportsGeminiRepetitionPenalty("gemini-3-flash-preview"))
        assertTrue(supportsGeminiRepetitionPenalty("gemini-3.5-pro"))
    }

    @Test
    fun newerAndSpecialModelsDoNotSupportPenalty() {
        assertFalse(supportsGeminiRepetitionPenalty("gemini-3.6-flash"))
        assertFalse(supportsGeminiRepetitionPenalty("gemini-3.7-flash"))
        assertFalse(supportsGeminiRepetitionPenalty("gemini-3.8-flash-high"))
        assertFalse(supportsGeminiRepetitionPenalty("gemini-4.0-pro"))
        assertFalse(supportsGeminiRepetitionPenalty("gemini-2.5-flash-tts"))
        assertFalse(supportsGeminiRepetitionPenalty("gemini-3.1-flash-image"))
        assertFalse(supportsGeminiRepetitionPenalty("other-model"))
    }
}
