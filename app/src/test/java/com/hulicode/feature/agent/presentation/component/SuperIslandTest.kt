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

    @Test
    fun readAndEditFileShowFileName() {
        assertEquals("A.kt", text(tool = "readFile", args = """{"path":"/p/A.kt"}""")?.detail)
        val edit = text(tool = "editFile", args = """{"path":"C:\\p\\B.kt","edits":[]}""")
        assertEquals(R.string.chat_status_editing_file, edit?.labelRes)
        assertEquals("B.kt", edit?.detail)
        assertEquals("c.png", text(tool = "sendFile", args = """{"paths":["/p/c.png"]}""")?.detail)
    }

    @Test
    fun searchWebAndCommandShowDetail() {
        assertEquals("super island", text(tool = "search", args = """{"query":"super island"}""")?.detail)
        assertEquals("example.com", text(tool = "webfetch", args = """{"url":"https://example.com/a?b=1"}""")?.detail)
        assertEquals("git", text(tool = "bash", args = """{"command":"git status"}""")?.detail)
        assertEquals("researcher", text(tool = "task", args = """{"agent":"researcher"}""")?.detail)
        assertEquals("my-skill", text(tool = "loadSkill", args = """{"skill_name":"my-skill"}""")?.detail)
    }

    @Test
    fun pluginAndParallelToolsShowDetail() {
        assertEquals("plug · run", text(tool = "plugin__plug__run")?.detail)
        val parallel = superIslandText(
            isBusy = true, runningToolName = "readFile",
            runningToolArgs = """{"path":"/p/A.kt"}""", preparingTool = null,
            pluginThinkingLabel = null, isCompacting = false,
            awaitingApproval = false, isCancelling = false, runningToolCount = 3
        )
        assertEquals("A.kt +2", parallel?.detail)
    }

    @Test
    fun cancellingAndRetryingShowOverStaleTool() {
        // 停止/重试时上一工具可能还挂在运行表里，文案必须盖过工具名，
        // 否则设置里宣称的「正在停止/正在重试」永远显示不出来。
        val cancelling = superIslandText(
            isBusy = true, runningToolName = "bash", runningToolArgs = null,
            preparingTool = null, pluginThinkingLabel = null, isCompacting = false,
            awaitingApproval = false, isCancelling = true
        )
        assertEquals(R.string.super_island_cancelling, cancelling?.labelRes)
        val retrying = superIslandText(
            isBusy = true, runningToolName = "bash", runningToolArgs = null,
            preparingTool = null, pluginThinkingLabel = null, isCompacting = false,
            awaitingApproval = false, isCancelling = false, isRetrying = true
        )
        assertEquals(R.string.super_island_retrying, retrying?.labelRes)
    }

    @Test
    fun retryQueuedAndTerminalStates() {
        fun state(retry: Boolean = false, queued: Boolean = false, failed: Boolean = false, done: Boolean = false) =
            superIslandText(
                isBusy = false, runningToolName = null, runningToolArgs = null,
                preparingTool = null, pluginThinkingLabel = null, isCompacting = false,
                awaitingApproval = false, isCancelling = false,
                isRetrying = retry, isQueued = queued, isFailed = failed, isCompleted = done
            )?.labelRes
        assertEquals(R.string.super_island_retrying, state(retry = true))
        assertEquals(R.string.super_island_queued, state(queued = true))
        assertEquals(R.string.super_island_failed, state(failed = true))
        assertEquals(R.string.super_island_completed, state(done = true))
    }
}
