package com.hulicode.feature.agent.domain.session

import android.content.Context
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 删除工作区时按 workspacePath 级联清理会话与消息的行为。 */
class SessionUseCaseWorkspaceDeletionTest {

    private fun session(id: String, workspacePath: String, parentId: String? = null) = ChatSession(
        id = id,
        title = "t",
        createdAt = 0L,
        updatedAt = 0L,
        workspacePath = workspacePath,
        parentId = parentId
    )

    @Test
    fun deleteSessionsByWorkspace_deletesMessagesThenSessions() = runTest {
        val sessionRepository = mockk<ChatSessionRepository>(relaxed = true)
        val messageRepository = mockk<MessageRepository>(relaxed = true)
        coEvery { sessionRepository.getAllSessionsByWorkspaceOnce("/ws/a") } returns listOf(
            session("root", "/ws/a"),
            session("sub", "/ws/a", parentId = "root")
        )
        coEvery { sessionRepository.getSubSessionsByParentOnce("root") } returns listOf(
            session("sub", "/ws/a", parentId = "root")
        )
        coEvery { sessionRepository.getSubSessionsByParentOnce("sub") } returns emptyList()
        coEvery { sessionRepository.getById("root") } returns session("root", "/ws/a")

        val useCase = SessionUseCase(sessionRepository, messageRepository, mockk<Context>(relaxed = true), com.hulicode.feature.agent.domain.session.SessionRepoStore())
        val deleted = useCase.deleteSessionsByWorkspace("/ws/a")

        assertEquals(2, deleted)
        coVerify(exactly = 1) { messageRepository.deleteBySession("root") }
        coVerify(exactly = 1) { messageRepository.deleteBySession("sub") }
        // 逐会话级联删除（子会话先于父会话），不再整表删。
        coVerify(exactly = 1) { sessionRepository.delete("sub") }
        coVerify(exactly = 1) { sessionRepository.delete("root") }
        coVerify(exactly = 0) { sessionRepository.deleteByWorkspace(any()) }
    }

    @Test
    fun deleteSessionsByWorkspace_noSessions_skipsDeletion() = runTest {
        val sessionRepository = mockk<ChatSessionRepository>(relaxed = true)
        val messageRepository = mockk<MessageRepository>(relaxed = true)
        coEvery { sessionRepository.getAllSessionsByWorkspaceOnce("/ws/empty") } returns emptyList()

        val useCase = SessionUseCase(sessionRepository, messageRepository, mockk<Context>(relaxed = true), com.hulicode.feature.agent.domain.session.SessionRepoStore())
        val deleted = useCase.deleteSessionsByWorkspace("/ws/empty")

        assertEquals(0, deleted)
        coVerify(exactly = 0) { messageRepository.deleteBySession(any()) }
        coVerify(exactly = 0) { sessionRepository.deleteByWorkspace(any()) }
    }

    @Test
    fun deleteSession_stopsWholeFamilyIncludingGrandchildren_andTombstones() = runTest {
        val sessionRepository = mockk<ChatSessionRepository>(relaxed = true)
        val messageRepository = mockk<MessageRepository>(relaxed = true)
        coEvery { sessionRepository.getById("root") } returns session("root", "/ws/a")
        coEvery { sessionRepository.getSubSessionsByParentOnce("root") } returns listOf(
            session("sub", "/ws/a", parentId = "root")
        )
        coEvery { sessionRepository.getSubSessionsByParentOnce("sub") } returns listOf(
            session("grand", "/ws/a", parentId = "sub")
        )
        coEvery { sessionRepository.getSubSessionsByParentOnce("grand") } returns emptyList()

        val stopped = mutableListOf<String>()
        val stopper = object : SessionRunStopper {
            override suspend fun stopSessionAndJoin(sessionId: String) {
                stopped += sessionId
            }
        }
        val useCase = SessionUseCase(
            sessionRepository, messageRepository, mockk<Context>(relaxed = true),
            com.hulicode.feature.agent.domain.session.SessionRepoStore(),
            runStopper = javax.inject.Provider { stopper }
        )
        val deleted = useCase.deleteSession("root")
        assertEquals(setOf("root", "sub", "grand"), deleted.toSet())
        // 孙会话也必须先停运行，后代先于根。
        assertEquals(listOf("grand", "sub", "root"), stopped)
        // 墓碑：迟到 upsert 不能复活已删会话。
        assertTrue(useCase.isSessionDeleted("grand"))
        useCase.upsertSession(session("grand", "/ws/a", parentId = "sub"))
        coVerify(exactly = 0) { sessionRepository.upsert(any()) }
    }
}
