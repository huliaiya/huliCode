package com.hulicode.feature.agent.presentation.notification

import com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingWindowPolicyTest {

    @Test
    fun visibilityRules() {
        val on = FloatingWindowSettings(enabled = true, onlyInBackground = true)
        assertTrue(shouldShowFloatingWindow(on, hasContent = true, canDrawOverlays = true, inForeground = false))
        assertFalse(shouldShowFloatingWindow(on, hasContent = true, canDrawOverlays = true, inForeground = true))
        assertFalse(shouldShowFloatingWindow(on, hasContent = false, canDrawOverlays = true, inForeground = false))
        assertFalse(shouldShowFloatingWindow(on, hasContent = true, canDrawOverlays = false, inForeground = false))
        assertFalse(
            shouldShowFloatingWindow(
                FloatingWindowSettings(enabled = false),
                hasContent = true, canDrawOverlays = true, inForeground = false
            )
        )
        val always = FloatingWindowSettings(enabled = true, onlyInBackground = false)
        assertTrue(shouldShowFloatingWindow(always, hasContent = true, canDrawOverlays = true, inForeground = true))
    }

    @Test
    fun positionClampedToScreen() {
        assertEquals(
            12 to 12,
            clampFloatingPosition(-50, -50, 200, 60, 1080, 2400, 12)
        )
        assertEquals(
            868 to 2328,
            clampFloatingPosition(5000, 5000, 200, 60, 1080, 2400, 12)
        )
        assertEquals(
            100 to 200,
            clampFloatingPosition(100, 200, 200, 60, 1080, 2400, 12)
        )
    }

    @Test
    fun personalizationWidthAndDockSide() {
        assertEquals(188, floatingWindowExpandedWidthDp(FloatingWindowSettings(sizeDp = 56, showText = true)))
        assertEquals(56, floatingWindowExpandedWidthDp(FloatingWindowSettings(sizeDp = 56, showText = false)))
        assertEquals(false, floatingWindowDockSide(10, 500, 1080, 72))
        assertEquals(true, floatingWindowDockSide(560, 500, 1080, 72))
        assertEquals(null, floatingWindowDockSide(300, 500, 1080, 72))
    }

    @Test
    fun shortCriticalTextKeepsStatusHead() {
        assertEquals("写入文件", shortCriticalText("写入文件 · MainActivity.kt"))
        assertEquals("正在思考", shortCriticalText("正在思考"))
        assertTrue(shortCriticalText("调用 MCP 工具 · bt-panel · list_sites").length <= 12)
    }
}
