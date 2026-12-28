package com.hulicode

import com.hulicode.feature.agent.domain.model.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun process_cpu_ticks_parse_comm_with_spaces_and_parens() {
        // comm 含空格与括号；utime=120、stime=30。
        val stat = "123 (proot (worker) x) S 1 2 3 4 5 6 7 8 9 10 120 30 0 0"
        assertEquals(150L, parseProcessCpuTicks(stat))
        assertNull(parseProcessCpuTicks("garbage"))
    }
}
