package com.hulicode.feature.agent.presentation.run

/** 流式输出被防循环检测打断后的 UI 状态（用于展示提示与重试按钮）。 */
data class LoopInterruptionUiState(
    val kind: String,
    val excerpt: String,
    val elapsedMs: Long,
    val reasoningTokens: Int,
    val attempt: Int,
    val canRetry: Boolean,
    val model: String?
)
