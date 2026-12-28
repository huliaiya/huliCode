package com.hulicode.feature.imbridge.runtime

import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.session.AgentRunLiveSnapshot
import com.hulicode.feature.agent.domain.session.AgentRunLiveTool
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeStreamTrackerTest {

    @Test
    fun emitsReasoningAndToolProgressOnceAndReportsToolFailure() {
        val tracker = BridgeStreamTracker()
        val live = AgentRunLiveSnapshot(
            messageId = "assistant-1",
            reasoning = "先分析一下",
            preparingTool = "readFile",
            runningTools = listOf(
                AgentRunLiveTool(
                    messageId = "tool_1",
                    toolName = "readFile",
                    toolArgs = "{\"path\":\"a.txt\"}"
                )
            )
        )

        val first = tracker.collect(emptyList(), live)
        assertTrue(first != null)
        assertTrue(first!!.contains("【深度思考】"))
        assertTrue(first.contains("先分析一下"))
        assertTrue(first.contains("readFile（准备中）"))
        assertTrue(first.contains("readFile（执行中）"))
        assertTrue(tracker.sentAnything)

        assertNull(tracker.collect(emptyList(), live))

        val failedTool = AgentMessageRecord(
            id = "tool_1",
            sessionId = "session-1",
            role = MessageRole.TOOL,
            content = "{\"code\":500,\"message\":\"boom\"}",
            timestamp = 2L,
            toolName = "readFile",
            toolArgs = "{\"path\":\"a.txt\"}",
            isError = true
        )
        val second = tracker.collect(
            listOf(failedTool),
            live.copy(preparingTool = null, runningTools = emptyList())
        )
        assertTrue(second != null)
        assertTrue(second!!.contains("（失败）"))
        assertTrue(second.contains("错误："))
        assertTrue(second.contains("500"))
    }

    @Test
    fun emitsOnlyAssistantAndReasoningDeltasAcrossLiveAndPersisted() {
        val tracker = BridgeStreamTracker()
        val first = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(
                messageId = "assistant-1",
                content = "你好",
                reasoning = "思考一"
            )
        )
        assertTrue(first != null)
        assertTrue(first!!.contains("【深度思考】"))
        assertTrue(first.contains("思考一"))
        assertTrue(first.contains("你好"))
        assertTrue(tracker.sentAssistantText)

        val persisted = AgentMessageRecord(
            id = "assistant-1",
            sessionId = "session-1",
            role = MessageRole.ASSISTANT,
            content = "你好，世界",
            timestamp = 2L,
            reasoning = "思考一继续"
        )
        val second = tracker.collect(listOf(persisted), null)
        assertTrue(second != null)
        assertTrue(second!!.contains("继续"))
        assertTrue(second.contains("，世界"))
        assertFalse(second.contains("思考一"))
    }

    @Test
    fun nonOwnerGetsNoReasoningOrToolArgs() {
        val tracker = BridgeStreamTracker(includeReasoning = false, includeToolArgs = false)
        val out = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(
                messageId = "assistant-1",
                content = "结论",
                reasoning = "内部思考细节",
                runningTools = listOf(
                    AgentRunLiveTool(
                        messageId = "tool_1",
                        toolName = "Bash",
                        toolArgs = "{\"command\":\"cat secret.txt\"}"
                    )
                )
            )
        )
        assertTrue(out != null)
        assertFalse(out!!.contains("内部思考细节"))
        assertFalse(out.contains("secret.txt"))
        assertTrue(out.contains("结论"))
        assertTrue(out.contains("Bash（执行中）"))
    }
}
