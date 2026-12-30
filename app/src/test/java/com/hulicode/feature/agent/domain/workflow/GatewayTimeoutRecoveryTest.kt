package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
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
        // 瘦身跌破阈值也继续升级：原始体量锁定，不回落原样重发
        assertTrue(GatewayTimeoutRecovery.shouldRecover(30_000, 1, 295_000))
        assertTrue(GatewayTimeoutRecovery.shouldRecover(30_000, 2))
    }

    @Test
    fun lowerEffort_forcesLowIncludingUnknown() {
        // 瘦身一律强制 low 落请求：max 不再只降两档到 high
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("max"))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("xhigh"))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("medium"))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("low"))
        // none/minimal 绝不被下限钳制升成 low
        assertEquals("none", GatewayTimeoutRecovery.lowerEffort("none"))
        assertEquals("minimal", GatewayTimeoutRecovery.lowerEffort("minimal"))
        // 未知/为空显式 low：服务端默认可能是高档，不下发等于没降
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort(null))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("unknown"))
        assertEquals("low", GatewayTimeoutRecovery.lowerEffort("default"))
    }

    @Test
    fun identicalStageRetries_zeroForLargeContext() {
        assertEquals(2, GatewayTimeoutRecovery.identicalStageRetries(30_000, 2))
        // 大上下文 504 零原样重发，第一次失败就换更小的包
        assertEquals(0, GatewayTimeoutRecovery.identicalStageRetries(40_000, 2))
        assertEquals(0, GatewayTimeoutRecovery.identicalStageRetries(150_000, 2))
        assertEquals(0, GatewayTimeoutRecovery.identicalStageRetries(901_000, 2))
    }

    @Test
    fun preSlimLevel_forcesCompactionAt150kRegardlessOfRatio() {
        assertEquals(0, GatewayTimeoutRecovery.preSlimLevel(10_000, 900_000))
        assertEquals(1, GatewayTimeoutRecovery.preSlimLevel(100_000, 900_000))
        // 295k 在大窗口下占比远低于 85% 也强制压缩（旧死区）
        assertEquals(3, GatewayTimeoutRecovery.preSlimLevel(295_000, 900_000))
        assertEquals(3, GatewayTimeoutRecovery.preSlimLevel(150_000, 900_000))
        assertEquals(3, GatewayTimeoutRecovery.preSlimLevel(901_000, 950_000))
        // 小窗口占比高同样升级
        assertEquals(2, GatewayTimeoutRecovery.preSlimLevel(95_000, 100_000))
    }

    @Test
    fun needsEscalation_whenStillAboveTargetAndBarelyShrank() {
        // 仍 >60k 且削减不足两成：跳级不发送
        assertTrue(GatewayTimeoutRecovery.needsEscalation(295_000, 280_000))
        assertTrue(GatewayTimeoutRecovery.needsEscalation(100_000, 90_000))
        // 削减足够或已达目标：发送本级包
        assertFalse(GatewayTimeoutRecovery.needsEscalation(295_000, 100_000))
        assertFalse(GatewayTimeoutRecovery.needsEscalation(100_000, 60_000))
        assertFalse(GatewayTimeoutRecovery.needsEscalation(70_000, 65_000))
    }

    @Test
    fun overflowRecoveryHint_tightensEachRoundAndCapsByPredicted() {
        // 已知上游上限 100k：逐轮收紧，不按同一目标复压
        assertEquals(85_000, GatewayTimeoutRecovery.overflowRecoveryHint(100_000, 1, 136_300, 1_000_000))
        assertEquals(65_000, GatewayTimeoutRecovery.overflowRecoveryHint(100_000, 2, 136_300, 1_000_000))
        assertEquals(45_000, GatewayTimeoutRecovery.overflowRecoveryHint(100_000, 3, 136_300, 1_000_000))
        // 上限未知：以预测量为基数打折，不按 1M 配置窗口给 700k 目标
        assertEquals(95_410, GatewayTimeoutRecovery.overflowRecoveryHint(null, 1, 136_300, 1_000_000))
        assertEquals(66_787, GatewayTimeoutRecovery.overflowRecoveryHint(null, 2, 136_300, 1_000_000))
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

    @Test
    fun aggressiveTrim_trimsRecentToolResultsAndArrayArguments() {
        val recentAssistant = AgentMessage.AssistantMessage(
            content = "继续",
            toolCalls = listOf(
                ToolCall(
                    id = "call-1",
                    name = "bash",
                    arguments = mapOf(
                        "files" to JsonArray(
                            listOf(JsonPrimitive("x".repeat(5_000)))
                        )
                    )
                )
            )
        )
        val recentTool = AgentMessage.ToolResultMessage(
            toolName = "bash", result = "y".repeat(10_000)
        )
        val (trimmed, trimmedChars) = GatewayTimeoutRecovery.aggressiveTrim(
            listOf(recentAssistant, recentTool), keepRecentMessages = 2
        )
        assertTrue(trimmedChars > 0)
        val assistant = trimmed.first() as AgentMessage.AssistantMessage
        // 最近正文保留，但数组入参被裁
        assertEquals("继续", assistant.content)
        assertTrue(
            assistant.toolCalls.first().arguments.getValue("files").toString().length < 3_000
        )
        // 最近工具结果同样裁，不再全保护
        val tool = trimmed.last() as AgentMessage.ToolResultMessage
        assertTrue((tool.modelResult?.length ?: 0) < 3_000)
    }

    @Test
    fun fitRequestBodyBytes_stripsOldImagesKeepsNewest() {
        val image = AgentImage("image/png", "a".repeat(600_000))
        val messages = listOf(
            AgentMessage.UserMessage(content = "旧图", images = listOf(image)),
            AgentMessage.AssistantMessage(content = "好"),
            AgentMessage.UserMessage(content = "新图", images = listOf(image))
        )
        val (fitted, before) = GatewayTimeoutRecovery.fitRequestBodyBytes(
            "", messages, emptyList(), budgetBytes = 700_000
        )
        assertTrue(before > 1_200_000)
        assertTrue(
            GatewayTimeoutRecovery.estimateRequestBytes("", fitted, emptyList()) <= 700_000
        )
        assertTrue((fitted[0] as AgentMessage.UserMessage).images.isEmpty())
        assertEquals(1, (fitted[2] as AgentMessage.UserMessage).images.size)
        // 只改副本，原文图片不丢
        assertEquals(1, (messages[0] as AgentMessage.UserMessage).images.size)
    }

    @Test
    fun estimateRequestBytes_countsSignatureAndThinkingBlocks() {
        val message = AgentMessage.AssistantMessage(
            content = "x",
            signature = "s".repeat(10_000),
            thinkingBlocksJson = "t".repeat(20_000)
        )
        val bytes = GatewayTimeoutRecovery.estimateRequestBytes(
            "", listOf(message), emptyList()
        )
        assertTrue(bytes > 30_000)
    }

    @Test
    fun fitRequestBodyBytes_hundredsOfMessagesReachesBudget() {
        // 数百条消息时单条截断下限仍超预算，必须继续收紧并丢最旧消息。
        val messages = (1..400).map {
            AgentMessage.UserMessage(content = "x".repeat(4_000))
        }
        val (fitted, _) = GatewayTimeoutRecovery.fitRequestBodyBytes(
            "", messages, emptyList(), budgetBytes = 100_000
        )
        assertTrue(
            GatewayTimeoutRecovery.estimateRequestBytes("", fitted, emptyList()) <= 100_000
        )
        assertTrue(fitted.size < messages.size)
    }

    @Test
    fun fitRequestBodyBytes_smallRequestUnchanged() {
        val messages = listOf(AgentMessage.UserMessage(content = "hi"))
        val (fitted, _) = GatewayTimeoutRecovery.fitRequestBodyBytes(
            "", messages, emptyList()
        )
        assertTrue(fitted === messages)
    }
}
