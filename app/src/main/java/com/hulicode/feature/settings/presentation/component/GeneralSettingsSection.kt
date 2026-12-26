package com.hulicode.feature.settings.presentation.component

import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.AppTextField
import com.hulicode.feature.settings.data.repository.MAX_RETRY_DELAY_SEC
import com.hulicode.feature.settings.data.repository.MAX_SFTP_CHANNEL_LIMIT
import com.hulicode.feature.settings.data.repository.MIN_SFTP_CHANNEL_LIMIT
import com.hulicode.feature.settings.domain.model.DefaultSessionMode
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow

/**
 * 偏好设置：集中放置不属于单个提供商配置、也不针对某个专用模型的全局偏好。
 */
@Composable
internal fun GeneralSettingsSection(
    autoRemoveStaleModels: Boolean,
    onToggleAutoRemoveStaleModels: (Boolean) -> Unit,
    startupSessionMode: StartupSessionMode,
    onSelectStartupSessionMode: (StartupSessionMode) -> Unit,
    defaultSessionMode: DefaultSessionMode,
    onSelectDefaultSessionMode: (DefaultSessionMode) -> Unit,
    firstByteTimeoutSec: Int,
    onSetFirstByteTimeoutSec: (Int) -> Unit,
    streamIdleTimeoutSec: Int,
    onSetStreamIdleTimeoutSec: (Int) -> Unit,
    maxNetworkRetries: Int,
    onSetMaxNetworkRetries: (Int) -> Unit,
    retryBaseDelaySec: Int,
    onSetRetryBaseDelaySec: (Int) -> Unit,
    retryMaxDelaySec: Int,
    onSetRetryMaxDelaySec: (Int) -> Unit,
    sftpChannelLimit: Int,
    onSetSftpChannelLimit: (Int) -> Unit,
    sandboxKeepaliveEnabled: Boolean,
    onToggleSandboxKeepalive: (Boolean) -> Unit,
    enterToSend: Boolean,
    onToggleEnterToSend: (Boolean) -> Unit,
    superIslandEnabled: Boolean = true,
    onToggleSuperIsland: (Boolean) -> Unit = {},
    floatingWindowSettings: com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings =
        com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings(),
    onToggleFloatingWindow: (Boolean) -> Unit = {},
    onSetFloatingWindowSizeDp: (Int) -> Unit = {},
    onSetFloatingWindowOpacityPercent: (Int) -> Unit = {},
    onToggleFloatingWindowOnlyBackground: (Boolean) -> Unit = {},
    onToggleFloatingWindowEdgeDock: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowText: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowStatusDot: (Boolean) -> Unit = {},
    runMessageDeliveryMode: RunMessageDeliveryMode = RunMessageDeliveryMode.QUEUE,
    onSelectRunMessageDeliveryMode: (RunMessageDeliveryMode) -> Unit = {},
    autoExpandReasoning: Boolean,
    onToggleAutoExpandReasoning: (Boolean) -> Unit,
    autoCollapseReasoningDone: Boolean = false,
    onToggleAutoCollapseReasoningDone: (Boolean) -> Unit = {},
    sidebarSessionGroupExpansion: Set<SidebarSessionGroupPreference> = SidebarSessionGroupPreference.DEFAULT_EXPANDED,
    onToggleSidebarSessionGroup: (SidebarSessionGroupPreference, Boolean) -> Unit = { _, _ -> },
    compactionThresholdPercent: Int,
    onSetCompactionThresholdPercent: (Int) -> Unit,
    sendFileMaxSizeMb: Int,
    onSetSendFileMaxSizeMb: (Int) -> Unit,
    goalMaxTurns: Int,
    onSetGoalMaxTurns: (Int) -> Unit,
    goalMaxTokens: Int,
    onSetGoalMaxTokens: (Int) -> Unit,
    goalProMode: Boolean = false,
    onToggleGoalProMode: (Boolean) -> Unit = {},
    maxIterationsPerRun: Int = com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings.DEFAULT_MAX_ITERATIONS_PER_RUN,
    onSetMaxIterationsPerRun: (Int) -> Unit = {},
    reasoningMaxDurationSec: Int,
    onSetReasoningMaxDurationSec: (Int) -> Unit,
    reasoningMaxTokens: Int,
    onSetReasoningMaxTokens: (Int) -> Unit,
    toolLoopRepeatLimit: Int,
    onSetToolLoopRepeatLimit: (Int) -> Unit,
    loopDetectionEnabled: Boolean = false,
    onToggleLoopDetection: (Boolean) -> Unit = {},
    loopDetectionMode: LoopDetectionMode = LoopDetectionMode.LOCAL_WITH_JUDGE,
    onSelectLoopDetectionMode: (LoopDetectionMode) -> Unit = {},
    loopJudgeProviderId: String = "",
    loopJudgeModel: String = "",
    providers: List<AIProviderConfig> = emptyList(),
    modelMetadata: Map<String, ModelMetadata> = emptyMap(),
    onSelectLoopJudgeModel: (providerId: String, model: String) -> Unit = { _, _ -> },
    onClearLoopJudgeModel: () -> Unit = {},
    deleteExternalWorkspaceSessions: Boolean,
    onToggleDeleteExternalWorkspaceSessions: (Boolean) -> Unit
) {
    var showStartupSessionSheet by remember { mutableStateOf(false) }
    var showDefaultSessionSheet by remember { mutableStateOf(false) }
    var showRunMessageDeliverySheet by remember { mutableStateOf(false) }
    var showSidebarSessionGroupSheet by remember { mutableStateOf(false) }
    var editingFirstByteTimeout by remember { mutableStateOf(false) }
    var editingStreamIdleTimeout by remember { mutableStateOf(false) }
    var editingMaxNetworkRetries by remember { mutableStateOf(false) }
    var editingRetryBaseDelay by remember { mutableStateOf(false) }
    var editingRetryMaxDelay by remember { mutableStateOf(false) }
    var editingSftpChannelLimit by remember { mutableStateOf(false) }
    var editingCompactionThreshold by remember { mutableStateOf(false) }
    var editingSendFileMaxSize by remember { mutableStateOf(false) }
    var editingGoalMaxTurns by remember { mutableStateOf(false) }
    var editingGoalMaxTokens by remember { mutableStateOf(false) }
    var editingMaxIterationsPerRun by remember { mutableStateOf(false) }
    var editingReasoningMaxDuration by remember { mutableStateOf(false) }
    var editingReasoningMaxTokens by remember { mutableStateOf(false) }
    var editingToolLoopRepeatLimit by remember { mutableStateOf(false) }
    var showLoopDetectionModeSheet by remember { mutableStateOf(false) }
    var showLoopJudgeModelSheet by remember { mutableStateOf(false) }
    var showLoopJudgeLogSheet by remember { mutableStateOf(false) }
    var editingFloatingSize by remember { mutableStateOf(false) }
    var editingFloatingOpacity by remember { mutableStateOf(false) }
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_general_models))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_auto_remove_stale_models),
                subtitle = stringResource(R.string.settings_auto_remove_stale_models_desc),
                trailing = {
                    AppSwitch(
                        checked = autoRemoveStaleModels,
                        onCheckedChange = onToggleAutoRemoveStaleModels
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_compaction_threshold),
                subtitle = stringResource(R.string.settings_compaction_threshold_desc),
                onClick = { editingCompactionThreshold = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_percent_value, compactionThresholdPercent),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_session))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_startup_session),
                onClick = { showStartupSessionSheet = true },
                trailing = {
                    Text(
                        text = stringResource(startupSessionMode.labelRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_default_session_mode),
                onClick = { showDefaultSessionSheet = true },
                trailing = {
                    Text(
                        text = stringResource(defaultSessionMode.labelRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_sidebar_session_groups),
                subtitle = stringResource(R.string.settings_sidebar_session_groups_desc),
                onClick = { showSidebarSessionGroupSheet = true },
                trailing = {
                    Text(
                        text = sidebarSessionGroupSummary(sidebarSessionGroupExpansion),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_delete_external_workspace_sessions),
                subtitle = stringResource(R.string.settings_delete_external_workspace_sessions_desc),
                trailing = {
                    AppSwitch(
                        checked = deleteExternalWorkspaceSessions,
                        onCheckedChange = onToggleDeleteExternalWorkspaceSessions
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_reply))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_auto_expand_reasoning),
                subtitle = stringResource(R.string.settings_auto_expand_reasoning_desc),
                trailing = {
                    AppSwitch(
                        checked = autoExpandReasoning,
                        onCheckedChange = onToggleAutoExpandReasoning
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_auto_collapse_reasoning_done),
                subtitle = stringResource(R.string.settings_auto_collapse_reasoning_done_desc),
                trailing = {
                    AppSwitch(
                        checked = autoCollapseReasoningDone,
                        onCheckedChange = onToggleAutoCollapseReasoningDone
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_input))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_enter_to_send),
                subtitle = stringResource(R.string.settings_enter_to_send_desc),
                trailing = {
                    AppSwitch(
                        checked = enterToSend,
                        onCheckedChange = onToggleEnterToSend
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_super_island),
                subtitle = stringResource(R.string.settings_super_island_desc),
                trailing = {
                    AppSwitch(
                        checked = superIslandEnabled,
                        onCheckedChange = onToggleSuperIsland
                    )
                }
            )
            // OPPO 流体云/Android 16 实时更新权限引导：未允许提升通知时点这里去系统设置开。
            if (Build.VERSION.SDK_INT >= 36) {
                val canPromote = remember {
                    runCatching {
                        context.getSystemService(NotificationManager::class.java)
                            ?.canPostPromotedNotifications() ?: false
                    }.getOrDefault(false)
                }
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_live_update_permission),
                    subtitle = stringResource(
                        if (canPromote) R.string.settings_live_update_permission_granted
                        else R.string.settings_live_update_permission_desc
                    ),
                    onClick = {
                        val promotion = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        runCatching { context.startActivity(promotion) }.onFailure {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                )
                            }
                        }
                    }
                )
            }
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_floating_window),
                subtitle = stringResource(R.string.settings_floating_window_desc),
                trailing = {
                    AppSwitch(
                        checked = floatingWindowSettings.enabled,
                        onCheckedChange = { enabled ->
                            onToggleFloatingWindow(enabled)
                            if (enabled && !Settings.canDrawOverlays(context)) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + context.packageName)
                                        )
                                    )
                                }
                            }
                        }
                    )
                }
            )
            if (floatingWindowSettings.enabled) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_permission),
                    subtitle = stringResource(
                        if (Settings.canDrawOverlays(context)) {
                            R.string.settings_floating_window_permission_granted
                        } else {
                            R.string.settings_floating_window_permission_desc
                        }
                    ),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + context.packageName)
                                )
                            )
                        }
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_size),
                    subtitle = stringResource(R.string.settings_floating_window_size_desc),
                    onClick = { editingFloatingSize = true },
                    trailing = {
                        Text(
                            text = stringResource(
                                R.string.settings_floating_window_size_value,
                                floatingWindowSettings.sizeDp
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.semanticColors.subtleText
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_opacity),
                    onClick = { editingFloatingOpacity = true },
                    trailing = {
                        Text(
                            text = stringResource(
                                R.string.settings_percent_value,
                                floatingWindowSettings.opacityPercent
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.semanticColors.subtleText
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_only_background),
                    subtitle = stringResource(R.string.settings_floating_window_only_background_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.onlyInBackground,
                            onCheckedChange = onToggleFloatingWindowOnlyBackground
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_edge_dock),
                    subtitle = stringResource(R.string.settings_floating_window_edge_dock_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.edgeDockEnabled,
                            onCheckedChange = onToggleFloatingWindowEdgeDock
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_text),
                    subtitle = stringResource(R.string.settings_floating_window_show_text_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showText,
                            onCheckedChange = onToggleFloatingWindowShowText
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_status_dot),
                    subtitle = stringResource(R.string.settings_floating_window_show_status_dot_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showStatusDot,
                            onCheckedChange = onToggleFloatingWindowShowStatusDot
                        )
                    }
                )
            }
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_run_message_delivery),
                subtitle = stringResource(R.string.settings_run_message_delivery_desc),
                onClick = { showRunMessageDeliverySheet = true },
                trailing = {
                    Text(
                        text = stringResource(
                            when (runMessageDeliveryMode) {
                                RunMessageDeliveryMode.QUEUE -> R.string.settings_run_message_delivery_queue
                                RunMessageDeliveryMode.INTERJECT -> R.string.settings_run_message_delivery_interject
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_network))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_first_byte_timeout),
                subtitle = stringResource(R.string.settings_first_byte_timeout_desc),
                onClick = { editingFirstByteTimeout = true },
                trailing = {
                    Text(
                        text = timeoutLabel(firstByteTimeoutSec),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_stream_idle_timeout),
                subtitle = stringResource(R.string.settings_stream_idle_timeout_desc),
                onClick = { editingStreamIdleTimeout = true },
                trailing = {
                    Text(
                        text = timeoutLabel(streamIdleTimeoutSec),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_max_network_retries),
                subtitle = stringResource(R.string.settings_max_network_retries_desc),
                onClick = { editingMaxNetworkRetries = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_retries_count, maxNetworkRetries),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_retry_base_delay),
                subtitle = stringResource(R.string.settings_retry_base_delay_desc),
                onClick = { editingRetryBaseDelay = true },
                trailing = {
                    Text(
                        text = delayLabel(retryBaseDelaySec),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_retry_max_delay),
                subtitle = stringResource(R.string.settings_retry_max_delay_desc),
                onClick = { editingRetryMaxDelay = true },
                trailing = {
                    Text(
                        text = delayLabel(retryMaxDelaySec),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_remote))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_sftp_channel_limit),
                subtitle = stringResource(R.string.settings_sftp_channel_limit_desc),
                onClick = { editingSftpChannelLimit = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_sftp_channel_limit_value, sftpChannelLimit),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_sandbox_keepalive),
                subtitle = stringResource(R.string.settings_sandbox_keepalive_desc),
                trailing = {
                    AppSwitch(
                        checked = sandboxKeepaliveEnabled,
                        onCheckedChange = onToggleSandboxKeepalive
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_tools))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_sendfile_max_size),
                subtitle = stringResource(R.string.settings_sendfile_max_size_desc),
                onClick = { editingSendFileMaxSize = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_mb_value, sendFileMaxSizeMb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_goal))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_goal_pro_mode),
                subtitle = stringResource(R.string.settings_goal_pro_mode_desc),
                trailing = {
                    AppSwitch(
                        checked = goalProMode,
                        onCheckedChange = onToggleGoalProMode
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_goal_max_turns),
                subtitle = stringResource(R.string.settings_goal_max_turns_desc),
                onClick = { editingGoalMaxTurns = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_turns_value, goalMaxTurns),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_goal_max_tokens),
                subtitle = stringResource(R.string.settings_goal_max_tokens_desc),
                onClick = { editingGoalMaxTokens = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_tokens_value, goalMaxTokens),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_max_iterations_per_run),
                subtitle = stringResource(R.string.settings_max_iterations_per_run_desc),
                onClick = { editingMaxIterationsPerRun = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_iterations_value, maxIterationsPerRun),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_general_loop_guard))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_loop_detection_enabled),
                subtitle = stringResource(R.string.settings_loop_detection_enabled_desc),
                trailing = {
                    AppSwitch(
                        checked = loopDetectionEnabled,
                        onCheckedChange = onToggleLoopDetection
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_loop_detection_mode),
                subtitle = stringResource(R.string.settings_loop_detection_mode_desc),
                onClick = { showLoopDetectionModeSheet = true },
                trailing = {
                    Text(
                        text = stringResource(loopDetectionMode.labelRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_loop_judge_model),
                subtitle = stringResource(
                    if (loopJudgeModel.isBlank()) {
                        R.string.settings_loop_judge_model_unselected_desc
                    } else {
                        R.string.settings_loop_judge_model_desc
                    }
                ),
                onClick = { showLoopJudgeModelSheet = true },
                trailing = {
                    Text(
                        text = if (loopJudgeModel.isBlank()) {
                            stringResource(R.string.settings_loop_judge_model_unselected)
                        } else {
                            val providerName = providers.firstOrNull { it.id == loopJudgeProviderId }?.name
                            if (providerName.isNullOrBlank()) loopJudgeModel else "$providerName / $loopJudgeModel"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 180.dp)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_loop_judge_log),
                subtitle = stringResource(R.string.settings_loop_judge_log_desc),
                onClick = { showLoopJudgeLogSheet = true }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_reasoning_max_duration),
                subtitle = stringResource(R.string.settings_reasoning_max_duration_desc),
                onClick = { editingReasoningMaxDuration = true },
                trailing = {
                    Text(
                        text = if (reasoningMaxDurationSec <= 0) {
                            stringResource(R.string.settings_reasoning_limit_default)
                        } else {
                            stringResource(R.string.settings_reasoning_duration_value, reasoningMaxDurationSec)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_reasoning_max_tokens),
                subtitle = stringResource(R.string.settings_reasoning_max_tokens_desc),
                onClick = { editingReasoningMaxTokens = true },
                trailing = {
                    Text(
                        text = if (reasoningMaxTokens <= 0) {
                            stringResource(R.string.settings_reasoning_limit_default)
                        } else {
                            stringResource(R.string.settings_reasoning_tokens_value, reasoningMaxTokens)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_tool_loop_repeat_limit),
                subtitle = stringResource(R.string.settings_tool_loop_repeat_limit_desc),
                onClick = { editingToolLoopRepeatLimit = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_times_value, toolLoopRepeatLimit),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }
    }

    if (showLoopDetectionModeSheet) {
        ChoiceSheet(
            title = stringResource(R.string.settings_loop_detection_mode),
            options = LoopDetectionMode.entries,
            selected = loopDetectionMode,
            onSelect = {
                onSelectLoopDetectionMode(it)
                showLoopDetectionModeSheet = false
            },
            onDismiss = { showLoopDetectionModeSheet = false },
            labelRes = LoopDetectionMode::labelRes,
            descRes = LoopDetectionMode::descRes
        )
    }

    if (showLoopJudgeModelSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_loop_judge_model),
            noModelsText = stringResource(R.string.settings_loop_judge_no_models),
            providers = providers,
            currentProviderId = loopJudgeProviderId,
            currentModel = loopJudgeModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectLoopJudgeModel(pid, model)
                showLoopJudgeModelSheet = false
            },
            onClear = {
                onClearLoopJudgeModel()
                showLoopJudgeModelSheet = false
            },
            onDismiss = { showLoopJudgeModelSheet = false }
        )
    }

    if (showLoopJudgeLogSheet) {
        LoopJudgeLogSheet(onDismiss = { showLoopJudgeLogSheet = false })
    }

    if (showStartupSessionSheet) {
        ChoiceSheet(
            title = stringResource(R.string.settings_startup_session),
            options = StartupSessionMode.entries,
            selected = startupSessionMode,
            onSelect = {
                onSelectStartupSessionMode(it)
                showStartupSessionSheet = false
            },
            onDismiss = { showStartupSessionSheet = false },
            labelRes = StartupSessionMode::labelRes,
            descRes = StartupSessionMode::descRes
        )
    }

    if (showDefaultSessionSheet) {
        ChoiceSheet(
            title = stringResource(R.string.settings_default_session_mode),
            options = DefaultSessionMode.entries,
            selected = defaultSessionMode,
            onSelect = {
                onSelectDefaultSessionMode(it)
                showDefaultSessionSheet = false
            },
            onDismiss = { showDefaultSessionSheet = false },
            labelRes = DefaultSessionMode::labelRes,
            descRes = DefaultSessionMode::descRes
        )
    }

    if (showSidebarSessionGroupSheet) {
        SidebarSessionGroupSheet(
            selected = sidebarSessionGroupExpansion,
            onToggle = onToggleSidebarSessionGroup,
            onDismiss = { showSidebarSessionGroupSheet = false }
        )
    }

    if (showRunMessageDeliverySheet) {
        ChoiceSheet(
            title = stringResource(R.string.settings_run_message_delivery),
            options = RunMessageDeliveryMode.entries,
            selected = runMessageDeliveryMode,
            onSelect = {
                onSelectRunMessageDeliveryMode(it)
                showRunMessageDeliverySheet = false
            },
            onDismiss = { showRunMessageDeliverySheet = false },
            labelRes = {
                when (it) {
                    RunMessageDeliveryMode.QUEUE -> R.string.settings_run_message_delivery_queue
                    RunMessageDeliveryMode.INTERJECT -> R.string.settings_run_message_delivery_interject
                }
            },
            descRes = {
                when (it) {
                    RunMessageDeliveryMode.QUEUE -> R.string.settings_run_message_delivery_queue_desc
                    RunMessageDeliveryMode.INTERJECT -> R.string.settings_run_message_delivery_interject_desc
                }
            }
        )
    }

    if (editingFloatingSize) {
        NumberInputDialog(
            title = stringResource(R.string.settings_floating_window_size),
            initialValue = floatingWindowSettings.sizeDp,
            hint = stringResource(R.string.settings_floating_window_size_hint),
            minValue = com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MIN_SIZE_DP,
            maxValue = com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MAX_SIZE_DP,
            onConfirm = {
                onSetFloatingWindowSizeDp(it)
                editingFloatingSize = false
            },
            onDismiss = { editingFloatingSize = false }
        )
    }

    if (editingFloatingOpacity) {
        NumberInputDialog(
            title = stringResource(R.string.settings_floating_window_opacity),
            initialValue = floatingWindowSettings.opacityPercent,
            hint = stringResource(R.string.settings_floating_window_opacity_hint),
            minValue = com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MIN_OPACITY_PERCENT,
            maxValue = com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MAX_OPACITY_PERCENT,
            onConfirm = {
                onSetFloatingWindowOpacityPercent(it)
                editingFloatingOpacity = false
            },
            onDismiss = { editingFloatingOpacity = false }
        )
    }

    if (editingFirstByteTimeout) {
        NumberInputDialog(
            title = stringResource(R.string.settings_first_byte_timeout),
            initialValue = firstByteTimeoutSec,
            hint = stringResource(R.string.settings_timeout_input_hint),
            onConfirm = {
                onSetFirstByteTimeoutSec(it)
                editingFirstByteTimeout = false
            },
            onDismiss = { editingFirstByteTimeout = false }
        )
    }

    if (editingStreamIdleTimeout) {
        NumberInputDialog(
            title = stringResource(R.string.settings_stream_idle_timeout),
            initialValue = streamIdleTimeoutSec,
            hint = stringResource(R.string.settings_timeout_input_hint),
            onConfirm = {
                onSetStreamIdleTimeoutSec(it)
                editingStreamIdleTimeout = false
            },
            onDismiss = { editingStreamIdleTimeout = false }
        )
    }

    if (editingMaxNetworkRetries) {
        NumberInputDialog(
            title = stringResource(R.string.settings_max_network_retries),
            initialValue = maxNetworkRetries,
            hint = stringResource(R.string.settings_retries_input_hint),
            onConfirm = {
                onSetMaxNetworkRetries(it)
                editingMaxNetworkRetries = false
            },
            onDismiss = { editingMaxNetworkRetries = false }
        )
    }

    if (editingRetryBaseDelay) {
        NumberInputDialog(
            title = stringResource(R.string.settings_retry_base_delay),
            initialValue = retryBaseDelaySec,
            hint = stringResource(R.string.settings_retry_delay_input_hint),
            maxValue = MAX_RETRY_DELAY_SEC,
            onConfirm = {
                onSetRetryBaseDelaySec(it)
                editingRetryBaseDelay = false
            },
            onDismiss = { editingRetryBaseDelay = false }
        )
    }

    if (editingRetryMaxDelay) {
        NumberInputDialog(
            title = stringResource(R.string.settings_retry_max_delay),
            initialValue = retryMaxDelaySec,
            hint = stringResource(R.string.settings_retry_delay_input_hint),
            maxValue = MAX_RETRY_DELAY_SEC,
            onConfirm = {
                onSetRetryMaxDelaySec(it)
                editingRetryMaxDelay = false
            },
            onDismiss = { editingRetryMaxDelay = false }
        )
    }

    if (editingSftpChannelLimit) {
        NumberInputDialog(
            title = stringResource(R.string.settings_sftp_channel_limit),
            initialValue = sftpChannelLimit,
            hint = stringResource(R.string.settings_sftp_channel_limit_input_hint),
            minValue = MIN_SFTP_CHANNEL_LIMIT,
            maxValue = MAX_SFTP_CHANNEL_LIMIT,
            onConfirm = {
                onSetSftpChannelLimit(it)
                editingSftpChannelLimit = false
            },
            onDismiss = { editingSftpChannelLimit = false }
        )
    }

    if (editingCompactionThreshold) {
        NumberInputDialog(
            title = stringResource(R.string.settings_compaction_threshold),
            initialValue = compactionThresholdPercent,
            hint = stringResource(R.string.settings_compaction_threshold_input_hint),
            minValue = 1,
            maxValue = 100,
            onConfirm = {
                onSetCompactionThresholdPercent(it)
                editingCompactionThreshold = false
            },
            onDismiss = { editingCompactionThreshold = false }
        )
    }

    if (editingSendFileMaxSize) {
        NumberInputDialog(
            title = stringResource(R.string.settings_sendfile_max_size),
            initialValue = sendFileMaxSizeMb,
            hint = stringResource(R.string.settings_sendfile_max_size_input_hint),
            minValue = 1,
            onConfirm = {
                onSetSendFileMaxSizeMb(it)
                editingSendFileMaxSize = false
            },
            onDismiss = { editingSendFileMaxSize = false }
        )
    }

    if (editingGoalMaxTurns) {
        NumberInputDialog(
            title = stringResource(R.string.settings_goal_max_turns),
            initialValue = goalMaxTurns,
            hint = stringResource(R.string.settings_goal_max_turns_input_hint),
            minValue = 1,
            onConfirm = {
                onSetGoalMaxTurns(it)
                editingGoalMaxTurns = false
            },
            onDismiss = { editingGoalMaxTurns = false }
        )
    }

    if (editingGoalMaxTokens) {
        NumberInputDialog(
            title = stringResource(R.string.settings_goal_max_tokens),
            initialValue = goalMaxTokens,
            hint = stringResource(R.string.settings_goal_max_tokens_input_hint),
            minValue = 1000,
            onConfirm = {
                onSetGoalMaxTokens(it)
                editingGoalMaxTokens = false
            },
            onDismiss = { editingGoalMaxTokens = false }
        )
    }

    if (editingMaxIterationsPerRun) {
        NumberInputDialog(
            title = stringResource(R.string.settings_max_iterations_per_run),
            initialValue = maxIterationsPerRun,
            hint = stringResource(R.string.settings_max_iterations_per_run_input_hint),
            minValue = com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings.MIN_MAX_ITERATIONS_PER_RUN,
            maxValue = com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings.ABSOLUTE_MAX_ITERATIONS_PER_RUN,
            onConfirm = {
                onSetMaxIterationsPerRun(it)
                editingMaxIterationsPerRun = false
            },
            onDismiss = { editingMaxIterationsPerRun = false }
        )
    }

    if (editingReasoningMaxDuration) {
        NumberInputDialog(
            title = stringResource(R.string.settings_reasoning_max_duration),
            initialValue = reasoningMaxDurationSec,
            hint = stringResource(R.string.settings_reasoning_max_duration_input_hint),
            minValue = 0,
            maxValue = ReasoningLoopDefaults.ABSOLUTE_MAX_DURATION_SEC,
            onConfirm = {
                onSetReasoningMaxDurationSec(it)
                editingReasoningMaxDuration = false
            },
            onDismiss = { editingReasoningMaxDuration = false }
        )
    }

    if (editingReasoningMaxTokens) {
        NumberInputDialog(
            title = stringResource(R.string.settings_reasoning_max_tokens),
            initialValue = reasoningMaxTokens,
            hint = stringResource(R.string.settings_reasoning_max_tokens_input_hint),
            minValue = 0,
            maxValue = ReasoningLoopDefaults.ABSOLUTE_MAX_REASONING_TOKENS,
            onConfirm = {
                onSetReasoningMaxTokens(it)
                editingReasoningMaxTokens = false
            },
            onDismiss = { editingReasoningMaxTokens = false }
        )
    }

    if (editingToolLoopRepeatLimit) {
        NumberInputDialog(
            title = stringResource(R.string.settings_tool_loop_repeat_limit),
            initialValue = toolLoopRepeatLimit,
            hint = stringResource(R.string.settings_tool_loop_repeat_limit_input_hint),
            minValue = ReasoningLoopDefaults.MIN_TOOL_LOOP_REPEAT_LIMIT,
            maxValue = ReasoningLoopDefaults.MAX_TOOL_LOOP_REPEAT_LIMIT,
            onConfirm = {
                onSetToolLoopRepeatLimit(it)
                editingToolLoopRepeatLimit = false
            },
            onDismiss = { editingToolLoopRepeatLimit = false }
        )
    }
}

@Composable
private fun sidebarSessionGroupSummary(selected: Set<SidebarSessionGroupPreference>): String {
    val labels = mutableListOf<String>()
    for (group in SidebarSessionGroupPreference.entries) {
        if (group in selected) labels.add(stringResource(group.labelRes()))
    }
    return if (labels.isEmpty()) {
        stringResource(R.string.settings_sidebar_session_groups_all_collapsed)
    } else {
        labels.joinToString(stringResource(R.string.common_list_separator))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SidebarSessionGroupSheet(
    selected: Set<SidebarSessionGroupPreference>,
    onToggle: (SidebarSessionGroupPreference, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.settings_sidebar_session_groups),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.sm)
            )
            Text(
                text = stringResource(R.string.settings_sidebar_session_groups_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.sm)
            )
            SidebarSessionGroupPreference.entries.forEach { group ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(group.labelRes()),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    AppSwitch(
                        checked = group in selected,
                        onCheckedChange = { expanded -> onToggle(group, expanded) }
                    )
                }
            }
        }
    }
}

