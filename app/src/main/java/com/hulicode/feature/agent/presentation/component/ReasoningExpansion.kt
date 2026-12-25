package com.hulicode.feature.agent.presentation.component

internal class ReasoningExpansion(
    private val autoExpand: Boolean,
    private val collapseWhenDone: Boolean,
    private val overrides: Map<String, Boolean>,
) {
    // 流式卡片交给历史列表时可能跳过最后一帧，不能依赖组件观察到 live 的变化。
    fun isExpanded(messageId: String, live: Boolean = false): Boolean =
        overrides[messageId] ?: (autoExpand && (live || !collapseWhenDone))
}
