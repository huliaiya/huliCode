package com.hulicode.feature.agent.domain.subagent

import com.hulicode.feature.agent.domain.session.AgentRunLiveSnapshot
import com.hulicode.feature.agent.domain.session.AgentRunLiveTool
import com.hulicode.feature.agent.domain.session.AgentRunSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 子代理状态推导与输出片段截取的纯逻辑：运行中读取、续跑与停止都要拿到正确状态。 */
class SubAgentRunStateTest {

    private fun snapshot(running: Boolean, status: String) = AgentRunSnapshot(
        sessionId = "sub",
        running = running,
        status = status
    )

    @Test
    fun resolve_activeWithoutSnapshot_isRunning() {
        assertEquals(SubAgentRunState.RUNNING, SubAgentRunStateResolver.resolve(active = true, snapshot = null))
    }

    @Test
    fun resolve_activeWinsOverPreviousFinishedSnapshot() {
        assertEquals(
            SubAgentRunState.RUNNING,
            SubAgentRunStateResolver.resolve(active = true, snapshot = snapshot(running = false, status = "success"))
        )
    }

    @Test
    fun resolve_snapshotRunningWithoutActiveSet_isRunning() {
        // send 唤醒已完成的子代理续跑时不经过 SPAWNED，活跃集合可能没有它，以运行快照为准
        assertEquals(
            SubAgentRunState.RUNNING,
            SubAgentRunStateResolver.resolve(active = false, snapshot = snapshot(running = true, status = "running"))
        )
    }

    @Test
    fun resolve_finishedStatusesMapToCompletedFailedStopped() {
        assertEquals(
            SubAgentRunState.COMPLETED,
            SubAgentRunStateResolver.resolve(active = false, snapshot = snapshot(running = false, status = "success"))
        )
        assertEquals(
            SubAgentRunState.FAILED,
            SubAgentRunStateResolver.resolve(active = false, snapshot = snapshot(running = false, status = "error"))
        )
        assertEquals(
            SubAgentRunState.STOPPED,
            SubAgentRunStateResolver.resolve(active = false, snapshot = snapshot(running = false, status = "cancelled"))
        )
    }

    @Test
    fun resolve_missingSnapshotFallsBackToCompleted() {
        // 进程重启后历史子会话没有运行快照，维持既有口径视为已完成
        assertEquals(SubAgentRunState.COMPLETED, SubAgentRunStateResolver.resolve(active = false, snapshot = null))
        assertEquals(
            SubAgentRunState.COMPLETED,
            SubAgentRunStateResolver.resolve(active = false, snapshot = snapshot(running = false, status = "unknown"))
        )
    }

    @Test
    fun resolve_usesTerminalEventWhenSnapshotMissing() {
        assertEquals(
            SubAgentRunState.STOPPED,
            SubAgentRunStateResolver.resolve(
                active = false, snapshot = null, terminalEventState = SubAgentRunState.STOPPED
            )
        )
        assertEquals(
            SubAgentRunState.FAILED,
            SubAgentRunStateResolver.resolve(
                active = false, snapshot = null, terminalEventState = SubAgentRunState.FAILED
            )
        )
    }

    @Test
    fun resolve_terminalFailureOrStopOverridesStaleSuccessSnapshot() {
        assertEquals(
            SubAgentRunState.FAILED,
            SubAgentRunStateResolver.resolve(
                active = false,
                snapshot = snapshot(running = false, status = "success"),
                terminalEventState = SubAgentRunState.FAILED
            )
        )
        assertEquals(
            SubAgentRunState.STOPPED,
            SubAgentRunStateResolver.resolve(
                active = false,
                snapshot = snapshot(running = false, status = "success"),
                terminalEventState = SubAgentRunState.STOPPED
            )
        )
        assertEquals(
            SubAgentRunState.STOPPED,
            SubAgentRunStateResolver.resolve(
                active = false,
                snapshot = snapshot(running = false, status = "cancelled"),
                terminalEventState = SubAgentRunState.COMPLETED
            )
        )
    }

    @Test
    fun resolve_runningSnapshotWinsOverPreviousTerminalEvent() {
        // send 唤醒续跑：上一轮留下的终态事件不能遮住新一轮进行中的快照
        assertEquals(
            SubAgentRunState.RUNNING,
            SubAgentRunStateResolver.resolve(
                active = false,
                snapshot = snapshot(running = true, status = "running"),
                terminalEventState = SubAgentRunState.STOPPED
            )
        )
    }

    @Test
    fun tail_returnsWholeTextWhenShort() {
        assertEquals("hello", SubAgentOutputPreview.tail("  hello  ", 10))
    }

    @Test
    fun tail_keepsLatestSegmentAndMarksTruncation() {
        val text = "old-output-" + "x".repeat(40) + "LATEST"
        val preview = SubAgentOutputPreview.tail(text, 10)
        assertEquals("…xxxxLATEST", preview)
    }

    @Test
    fun tail_returnsNullForBlankOrNonPositiveLimit() {
        assertNull(SubAgentOutputPreview.tail(null, 10))
        assertNull(SubAgentOutputPreview.tail("   ", 10))
        assertNull(SubAgentOutputPreview.tail("content", 0))
    }

    @Test
    fun activeTool_prefersPreparingToolThenRunningTool() {
        val live = AgentRunLiveSnapshot(
            messageId = "m1",
            content = "streaming",
            preparingTool = "editFile",
            runningTools = listOf(AgentRunLiveTool(messageId = "tool_1", toolName = "Bash"))
        )
        assertEquals("editFile", SubAgentOutputPreview.activeTool(live))
        assertEquals(
            "Bash",
            SubAgentOutputPreview.activeTool(live.copy(preparingTool = null))
        )
        assertNull(SubAgentOutputPreview.activeTool(live.copy(preparingTool = null, runningTools = emptyList())))
        assertNull(SubAgentOutputPreview.activeTool(null))
    }
}
