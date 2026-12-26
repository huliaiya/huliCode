package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.CompactionChunkProgress
import com.hulicode.feature.agent.domain.workflow.CompactionPhase
import com.hulicode.feature.agent.domain.workflow.CompactionSummary

/** 上下文压缩在 UI 上的状态：真实进度、分块明细、速度/ETA、完成摘要。 */
data class CompactionUiState(
    val active: Boolean = false,
    val phase: CompactionPhase = CompactionPhase.PREPARE,
    val percent: Int = 0,
    val processedChunks: Int = 0,
    val totalChunks: Int = 0,
    val processedTokens: Int = 0,
    val totalTokens: Int = 0,
    val elapsedMs: Long = 0,
    val etaMs: Long? = null,
    val speedTokensPerSecond: Double? = null,
    val model: String? = null,
    val provider: String? = null,
    val detail: String? = null,
    val chunks: List<CompactionChunkProgress> = emptyList(),
    val originalTokens: Int = 0,
    val compactedTokens: Int = 0,
    val summary: CompactionSummary? = null,
    val failedReason: String? = null,
    val cancelled: Boolean = false,
    /** 会话内本轮压缩开始时的墙钟时间（elapsed 为 0 时兜底计时）。 */
    val startedAtWallMs: Long = 0
) {
    val isTerminal: Boolean
        get() = phase == CompactionPhase.DONE || phase == CompactionPhase.FAILED || phase == CompactionPhase.CANCELLED
}

internal fun CompactionUiState.withProgress(event: AgentEvent.CompactionProgress): CompactionUiState = copy(
    active = !isTerminalPhase(event.phase),
    phase = event.phase,
    percent = event.percent.coerceIn(0, 100),
    processedChunks = event.processedChunks,
    totalChunks = event.totalChunks,
    processedTokens = event.processedTokens,
    totalTokens = event.totalTokens,
    elapsedMs = event.elapsedMs,
    etaMs = event.etaMs,
    speedTokensPerSecond = event.speedTokensPerSecond,
    model = event.model ?: model,
    provider = event.provider ?: provider,
    detail = event.detail,
    chunks = event.chunks,
    originalTokens = if (event.originalTokens > 0) event.originalTokens else originalTokens,
    compactedTokens = if (event.compactedTokens > 0) event.compactedTokens else compactedTokens
)

private fun isTerminalPhase(phase: CompactionPhase): Boolean =
    phase == CompactionPhase.DONE || phase == CompactionPhase.FAILED || phase == CompactionPhase.CANCELLED
