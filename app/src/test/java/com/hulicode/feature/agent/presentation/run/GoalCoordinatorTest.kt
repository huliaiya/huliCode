package com.hulicode.feature.agent.presentation.run

import android.content.Context
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.session.ChatObservationEvents
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class GoalCoordinatorTest {

    /**
     * 只排队、手动泵送的调度器：模拟重试 job 已创建但 body 尚未被首次调度。
     * 取消后泵送队列，协程机器会跳过 body 直接完成 job——正是 finally
     * 不执行、只能靠 invokeOnCompletion 释放保活的场景。
     */
    private class QueueDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }
        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    @Test
    fun proRetryCancelledBeforeBodyStarts_releasesKeepaliveExactlyOnce() = runBlocking {
        val sessionId = "session-1"
        val context = mockk<Context>(relaxed = true) {
            every { getString(any<Int>()) } returns "notice"
            every { getString(any<Int>(), *anyVararg<Any>()) } returns "notice"
        }
        val sessionUseCase = mockk<SessionUseCase>(relaxed = true)
        coEvery { sessionUseCase.getSessionById(sessionId) } returns ChatSession(
            id = sessionId,
            title = "测试会话",
            createdAt = 1L,
            updatedAt = 1L,
            workspacePath = "/root/workspace",
            goal = "完成目标",
            goalStatus = GoalStatus.ACTIVE
        )
        val settings = mockk<AgentRuntimeSettings>(relaxed = true)
        coEvery { settings.goalProMode() } returns true
        coEvery { settings.goalMaxTurns() } returns 100
        coEvery { settings.goalMaxTokens() } returns 1_000_000

        val holds = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val dispatcher = QueueDispatcher()
        val scope = CoroutineScope(Job() + dispatcher)
        val coordinator = GoalCoordinator(
            context = context,
            scope = scope,
            sessionUseCase = sessionUseCase,
            messagePersistenceUseCase = mockk<MessagePersistenceUseCase>(relaxed = true),
            generalSettingsRepository = settings,
            observationEvents = mockk<ChatObservationEvents>(relaxed = true),
            resolveRunContext = { null },
            rejectRun = { Job().apply { complete() } },
            enqueueGoalTurn = { _, _, _ -> },
            hasQueuedRequests = { false },
            holdKeepalive = { holds.incrementAndGet() },
            releaseKeepalive = { releases.incrementAndGet() }
        )

        coordinator.maybeQueueGoalProRetry(sessionId, "network timeout", null)
        assertEquals(1, holds.get())
        assertEquals(0, releases.get())

        // body 从未执行就被取消（暂停/清除/停全部紧随调度之后）：
        // 释放必须由 invokeOnCompletion 触发，job 体内 finally 根本不会跑。
        coordinator.cancelAllProRetries()
        dispatcher.runAll()
        assertEquals(1, releases.get())

        // 重复取消不重复释放。
        coordinator.cancelAllProRetries()
        dispatcher.runAll()
        assertEquals(1, releases.get())
    }
}
