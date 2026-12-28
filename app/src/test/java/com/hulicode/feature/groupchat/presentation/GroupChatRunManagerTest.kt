package com.hulicode.feature.groupchat.presentation

import android.content.Context
import com.hulicode.feature.agent.domain.run.RunKeepalive
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupAgentRunEvent
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatCoordinator
import com.hulicode.feature.groupchat.domain.GroupChatEngine
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GroupChatRunManagerTest {

    private val repository = mockk<GroupChatRepository>(relaxed = true)
    private val coordinator = mockk<GroupChatCoordinator>()
    private val engine = mockk<GroupChatEngine>()
    private val context = mockk<Context> {
        every { getString(any()) } answers { "res:" + firstArg<Int>() }
        every { getString(any(), *anyVararg()) } answers { "res:" + firstArg<Int>() }
    }

    private val agent = GroupAgentProfile(id = "a1", name = "Alice", colorArgb = 1)

    private fun newManager() = GroupChatRunManager(repository, coordinator, engine, mockk<RunKeepalive>(relaxed = true), context)

    @Test
    fun `对话轮运行期间 busy 置位且流式回调写入状态，结束后清空`() = runBlocking {
        val manager = newManager()
        val streamingSlot = slot<(GroupAgentProfile, String, String, String?) -> Unit>()
        val endSlot = slot<(String) -> Unit>()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coEvery {
            coordinator.processUserMessage(
                any(), any(), any(), any(), any(),
                capture(streamingSlot), capture(endSlot), any()
            )
        } coAnswers {
            entered.complete(Unit)
            gate.await()
        }

        manager.sendUserMessage("g1", "hi", "user", "u1")
        entered.await()
        assertTrue(manager.busy.value)

        streamingSlot.captured.invoke(agent, "partial", "thinking", "search")
        val state = manager.streaming.value.getValue("a1")
        assertEquals("partial", state.content)
        assertEquals("thinking", state.reasoning)
        assertEquals("search", state.activity)
        assertEquals("Alice", state.name)

        endSlot.captured.invoke("a1")
        assertEquals(emptyMap<String, GroupAgentStreamingState>(), manager.streaming.value)

        gate.complete(Unit)
        withTimeout(5_000) { manager.busy.first { !it } }
        assertNull(manager.message.value)
    }

    @Test
    fun `stop 取消进行中的对话轮并复位状态`() = runBlocking {
        val manager = newManager()
        val entered = CompletableDeferred<Unit>()
        coEvery {
            coordinator.processUserMessage(any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }

        manager.sendUserMessage("g1", "hi", "user", "u1")
        entered.await()

        manager.stop()
        withTimeout(5_000) { manager.busy.first { !it } }
        assertEquals(emptyMap<String, GroupAgentStreamingState>(), manager.streaming.value)
    }

    @Test
    fun `对话轮异常时错误上浮到 message 并复位 busy`() = runBlocking {
        val manager = newManager()
        coEvery {
            coordinator.processUserMessage(any(), any(), any(), any(), any(), any(), any(), any())
        } throws IllegalStateException("boom")

        manager.sendUserMessage("g1", "hi", "user", "u1")
        withTimeout(5_000) { manager.message.first { it == "boom" } }
        assertEquals("boom", manager.message.value)
        manager.clearMessage()
        assertNull(manager.message.value)
    }

    @Test
    fun `公告轮成功后回调 onDone`() = runBlocking {
        val manager = newManager()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coEvery {
            coordinator.updateAnnouncement(any(), any(), any(), any(), any())
        } coAnswers {
            entered.complete(Unit)
            gate.await()
        }

        var onDoneCalled = false
        manager.updateAnnouncement("g1", "公告", onDone = { onDoneCalled = true })
        entered.await()
        assertFalse(onDoneCalled)

        gate.complete(Unit)
        withTimeout(5_000) { manager.busy.first { !it } }
        assertTrue(onDoneCalled)
    }

    @Test
    fun `公告轮失败时不回调 onDone 且错误上浮`() = runBlocking {
        val manager = newManager()
        coEvery {
            coordinator.updateAnnouncement(any(), any(), any(), any(), any())
        } throws IllegalStateException("boom")

        var onDoneCalled = false
        manager.updateAnnouncement("g1", "公告", onDone = { onDoneCalled = true })
        withTimeout(5_000) { manager.message.first { it == "boom" } }
        assertEquals("boom", manager.message.value)
        assertFalse(onDoneCalled)
    }

    @Test
    fun `进群介绍生成成功后回填占位消息`() = runBlocking {
        val manager = newManager()
        val group = GroupChat(id = "g1", name = "测试群")
        every { engine.runAgent(any(), any(), any(), any(), any()) } returns flow {
            emit(GroupAgentRunEvent.Delta("hi", ""))
            emit(GroupAgentRunEvent.Finished("hi there", ""))
        }
        manager.generateJoinIntro(group, agent)
        val placeholderSlot = slot<GroupChatMessage>()
        coVerify(timeout = 5_000) { repository.appendMessage(capture(placeholderSlot)) }
        coVerify(timeout = 5_000) {
            repository.updateMessageContent(placeholderSlot.captured.id, "hi there")
        }
    }

    @Test
    fun `进群介绍生成失败时回退固定模板`() = runBlocking {
        val manager = newManager()
        val group = GroupChat(id = "g1", name = "测试群")
        every { engine.runAgent(any(), any(), any(), any(), any()) } returns flow {
            emit(GroupAgentRunEvent.Failed("model down"))
        }
        manager.generateJoinIntro(group, agent)
        val placeholderSlot = slot<GroupChatMessage>()
        coVerify(timeout = 5_000) { repository.appendMessage(capture(placeholderSlot)) }
        coVerify(timeout = 5_000) {
            repository.updateMessageContent(placeholderSlot.captured.id, withArg { content ->
                assertTrue(content.contains("res:"))
            })
        }
    }

    @Test
    fun `运行中继续发送排队并按顺序处理`() = runBlocking {
        val manager = newManager()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val processed = mutableListOf<String>()
        coEvery {
            coordinator.processUserMessage(any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val text = secondArg<String>()
            synchronized(processed) { processed += text }
            if (text == "first") {
                entered.complete(Unit)
                gate.await()
            }
        }

        manager.sendUserMessage("g1", "first", "user", "u1")
        entered.await()
        // 运行中再 @其他成员发送：不拒绝，排队等待当前轮结束。
        manager.sendUserMessage("g1", "@工程师 second", "user", "u1")
        assertEquals(1, manager.queuedCount.value)
        assertTrue(manager.busy.value)

        gate.complete(Unit)
        withTimeout(5_000) { manager.busy.first { !it } }
        assertEquals(listOf("first", "@工程师 second"), synchronized(processed) { processed.toList() })
        assertEquals(0, manager.queuedCount.value)
    }

    @Test
    fun `stop 清空排队消息不再自动处理`() = runBlocking {
        val manager = newManager()
        val entered = CompletableDeferred<Unit>()
        coEvery {
            coordinator.processUserMessage(any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }

        manager.sendUserMessage("g1", "first", "user", "u1")
        entered.await()
        manager.sendUserMessage("g1", "second", "user", "u1")
        assertEquals(1, manager.queuedCount.value)

        manager.stop()
        assertEquals(0, manager.queuedCount.value)
        withTimeout(5_000) { manager.busy.first { !it } }
        coVerify(exactly = 1) {
            coordinator.processUserMessage(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
