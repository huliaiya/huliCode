package com.hulicode

import com.hulicode.feature.agent.domain.model.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeDashboardTest {

    private fun session(id: String, updatedAt: Long, parentId: String? = null) =
        ChatSession(
            id = id,
            title = id,
            createdAt = updatedAt,
            updatedAt = updatedAt,
            parentId = parentId
        )

    @Test
    fun recent_sessions_take_three_roots_by_updated_at() {
        val sessions = listOf(
            session("old", 1),
            session("newest", 5),
            session("child", 9, parentId = "newest"),
            session("middle", 3),
            session("second", 4)
        )
        assertEquals(
            listOf("newest", "second", "middle"),
            selectRecentSessions(sessions).map { it.id }
        )
    }

    @Test
    fun container_memory_format_shows_absolute_value() {
        // 空闲容器内存是几十 MB 量级，绝对值能看出是容器内部占用而非整机百分比。
        assertEquals("0 MB", formatMemoryBytes(0))
        assertEquals("45 MB", formatMemoryBytes(45L * 1024 * 1024))
        assertEquals("1.5 GB", formatMemoryBytes(1536L * 1024 * 1024))
    }
}
