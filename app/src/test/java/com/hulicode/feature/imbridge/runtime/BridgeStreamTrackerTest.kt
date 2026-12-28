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

    @Test
    fun resendAfterDisconnect_resetsSentCharsAndEmitsNewReplyFromStart() {
        val tracker = BridgeStreamTracker()
        val first = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "旧回复写到一半就断了")
        )
        assertTrue(first!!.contains("旧回复写到一半就断了"))

        // 断流重发：正文先被清空，再生成完全不同的新回复。旧逻辑按字符数
        // 增量会把新回复开头截掉；现在应重置并全文发出带标注的新回复。
        assertNull(
            tracker.collect(
                emptyList(),
                AgentRunLiveSnapshot(messageId = "assistant-1", content = "")
            )
        )
        val resent = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "新回复")
        )
        assertTrue(resent!!.contains("新回复"))
        // 清空已重置：新回复从头发送，不带旧半截拼接。
        assertFalse(resent.contains("旧回复"))
    }

    @Test
    fun shorterNewReplyThatIsStrictPrefix_clearsOldTailWithCorrection() {
        val tracker = BridgeStreamTracker()
        tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "旧回复写到一半就断了")
        )
        // 新回复是旧半截的严格前缀且就此结束：必须发纠正全文清旧尾巴，
        // 不能沉默让 IM 里的旧尾巴被当成回复的一部分。
        val corrected = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "旧回复")
        )
        assertTrue(corrected!!.contains("断流重发"))
        assertTrue(corrected.contains("旧回复"))
        // 后续增长只发增量，不重复全文。
        val delta = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "旧回复完成")
        )
        assertTrue(delta!!.contains("完成"))
        assertFalse(delta.contains("断流重发"))
    }

    @Test
    fun rewrittenContentWithoutClear_emitsFullNewTextWithNotice() {
        val tracker = BridgeStreamTracker()
        tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "旧的半截内容比较长")
        )
        // 没观察到清空瞬间、新回复直接分叉：标注后全文发出，不截开头。
        val resent = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "全新答复")
        )
        assertTrue(resent!!.contains("断流重发"))
        assertTrue(resent.contains("全新答复"))
        // 后续增量照常只发新增部分。
        val delta = tracker.collect(
            emptyList(),
            AgentRunLiveSnapshot(messageId = "assistant-1", content = "全新答复续")
        )
        assertTrue(delta!!.contains("续"))
        assertFalse(delta.contains("全新答复"))
    }
}
