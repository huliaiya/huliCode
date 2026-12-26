package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.CompactionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CompactionUiStateTest {

    private fun progress(
        phase: CompactionPhase,
        percent: Int,
        processedTokens: Int,
        elapsedMs: Long
    ) = AgentEvent.CompactionProgress(
        phase = phase,
        percent = percent,
        processedChunks = 1,
        totalChunks = 2,
        processedTokens = processedTokens,
        totalTokens = 1_000,
        elapsedMs = elapsedMs,
        etaMs = 5_000
    )

    @Test
    fun progressIsMonotonicAndCappedAtTotal() {
        val state = CompactionUiState(active = true)
            .withProgress(progress(CompactionPhase.SUMMARIZING, 50, 500, 2_000))
            .withProgress(progress(CompactionPhase.SUMMARIZING, 40, 400, 1_000))
        assertEquals(50, state.percent)
        assertEquals(500, state.processedTokens)
        assertEquals(2_000L, state.elapsedMs)

        val over = state.withProgress(progress(CompactionPhase.MERGING, 97, 1_200, 3_000))
        assertEquals(1_000, over.processedTokens)
    }

    @Test
    fun lateProgressDoesNotReviveTerminalState() {
        val done = CompactionUiState(active = true)
            .withProgress(progress(CompactionPhase.DONE, 100, 1_000, 3_000))
        assertFalse(done.active)
        assertNull(done.etaMs)

        val late = done.withProgress(progress(CompactionPhase.SUMMARIZING, 50, 500, 4_000))
        assertEquals(CompactionPhase.DONE, late.phase)
        assertEquals(100, late.percent)
        assertFalse(late.active)
    }
}
