package com.hulicode

import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.settings.domain.model.NavBarStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import androidx.compose.ui.unit.dp
import org.junit.Test

class MainTabsTest {

    @Test
    fun tab_routes_are_home_chat_picker_group_chat_files_settings() {
        assertEquals(
            listOf("home", "chat_picker", "group_chat", "files", "settings"),
            MainTab.entries.map { it.route }
        )
        assertEquals(MainTab.HOME, MainTab.fromRoute("home"))
        assertEquals(MainTab.CHAT, MainTab.fromRoute("chat_picker"))
        // 对话详情页仍归对话 tab，底部栏保持高亮。
        assertEquals(MainTab.CHAT, MainTab.fromRoute("chat"))
        assertEquals(MainTab.GROUP_CHAT, MainTab.fromRoute("group_chat"))
        assertNull(MainTab.fromRoute("terminal"))
        assertNull(MainTab.fromRoute(null))
    }

    @Test
    fun chat_picker_entries_pinned_first_then_recent_and_filterable() {
        fun session(id: String, title: String, updatedAt: Long, pinned: Boolean = false) =
            com.hulicode.feature.agent.domain.model.ChatSession(
                id = id,
                title = title,
                createdAt = updatedAt,
                updatedAt = updatedAt,
                isPinned = pinned
            )
        val groups = listOf(
            com.hulicode.feature.agent.presentation.WorkspaceSessionGroup(
                ref = com.hulicode.core.workspace.model.WorkspaceRef("b", "w1"),
                name = "项目一",
                path = "/w1",
                sessions = listOf(
                    session("old", "旧对话", 100),
                    session("pinned", "置顶对话", 50, pinned = true),
                    // 子代理会话不进选择页。
                    session("child", "子会话", 999).copy(parentId = "old")
                )
            ),
            com.hulicode.feature.agent.presentation.WorkspaceSessionGroup(
                ref = com.hulicode.core.workspace.model.WorkspaceRef("b", "w2"),
                name = "项目二",
                path = "/w2",
                sessions = listOf(
                    session("new", "新对话", 200),
                    // 跨组重复 id 只保留一份。
                    session("old", "旧对话", 100)
                )
            )
        )
        assertEquals(
            listOf("pinned", "new", "old"),
            chatPickerEntries(groups).map { it.session.id }
        )
        assertEquals(
            listOf("new"),
            chatPickerEntries(groups, "项目二").map { it.session.id }
        )
        assertEquals(
            listOf("pinned"),
            chatPickerEntries(groups, "置顶").map { it.session.id }
        )
    }

    @Test
    fun chat_running_only_when_loading_or_streaming() {
        assertFalse(isChatRunning(emptyMap()))
        assertFalse(isChatRunning(mapOf("a" to AgentUIState.Idle)))
        assertTrue(isChatRunning(mapOf("a" to AgentUIState.Streaming)))
        assertTrue(isChatRunning(mapOf("a" to AgentUIState.Loading)))
    }

    @Test
    fun floating_bar_clearance_covers_bar_margin_and_navigation_inset() {
        // 64 栏高 + 10*2 外边距 + 8 间隔，系统导航条另加。
        assertEquals(92.dp, floatingBottomBarClearance(0.dp))
        assertEquals(116.dp, floatingBottomBarClearance(24.dp))
    }

    @Test
    fun floating_bar_width_is_centered_capsule_not_edge_to_edge() {
        // 手机约占七成多、大屏封顶、小屏留边距。
        assertEquals(340.dp, floatingNavBarWidth(411.dp))
        assertEquals(309.6f, floatingNavBarWidth(360.dp).value, 0.01f)
        assertEquals(340.dp, floatingNavBarWidth(800.dp))
        assertEquals(248.dp, floatingNavBarWidth(280.dp))
        // 极窄容器宽度钳到 0，绝不为负。
        assertEquals(0.dp, floatingNavBarWidth(32.dp))
        assertEquals(0.dp, floatingNavBarWidth(20.dp))
        assertEquals(0.dp, floatingNavBarWidth(0.dp))
    }

    @Test
    fun nav_bar_style_persisted_fallback() {
        assertEquals(NavBarStyle.LIQUID_GLASS, NavBarStyle.fromPersisted("LIQUID_GLASS"))
        assertEquals(NavBarStyle.MIUI, NavBarStyle.fromPersisted("MIUI"))
        assertEquals(NavBarStyle.DEFAULT, NavBarStyle.fromPersisted("unknown"))
        assertEquals(NavBarStyle.DEFAULT, NavBarStyle.fromPersisted(null))
    }
}
