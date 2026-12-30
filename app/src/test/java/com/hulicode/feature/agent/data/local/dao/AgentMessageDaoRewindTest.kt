package com.hulicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.agent.data.repository.RoomLlmCallRecordRepository
import com.hulicode.feature.agent.data.repository.RoomMessageRepository
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.hulicode.feature.agent.domain.model.id
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.ContextCompactor
import com.hulicode.feature.agent.domain.workflow.TurnPersistence
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回退与上下文压缩的交互：回退点之后的压缩被撤销，回退点之前已生效的摘要必须保留，
 * 否则上下文会退回压缩前的全量历史，下一次发送前又要重新压缩。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class AgentMessageDaoRewindTest {

    private lateinit var db: AgentDatabase
    private lateinit var dao: AgentMessageDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.agentMessageDao()
    }

    @After
    fun tearDown() = db.close()

    private fun message(
        id: String,
        timestamp: Long,
        role: String = "USER",
        compacted: Boolean = false,
        summaryId: String? = null,
        summary: Boolean = false,
        marker: Boolean = false
    ) = AgentMessageEntity(
        id = id,
        sessionId = SESSION,
        role = role,
        content = id,
        timestamp = timestamp,
        isCompacted = compacted,
        isContextSummary = summary,
        isCompactionMarker = marker,
        compactedBySummaryId = summaryId
    )

    @Test
    fun rewindAfterCompactionKeepsSummaryAndCompactedHistory() = runTest {
        dao.insertAll(
            listOf(
                message("old", 100, compacted = true, summaryId = "summary"),
                message("marker", 200, marker = true),
                message("summary", 201, role = "ASSISTANT", summary = true),
                message("kept", 300),
                message("dropped", 400, role = "ASSISTANT")
            )
        )

        dao.rewindConversation(SESSION, 400)

        val byId = dao.getMessagesBySessionOnce(SESSION).associateBy { it.id }
        assertEquals(setOf("old", "marker", "summary", "kept"), byId.keys)
        assertTrue(byId.getValue("old").isCompacted)
        assertEquals("summary", byId.getValue("old").compactedBySummaryId)
        assertFalse(byId.getValue("summary").isCompacted)
        assertFalse(byId.getValue("marker").isCompacted)

        // 回放上下文仍是「摘要 + 保留的压缩后历史」，没有退回压缩前的全量历史。
        val history = MessagePersistenceUseCase(RoomMessageRepository(dao, db), com.hulicode.feature.plugin.runtime.PluginObservationEvents { null }).buildHistory(SESSION, "pending")
        assertEquals(listOf("marker", "summary", "kept"), history.map { it.id })
    }

    @Test
    fun rewindBeforeCompactionDropsSummaryAndRestoresHistory() = runTest {
        dao.insertAll(
            listOf(
                message("old", 100, compacted = true, summaryId = "summary"),
                message("cut", 150, compacted = true, summaryId = "summary"),
                message("marker", 200, marker = true),
                message("summary", 201, role = "ASSISTANT", summary = true)
            )
        )

        dao.rewindConversation(SESSION, 150)

        val byId = dao.getMessagesBySessionOnce(SESSION).associateBy { it.id }
        assertEquals(setOf("old"), byId.keys)
        assertFalse(byId.getValue("old").isCompacted)
        assertNull(byId.getValue("old").compactedBySummaryId)
    }

    @Test
    fun rewindBetweenCompactionsRestoresOlderSummary() = runTest {
        dao.insertAll(
            listOf(
                message("old", 100, compacted = true, summaryId = "summary1"),
                message("marker1", 200, marker = true, compacted = true, summaryId = "summary2"),
                message("summary1", 201, role = "ASSISTANT", summary = true, compacted = true, summaryId = "summary2"),
                message("mid", 300, compacted = true, summaryId = "summary2"),
                message("marker2", 400, marker = true),
                message("summary2", 401, role = "ASSISTANT", summary = true)
            )
        )

        dao.rewindConversation(SESSION, 300)

        val byId = dao.getMessagesBySessionOnce(SESSION).associateBy { it.id }
        assertEquals(setOf("old", "marker1", "summary1"), byId.keys)
        // 第二次压缩被撤销：它吞掉的旧摘要恢复为存活，旧摘要覆盖的历史继续保持压缩。
        assertFalse(byId.getValue("summary1").isCompacted)
        assertNull(byId.getValue("summary1").compactedBySummaryId)
        assertFalse(byId.getValue("marker1").isCompacted)
        assertTrue(byId.getValue("old").isCompacted)
        assertEquals("summary1", byId.getValue("old").compactedBySummaryId)
    }

    @Test
    fun rewindAfterCompactionKeepsLegacyUnattributedHistoryCompacted() = runTest {
        dao.insertAll(
            listOf(
                message("legacy", 100, compacted = true),
                message("marker", 200, marker = true),
                message("summary", 201, role = "ASSISTANT", summary = true),
                message("kept", 300)
            )
        )

        dao.rewindConversation(SESSION, 300)

        val legacy = dao.getMessageById("legacy")!!
        // 仍有存活摘要时，旧版无归属的压缩历史不能被重新放回上下文。
        assertTrue(legacy.isCompacted)
    }

    @Test
    fun automaticRoomCompactionPersistsMarkerSummaryAndTailForNextTurn() = runTest {
        val originalRows = seedCompactionHistory()
        val persistence = MessagePersistenceUseCase(RoomMessageRepository(dao, db), com.hulicode.feature.plugin.runtime.PluginObservationEvents { null })
        val original = persistence.buildHistory(SESSION, "pending")
        assertEquals(originalRows.map { it.id }, original.map { it.id })
        val sink = mockk<TurnPersistence>(relaxed = true)
        val provider = summaryProvider()
        val result = compactor(persistence).compactIfNeeded(original, provider, sessionId = SESSION, persistence = sink)

        assertTrue(result.compacted)
        val persisted = dao.getMessagesBySessionOnce(SESSION)
        val marker = persisted.single { it.isCompactionMarker }
        val summary = persisted.single { it.isContextSummary }
        assertEquals(
            originalRows.first().copy(isCompacted = true, compactedBySummaryId = summary.id),
            persisted.single { it.id == "old" }
        )
        val replay = persistence.buildHistory(SESSION, "pending")
        val summaryPair = listOf(
            AgentMessage.UserMessage(id = marker.id, content = CONTEXT_COMPACTION_MARKER, isCompactionMarker = true),
            AgentMessage.AssistantMessage(id = summary.id, content = SUMMARY)
        )
        assertEquals(summaryPair + original.drop(1), replay)
        assertEquals(result.messages, replay)
        assertEquals(0, db.chatSessionDao().getById(SESSION)!!.lastInputTokens)
        coVerify(atLeast = 1) { sink.recordLlmCall(match { it.kind == "compaction" && it.status == "success" }) }
        coVerify(exactly = 0) { sink.publishTransientInstruction(any(), any()) }
    }

    @Test
    fun automaticRoomCompactionReplacesOlderSummaryWithoutPersistedMarker() = runTest {
        seedCompactionHistory()
        dao.insert(message("legacy-summary", 50, role = "ASSISTANT", summary = true))
        val persistence = MessagePersistenceUseCase(RoomMessageRepository(dao, db), com.hulicode.feature.plugin.runtime.PluginObservationEvents { null })
        val original = persistence.buildHistory(SESSION, "pending")
        val result = compactor(persistence).compactIfNeeded(original, summaryProvider(), sessionId = SESSION)

        assertTrue(result.compacted)
        val persisted = dao.getMessagesBySessionOnce(SESSION)
        assertTrue(persisted.single { it.id == "legacy-summary" }.isCompacted)
        assertEquals(result.messages, persistence.buildHistory(SESSION, "pending"))
    }

    @Test
    fun automaticRoomCompactionReturnsInMemoryResultWhenCandidateChangesDuringSummary() = runTest {
        val originalRows = seedCompactionHistory()
        val persistence = MessagePersistenceUseCase(RoomMessageRepository(dao, db), com.hulicode.feature.plugin.runtime.PluginObservationEvents { null })
        val original = persistence.buildHistory(SESSION, "pending")
        val editedTail = originalRows.last().copy(content = "updated request")
        val sink = mockk<TurnPersistence>(relaxed = true)
        val provider = summaryProvider()
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            dao.insert(editedTail)
            AIResponse(SUMMARY, stopReason = "stop")
        }
        val events = mutableListOf<AgentEvent>()
        val result = compactor(persistence).compactIfNeeded(
            original, provider, sessionId = SESSION, onEvent = { events.add(it) }, persistence = sink
        )

        // 落库因历史变更被事务拒绝时不整轮失败：返回内存态压缩结果并发布 transient 摘要，
        // 数据库保持原样（摘要未落库、lastInputTokens 未重置），下轮重新压缩再落库。
        assertTrue(result.compacted)
        assertEquals(SUMMARY, (result.messages[1] as AgentMessage.AssistantMessage).content)
        assertTrue(events.none { it is AgentEvent.CompactionFailed })
        assertEquals(originalRows.dropLast(1) + editedTail, dao.getMessagesBySessionOnce(SESSION))
        val replay = MessagePersistenceUseCase(RoomMessageRepository(dao, db), com.hulicode.feature.plugin.runtime.PluginObservationEvents { null }).buildHistory(SESSION, "pending")
        assertEquals(
            original.dropLast(1) + AgentMessage.UserMessage(id = editedTail.id, content = editedTail.content),
            replay
        )
        assertEquals(LAST_INPUT_TOKENS, db.chatSessionDao().getById(SESSION)!!.lastInputTokens)
        coVerify(exactly = 1) { sink.publishTransientInstruction(any(), SUMMARY) }
    }

    @Test
    fun deleteSummaryRestoresCompactedHistoryAndRemovesMarker() = runTest {
        dao.insertAll(
            listOf(
                message("old", 100, compacted = true, summaryId = "summary"),
                message("marker", 200, marker = true),
                message("summary", 201, role = "ASSISTANT", summary = true),
                message("kept", 300)
            )
        )
        dao.deleteMessageById("summary")
        val byId = dao.getMessagesBySessionOnce(SESSION).associateBy { it.id }
        // 摘要+标记成对删除，被吞历史恢复，不留孤儿标记/孤儿压缩行。
        assertEquals(setOf("old", "kept"), byId.keys)
        assertFalse(byId.getValue("old").isCompacted)
        assertNull(byId.getValue("old").compactedBySummaryId)
    }

    @Test
    fun deleteAfterTimestampRemovingSummaryRestoresHistory() = runTest {
        dao.insertAll(
            listOf(
                message("old", 100, compacted = true, summaryId = "summary"),
                message("user", 150),
                message("marker", 200, marker = true),
                message("summary", 201, role = "ASSISTANT", summary = true)
            )
        )
        // 删用户消息连带整轮（含摘要）：被压缩历史必须恢复。
        dao.deleteMessagesAfterTimestamp(SESSION, 150)
        dao.deleteMessageById("user")
        val byId = dao.getMessagesBySessionOnce(SESSION).associateBy { it.id }
        assertEquals(setOf("old"), byId.keys)
        assertFalse(byId.getValue("old").isCompacted)
    }

    @Test
    fun commitCompactionWithoutHeadOrSummaryIsRejected() = runTest {
        db.chatSessionDao().upsert(
            ChatSessionEntity(id = SESSION, title = "Session", createdAt = 1, updatedAt = 300)
        )
        val old = message("old", 100)
        dao.insert(old)
        val summary = message("summary", 201, role = "ASSISTANT", summary = true)
        // 空 head：摘要无归属（孤儿摘要），拒绝落库。
        try {
            dao.commitCompaction(SESSION, emptyList(), listOf(summary), "summary", listOf(old))
            org.junit.Assert.fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            // expected
        }
        // 摘要行缺失同样拒绝，历史不被标记压缩。
        try {
            dao.commitCompaction(SESSION, listOf("old"), emptyList(), "summary", listOf(old))
            org.junit.Assert.fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            // expected
        }
        assertFalse(dao.getMessageById("old")!!.isCompacted)
        assertNull(dao.getMessageById("summary"))
    }

    private suspend fun seedCompactionHistory(): List<AgentMessageEntity> {
        db.chatSessionDao().upsert(
            ChatSessionEntity(id = SESSION, title = "Session", createdAt = 1, updatedAt = 300, lastInputTokens = LAST_INPUT_TOKENS)
        )
        val rows = listOf(
            message("old", 100).copy(content = "汉".repeat(10_400)),
            message("tail-reply", 200, role = "ASSISTANT"),
            message("tail-goal", 300)
        )
        dao.insertAll(rows)
        return rows
    }

    private fun compactor(persistence: MessagePersistenceUseCase): ContextCompactor {
        val metadata = mockk<ModelMetadataSource>()
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "summary", contextTokens = 16_000)
        val settings = mockk<AgentRuntimeSettings>()
        coEvery { settings.compactionThresholdPercent() } returns 70
        val prompts = mockk<SystemPromptProvider>()
        every { prompts.resolvePrompt(any()) } returns "{{INSTRUCTION}}"
        return ContextCompactor(
            RoomMessageRepository(dao, db), metadata, prompts,
            RoomLlmCallRecordRepository(db.llmCallRecordDao()), settings, persistence
        )
    }

    private fun summaryProvider(): AIProvider = mockk<AIProvider>().also { provider ->
        every { provider.providerId } returns "provider"
        every { provider.providerType } returns ProviderType.OPENAI
        every { provider.model } returns "summary"
        every { provider.maxOutputTokens } returns 8_000
        every { provider.maxOutputTokens = any() } returns Unit
        every { provider.maxNetworkRetries } returns 6
        every { provider.maxNetworkRetries = any() } returns Unit
        coEvery { provider.complete(any(), any(), any(), any(), any()) } returns AIResponse(SUMMARY, stopReason = "stop")
    }

    private companion object {
        const val SESSION = "session"
        const val SUMMARY = "Concise handoff"
        const val LAST_INPUT_TOKENS = 10_400
    }
}
