package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.session.attachmentContextText
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamAccumulatorLoopRetryTest {

    @Test
    fun `循环重试续跑段Final合并保留正文与思考前缀`() = runTest {
        val accumulator = StreamAccumulator(0L, "msg-1") {}
        accumulator.onChunk(AIStreamChunk.ReasoningDelta("思考前缀"))
        accumulator.onChunk(AIStreamChunk.TextDelta("正文前缀"))
        // 循环截断保留前缀，续跑段增量接在后面，Final 只含续跑段。
        accumulator.trimTo(null, null)
        accumulator.onChunk(AIStreamChunk.ReasoningDelta("续跑思考"))
        accumulator.onChunk(AIStreamChunk.TextDelta("续跑正文"))
        accumulator.onChunk(
            AIStreamChunk.Final(
                AIResponse(content = "续跑正文完整", reasoning = "续跑思考完整")
            )
        )
        assertEquals("正文前缀续跑正文完整", accumulator.text.toString())
        assertEquals("思考前缀续跑思考完整", accumulator.reasoning.toString())
    }

    @Test
    fun `插话附件文本清单与历史回放同格式`() {
        val attachment = AgentAttachment(
            fileName = "a.txt",
            containerPath = "~/workspace/a.txt",
            localPath = "/tmp/a.txt",
            mimeType = "text/plain",
            sizeBytes = 3,
            isImage = false
        )
        assertEquals(
            "看这个文件\n\n附件：\n- a.txt：~/workspace/a.txt",
            attachmentContextText("看这个文件", listOf(attachment))
        )
        assertEquals("纯文本", attachmentContextText("纯文本", emptyList()))
    }
}
