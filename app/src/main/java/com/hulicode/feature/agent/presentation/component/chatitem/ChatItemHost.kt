package com.hulicode.feature.agent.presentation.component.chatitem

import com.hulicode.core.ui.MarkdownRenderCache
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.domain.model.AgentUIMessage
import com.hulicode.feature.agent.presentation.ChatDisplayViewModel
import com.hulicode.feature.agent.presentation.RunningToolOutput
import com.hulicode.feature.agent.presentation.component.ChatExpansionState
import com.hulicode.feature.agent.presentation.component.ReasoningExpansion
import com.hulicode.feature.agent.presentation.component.TurnChangedFile
import com.hulicode.feature.agent.presentation.component.TurnUsage
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSummary
import com.hulicode.feature.agent.domain.model.ChatDisplayText

/**
 * 渲染聊天列表项时共享的宿主状态：一次重组内各 item 需要的值都在这里取，避免逐层散参透传。
 * 调用方以 remember 持有实例、字段变化才换新：强跳过模式按实例（===）比较，
 * 每帧新建会让全部可见 item 跟着流式增量逐项重组。
 */
internal class ChatItemHost(
    val viewModel: AIAgentViewModel,
    val expansion: ChatExpansionState,
    val markdownCache: MarkdownRenderCache,
    val taskDurations: Map<String, Long>,
    val turnUsages: Map<String, TurnUsage>,
    val turnChangedFiles: Map<String, List<TurnChangedFile>>,
    val reasoningDurations: Map<String, Long>,
    val reasoningExpansion: ReasoningExpansion,
    val toolOverrides: Map<String, Boolean>,
    val runningTool: List<RunningToolOutput>,
    val runningToolIds: Set<String>,
    val actionableMessageIds: Set<String>,
    val activeSkillMessageIds: Set<String>,
    val entryDelays: Map<String, Long>,
    val chatDisplayActive: Boolean,
    val displayExternalSession: ExternalSessionSummary?,
    val chatDisplays: Map<String, ChatDisplayText>,
    val currentSessionId: String?,
    val chatDisplayRevision: Long,
    val chatDisplayViewModel: ChatDisplayViewModel,
    val onToolItemToggled: () -> Unit,
    val onMessageMenu: (AgentUIMessage) -> Unit,
)
