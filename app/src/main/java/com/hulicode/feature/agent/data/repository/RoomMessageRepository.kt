package com.hulicode.feature.agent.data.repository

import androidx.room.InvalidationTracker
import com.hulicode.feature.agent.data.local.dao.AgentMessageDao
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.data.local.entity.toEntity
import com.hulicode.feature.agent.domain.model.ChatSearchMatch
import com.hulicode.feature.agent.domain.model.LOCAL_FALLBACK_SUMMARY_PREFIX
import com.hulicode.feature.agent.domain.model.SessionMessageCount
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.AgentMessageUiRow
import com.hulicode.feature.agent.domain.model.ScopedChatSearchMatch
import com.hulicode.feature.agent.domain.model.SessionStorageUsage
import com.hulicode.feature.agent.domain.model.UserMessageAnchor
import com.hulicode.feature.agent.domain.prompt.SkillEvent
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.DeletedSessionRegistry
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.callbackFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomMessageRepository @Inject constructor(
    private val dao: AgentMessageDao,
    private val database: AgentDatabase,
    private val deletedSessions: DeletedSessionRegistry = DeletedSessionRegistry()
) : MessageRepository {

    override val messageTableInvalidations: Flow<Unit> = callbackFlow {
        val observer = object : InvalidationTracker.Observer(arrayOf("agent_messages")) {
            override fun onInvalidated(tables: Set<String>) {
                trySend(Unit)
            }
        }
        database.invalidationTracker.addObserver(observer)
        awaitClose { database.invalidationTracker.removeObserver(observer) }
    }

    // 会话已删除时拒绝落盘：运行协程在删除后收尾写入会产生孤儿消息（无外键约束时
    // 表现为搜索/统计里「复活」的残留）。备份还原走 DAO 直写，不受此守卫影响。
    override suspend fun insert(record: AgentMessageRecord) {
        // 检查墓碑与落库持同一道门（与落墓碑原子互斥），再叠加 DAO 的
        // 会话存在事务检查：迟到消息既不能复活会话也不能成孤儿。
        deletedSessions.writeIfAlive(listOf(record.sessionId)) {
            dao.insertIfSessionExists(record.toEntity())
        }
    }

    override suspend fun insertAll(records: List<AgentMessageRecord>) {
        if (records.isEmpty()) return
        // 按会话分组持门写入：一组被墓碑拒绝不连带丢弃其他会话的消息。
        records.groupBy { it.sessionId }.forEach { (sessionId, group) ->
            deletedSessions.writeIfAlive(listOf(sessionId)) {
                dao.insertAllIfSessionExists(group.map { it.toEntity() })
            }
        }
    }

    override fun getMessagesBySessionPaged(sessionId: String, limit: Int): Flow<List<AgentMessageUiRow>> =
        dao.getMessagesBySessionPaged(sessionId, limit)

    override suspend fun getMessagesBySessionOnce(sessionId: String): List<AgentMessageRecord> =
        dao.getMessagesBySessionOnce(sessionId).toDomainList()

    override suspend fun getSkillEvents(sessionId: String): List<SkillEvent> =
        dao.getSkillEvents(sessionId, SkillEvent.MARKER)

    override suspend fun getMessageById(id: String): AgentMessageRecord? = dao.getMessageById(id)?.toDomain()

    override suspend fun hasMessages(sessionId: String): Boolean = dao.hasMessages(sessionId)

    override suspend fun sessionsWithMessages(sessionIds: Collection<String>): Set<String> =
        if (sessionIds.isEmpty()) emptySet()
        else dao.sessionsWithMessages(sessionIds.toList()).toSet()

    override suspend fun getCompactionCandidates(sessionId: String): List<AgentMessageRecord> =
        dao.getCompactionCandidates(sessionId).toDomainList()

    override suspend fun commitCompaction(
        sessionId: String,
        headIds: List<String>,
        messages: List<AgentMessageRecord>,
        summaryId: String,
        expectedHistory: List<AgentMessageRecord>
    ) {
        // 压缩摘要同样受墓碑门保护：会话删除进行中落库会留下孤儿摘要
        // （会话已删、摘要还在，搜索/统计里复活）。被拒绝时抛错，
        // 调用方（ContextCompactor）会改走内存态结果。
        val written = deletedSessions.writeIfAlive(listOf(sessionId)) {
            dao.commitCompaction(
                sessionId = sessionId,
                headIds = headIds,
                messages = messages.map { it.toEntity() },
                summaryId = summaryId,
                expectedHistory = expectedHistory.map { it.toEntity() }
            )
        }
        check(written) { "Session deleted while committing compaction: $sessionId" }
    }

    override suspend fun rewindConversation(sessionId: String, cutoff: Long) =
        dao.rewindConversation(sessionId, cutoff)

    override suspend fun restoreLocalFallbackCompactions(): Int =
        dao.restoreLocalFallbackCompactions(LOCAL_FALLBACK_SUMMARY_PREFIX)

    override suspend fun updateMessageContent(id: String, content: String) = dao.updateMessageContent(id, content)

    override suspend fun clearThinkingSnapshots(ids: List<String>) = dao.clearThinkingSnapshots(ids)

    override suspend fun deleteBySession(sessionId: String) = dao.deleteBySession(sessionId)

    override suspend fun deleteMessageById(id: String) = dao.deleteMessageById(id)

    override suspend fun deleteMessagesAfterTimestamp(sessionId: String, cutoffTimestamp: Long) =
        dao.deleteMessagesAfterTimestamp(sessionId, cutoffTimestamp)

    override suspend fun markPendingToolsInterrupted(
        toolRole: String,
        pendingPrefix: String,
        interruptedContent: String,
        beforeMs: Long
    ): Int = dao.markPendingToolsInterrupted(toolRole, pendingPrefix, interruptedContent, beforeMs)

    override suspend fun searchInBackendWorkspaces(
        backendInstanceId: String,
        workspaceIds: List<String>,
        legacyPaths: List<String>,
        escapedQuery: String,
        limit: Int
    ): List<ScopedChatSearchMatch> =
        dao.searchInBackendWorkspaces(backendInstanceId, workspaceIds, legacyPaths, escapedQuery, limit)

    override fun getUserMessageAnchors(sessionId: String): Flow<List<UserMessageAnchor>> =
        dao.getUserMessageAnchors(sessionId)

    override suspend fun countMessagesFromTimestamp(sessionId: String, timestamp: Long): Int =
        dao.countMessagesFromTimestamp(sessionId, timestamp)

    override suspend fun getMessagesPageDescending(
        sessionId: String,
        before: Long?,
        after: Long?,
        limit: Int
    ): List<AgentMessageRecord> = dao.getMessagesPageDescending(sessionId, before, after, limit).toDomainList()

    override suspend fun sessionStorageUsage(limit: Int): List<SessionStorageUsage> =
        dao.sessionStorageUsage(limit)

    override fun getSessionMessageCountsFlow(): Flow<List<SessionMessageCount>> = dao.getSessionMessageCountsFlow()

    override suspend fun searchAllWorkspaces(escapedQuery: String, limit: Int): List<ChatSearchMatch> =
        dao.searchAllWorkspaces(escapedQuery, limit)

    override fun getMessagesBySession(sessionId: String): Flow<List<AgentMessageRecord>> =
        dao.getMessagesBySession(sessionId).map { it.toDomainList() }

    private fun List<AgentMessageEntity>.toDomainList(): List<AgentMessageRecord> =
        map { it.toDomain() }
}
