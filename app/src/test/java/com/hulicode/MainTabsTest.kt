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
    fun floating_bar_clearance_covers_bar_margin_and_navigation_inset() {
        // 64 栏高 + 10*2 外边距 + 8 间隔，系统导航条另加。
        assertEquals(92.dp, floatingBottomBarClearance(0.dp))
        assertEquals(116.dp, floatingBottomBarClearance(24.dp))
    }

    @Test
    fun floating_bar_width_is_centered_capsule_not_edge_to_edge() {
        // 手机约占七成多、大屏封顶、小屏留边距。
        assertEquals(288.dp, floatingNavBarWidth(411.dp))
        assertEquals(280.8f, floatingNavBarWidth(360.dp).value, 0.01f)
        assertEquals(288.dp, floatingNavBarWidth(800.dp))
        assertEquals(232.dp, floatingNavBarWidth(280.dp))
    }

    @Test
    fun nav_bar_style_persisted_fallback() {
        assertEquals(NavBarStyle.LIQUID_GLASS, NavBarStyle.fromPersisted("LIQUID_GLASS"))
        assertEquals(NavBarStyle.MIUI, NavBarStyle.fromPersisted("MIUI"))
        assertEquals(NavBarStyle.DEFAULT, NavBarStyle.fromPersisted("unknown"))
        assertEquals(NavBarStyle.DEFAULT, NavBarStyle.fromPersisted(null))
    }
}
