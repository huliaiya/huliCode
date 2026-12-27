package com.hulicode.feature.agent.data.repository
import com.hulicode.feature.agent.data.local.dao.TodoItemDao
import com.hulicode.feature.agent.data.local.entity.toEntity
import com.hulicode.feature.agent.domain.model.TodoItem
import com.hulicode.feature.agent.domain.repository.TodoRepository
import com.hulicode.feature.agent.domain.session.DeletedSessionRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomTodoRepository @Inject constructor(
    private val dao: TodoItemDao,
    private val deletedSessions: DeletedSessionRegistry = DeletedSessionRegistry()
) : TodoRepository {

    override fun observeBySession(sessionId: String): Flow<List<TodoItem>> =
        dao.getBySession(sessionId).map { items -> items.map { it.toDomain() } }

    override suspend fun getBySessionOnce(sessionId: String): List<TodoItem> =
        dao.getBySessionOnce(sessionId).map { it.toDomain() }

    override suspend fun deleteBySession(sessionId: String) = dao.deleteBySession(sessionId)

    override suspend fun upsertAll(items: List<TodoItem>) {
        items.groupBy { it.sessionId }.forEach { (sessionId, group) ->
            deletedSessions.writeIfAlive(listOf(sessionId)) {
                dao.upsertAll(group.map { it.toEntity() })
            }
        }
    }

    override suspend fun replaceAll(sessionId: String, items: List<TodoItem>) {
        deletedSessions.writeIfAlive(listOf(sessionId)) {
            dao.replaceAll(sessionId, items.map { it.toEntity() })
        }
    }

    override suspend fun completeRemaining(sessionId: String, updatedAt: Long) =
        dao.completeRemaining(sessionId, updatedAt)
}
