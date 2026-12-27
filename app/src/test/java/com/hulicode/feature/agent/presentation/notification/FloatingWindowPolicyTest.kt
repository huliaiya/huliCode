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
        // 一直拖过边缘也吸附到对应一侧。
        assertEquals(false, floatingWindowDockSide(-400, 500, 1080, 72))
        assertEquals(true, floatingWindowDockSide(900, 500, 1080, 72))
    }

    @Test
    fun dragEndInMiddleReschedulesDock() {
        // 拖到中间松手必须重排贴边计时（拖动开始时已取消），否则永远停中间。
        assertEquals(
            FloatingDragEndAction.SCHEDULE_DOCK,
            floatingWindowDragEndAction(edgeDockEnabled = true, dockSide = null)
        )
        assertEquals(
            FloatingDragEndAction.DOCK_NOW,
            floatingWindowDragEndAction(edgeDockEnabled = true, dockSide = true)
        )
        assertEquals(
            FloatingDragEndAction.DOCK_NOW,
            floatingWindowDragEndAction(edgeDockEnabled = true, dockSide = false)
        )
        // 未开贴边收起时停在松手位置，拖到边缘也不强制贴边。
        assertEquals(
            FloatingDragEndAction.STAY,
            floatingWindowDragEndAction(edgeDockEnabled = false, dockSide = null)
        )
        assertEquals(
            FloatingDragEndAction.STAY,
            floatingWindowDragEndAction(edgeDockEnabled = false, dockSide = true)
        )
    }

    @Test
    fun dockedFoxFullyVisibleOnScreen() {
        // 贴边宽度与图标同宽，完整显示小狐狸。
        assertEquals(56, floatingWindowDockedWidthDp(FloatingWindowSettings(sizeDp = 56)))
        assertEquals(80, floatingWindowDockedWidthDp(FloatingWindowSettings(sizeDp = 80)))
        val dockedWidthPx = 168
        val leftX = floatingWindowDockedX(dockRight = false, dockedWidthPx, screenWidth = 1080)
        val rightX = floatingWindowDockedX(dockRight = true, dockedWidthPx, screenWidth = 1080)
        assertEquals(0, leftX)
        assertEquals(1080 - dockedWidthPx, rightX)
        // 两侧整窗都在屏内，不被裁掉一半。
        assertTrue(leftX >= 0 && leftX + dockedWidthPx <= 1080)
        assertTrue(rightX >= 0 && rightX + dockedWidthPx <= 1080)
        // 拖动钳制（margin=0）拖过边缘也只贴到边缘，不越界。
        assertEquals(
            0 to 200,
            clampFloatingPosition(-500, 200, 500, 168, 1080, 2400, 0)
        )
        assertEquals(
            580 to 200,
            clampFloatingPosition(5000, 200, 500, 168, 1080, 2400, 0)
        )
    }

    @Test
    fun dockedExpandedFlushWithEdge() {
        // 贴边后展开态与边缘齐平，不跳回 12dp 内侧。
        assertEquals(0, floatingWindowDockedExpandedX(false, 564, 1080))
        assertEquals(1080 - 564, floatingWindowDockedExpandedX(true, 564, 1080))
        assertEquals(0, floatingWindowDockedExpandedX(true, 2000, 1080))
    }

    @Test
    fun addViewRetryBackoffIsBounded() {
        assertEquals(500L, floatingWindowRetryDelayMs(0))
        assertEquals(1_500L, floatingWindowRetryDelayMs(1))
        assertEquals(4_000L, floatingWindowRetryDelayMs(2))
        assertEquals(null, floatingWindowRetryDelayMs(3))
    }

    @Test
    fun shortCriticalTextKeepsStatusHead() {
        assertEquals("写入文件", shortCriticalText("写入文件 · MainActivity.kt"))
        assertEquals("正在思考", shortCriticalText("正在思考"))
        assertTrue(shortCriticalText("调用 MCP 工具 · bt-panel · list_sites").length <= 12)
    }

    @Test
    fun collapsedDragKeepsPositionWithoutExpanding() {
        // 右贴边：展开 x=880(宽200) -> 收起 x=1020(宽60)，与贴边一致。
        assertEquals(1020, floatingWindowCollapsedX(880, 200, 60, 1080))
        // 左贴边：展开 x=0 -> 收起 x=0。
        assertEquals(0, floatingWindowCollapsedX(0, 200, 60, 1080))
        // 收起拖到中间：停在松手处，不拽回边缘。
        assertEquals(400, floatingWindowCollapsedX(400, 200, 60, 1080))
        assertEquals(640, floatingWindowCollapsedX(500, 200, 60, 1080))
    }
}
