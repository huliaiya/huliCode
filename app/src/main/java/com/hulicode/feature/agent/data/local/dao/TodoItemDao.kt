package com.hulicode.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.hulicode.feature.agent.data.local.entity.TodoItemEntity
import com.hulicode.feature.agent.domain.model.TodoStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface TodoItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: TodoItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<TodoItemEntity>)

    @Query("SELECT * FROM todo_items WHERE sessionId = :sessionId ORDER BY `order` ASC, priority DESC")
    fun getBySession(sessionId: String): Flow<List<TodoItemEntity>>

    @Query("SELECT * FROM todo_items WHERE sessionId = :sessionId ORDER BY `order` ASC, priority DESC")
    suspend fun getBySessionOnce(sessionId: String): List<TodoItemEntity>

    @Query("SELECT * FROM todo_items")
    suspend fun getAllOnce(): List<TodoItemEntity>

    /** 分页读取（keyset：按 createdAt,id 字典序取 [limit] 条），供备份流式导出。 */
    @Query("SELECT * FROM todo_items WHERE createdAt > :lastCreatedAt OR (createdAt = :lastCreatedAt AND id > :lastId) ORDER BY createdAt ASC, id ASC LIMIT :limit")
    suspend fun getPageAfter(lastCreatedAt: Long, lastId: String, limit: Int): List<TodoItemEntity>

    /** 按会话分页读取（keyset），供单会话备份流式导出。 */
    @Query("SELECT * FROM todo_items WHERE sessionId = :sessionId AND (createdAt > :lastCreatedAt OR (createdAt = :lastCreatedAt AND id > :lastId)) ORDER BY createdAt ASC, id ASC LIMIT :limit")
    suspend fun getBySessionPageAfter(sessionId: String, lastCreatedAt: Long, lastId: String, limit: Int): List<TodoItemEntity>

    @Query("DELETE FROM todo_items WHERE id = :id")
    suspend fun delete(id: String)

    /** 备份还原回滚日志：批量取将被覆盖的原行 / 删除还原新增行。 */
    @Query("SELECT * FROM todo_items WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<TodoItemEntity>

    @Query("DELETE FROM todo_items WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM todo_items WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)

    /**
     * 快照替换会话待办；快照全部已完成时在同一事务内整段清空该会话，
     * 避免全部完成的清单永久残留（事务保证 UI 只看到最终态，不会闪现完成列表）。
     */
    @Transaction
    suspend fun replaceAll(sessionId: String, items: List<TodoItemEntity>) {
        deleteBySession(sessionId)
        if (items.isEmpty()) return
        upsertAll(items)
        if (items.all { it.status == TodoStatus.COMPLETED.name }) deleteBySession(sessionId)
    }

    @Query("UPDATE todo_items SET status = 'COMPLETED', updatedAt = :updatedAt WHERE sessionId = :sessionId AND status != 'COMPLETED'")
    suspend fun markRemainingCompleted(sessionId: String, updatedAt: Long)

    @Query("SELECT COUNT(*) FROM todo_items WHERE sessionId = :sessionId AND status != 'COMPLETED'")
    suspend fun countUnfinished(sessionId: String): Int

    /**
     * 兜底打勾（成功结束一轮后对齐状态）；打勾后该会话若无未完成待办，
     * 则在同一事务内整段清空，避免全部完成的清单常驻。顺带清掉历史遗留的全完成存量。
     */
    @Transaction
    suspend fun completeRemaining(sessionId: String, updatedAt: Long) {
        markRemainingCompleted(sessionId, updatedAt)
        if (countUnfinished(sessionId) == 0) deleteBySession(sessionId)
    }

    @Query("SELECT MAX(`order`) FROM todo_items WHERE sessionId = :sessionId")
    suspend fun getMaxOrder(sessionId: String): Int?
}
