package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayTimeoutRecoveryTest {

    @Test
    fun shouldRecover_onlyLargeContextAndBounded() {
        assertTrue(GatewayTimeoutRecovery.shouldRecover(842_600, 0))
        assertTrue(GatewayTimeoutRecovery.shouldRecover(842_600, 1))
        assertTrue(GatewayTimeoutRecovery.shouldRecover(842_600, 2))
        assertTrue(GatewayTimeoutRecovery.shouldRecover(842_600, 4))
        assertFalse(GatewayTimeoutRecovery.shouldRecover(842_600, 5))
        assertTrue(GatewayTimeoutRecovery.shouldRecover(80_000, 0))
        assertFalse(GatewayTimeoutRecovery.shouldRecover(10_000, 0))
    }

    @Test
    fun lowerEffort_dropsTwoLevelsNotBelowLow() {
        assertEquals("high", GatewayTimeoutRecovery.lowerEffort("max"))
        assertEquals("medium", GatewayTimeoutRecovery.lowerEffort("xhigh"))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("medium"))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("low"))
        // none/minimal 绝不被下限钳制升成 low
        assertEquals("none", GatewayTimeoutRecovery.lowerEffort("none"))
        assertEquals("minimal", GatewayTimeoutRecovery.lowerEffort("minimal"))
        assertEquals(null, GatewayTimeoutRecovery.lowerEffort(null))
        assertEquals("unknown", GatewayTimeoutRecovery.lowerEffort("unknown"))
    }

    @Test
    fun identicalStageRetries_shrinksWithContextSize() {
        assertEquals(2, GatewayTimeoutRecovery.identicalStageRetries(30_000, 2))
        assertEquals(1, GatewayTimeoutRecovery.identicalStageRetries(50_000, 2))
        // 150k+ 第一次 504 就瘦身，不原样重发大包
        assertEquals(0, GatewayTimeoutRecovery.identicalStageRetries(150_000, 2))
        assertEquals(0, GatewayTimeoutRecovery.identicalStageRetries(901_000, 2))
    }

    @Test
    fun preSlimLevel_escalatesBySizeAndRatio() {
        assertEquals(0, GatewayTimeoutRecovery.preSlimLevel(10_000, 900_000))
        assertEquals(1, GatewayTimeoutRecovery.preSlimLevel(100_000, 900_000))
        assertEquals(2, GatewayTimeoutRecovery.preSlimLevel(400_000, 900_000))
        // 901k 对话：首发前预压缩
        assertEquals(3, GatewayTimeoutRecovery.preSlimLevel(901_000, 950_000))
        // 小窗口占比高同样升级
        assertEquals(2, GatewayTimeoutRecovery.preSlimLevel(95_000, 100_000))
    }

    @Test
    fun aggressiveTrim_stripsOldReasoningAndImagesKeepsRecent() {
        val old = AgentMessage.AssistantMessage(
            content = "x".repeat(5_000),
            reasoning = "y".repeat(5_000),
            signature = "sig",
            thinkingBlocksJson = "[{}]"
        )
        val recent = AgentMessage.UserMessage(content = "继续")
        val (trimmed, trimmedChars) =
            GatewayTimeoutRecovery.aggressiveTrim(listOf(old, recent), keepRecentMessages = 1)
        assertTrue(trimmedChars > 0)
        val first = trimmed.first() as AgentMessage.AssistantMessage
        assertEquals("", first.reasoning)
        assertEquals("", first.thinkingBlocksJson)
        assertTrue(first.content.length < 3_000)
        assertEquals(recent, trimmed.last())
    }

    @Test
    fun trimOldToolOutputs_keepsRecentAndTrimsOld() {
        val old = AgentMessage.ToolResultMessage(
            toolName = "bash", result = "x".repeat(10_000)
        )
        val recent = (1..GatewayTimeoutRecovery.KEEP_RECENT_TOOL_RESULTS).map {
            AgentMessage.ToolResultMessage(toolName = "bash", result = "y".repeat(10_000))
        }
        val (trimmed, trimmedChars) =
            GatewayTimeoutRecovery.trimOldToolOutputs(listOf(old) + recent)
        assertTrue(trimmedChars > 0)
        val first = trimmed.first() as AgentMessage.ToolResultMessage
        assertTrue((first.modelResult?.length ?: 0) < 3_000)
        // 原始结果不动（不落库、不改历史），只改喂模型文本。
        assertEquals(10_000, first.result.length)
        // 最近工具结果原样保留。
        val last = trimmed.last() as AgentMessage.ToolResultMessage
        assertEquals(null, last.modelResult)
    }
}
