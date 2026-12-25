package com.hulicode.feature.agent.presentation.component.chatitem

import androidx.compose.runtime.Composable
import com.hulicode.feature.agent.domain.model.AgentUIMessage
import com.hulicode.feature.agent.presentation.component.ReasoningBubble
import com.hulicode.feature.agent.presentation.component.newReasoningScrollState

/** 助手思考独立过程项的渲染参数。 */
internal class ReasoningItemState(
    val message: AgentUIMessage,
    val host: ChatItemHost,
)

@Composable
internal fun ReasoningItem(state: ReasoningItemState) {
    val message = state.message
    val host = state.host
    ReasoningBubble(
        text = message.reasoning.orEmpty(),
        cache = host.markdownCache,
        durationMs = host.reasoningDurations[message.id],
        expandedOverride = host.reasoningOverrides[message.id],
        // 已结束的思考：开启「完成自动收回」时默认收起
        defaultExpanded = host.autoExpandReasoning && !host.autoCollapseReasoningDone,
        onExpandedChange = {
            host.expansion.setReasoningExpanded(message.id, it)
            host.onToolItemToggled()
        },
        scrollState = host.expansion.reasoningScrollStates.getOrPut(message.id) { newReasoningScrollState() },
    )
}
