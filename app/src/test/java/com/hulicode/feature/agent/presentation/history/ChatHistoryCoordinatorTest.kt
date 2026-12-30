package com.hulicode.feature.agent.presentation.history

import com.hulicode.feature.agent.domain.model.AgentUIMessage
import com.hulicode.feature.agent.presentation.ChatMessagesState
import com.hulicode.feature.agent.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryCoordinatorTest {

    private fun message(id: String) = AgentUIMessage(
        id = id,
        role = MessageRole.USER,
        content = "hello",
        timestamp = 1L
    )

    @Test
    fun defaultPageIsOneHundred() {
        // 30 条一页会让长工具任务的上文立刻被挤出页面，看起来像历史消失。
        assertEquals(100, ChatHistoryCoordinator.DEFAULT_MESSAGE_LIMIT)
    }

    @Test
    fun readFailureRetainsLastFrameAndStaysRetryable() {
        val lastGood = ChatMessagesState(
            sessionId = "s1",
            messages = listOf(message("m1"), message("m2")),
            loaded = true,
            hasMore = false,
            limit = 100
        )
        val retained = retainedStateOnReadFailure(lastGood, "s1", limit = 150)
        assertEquals(listOf("m1", "m2"), retained.messages.map { it.id })
        assertTrue(retained.loaded)
        assertTrue(retained.hasMore)
        assertEquals(150, retained.limit)
    }

    @Test
    fun firstReadFailureIsEmptyButRetryable() {
        val retained = retainedStateOnReadFailure(null, "s1", limit = 100)
        assertTrue(retained.messages.isEmpty())
        assertTrue(retained.loaded)
        // hasMore 必须为真：补载/重试才能重新查询，不能把历史装成不存在。
        assertTrue(retained.hasMore)
    }

    @Test
    fun lastFrameFromAnotherSessionIsNotRetained() {
        val other = ChatMessagesState(
            sessionId = "other",
            messages = listOf(message("m1")),
            loaded = true,
            hasMore = false,
            limit = 100
        )
        val retained = retainedStateOnReadFailure(other, "s1", limit = 100)
        assertTrue(retained.messages.isEmpty())
        assertEquals("s1", retained.sessionId)
    }
}
