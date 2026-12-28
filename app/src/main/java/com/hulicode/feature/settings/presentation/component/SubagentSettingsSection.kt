package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.annotation.StringRes
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.subagent.SubagentModelTier
import com.hulicode.feature.agent.domain.subagent.SubagentTierSelection
import com.hulicode.feature.settings.data.repository.MAX_SUBAGENT_MAX_RUNNING
import com.hulicode.feature.settings.data.repository.MIN_SUBAGENT_MAX_RUNNING
import compose.icons.FeatherIcons
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Zap

/**
 * 子代理设置：统一管理子代理模型档位（轻量 / 均衡 / 强力）与每会话并发上限。
 * 档位到具体 provider/model 的映射由用户定义，主代理派发时按任务难度选择。
 */
@Composable
internal fun SubagentSettingsSection(
    providers: List<AIProviderConfig>,
    modelMetadata: Map<String, ModelMetadata>,
    tierSelections: Map<SubagentModelTier, SubagentTierSelection>,
    maxRunning: Int,
    onLoadMetadata: () -> Unit,
    onSelectTierModel: (SubagentModelTier, String, String) -> Unit,
    onClearTierModel: (SubagentModelTier) -> Unit,
    onSetMaxRunning: (Int) -> Unit
) {
    var tierSheet by remember { mutableStateOf<SubagentModelTier?>(null) }
    var editingMaxRunning by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { onLoadMetadata() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_subagent_tiers_header))
        Text(
            text = stringResource(R.string.settings_subagent_tiers_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.xs)
        )
        SettingsGroup {
            SubagentModelTier.entries.forEachIndexed { index, tier ->
                if (index > 0) {
                    androidx.compose.material3.HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
                val selection = tierSelections[tier] ?: SubagentTierSelection()
                SettingsRow(
                    icon = tierIcon(tier),
                    title = stringResource(tierTitleRes(tier)),
                    onClick = { tierSheet = tier },
                    trailing = {
                        Text(
                            text = if (selection.isConfigured) {
                                selection.model
                            } else {
                                stringResource(R.string.settings_subagent_tier_unconfigured)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(2f)
                        )
                    }
                )
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_subagent_runtime_header))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Sliders,
                title = stringResource(R.string.settings_subagent_max_running),
                subtitle = stringResource(R.string.settings_subagent_max_running_desc),
                onClick = { editingMaxRunning = true },
                trailing = {
                    Text(
                        text = stringResource(R.string.settings_subagent_max_running_value, maxRunning),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
        }
        Text(
            text = stringResource(R.string.settings_subagent_settings_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.xs)
        )
    }

    tierSheet?.let { tier ->
        val selection = tierSelections[tier] ?: SubagentTierSelection()
        ModelSelectionSheet(
            title = stringResource(tierTitleRes(tier)),
            noModelsText = stringResource(R.string.subagent_no_models),
            providers = providers,
            currentProviderId = selection.providerId,
            currentModel = selection.model,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectTierModel(tier, pid, model)
                tierSheet = null
            },
            onClear = {
                onClearTierModel(tier)
                tierSheet = null
            },
            onDismiss = { tierSheet = null }
        )
    }

    if (editingMaxRunning) {
        NumberInputDialog(
            title = stringResource(R.string.settings_subagent_max_running),
            initialValue = maxRunning,
            hint = stringResource(R.string.settings_subagent_max_running_input_hint),
            minValue = MIN_SUBAGENT_MAX_RUNNING,
            maxValue = MAX_SUBAGENT_MAX_RUNNING,
            onConfirm = {
                onSetMaxRunning(it)
                editingMaxRunning = false
            },
            onDismiss = { editingMaxRunning = false }
        )
    }
}

@StringRes
private fun tierTitleRes(tier: SubagentModelTier): Int = when (tier) {
    SubagentModelTier.LIGHT -> R.string.settings_subagent_tier_light
    SubagentModelTier.STANDARD -> R.string.settings_subagent_tier_standard
    SubagentModelTier.STRONG -> R.string.settings_subagent_tier_strong
}

private fun tierIcon(tier: SubagentModelTier): ImageVector = when (tier) {
    SubagentModelTier.LIGHT -> FeatherIcons.Zap
    SubagentModelTier.STANDARD -> FeatherIcons.Sliders
    SubagentModelTier.STRONG -> FeatherIcons.Cpu
}