private fun SidebarSessionGroupPreference.labelRes(): Int = when (this) {
    SidebarSessionGroupPreference.PINNED -> R.string.session_group_pinned
    SidebarSessionGroupPreference.TODAY -> R.string.session_group_today
    SidebarSessionGroupPreference.YESTERDAY -> R.string.session_group_yesterday
    SidebarSessionGroupPreference.LAST_7_DAYS -> R.string.session_group_last_7_days
    SidebarSessionGroupPreference.LAST_30_DAYS -> R.string.session_group_last_30_days
    SidebarSessionGroupPreference.OLDER -> R.string.settings_sidebar_session_group_older
}

/** 超时值的行尾展示：0（或负数）视为不限制。 */
@Composable
private fun timeoutLabel(sec: Int): String =
    if (sec <= 0) stringResource(R.string.settings_timeout_unlimited)
    else stringResource(R.string.settings_timeout_seconds, sec)

/** 重试延迟的行尾展示：0（或负数）视为不等待。 */
@Composable
private fun delayLabel(sec: Int): String =
    if (sec <= 0) stringResource(R.string.settings_retry_delay_none)
    else stringResource(R.string.settings_timeout_seconds, sec)

/**
 * 数值输入弹窗：只接受非负整数，留空或填 0 按 0 处理（由调用方决定 0 的语义）。
 */
