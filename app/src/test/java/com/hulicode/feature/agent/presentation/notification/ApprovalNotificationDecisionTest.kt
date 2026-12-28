package com.hulicode.feature.agent.presentation.notification

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalNotificationDecisionTest {

    @Test
    fun shortBodyAllowsAction() {
        val d = approvalNotificationDecision(
            requiresInAppConfirmation = false,
            body = "会话 · Bash\nls -la"
        )
        assertFalse(d.truncated)
        assertFalse(d.foldedTooLong)
        assertTrue(d.allowActionVisible)
    }

    @Test
    fun overFoldedBudgetDisablesAllowEvenWhenNotTruncated() {
        // 折叠态按钮未展开就可点：展开预算内（未截断）但超折叠预算
        // 仍不挂放行按钮，防未展开盲批。45 个汉字宽度 90 > 88。
        val d = approvalNotificationDecision(
            requiresInAppConfirmation = false,
            body = "说".repeat(45)
        )
        assertFalse(d.truncated)
        assertTrue(d.foldedTooLong)
        assertFalse(d.allowActionVisible)
        // 旧 160 字口径下能放行的 100 字中文正文现在不放行。
        assertFalse(
            approvalNotificationDecision(false, "说".repeat(100)).allowActionVisible
        )
        // 行数超限同样不放行（每行都很短也一样，折叠态看不到尾行）。
        assertFalse(
            approvalNotificationDecision(false, "一\n二\n三\n四\n五").allowActionVisible
        )
    }

    @Test
    fun overBudgetTruncatesAndDisablesAllow() {
        val d = approvalNotificationDecision(
            requiresInAppConfirmation = false,
            body = "x".repeat(APPROVAL_NOTIFICATION_VISIBLE_BUDGET_CHARS + 1)
        )
        assertTrue(d.truncated)
        assertTrue(d.foldedTooLong)
        assertFalse(d.allowActionVisible)
    }

    @Test
    fun strongConfirmationDisablesAllowEvenWhenShort() {
        val d = approvalNotificationDecision(requiresInAppConfirmation = true, body = "短")
        assertFalse(d.truncated)
        assertFalse(d.allowActionVisible)
    }

    private fun pending(
        summary: String = "用哪个方案？",
        options: List<ApprovalQuestionOption> = emptyList(),
        requiresInAppConfirmation: Boolean = false
    ) = AgentApprovalNotificationManager.PendingApproval(
        sessionId = "s1",
        sessionTitle = "会话",
        label = "需要回答",
        kind = AgentApprovalNotificationManager.ApprovalKind.QUESTION,
        requestId = "q1",
        summary = summary,
        requiresInAppConfirmation = requiresInAppConfirmation,
        questionOptions = options
    )

    @Test
    fun questionOptionLabelAndDescriptionCountAndShowInBody() {
        val item = pending(
            options = listOf(
                ApprovalQuestionOption("方案甲", "改动小但要停机"),
                ApprovalQuestionOption("方案乙", "不停机但改动大")
            )
        )
        val body = approvalNotificationBodyText(item)
        // description 必须展示，label 与 description 都计入预算长度。
        assertTrue(body.contains("方案甲"))
        assertTrue(body.contains("改动小但要停机"))
        assertTrue(body.contains("不停机但改动大"))
        assertTrue(approvalAllowRecheck(item))
    }

    @Test
    fun longQuestionOptionDescriptionDisablesAllowOnRecheck() {
        // 选项说明很长时正文超折叠预算：接收端复查不放行。
        val item = pending(
            options = listOf(
                ApprovalQuestionOption("方案甲", "说".repeat(300)),
                ApprovalQuestionOption("方案乙", "短")
            )
        )
        assertFalse(approvalAllowRecheck(item))
    }

    @Test
    fun recheckRejectsMissingOrStrongItem() {
        assertFalse(approvalAllowRecheck(null))
        assertFalse(approvalAllowRecheck(pending(requiresInAppConfirmation = true)))
    }
}
