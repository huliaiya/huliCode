package com.hulicode

import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import com.hulicode.feature.settings.domain.model.NavBarStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import androidx.compose.ui.unit.dp
import org.junit.Test

class MainTabsTest {

    @Test
    fun tab_routes_are_home_chat_files_settings() {
        assertEquals(
            listOf("home", "chat", "files", "settings"),
            MainTab.entries.map { it.route }
        )
        assertEquals(MainTab.HOME, MainTab.fromRoute("home"))
        assertNull(MainTab.fromRoute("terminal"))
        assertNull(MainTab.fromRoute(null))
    }

    @Test
    fun chat_running_only_when_loading_or_streaming() {
        assertFalse(isChatRunning(emptyMap()))
        assertFalse(isChatRunning(mapOf("a" to AgentUIState.Idle)))
        assertTrue(isChatRunning(mapOf("a" to AgentUIState.Streaming)))
        assertTrue(isChatRunning(mapOf("a" to AgentUIState.Loading)))
    }

    @Test
    fun recent_sessions_sorted_deduped_and_limited() {
        fun session(id: String, updatedAt: Long) =
            ChatSession(id = id, title = id, createdAt = 0, updatedAt = updatedAt)
        val g1 = WorkspaceSessionGroup(
            ref = WorkspaceRef("b", "w1"), name = "w1", path = "/w1",
            sessions = listOf(session("a", 10), session("b", 30))
        )
        val g2 = WorkspaceSessionGroup(
            ref = WorkspaceRef("b", "w2"), name = "w2", path = "/w2",
            sessions = listOf(session("b", 30), session("c", 20))
        )
        val recent = selectRecentSessions(listOf(g1, g2), limit = 2)
        assertEquals(listOf("b", "c"), recent.map { it.session.id })
    }

    @Test
    fun liquid_glass_clearance_covers_bar_margin_and_navigation_inset() {
        // 64 栏高 + 10*2 外边距 + 8 间隔，系统导航条另加。
        assertEquals(92.dp, liquidGlassBottomClearance(0.dp))
        assertEquals(116.dp, liquidGlassBottomClearance(24.dp))
    }

    @Test
    fun nav_bar_style_persisted_fallback() {
        assertEquals(NavBarStyle.LIQUID_GLASS, NavBarStyle.fromPersisted("LIQUID_GLASS"))
        assertEquals(NavBarStyle.MIUI, NavBarStyle.fromPersisted("MIUI"))
        assertEquals(NavBarStyle.DEFAULT, NavBarStyle.fromPersisted("unknown"))
        assertEquals(NavBarStyle.DEFAULT, NavBarStyle.fromPersisted(null))
    }
}
