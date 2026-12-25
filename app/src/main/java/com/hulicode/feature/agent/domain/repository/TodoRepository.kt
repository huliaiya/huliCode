package com.hulicode.feature.agent.domain.repository
import com.hulicode.feature.agent.domain.model.TodoItem
import kotlinx.coroutines.flow.Flow

interface TodoRepository {
    fun observeBySession(sessionId: String): Flow<List<TodoItem>>
    suspend fun getBySessionOnce(sessionId: String): List<TodoItem>
    suspend fun deleteBySession(sessionId: String)
    suspend fun upsertAll(items: List<TodoItem>)

    /** 原子替换会话待办快照，避免 delete 与 insert 之间向 UI 发射短暂空列表；快照全部已完成时整段清空该会话待办，不残留完成条目。 */
    suspend fun replaceAll(sessionId: String, items: List<TodoItem>)

    /** 将尚未完成的待办统一标记为 completed（成功结束一轮后兜底对齐）；随后该会话若无未完成待办则整段清空，全完成清单不常驻。 */
    suspend fun completeRemaining(sessionId: String, updatedAt: Long)
}
