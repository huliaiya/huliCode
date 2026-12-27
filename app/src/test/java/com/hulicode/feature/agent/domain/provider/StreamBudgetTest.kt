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

    @Test
    fun signatureBudget_cappedSeparately() {
        val budget = StreamBudget(maxChars = 10, maxSignatureChars = 5)
        budget.addSignature("12345")
        assertThrows(StreamApiException::class.java) { budget.addSignature("6") }
        // 签名不占正文预算
        budget.add("1234567890")
    }

    @Test
    fun concurrentAdds_doNotLoseCount() {
        val budget = StreamBudget(maxChars = 1000)
        val threads = (1..10).map {
            Thread { repeat(10) { budget.add("0123456789") } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        // 已恰好用满 1000，再加任意字符必超限（计数未因并发丢失）。
        assertThrows(StreamApiException::class.java) { budget.add("x") }
    }

    @Test
    fun growthCountsOnlyExcessOverAlreadyCounted() {
        val budget = StreamBudget(maxChars = 10, maxSignatureChars = 10, maxImageChars = 10, maxImages = 1)
        budget.add("12345678")
        // 完整值覆盖已计 8 字符：只补 2，不把同一内容计第二遍。
        budget.addGrowth(previousLength = 8, currentLength = 10)
        assertThrows(StreamApiException::class.java) { budget.addGrowth(10, 11) }
        budget.addSignature("12345678")
        budget.addSignatureGrowth(previousLength = 8, currentLength = 10)
        budget.addImage(8)
        // 同一张图重复到达只计字符增量、不重复计张数（maxImages=1 也不误杀）。
        budget.addImageGrowth(previousChars = 8, currentChars = 10)
        assertThrows(StreamApiException::class.java) { budget.addImageGrowth(10, 11) }
    }
}
