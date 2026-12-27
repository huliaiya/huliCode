package com.hulicode.feature.agent.domain.tool.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** manageMcp 审批详情转义：控制/bidi 字符不得伪造行或混淆 args 边界。 */
class ManageMcpApprovalQuoteTest {

    @Test
    fun quotesAndEscapesControlAndBidi() {
        val quoted = ManageMcpTool.quoteForApproval("a\nb\u202Eevil\u200B\"x\"")
        assertFalse(quoted.contains('\n'))
        assertFalse(quoted.contains('\u202E'))
        assertEquals("\"a\\u000ab\\u202eevil\\u200b\\\"x\\\"\"", quoted)
    }

    @Test
    fun argBoundariesAreUnambiguous() {
        val left = listOf("a b", "c").joinToString(" ") { ManageMcpTool.quoteForApproval(it) }
        val right = listOf("a", "b c").joinToString(" ") { ManageMcpTool.quoteForApproval(it) }
        assertFalse(left == right)
    }
}
