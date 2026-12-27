package com.hulicode.feature.agent.presentation.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleSessionTrackerTest {
    @Test fun visibleOnlyMatchesCurrentSession() {
        val tracker = VisibleSessionTracker()
        tracker.update("a")
        assertTrue(tracker.isVisible("a"))
        assertFalse(tracker.isVisible("b"))
        assertFalse(tracker.isVisible(null))
    }

    @Test fun visibleSessionIdFlowTracksSwitches() {
        // 切会话必须能触发审批通知重渲染补弹：可见会话要走 StateFlow。
        val tracker = VisibleSessionTracker()
        assertEquals(null, tracker.visibleSessionId.value)
        tracker.update("a")
        assertEquals("a", tracker.visibleSessionId.value)
        tracker.update("b")
        assertEquals("b", tracker.visibleSessionId.value)
        assertEquals("b", tracker.sessionId)
        tracker.update(null)
        assertEquals(null, tracker.visibleSessionId.value)
    }

    @Test fun pendingOpenConsumed() {
        val tracker = VisibleSessionTracker()
        tracker.requestOpen("s1")
        assertEquals("s1", tracker.pendingOpenSessionId.value)
        tracker.consumePendingOpen()
        assertEquals(null, tracker.pendingOpenSessionId.value)
    }

    @Test fun notificationIdsPerSession() {
        assertEquals(
            NotificationSessionIntent.notificationId("a"),
            NotificationSessionIntent.notificationId("a")
        )
        assertNotEquals(
            NotificationSessionIntent.notificationId("a"),
            NotificationSessionIntent.notificationId("b")
        )
    }
}
