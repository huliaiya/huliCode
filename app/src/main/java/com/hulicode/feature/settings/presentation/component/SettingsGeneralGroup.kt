package com.hulicode.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.domain.model.DefaultSessionMode
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import com.hulicode.feature.settings.data.repository.UpdateChannel
import com.hulicode.feature.settings.presentation.TokenStatsUiState

/** 通用 / 后台运行 / Token 统计 / 关于分区渲染所需的只读数据。 */
internal data class SettingsGeneralState(
    val viewModel: SettingsViewModel,
    val autoRemoveStaleModels: Boolean,
    val startupSessionMode: StartupSessionMode,
    val defaultSessionMode: DefaultSessionMode,
    val firstByteTimeoutSec: Int,
    val streamIdleTimeoutSec: Int,
    val maxNetworkRetries: Int,
    val retryBaseDelaySec: Int,
    val retryMaxDelaySec: Int,
    val sftpChannelLimit: Int,
    val sandboxKeepaliveEnabled: Boolean,
    val enterToSend: Boolean,
    val superIslandEnabled: Boolean = true,
    val floatingWindowSettings: com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings =
        com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings(),
    val runMessageDeliveryMode: RunMessageDeliveryMode,
    val autoExpandReasoning: Boolean,
    val autoCollapseReasoningDone: Boolean = false,
    val sidebarSessionGroupExpansion: Set<SidebarSessionGroupPreference>,
    val compactionThresholdPercent: Int,
    val compactionMemoryEnabled: Boolean = true,
    val sendFileMaxSizeMb: Int,
    val goalMaxTurns: Int,
    val goalMaxTokens: Int,
    val goalProMode: Boolean = false,
    val reasoningMaxDurationSec: Int,
    val reasoningMaxTokens: Int,
    val toolLoopRepeatLimit: Int,
    val loopDetectionEnabled: Boolean = false,
    val loopDetectionMode: com.hulicode.feature.agent.domain.preferences.LoopDetectionMode =
        com.hulicode.feature.agent.domain.preferences.LoopDetectionMode.LOCAL_WITH_JUDGE,
    val loopJudgeProviderId: String = "",
    val loopJudgeModel: String = "",
    val providers: List<com.hulicode.feature.agent.domain.provider.model.AIProviderConfig> = emptyList(),
    val modelMetadata: Map<String, com.hulicode.feature.agent.domain.provider.model.ModelMetadata> = emptyMap(),
    val deleteExternalWorkspaceSessions: Boolean,
    val keepaliveEnabled: Boolean,
    val screenOnEnabled: Boolean,
    val screenCaptureBlocked: Boolean = true,
    val agentSoundEnabled: Boolean,
    val liveNotificationEnabled: Boolean,
    val approvalNotificationEnabled: Boolean,
    val tokenStats: TokenStatsUiState,
    val updateCheckEnabled: Boolean,
    val updateCheckChannel: UpdateChannel,
    val onShowStarPrompt: () -> Unit
)

