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
        assertFalse(GatewayTimeoutRecovery.shouldRecover(842_600, 2))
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
