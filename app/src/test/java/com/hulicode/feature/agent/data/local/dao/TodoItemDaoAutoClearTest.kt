package com.hulicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.agent.data.local.entity.TodoItemEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class TodoItemDaoAutoClearTest {
    private lateinit var db: AgentDatabase
    private lateinit var dao: TodoItemDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.todoItemDao()
    }

    @After
    fun tearDown() = db.close()

    private fun item(id: String, sessionId: String, status: String, order: Int = 0) = TodoItemEntity(
        id = id, sessionId = sessionId, subject = "task-$id", description = "",
        status = status, priority = 0, order = order, createdAt = 1L, updatedAt = 1L
    )

    @Test
    fun replaceAllKeepsRowsWhenSnapshotStillHasUnfinishedItems() = runTest {
        dao.replaceAll("s1", listOf(
            item("t1", "s1", "COMPLETED"),
            item("t2", "s1", "IN_PROGRESS", order = 1)
        ))

        assertEquals(listOf("t1", "t2"), dao.getBySessionOnce("s1").map { it.id })
    }

    @Test
    fun replaceAllClearsSessionWhenEveryItemCompleted() = runTest {
        dao.replaceAll("s1", listOf(
            item("t1", "s1", "COMPLETED"),
            item("t2", "s1", "COMPLETED", order = 1)
        ))

        assertTrue(dao.getBySessionOnce("s1").isEmpty())
    }

    @Test
    fun replaceAllOnlyTouchesItsOwnSession() = runTest {
        dao.replaceAll("s2", listOf(item("keep", "s2", "PENDING")))
        dao.replaceAll("s1", listOf(item("t1", "s1", "COMPLETED")))

        assertEquals(listOf("keep"), dao.getBySessionOnce("s2").map { it.id })
    }

    @Test
    fun replaceAllWithEmptySnapshotClearsSession() = runTest {
        dao.replaceAll("s1", listOf(item("t1", "s1", "PENDING")))
        dao.replaceAll("s1", emptyList())

        assertTrue(dao.getBySessionOnce("s1").isEmpty())
    }

    @Test
    fun completeRemainingClearsSessionOnceNothingUnfinished() = runTest {
        dao.replaceAll("s1", listOf(
            item("t1", "s1", "COMPLETED"),
            item("t2", "s1", "PENDING", order = 1)
        ))

        dao.completeRemaining("s1", updatedAt = 2L)

        assertTrue(dao.getBySessionOnce("s1").isEmpty())
    }

    @Test
    fun completeRemainingHealsLegacyAllCompletedResidue() = runTest {
        dao.upsertAll(listOf(
            item("t1", "s1", "COMPLETED"),
            item("t2", "s1", "COMPLETED", order = 1)
        ))

        dao.completeRemaining("s1", updatedAt = 2L)

        assertTrue(dao.getBySessionOnce("s1").isEmpty())
    }

    @Test
    fun completeRemainingDoesNotTouchOtherSessions() = runTest {
        dao.replaceAll("s2", listOf(item("keep", "s2", "PENDING")))
        dao.replaceAll("s1", listOf(item("t1", "s1", "PENDING")))

        dao.completeRemaining("s1", updatedAt = 2L)

        assertEquals(listOf("keep"), dao.getBySessionOnce("s2").map { it.id })
    }

    @Test
    fun completeRemainingOnEmptySessionIsHarmless() = runTest {
        dao.completeRemaining("s1", updatedAt = 2L)

        assertTrue(dao.getBySessionOnce("s1").isEmpty())
    }
}
