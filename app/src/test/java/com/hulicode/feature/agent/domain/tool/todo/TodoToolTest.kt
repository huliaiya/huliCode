package com.hulicode.feature.agent.domain.tool.todo

import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.TodoItem
import com.hulicode.feature.agent.domain.model.TodoStatus
import com.hulicode.feature.agent.domain.repository.TodoRepository
import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoToolTest {

    /** 内存实现，只做快照存取，不含任何自动清空语义（清空判定在 DAO 层）。 */
    private class FakeTodoRepository : TodoRepository {
        val store = mutableMapOf<String, List<TodoItem>>()

        override fun observeBySession(sessionId: String): Flow<List<TodoItem>> =
            MutableStateFlow(store[sessionId].orEmpty())

        override suspend fun getBySessionOnce(sessionId: String): List<TodoItem> = store[sessionId].orEmpty()

        override suspend fun deleteBySession(sessionId: String) {
            store.remove(sessionId)
        }

        override suspend fun upsertAll(items: List<TodoItem>) {
            items.forEach { item -> store[item.sessionId] = (store[item.sessionId].orEmpty() + item).sortedBy { it.order } }
        }

        override suspend fun replaceAll(sessionId: String, items: List<TodoItem>) {
            store[sessionId] = items
        }

        override suspend fun completeRemaining(sessionId: String, updatedAt: Long) {
            store[sessionId] = store[sessionId].orEmpty().map {
                if (it.status == TodoStatus.COMPLETED) it else it.copy(status = TodoStatus.COMPLETED, updatedAt = updatedAt)
            }
        }
    }

    private fun context(sessionId: String?) = AgentContext(
        currentFile = null,
        selectedCode = null,
        projectRoot = "/tmp/project",
        language = null,
        sessionId = sessionId
    )

    private fun itemsArg(vararg items: JsonObject) = mapOf("items" to JsonArray(items.toList()))

    private fun item(subject: String, status: String? = null) = buildJsonObject {
        put("subject", JsonPrimitive(subject))
        if (status != null) put("status", JsonPrimitive(status))
    }

    private suspend fun seed(repo: FakeTodoRepository, sessionId: String, item: TodoItem) {
        repo.replaceAll(sessionId, listOf(item))
    }

    private fun todoItem(
        id: String, subject: String, status: TodoStatus, order: Int = 0
    ) = TodoItem(id = id, sessionId = "s1", subject = subject, status = status, order = order, createdAt = 1L, updatedAt = 1L)

    private fun resultTotals(result: ToolResult): Pair<Int, Int> {
        assertTrue("期望 Success，实际 $result", result is ToolResult.Success)
        val data = (result as ToolResult.Success).data.jsonObject
        return requireNotNull(data["total"]!!.jsonPrimitive.intOrNull) to
            requireNotNull(data["completed"]!!.jsonPrimitive.intOrNull)
    }

    @Test
    fun snapshotWithoutStatusInheritsPreviousStatusAndId() = runTest {
        val repo = FakeTodoRepository()
        seed(repo, "s1", todoItem("id-a", "写文档", TodoStatus.COMPLETED))
        val tool = TodoTool(repo)

        val result = tool.executeWithContext(itemsArg(item("写文档")), context("s1"))

        assertEquals(1 to 1, resultTotals(result))
        val stored = repo.store.getValue("s1").single()
        assertEquals("id-a", stored.id)
        assertEquals(TodoStatus.COMPLETED, stored.status)
    }

    @Test
    fun newSubjectWithoutHistoryDefaultsToPending() = runTest {
        val repo = FakeTodoRepository()
        val tool = TodoTool(repo)

        val result = tool.executeWithContext(itemsArg(item("全新任务")), context("s1"))

        assertEquals(1 to 0, resultTotals(result))
        assertEquals(TodoStatus.PENDING, repo.store.getValue("s1").single().status)
    }

    @Test
    fun explicitCompletedStatusIsForwardedUntouched() = runTest {
        val repo = FakeTodoRepository()
        val tool = TodoTool(repo)

        val result = tool.executeWithContext(itemsArg(item("收尾", "completed")), context("s1"))

        assertEquals(1 to 1, resultTotals(result))
        assertEquals(TodoStatus.COMPLETED, repo.store.getValue("s1").single().status)
    }

    @Test
    fun emptyArrayClearsList() = runTest {
        val repo = FakeTodoRepository()
        seed(repo, "s1", todoItem("id-a", "写文档", TodoStatus.PENDING))
        val tool = TodoTool(repo)

        val result = tool.executeWithContext(itemsArg(), context("s1"))

        assertEquals(0 to 0, resultTotals(result))
        assertTrue(repo.store.getValue("s1").isEmpty())
    }

    @Test
    fun missingSessionReturnsError() = runTest {
        val tool = TodoTool(FakeTodoRepository())

        val result = tool.executeWithContext(itemsArg(item("任意")), context(null))

        assertTrue(result is ToolResult.Error)
        assertEquals("NO_SESSION", (result as ToolResult.Error).code)
    }

    @Test
    fun missingItemsArgReturnsError() = runTest {
        val tool = TodoTool(FakeTodoRepository())

        val result = tool.executeWithContext(emptyMap(), context("s1"))

        assertTrue(result is ToolResult.Error)
        assertEquals("MISSING_ITEMS", (result as ToolResult.Error).code)
    }

    @Test
    fun multipleSnapshotEntriesKeepOrder() = runTest {
        val repo = FakeTodoRepository()
        val tool = TodoTool(repo)

        tool.executeWithContext(
            itemsArg(item("任务一"), item("任务二", "in_progress"), item("任务三", "completed")),
            context("s1")
        )

        val stored = repo.store.getValue("s1")
        assertEquals(listOf("任务一", "任务二", "任务三"), stored.map { it.subject })
        assertEquals(listOf(0, 1, 2), stored.map { it.order })
        assertEquals(TodoStatus.IN_PROGRESS, stored[1].status)
    }
}
