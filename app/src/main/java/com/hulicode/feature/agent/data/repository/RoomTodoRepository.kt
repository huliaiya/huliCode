package com.hulicode.feature.agent.data.repository
import com.hulicode.feature.agent.data.local.dao.TodoItemDao
import com.hulicode.feature.agent.data.local.entity.toEntity
import com.hulicode.feature.agent.domain.model.TodoItem
import com.hulicode.feature.agent.domain.repository.TodoRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomTodoRepository @Inject constructor(
    private val dao: TodoItemDao
) : TodoRepository {

    override fun observeBySession(sessionId: String): Flow<List<TodoItem>> =
        dao.getBySession(sessionId).map { items -> items.map { it.toDomain() } }

    override suspend fun getBySessionOnce(sessionId: String): List<TodoItem> =
        dao.getBySessionOnce(sessionId).map { it.toDomain() }

    override suspend fun deleteBySession(sessionId: String) = dao.deleteBySession(sessionId)

    override suspend fun upsertAll(items: List<TodoItem>) =
        dao.upsertAll(items.map { it.toEntity() })

    override suspend fun replaceAll(sessionId: String, items: List<TodoItem>) =
        dao.replaceAll(sessionId, items.map { it.toEntity() })

    override suspend fun completeRemaining(sessionId: String, updatedAt: Long) =
        dao.completeRemaining(sessionId, updatedAt)
}
