package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.LoopGuardRunOptions
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopSettings
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningLoopGuardTest {

    private fun quietDetectorConfig() = StreamLoopConfig(
        windowChars = 2000,
        repeatSegmentCount = 100,
        minSegmentChars = 100,
        maxClauseChars = 1800,
        consecutiveSimilarity = 1.0,
        minSimilarChunkChars = 1000,
        phrasePeriodicCount = 100,
        phraseMinChars = 1000
    )

    private fun guard(
        detector: StreamLoopConfig = StreamLoopConfig(),
        watchdogWarnMs: Long = 90_000L,
        watchdogAbortMs: Long = 180_000L,
        maxDurationMs: Long = 600_000L,
        maxTokens: Int = 16_384,
        callStart: Long = 0L
    ) = ReasoningLoopGuard(
        LoopGuardConfig(
            detector = detector,
            watchdogWarnMs = watchdogWarnMs,
            watchdogAbortMs = watchdogAbortMs,
            maxReasoningDurationMs = maxDurationMs,
            maxReasoningTokens = maxTokens
        ),
        callStartElapsedMs = callStart
    )

    @Test
    fun configResolvesEffortDefaultAndAbsoluteCaps() {
        val metadata = ModelMetadata(id = "m", contextTokens = 128_000, outputTokens = 8_192)
        val defaultConfig = LoopGuardConfig.resolve(ReasoningLoopSettings(), "max", metadata)
        assertEquals(600_000L, defaultConfig.maxReasoningDurationMs)
        assertEquals(8_192, defaultConfig.maxReasoningTokens)

        val huge = LoopGuardConfig.resolve(
            ReasoningLoopSettings(maxReasoningDurationSec = 99_999, maxReasoningTokens = 9_999_999),
            "high",
            metadata
        )
        assertEquals(1_800_000L, huge.maxReasoningDurationMs)
        assertEquals(65_536, huge.maxReasoningTokens)

        val medium = LoopGuardConfig.resolve(ReasoningLoopSettings(), "medium", metadata)
        assertEquals(240_000L, medium.maxReasoningDurationMs)
    }

    @Test
    fun watchdogWarnsThenAbortsWhenNoNovelInfo() {
        val g = guard(detector = quietDetectorConfig())
        assertNull(g.onReasoningDelta("无进展看门狗测试", 0L))
        // 只重复窗口里已有的片段，不构成新信息，也不应触发重复规则（quiet config）。
        assertNull(g.onReasoningDelta("无进展看门", 30_000L))
        assertNull(g.onReasoningDelta("无进展看门", 60_000L))
        assertFalse(g.takeWatchdogWarning(89_000L))
        assertTrue(g.takeWatchdogWarning(90_000L))
        assertFalse(g.takeWatchdogWarning(120_000L))
        assertNull(g.onReasoningDelta("无进展看门", 150_000L))
        val abort = g.onReasoningDelta("无进展看门", 180_000L)
        assertNotNull(abort)
        assertEquals(LoopKinds.WATCHDOG, abort!!.kind)
        assertEquals(180_000L, abort.elapsedMs)
    }

    @Test
    fun watchdogTimerResetsOnNovelInfo() {
        val g = guard(detector = quietDetectorConfig())
        assertNull(g.onReasoningDelta("开始分析这个问题", 0L))
        assertNull(g.onReasoningDelta("换个全新的问题", 100_000L))
        assertFalse(g.takeWatchdogWarning(120_000L))
        assertNull(g.onReasoningDelta("无进展看门", 189_000L))
    }

    @Test
    fun reasoningDurationHardLimitAborts() {
        val g = guard(maxDurationMs = 100_000L)
        assertNull(g.onReasoningDelta("开始思考", 0L))
        val abort = g.onReasoningDelta("继续思考", 100_000L)
        assertNotNull(abort)
        assertEquals(LoopKinds.REASONING_TIMEOUT, abort!!.kind)
    }

    @Test
    fun reasoningTokenHardLimitAborts() {
        val g = guard(maxTokens = 8)
        assertNull(g.onReasoningDelta("四个字", 0L))
        assertNull(g.onReasoningDelta("四个字", 1L))
        val abort = g.onReasoningDelta("四个字", 2L)
        assertNotNull(abort)
        assertEquals(LoopKinds.REASONING_BUDGET, abort!!.kind)
        assertTrue(abort.reasoningTokens >= 8)
    }

    @Test
    fun streamLoopDetectionReturnsTrimPosition() {
        val g = guard()
        val sentence = "我需要再次检查这个问题"
        val abort = g.onReasoningDelta("$sentence。$sentence。$sentence。", 0L)
        assertNotNull(abort)
        assertEquals("repeated_segment", abort!!.kind)
        assertEquals((sentence.length + 1).toLong(), abort.trimReasoningRaw)
        assertEquals(LoopChannel.REASONING, abort.channel)
    }

    @Test
    fun resetForRetryClearsStreamState() {
        val g = guard()
        val sentence = "我会重复这句话"
        assertNotNull(g.onReasoningDelta("$sentence。$sentence。$sentence。", 0L))
        g.resetForRetry()
        assertEquals(0, g.reasoningTokens)
        assertNull(g.onReasoningDelta(sentence, 1L))
    }

    @Test
    fun retryPolicyDowngradesEffortAndStopsAfterTwoTriggers() {
        val base = AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = "/workspace",
            language = null,
            reasoningEffort = "max"
        )
        assertTrue(LoopRetryPolicy.canRetry(1))
        assertFalse(LoopRetryPolicy.canRetry(2))
        assertEquals("xhigh", LoopRetryPolicy.downgradeEffort("max"))
        assertEquals("medium", LoopRetryPolicy.downgradeEffort("high"))
        assertEquals("none", LoopRetryPolicy.downgradeEffort("none"))
        assertNull(LoopRetryPolicy.downgradeEffort(null))

        val retry1 = LoopRetryPolicy.retryContext(base)
        assertEquals(1, retry1.loopGuard.triggerCount)
        assertEquals(1, retry1.loopGuard.retryAttempt)
        assertTrue(retry1.loopGuard.antiLoopRetry)
        assertEquals("xhigh", retry1.loopGuard.reasoningEffortOverride)
        assertEquals(RepetitionPenalty.RETRY_FREQUENCY_PENALTY, retry1.loopGuard.frequencyPenalty)
        assertEquals(RepetitionPenalty.RETRY_PRESENCE_PENALTY, retry1.loopGuard.presencePenalty)
        assertEquals("max", base.reasoningEffort)
        assertEquals(
            "xhigh",
            LoopRetryPolicy.effectiveReasoningEffort(base.reasoningEffort, retry1.loopGuard)
        )
        val prompt = LoopRetryPolicy.effectiveSystemPrompt("基础提示词", retry1.loopGuard)
        assertTrue(prompt.contains(LoopRetryPolicy.ANTI_LOOP_INSTRUCTION))
        assertEquals(2, LoopRetryPolicy.attemptNumber(retry1.loopGuard.triggerCount, 1))
        assertFalse(LoopRetryPolicy.canRetry(2))

        val retry2 = LoopRetryPolicy.retryContext(retry1)
        assertEquals(2, retry2.loopGuard.triggerCount)
        assertEquals(2, retry2.loopGuard.retryAttempt)
        assertEquals("xhigh", retry2.loopGuard.reasoningEffortOverride)
    }

    @Test
    fun defaultOptionsDoNotChangePromptOrEffort() {
        val options = LoopGuardRunOptions.DEFAULT
        assertEquals("基础", LoopRetryPolicy.effectiveSystemPrompt("基础", options))
        assertEquals("high", LoopRetryPolicy.effectiveReasoningEffort("high", options))
        assertEquals(1, LoopRetryPolicy.attemptNumber(0, 1))
    }

    @Test
    fun suppressDetectionAfterJudgeNormalKeepsStreamAlive() {
        val g = guard()
        val sentence = "我需要再次检查这个问题"
        // 先喂五次（未达六次阈值），模拟辅助判定正常后抑制检测。
        assertNull(g.onReasoningDelta("$sentence。".repeat(5), 0L))
        g.suppressDetection()
        // 之后即使继续重复也不再打断，原流继续。
        assertNull(g.onReasoningDelta("$sentence。".repeat(5), 1_000L))
        assertNull(g.onTextDelta("$sentence。".repeat(8), 2_000L))
    }
}
