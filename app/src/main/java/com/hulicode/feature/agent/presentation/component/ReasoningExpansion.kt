package com.hulicode.feature.agent.presentation.component

/**
 * 思考区展开规则：
 * - 新一轮思考开始（[onRunStarted]）清空本轮手动覆盖，重新按自动规则走；
 * - 思考进行中 [live=true] 自动展开，思考结束（进入正文或工具调用）自动收回；
 * - 用户在本轮手动展开/收起后，[overrides] 记住选择，本轮不再自动改变；
 * - 历史消息按 [collapseWhenDone] 决定默认收起还是展开，手动覆盖同样优先。
 */
internal class ReasoningExpansion(
    private val autoExpand: Boolean,
    private val collapseWhenDone: Boolean,
    private val overrides: Map<String, Boolean>,
) {
    // 流式卡片交给历史列表时可能跳过最后一帧，不能依赖组件观察到 live 的变化。
    fun isExpanded(messageId: String, live: Boolean = false): Boolean =
        overrides[messageId] ?: when {
            live -> autoExpand
            collapseWhenDone -> false
            else -> autoExpand && !collapseWhenDone
        }
}