@Composable
internal fun SettingsGeneralGroupBody(
    current: SettingsSection,
    state: SettingsGeneralState,
    ui: SettingsUiState
) {
    with(state) {
        with(ui) {
            when (current) {
                SettingsSection.General -> GeneralSettingsSection(
                    autoRemoveStaleModels = autoRemoveStaleModels,
                    onToggleAutoRemoveStaleModels = { viewModel.setAutoRemoveStaleModels(it) },
                    startupSessionMode = startupSessionMode,
                    onSelectStartupSessionMode = { viewModel.setStartupSessionMode(it) },
                    defaultSessionMode = defaultSessionMode,
                    onSelectDefaultSessionMode = { viewModel.setDefaultSessionMode(it) },
                    firstByteTimeoutSec = firstByteTimeoutSec,
                    onSetFirstByteTimeoutSec = { viewModel.setFirstByteTimeoutSec(it) },
                    streamIdleTimeoutSec = streamIdleTimeoutSec,
                    onSetStreamIdleTimeoutSec = { viewModel.setStreamIdleTimeoutSec(it) },
                    maxNetworkRetries = maxNetworkRetries,
                    onSetMaxNetworkRetries = { viewModel.setMaxNetworkRetries(it) },
                    retryBaseDelaySec = retryBaseDelaySec,
                    onSetRetryBaseDelaySec = { viewModel.setRetryBaseDelaySec(it) },
                    retryMaxDelaySec = retryMaxDelaySec,
                    onSetRetryMaxDelaySec = { viewModel.setRetryMaxDelaySec(it) },
                    sftpChannelLimit = sftpChannelLimit,
                    onSetSftpChannelLimit = { viewModel.setSftpChannelLimit(it) },
                    sandboxKeepaliveEnabled = sandboxKeepaliveEnabled,
                    onToggleSandboxKeepalive = { viewModel.setSandboxKeepaliveEnabled(it) },
                    enterToSend = enterToSend,
                    onToggleEnterToSend = { viewModel.setEnterToSend(it) },
                    runMessageDeliveryMode = runMessageDeliveryMode,
                    onSelectRunMessageDeliveryMode = { viewModel.setRunMessageDeliveryMode(it) },
                    autoExpandReasoning = autoExpandReasoning,
                    onToggleAutoExpandReasoning = { viewModel.setAutoExpandReasoning(it) },
                    autoCollapseReasoningDone = autoCollapseReasoningDone,
                    onToggleAutoCollapseReasoningDone = { viewModel.setAutoCollapseReasoningDone(it) },
                    sidebarSessionGroupExpansion = sidebarSessionGroupExpansion,
                    onToggleSidebarSessionGroup = { group, expanded ->
                        viewModel.setSidebarSessionGroupExpanded(group, expanded)
                    },
                    compactionThresholdPercent = compactionThresholdPercent,
                    onSetCompactionThresholdPercent = { viewModel.setCompactionThresholdPercent(it) },
                    compactionMemoryEnabled = compactionMemoryEnabled,
                    onToggleCompactionMemory = { viewModel.setCompactionMemoryEnabled(it) },
                    sendFileMaxSizeMb = sendFileMaxSizeMb,
                    onSetSendFileMaxSizeMb = { viewModel.setSendFileMaxSizeMb(it) },
                    goalMaxTurns = goalMaxTurns,
                    onSetGoalMaxTurns = { viewModel.setGoalMaxTurns(it) },
                    goalMaxTokens = goalMaxTokens,
                    onSetGoalMaxTokens = { viewModel.setGoalMaxTokens(it) },
                    goalProMode = goalProMode,
                    onToggleGoalProMode = { viewModel.setGoalProMode(it) },
                    reasoningMaxDurationSec = reasoningMaxDurationSec,
                    onSetReasoningMaxDurationSec = { viewModel.setReasoningMaxDurationSec(it) },
                    reasoningMaxTokens = reasoningMaxTokens,
                    onSetReasoningMaxTokens = { viewModel.setReasoningMaxTokens(it) },
                    toolLoopRepeatLimit = toolLoopRepeatLimit,
                    onSetToolLoopRepeatLimit = { viewModel.setToolLoopRepeatLimit(it) },
                    loopDetectionEnabled = loopDetectionEnabled,
                    onToggleLoopDetection = { viewModel.setLoopDetectionEnabled(it) },
                    loopDetectionMode = loopDetectionMode,
                    onSelectLoopDetectionMode = { viewModel.setLoopDetectionMode(it) },
                    loopJudgeProviderId = loopJudgeProviderId,
                    loopJudgeModel = loopJudgeModel,
                    providers = providers,
                    modelMetadata = modelMetadata,
                    onSelectLoopJudgeModel = { pid, model -> viewModel.setLoopJudgeModel(pid, model) },
                    onClearLoopJudgeModel = { viewModel.clearLoopJudgeModel() },
                    deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
                    onToggleDeleteExternalWorkspaceSessions = { viewModel.setDeleteExternalWorkspaceSessions(it) }
                )
                SettingsSection.SuperIsland -> SuperIslandSettingsSection(
                    superIslandEnabled = superIslandEnabled,
                    onToggleSuperIsland = { viewModel.setSuperIslandEnabled(it) },
                    floatingWindowSettings = floatingWindowSettings,
                    onToggleFloatingWindow = { viewModel.setFloatingWindowEnabled(it) },
                    onSetFloatingWindowSizeDp = { viewModel.setFloatingWindowSizeDp(it) },
                    onSetFloatingWindowOpacityPercent = { viewModel.setFloatingWindowOpacityPercent(it) },
                    onToggleFloatingWindowOnlyBackground = { viewModel.setFloatingWindowOnlyInBackground(it) },
                    onToggleFloatingWindowEdgeDock = { viewModel.setFloatingWindowEdgeDock(it) },
                    onToggleFloatingWindowShowText = { viewModel.setFloatingWindowShowText(it) },
                    onToggleFloatingWindowShowStatusDot = { viewModel.setFloatingWindowShowStatusDot(it) },
                    onToggleFloatingWindowShowContextInfo = { viewModel.setFloatingWindowShowContextInfo(it) },
                    onToggleFloatingWindowShowSshInfo = { viewModel.setFloatingWindowShowSshInfo(it) },
                    onToggleFloatingWindowShowRemoteStatsInfo = { viewModel.setFloatingWindowShowRemoteStatsInfo(it) }
                )
                SettingsSection.BackgroundRun -> BackgroundRunSection(
                    keepaliveEnabled = keepaliveEnabled,
                    onToggleKeepalive = { viewModel.setKeepaliveEnabled(it) },
                    screenOnEnabled = screenOnEnabled,
                    onToggleScreenOn = { viewModel.setScreenOnEnabled(it) },
                    screenCaptureBlocked = screenCaptureBlocked,
                    onToggleScreenCaptureBlocked = { viewModel.setScreenCaptureBlocked(it) },
                    agentSoundEnabled = agentSoundEnabled,
                    onToggleAgentSound = { viewModel.setAgentSoundEnabled(it) },
                    liveNotificationEnabled = liveNotificationEnabled,
                    onToggleLiveNotification = { viewModel.setLiveNotificationEnabled(it) },
                    approvalNotificationEnabled = approvalNotificationEnabled,
                    onToggleApprovalNotification = { viewModel.setApprovalNotificationEnabled(it) }
                )
                SettingsSection.TokenStats -> TokenStatsSection(
                    state = tokenStats,
                    onSelectPeriod = { viewModel.setTokenStatsPeriod(it) },
                    onSelectPage = { viewModel.setTokenStatsPage(it) },
                    onSelectProviderPage = { viewModel.setProviderStatsPage(it) },
                    onSelectModelPage = { viewModel.setModelStatsPage(it) },
                    onSelectFilterProvider = { viewModel.setFilterProviderId(it) },
                    onSelectFilterModel = { viewModel.setFilterModel(it) },
                    onSelectFilterCallKind = { viewModel.setFilterCallKind(it) },
                    onSelectFilterCallStatus = { viewModel.setFilterCallStatus(it) },
                    onClearFilters = { viewModel.clearTokenStatsFilters() }
                )
                SettingsSection.About -> AboutSection(
                    updateCheckEnabled = updateCheckEnabled,
                    updateCheckChannel = updateCheckChannel,
                    onToggleUpdateCheck = { viewModel.setUpdateCheckEnabled(it) },
                    onSelectChannel = { viewModel.setUpdateCheckChannel(it) },
                    onCheckUpdate = { viewModel.checkUpdate(manual = true) },
                    onShowStarPrompt = onShowStarPrompt
                )
                else -> {}
            }
        }
    }
}
