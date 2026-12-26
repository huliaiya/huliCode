package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopJudgeTest {

    @Test
    fun parseJsonLoopVerdict() {
        val verdict = LoopJudge.parseVerdict("""{"loop": true, "reason": "同一句重复多次"}""")
        assertTrue(verdict!!.isLoop)
        assertEquals("同一句重复多次", verdict.reason)
    }

    @Test
    fun parseJsonNormalVerdict() {
        val verdict = LoopJudge.parseVerdict("""{"loop": false, "reason": "在逐步推进"}""")
        assertFalse(verdict!!.isLoop)
    }

    @Test
    fun parsePlainConclusionAndRejectGarbage() {
        assertTrue(LoopJudge.parseVerdict("结论：陷入循环")!!.isLoop)
        assertFalse(LoopJudge.parseVerdict("结论：正常，未循环")!!.isLoop)
        assertNull(LoopJudge.parseVerdict("嗯……"))
        assertNull(LoopJudge.parseVerdict(""))
    }

    @Test
    fun needsJudgeOnlyWhenModeAndModelPresent() {
        assertFalse(LoopJudge.needsJudge(LoopDetectionMode.LOCAL_ONLY, hasJudgeModel = true))
        assertTrue(LoopJudge.needsJudge(LoopDetectionMode.LOCAL_WITH_JUDGE, hasJudgeModel = true))
        assertTrue(LoopJudge.needsJudge(LoopDetectionMode.JUDGE_ONLY, hasJudgeModel = true))
        assertFalse(LoopJudge.needsJudge(LoopDetectionMode.JUDGE_ONLY, hasJudgeModel = false))
    }

    @Test
    fun normalVerdictContinuesOriginalStream() {
        assertEquals(
            LoopJudgeAction.CONTINUE,
            LoopJudge.decide(LoopJudgeVerdict(isLoop = false, reason = ""), autoRetriesUsed = 0)
        )
    }

    @Test
    fun confirmedLoopAutoRetriesUntilLimitThenStops() {
        val loop = LoopJudgeVerdict(isLoop = true, reason = "")
        assertEquals(LoopJudgeAction.AUTO_RETRY, LoopJudge.decide(loop, autoRetriesUsed = 0))
        assertEquals(LoopJudgeAction.AUTO_RETRY, LoopJudge.decide(loop, autoRetriesUsed = 1))
        assertEquals(LoopJudgeAction.STOP, LoopJudge.decide(loop, autoRetriesUsed = 2))
    }

    @Test
    fun judgeFailureDegradesToLocalAutoRetry() {
        // verdict=null 表示无辅助模型/调用失败/超时/不可解析：按本地规则自动重试，不结束对话。
        assertEquals(LoopJudgeAction.AUTO_RETRY, LoopJudge.decide(null, autoRetriesUsed = 0))
        assertEquals(LoopJudgeAction.STOP, LoopJudge.decide(null, autoRetriesUsed = 2))
    }

    @Test
    fun promptTruncatesTail() {
        val prompt = LoopJudge.buildPrompt("repeated_segment", "reasoning", "x".repeat(10_000))
        assertTrue(prompt.length < LoopJudge.MAX_EXCERPT_CHARS + 200)
        assertTrue(prompt.contains("repeated_segment"))
    }

    @Test
    fun parseToleratesFenceStringBoolAndVerdictField() {
        assertEquals(false, LoopJudge.parseVerdict("```json\n{\"loop\": \"false\", \"reason\": \"正常推进\"}\n```")!!.isLoop)
        assertEquals(true, LoopJudge.parseVerdict("{\"verdict\": \"yes\"}")!!.isLoop)
        assertEquals(false, LoopJudge.parseVerdict("不是循环，内容在正常推进")!!.isLoop)
    }
}
