package com.hulicode.feature.agent.domain.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class StreamBudgetTest {

    @Test
    fun underLimit_doesNotThrow() {
        val budget = StreamBudget(maxChars = 10)

        budget.add("12345")
        budget.add("67890")
    }

    @Test
    fun emptyDelta_isIgnored() {
        val budget = StreamBudget(maxChars = 0)

        budget.add("")
    }

    @Test
    fun exceedingLimit_throwsNonRetryableStreamApiException() {
        val budget = StreamBudget(maxChars = 10)

        val e = assertThrows(StreamApiException::class.java) { budget.add("12345678901") }

        assertEquals("response_too_large", e.code)
        assertFalse(isRetriableNetworkError(e))
    }

    @Test
    fun imageBudget_countAndSizeCapped() {
        val budget = StreamBudget(maxChars = 10, maxImageChars = 100, maxImages = 2)
        budget.addImage(60)
        budget.addImage(40)
        assertThrows(StreamApiException::class.java) { budget.addImage(1) }
        val sizeBudget = StreamBudget(maxChars = 10, maxImageChars = 10, maxImages = 5)
        assertThrows(StreamApiException::class.java) { sizeBudget.addImage(11) }
    }

    @Test
    fun budgetIsAccumulatedAcrossCalls() {
        val budget = StreamBudget(maxChars = 10)
        budget.add("12345")

        assertThrows(StreamApiException::class.java) { budget.add("123456") }
    }
}