@Composable
internal fun NumberInputDialog(
    title: String,
    initialValue: Int,
    hint: String,
    minValue: Int = 0,
    maxValue: Int = Int.MAX_VALUE,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf(if (initialValue > 0) initialValue.toString() else "") }
    val parsed = text.trim().toIntOrNull()
    // 留空按 [minValue] 的语义处理：允许 0 的场景（超时/重试）视为不限制，否则视为未填。
    val isValid = if (text.isBlank()) minValue <= 0 else parsed != null && parsed in minValue..maxValue

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title) },
        text = {
            AppTextField(
                value = text,
                onValueChange = { input -> text = input.filter { it.isDigit() } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = !isValid,
                supportingText = { Text(hint) }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(parsed ?: 0) },
                enabled = isValid
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ChoiceSheet(
    title: String,
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    labelRes: (T) -> Int,
    descRes: (T) -> Int
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )

            options.forEach { option ->
                val isSelected = option == selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(option) }
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(labelRes(option)),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(descRes(option)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isSelected) {
                        Icon(
                            imageVector = FeatherIcons.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun StartupSessionMode.labelRes(): Int = when (this) {
    StartupSessionMode.NEW_SESSION -> R.string.settings_startup_session_new
    StartupSessionMode.RECENT_SESSION -> R.string.settings_startup_session_recent
}

private fun StartupSessionMode.descRes(): Int = when (this) {
    StartupSessionMode.NEW_SESSION -> R.string.settings_startup_session_new_desc
    StartupSessionMode.RECENT_SESSION -> R.string.settings_startup_session_recent_desc
}

private fun DefaultSessionMode.labelRes(): Int = when (this) {
    DefaultSessionMode.REMEMBER_LAST -> R.string.settings_default_session_mode_remember
    DefaultSessionMode.BUILD -> R.string.settings_default_session_mode_build
    DefaultSessionMode.PLAN -> R.string.settings_default_session_mode_plan
    DefaultSessionMode.AUTO -> R.string.settings_default_session_mode_auto
}

private fun DefaultSessionMode.descRes(): Int = when (this) {
    DefaultSessionMode.REMEMBER_LAST -> R.string.settings_default_session_mode_remember_desc
    DefaultSessionMode.BUILD -> R.string.settings_default_session_mode_build_desc
    DefaultSessionMode.PLAN -> R.string.settings_default_session_mode_plan_desc
    DefaultSessionMode.AUTO -> R.string.settings_default_session_mode_auto_desc
}
private fun LoopDetectionMode.labelRes(): Int = when (this) {
    LoopDetectionMode.LOCAL_ONLY -> R.string.settings_loop_mode_local_only
    LoopDetectionMode.LOCAL_WITH_JUDGE -> R.string.settings_loop_mode_local_with_judge
    LoopDetectionMode.JUDGE_ONLY -> R.string.settings_loop_mode_judge_only
}

private fun LoopDetectionMode.descRes(): Int = when (this) {
    LoopDetectionMode.LOCAL_ONLY -> R.string.settings_loop_mode_local_only_desc
    LoopDetectionMode.LOCAL_WITH_JUDGE -> R.string.settings_loop_mode_local_with_judge_desc
    LoopDetectionMode.JUDGE_ONLY -> R.string.settings_loop_mode_judge_only_desc
}

/** 判定日志：从 FileLogger 日志文件里筛 LoopJudge 标签行（疑似/请求/回复/结论/动作），最近在前。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoopJudgeLogSheet(onDismiss: () -> Unit) {
    val lines = remember {
        FileLogger.flushSync()
        runCatching {
            FileLogger.listLogFiles().takeLast(3).flatMap { file ->
                file.readLines().filter { it.contains("LoopJudge") }
            }.takeLast(200).reversed()
        }.getOrDefault(emptyList())
    }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.settings_loop_judge_log),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            if (lines.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_loop_judge_log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.semanticColors.subtleText
                )
            } else {
                lines.forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            }
        }
    }
}
