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

internal fun CompactionUiState.withProgress(event: AgentEvent.CompactionProgress): CompactionUiState {
    // 终态后到达的迟到进度事件不许把状态拉回进行中；同一轮内百分比/已处理/耗时只增不减，避免跳变。
    if (isTerminal && !isTerminalPhase(event.phase)) return this
    val totalTokens = if (event.totalTokens > 0) event.totalTokens else totalTokens
    return copy(
        active = !isTerminalPhase(event.phase),
        phase = event.phase,
        percent = maxOf(percent, event.percent.coerceIn(0, 100)),
        processedChunks = maxOf(processedChunks, event.processedChunks),
        totalChunks = if (event.totalChunks > 0) event.totalChunks else totalChunks,
        processedTokens = maxOf(processedTokens, event.processedTokens)
            .let { if (totalTokens > 0) it.coerceAtMost(totalTokens) else it },
        totalTokens = totalTokens,
        elapsedMs = maxOf(elapsedMs, event.elapsedMs),
        etaMs = if (isTerminalPhase(event.phase)) null else event.etaMs,
        speedTokensPerSecond = event.speedTokensPerSecond,
        model = event.model ?: model,
        provider = event.provider ?: provider,
        detail = event.detail,
        chunks = if (event.chunks.isNotEmpty()) event.chunks else chunks,
        originalTokens = if (event.originalTokens > 0) event.originalTokens else originalTokens,
        compactedTokens = if (event.compactedTokens > 0) event.compactedTokens else compactedTokens
    )
}

private fun isTerminalPhase(phase: CompactionPhase): Boolean =
    phase == CompactionPhase.DONE || phase == CompactionPhase.FAILED || phase == CompactionPhase.CANCELLED
