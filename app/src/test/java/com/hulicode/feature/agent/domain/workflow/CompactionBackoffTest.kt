package com.hulicode.feature.agent.domain.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionBackoffTest {

    @Test
    fun cooldownGrowsExponentiallyAndCaps() {
        assertEquals(0L, CompactionBackoff.cooldownMs(0))
        assertEquals(60_000L, CompactionBackoff.cooldownMs(1))
        assertEquals(120_000L, CompactionBackoff.cooldownMs(2))
        assertEquals(240_000L, CompactionBackoff.cooldownMs(3))
        assertEquals(CompactionBackoff.MAX_COOLDOWN_MS, CompactionBackoff.cooldownMs(20))
    }

    @Test
    fun failureCoolsDownPerSessionUntilExpiry() {
        val backoff = CompactionBackoff()
        backoff.recordFailure("a", nowMs = 0, historyTokens = 10_000, fixedTokens = 60_000)
        assertTrue(backoff.isCoolingDown("a", nowMs = 30_000, historyTokens = 10_500, fixedTokens = 60_000))
        assertFalse(backoff.isCoolingDown("b", nowMs = 30_000, historyTokens = 10_500, fixedTokens = 60_000))
        assertFalse(backoff.isCoolingDown("a", nowMs = 60_000, historyTokens = 10_500, fixedTokens = 60_000))
        assertEquals(1, backoff.failures("a"))
    }

    @Test
    fun historyGrowthOrFixedDropReleasesCooldownEarly() {
        val backoff = CompactionBackoff()
        backoff.recordFailure("a", nowMs = 0, historyTokens = 10_000, fixedTokens = 60_000)
        // 历史增长达到 max(2000, 25%)：局面已变，允许重试模型摘要。
        assertFalse(backoff.isCoolingDown("a", nowMs = 1_000, historyTokens = 12_500, fixedTokens = 60_000))
        // 固定开销明显下降（关工具/换模型）：同样提前解除。
        assertFalse(backoff.isCoolingDown("a", nowMs = 1_000, historyTokens = 10_100, fixedTokens = 50_000))
        // 小幅变化不解除。
        assertTrue(backoff.isCoolingDown("a", nowMs = 1_000, historyTokens = 10_100, fixedTokens = 59_500))
    }

    @Test
    fun successClearsFailuresAndNullSessionIsUntracked() {
        val backoff = CompactionBackoff()
        backoff.recordFailure("a", nowMs = 0, historyTokens = 1_000, fixedTokens = 1_000)
        backoff.recordFailure("a", nowMs = 0, historyTokens = 1_000, fixedTokens = 1_000)
        assertEquals(2, backoff.failures("a"))
        backoff.recordSuccess("a")
        assertEquals(0, backoff.failures("a"))
        assertFalse(backoff.isCoolingDown("a", nowMs = 0, historyTokens = 1_000, fixedTokens = 1_000))
        assertEquals(0, backoff.recordFailure(null, nowMs = 0, historyTokens = 1_000, fixedTokens = 1_000))
        assertFalse(backoff.isCoolingDown(null, nowMs = 0, historyTokens = 1_000, fixedTokens = 1_000))
    }

    @Test
    fun modelSuccessWithoutCommitRecordsFailureOutcome() {
        // 落库失败/无锚点：成功不清退避，防下一轮同历史重跑摘要计费。
        assertEquals(
            CompactionOutcome.FAILURE,
            compactionOutcome(usedLocalFallback = false, commitExpected = true, committed = false)
        )
        assertEquals(
            CompactionOutcome.SUCCESS,
            compactionOutcome(usedLocalFallback = false, commitExpected = true, committed = true)
        )
        // 内存态会话不落库是预期，不记失败。
        assertEquals(
            CompactionOutcome.SUCCESS,
            compactionOutcome(usedLocalFallback = false, commitExpected = false, committed = false)
        )
        assertEquals(
            CompactionOutcome.FAILURE,
            compactionOutcome(usedLocalFallback = true, commitExpected = false, committed = false)
        )
    }
}
