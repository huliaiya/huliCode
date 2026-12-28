package com.hulicode.feature.agent.presentation.notification

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalNotificationDecisionTest {

    @Test
    fun shortBodyAllowsAction() {
        val d = approvalNotificationDecision(requiresInAppConfirmation = false, bodyChars = 200)
        assertFalse(d.truncated)
        assertTrue(d.allowActionVisible)
    }

    @Test
    fun overBudgetTruncatesAndDisablesAllow() {
        val d = approvalNotificationDecision(
            requiresInAppConfirmation = false,
            bodyChars = APPROVAL_NOTIFICATION_VISIBLE_BUDGET_CHARS + 1
        )
        assertTrue(d.truncated)
        assertFalse(d.allowActionVisible)
    }

    @Test
    fun strongConfirmationDisablesAllowEvenWhenShort() {
        val d = approvalNotificationDecision(requiresInAppConfirmation = true, bodyChars = 10)
        assertFalse(d.truncated)
        assertFalse(d.allowActionVisible)
    }
}
