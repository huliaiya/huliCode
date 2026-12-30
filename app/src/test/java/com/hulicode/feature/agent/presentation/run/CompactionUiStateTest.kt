package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.CompactionChunkProgress
import com.hulicode.feature.agent.domain.workflow.CompactionChunkState
import com.hulicode.feature.agent.domain.workflow.CompactionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun localFallbackClearsAbandonedChunks() {
        val running = CompactionUiState(
            active = true,
            phase = CompactionPhase.SUMMARIZING,
            processedChunks = 0,
            totalChunks = 1,
            chunks = listOf(
                CompactionChunkProgress(
                    index = 1,
                    total = 1,
                    state = CompactionChunkState.RUNNING,
                    tokens = 1_000,
                    elapsedMs = 23_000
                )
            )
        )
        val fallback = running.withProgress(
            AgentEvent.CompactionProgress(
                phase = CompactionPhase.LOCAL_FALLBACK,
                percent = 0,
                processedChunks = 0,
                totalChunks = 0,
                processedTokens = 0,
                totalTokens = 1_000,
                elapsedMs = 23_000,
                detail = "模型摘要失败，已降级本地兜底摘要"
            )
        )
        assertEquals(CompactionPhase.LOCAL_FALLBACK, fallback.phase)
        assertTrue(fallback.active)
        assertEquals(0, fallback.totalChunks)
        assertTrue(fallback.chunks.isEmpty())
        assertEquals(1_000, fallback.totalTokens)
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
