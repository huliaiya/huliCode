package com.hulicode.core.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class FloatingTabBarTest {

    @Test
    fun `sub tab capsule width fits item count`() {
        assertEquals(200.dp, floatingSubTabBarWidth(411.dp, 2))
        assertEquals(296.dp, floatingSubTabBarWidth(411.dp, 3))
        assertEquals(296.dp, floatingSubTabBarWidth(800.dp, 3))
    }

    @Test
    fun `sub tab capsule width leaves side margins on narrow screens`() {
        assertEquals(248.dp, floatingSubTabBarWidth(280.dp, 3))
        assertEquals(104.dp, floatingSubTabBarWidth(411.dp, 0))
        // 极窄容器宽度钳到 0，绝不为负。
        assertEquals(0.dp, floatingSubTabBarWidth(32.dp, 3))
        assertEquals(0.dp, floatingSubTabBarWidth(20.dp, 3))
        assertEquals(0.dp, floatingSubTabBarWidth(0.dp, 2))
    }
}
