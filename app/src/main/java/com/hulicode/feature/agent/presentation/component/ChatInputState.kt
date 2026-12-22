package com.hulicode.feature.agent.presentation.component

import com.hulicode.feature.agent.domain.command.SlashCommand
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.presentation.SessionGoalUi
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.model.TodoItem
import com.hulicode.feature.agent.domain.mention.FileMentionState
import com.hulicode.feature.agent.presentation.QueuedRequest
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ModelTestResult
import com.hulicode.feature.agent.domain.provider.model.ProviderDashboardState
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode

/** [ChatInputBar] 的只读输入快照：主 Composable 收到的状态参数，按段下发给各子 Composable。 */
internal data class ChatInputState(
    val value: String,
    val enterToSend: Boolean,
    val runMessageDeliveryMode: RunMessageDeliveryMode,
    val isBusy: Boolean,
    val activeProvider: AIProviderConfig?,
    val providers: List<AIProviderConfig>,
    val modelMetadata: Map<String, ModelMetadata>,
    val currentMode: AgentMode,
    val currentGoal: SessionGoalUi?,
    val reasoningEffort: ReasoningEffort,
    val fastMode: Boolean,
    val pendingAttachments: List<PendingUploadAttachment>,
    val canUploadFiles: Boolean,
    val canUploadImages: Boolean,
    val slashCommands: List<SlashCommand>,
    val fileMentionState: FileMentionState,
    val queuedRequests: List<QueuedRequest>,
    val isStoppingPreviousRun: Boolean,
    val tokenProgress: Float,
    val tokenEstimated: Boolean,
    val tokenEstimatePending: Boolean,
    val dashboardState: ProviderDashboardState,
    val todoItems: List<TodoItem>,
    val sessionId: String,
    val forceCollapseDashboard: Boolean,
    val forceOpenModelSheet: Boolean
)

/** [ChatInputBar] 的回调集合：所有会回写到宿主状态的用户操作。 */
internal interface ChatInputActions {
    val onValueChange: (String) -> Unit
    val onSend: () -> Unit
    val onStop: () -> Unit
    val onSelectModel: (String, String) -> Unit
    val onToggleMode: (AgentMode) -> Unit
    val onSetGoalPaused: (Boolean) -> Unit
    val onClearGoal: () -> Unit
    val onReasoningEffortChange: (ReasoningEffort) -> Unit
    val onFastModeChange: (Boolean) -> Unit
    val onRemoveAttachment: (Int) -> Unit
    val onUploadFile: () -> Unit
    val onUploadImage: () -> Unit
    val onUploadVideo: () -> Unit
    val onTakePhoto: () -> Unit
    val onFileMentionOpen: () -> Unit
    val onFileMentionDismiss: () -> Unit
    val matchFileMentions: (String) -> List<String>
    val onRemoveQueued: (String) -> Unit
    val onMoveQueued: (Int, Int) -> Unit
    val onEditQueued: (QueuedRequest) -> Unit
    val onInterjectQueued: (String) -> Unit
    val onRefreshDashboard: () -> Unit
    val onRefreshDashboardByButton: () -> Unit
    val onDashboardExpandedChange: (Boolean) -> Unit
    val onTodoExpandedChange: (Boolean) -> Unit
    val onSelectModelInOnboarding: (() -> Unit)?
    val onModelSheetDismiss: (() -> Unit)?
    val onRunModelTest: (suspend (AIProviderConfig, String) -> ModelTestResult)?
}
