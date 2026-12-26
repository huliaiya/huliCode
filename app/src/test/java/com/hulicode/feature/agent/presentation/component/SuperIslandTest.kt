package com.hulicode.feature.agent.presentation.component

import com.hulicode.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SuperIslandTest {

    private fun text(
        isBusy: Boolean = true,
        tool: String? = null,
        args: String? = null,
        preparing: String? = null,
        compacting: Boolean = false,
        approval: Boolean = false
    ) = superIslandText(
        isBusy = isBusy,
        runningToolName = tool,
        runningToolArgs = args,
        preparingTool = preparing,
        pluginThinkingLabel = null,
        isCompacting = compacting,
        awaitingApproval = approval,
        isCancelling = false
    )

    @Test
    fun idleHidesIsland() {
        assertNull(text(isBusy = false))
    }

    @Test
    fun busyWithoutToolShowsThinking() {
        assertEquals(R.string.chat_status_thinking, text()?.labelRes)
    }

    @Test
    fun writeFileShowsFileName() {
        val result = text(tool = "writeFile", args = """{"path":"/root/project/Main.kt","content":"x"}""")
        assertEquals(R.string.chat_status_writing_file, result?.labelRes)
        assertEquals("Main.kt", result?.detail)
    }

    @Test
    fun mcpToolShowsServerAndTool() {
        val result = text(tool = "mcp__bt-panel__list_sites")
        assertEquals(R.string.chat_status_calling_mcp_tool, result?.labelRes)
        assertEquals("bt-panel · list_sites", result?.detail)
    }

    @Test
    fun approvalAndCompactionTakePriority() {
        assertEquals(
            R.string.super_island_awaiting_approval,
            text(tool = "bash", approval = true)?.labelRes
        )
        assertEquals(
            R.string.super_island_compacting,
            text(tool = "bash", compacting = true)?.labelRes
        )
    }

    @Test
    fun preparingToolShowsBeforeArgsArrive() {
        val result = text(preparing = "editFile")
        assertEquals(R.string.chat_status_editing_file, result?.labelRes)
    }
}
