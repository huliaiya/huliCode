package com.hulicode.feature.groupchat.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupReplyMode
import com.hulicode.feature.settings.plugin.GroupChatSettingsContribution
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Minus
import compose.icons.feathericons.Plus
import javax.inject.Inject

class GroupChatSettingsContributionImpl @Inject constructor() : GroupChatSettingsContribution {
    @Composable
    override fun Section() {
        GroupChatSettingsSection()
    }
}

/** 设置 → AI 群聊：群聊默认模型（全员共用）、回复模式、轮次，以及每个智能体的模型/个性化。 */
@Composable
internal fun GroupChatSettingsSection(
    viewModel: GroupChatViewModel = hiltViewModel()
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val skills by viewModel.skills.collectAsStateWithLifecycle()
    val settings = snapshot.settings.normalized()
    var showDefaultModelSheet by remember { mutableStateOf(false) }
    var agentToEdit by remember { mutableStateOf<GroupAgentProfile?>(null) }
    var showAgentEditor by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refreshProviders()
        viewModel.refreshSkills()
    }

    val defaultModelLabel = if (settings.defaultProviderId.isNullOrBlank() || settings.defaultModel.isNullOrBlank()) {
        stringResource(R.string.group_chat_settings_default_model_inherit)
    } else {
        val providerName = providers.firstOrNull { it.id == settings.defaultProviderId }?.name
            ?: settings.defaultProviderId
        "$providerName / ${settings.defaultModel}"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.group_chat_settings_global))
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.group_chat_settings_default_model),
                subtitle = defaultModelLabel,
                onClick = { showDefaultModelSheet = true },
                trailing = {
                    Icon(
                        imageVector = FeatherIcons.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            )
            SettingsDivider()
            Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
                Text(
                    text = stringResource(R.string.group_chat_settings_reply_mode),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.padding(top = Spacing.xs))
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    ReplyModeChip(
                        label = stringResource(R.string.group_chat_reply_mode_commander),
                        selected = settings.replyMode == GroupReplyMode.COMMANDER,
                        onClick = { viewModel.updateSettings { it.copy(replyMode = GroupReplyMode.COMMANDER) } }
                    )
                    ReplyModeChip(
                        label = stringResource(R.string.group_chat_reply_mode_free),
                        selected = settings.replyMode == GroupReplyMode.FREE,
                        onClick = { viewModel.updateSettings { it.copy(replyMode = GroupReplyMode.FREE) } }
                    )
                    ReplyModeChip(
                        label = stringResource(R.string.group_chat_reply_mode_mention),
                        selected = settings.replyMode == GroupReplyMode.MENTION_ONLY,
                        onClick = { viewModel.updateSettings { it.copy(replyMode = GroupReplyMode.MENTION_ONLY) } }
                    )
                }
                Text(
                    text = stringResource(R.string.group_chat_settings_reply_mode_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.xs)
                )
            }
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.group_chat_settings_max_rounds),
                subtitle = stringResource(R.string.group_chat_settings_max_rounds_desc),
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { viewModel.updateSettings { it.copy(maxRounds = it.maxRounds - 1) } },
                            enabled = settings.maxRounds > 1
                        ) {
                            Icon(FeatherIcons.Minus, contentDescription = stringResource(R.string.group_chat_settings_max_rounds), modifier = Modifier.size(18.dp))
                        }
                        Text(
                            text = settings.maxRounds.toString(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        IconButton(
                            onClick = { viewModel.updateSettings { it.copy(maxRounds = it.maxRounds + 1) } },
                            enabled = settings.maxRounds < 20
                        ) {
                            Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.group_chat_settings_max_rounds), modifier = Modifier.size(18.dp))
                        }
                    }
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.group_chat_settings_max_concurrent),
                subtitle = stringResource(R.string.group_chat_settings_max_concurrent_desc),
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { viewModel.updateSettings { it.copy(maxConcurrent = it.maxConcurrent - 1) } },
                            enabled = settings.maxConcurrent > 1
                        ) {
                            Icon(FeatherIcons.Minus, contentDescription = stringResource(R.string.group_chat_settings_max_concurrent), modifier = Modifier.size(18.dp))
                        }
                        Text(
                            text = settings.maxConcurrent.toString(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        IconButton(
                            onClick = { viewModel.updateSettings { it.copy(maxConcurrent = it.maxConcurrent + 1) } },
                            enabled = settings.maxConcurrent < 8
                        ) {
                            Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.group_chat_settings_max_concurrent), modifier = Modifier.size(18.dp))
                        }
                    }
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.group_chat_settings_show_avatar),
                subtitle = stringResource(R.string.group_chat_settings_show_avatar_desc),
                trailing = {
                    AppSwitch(
                        checked = settings.showAvatarNickname,
                        onCheckedChange = { checked -> viewModel.updateSettings { it.copy(showAvatarNickname = checked) } }
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.group_chat_settings_agents))
        Text(
            text = stringResource(R.string.group_chat_settings_agents_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SettingsGroup {
            snapshot.agents.forEachIndexed { index, agent ->
                if (index > 0) SettingsDivider()
                val modelLabel = if (!agent.providerId.isNullOrBlank() && !agent.model.isNullOrBlank()) {
                    val providerName = providers.firstOrNull { it.id == agent.providerId }?.name ?: agent.providerId
                    "$providerName / ${agent.model}"
                } else {
                    stringResource(R.string.group_chat_agent_model_inherit)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { agentToEdit = agent; showAgentEditor = true }
                        .padding(horizontal = Spacing.lg, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GroupAvatar(agent.avatar, agent.colorArgb, size = 36.dp, imagePath = agent.avatarImagePath)
                    Spacer(Modifier.width(Spacing.sm))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = agent.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = modelLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = {
                        agentToEdit = agent
                        showAgentEditor = true
                    }) {
                        Icon(
                            imageVector = FeatherIcons.ChevronRight,
                            contentDescription = stringResource(R.string.group_chat_edit_agent),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    AppSwitch(
                        checked = agent.enabled,
                        onCheckedChange = { enabled ->
                            viewModel.saveAgent(agent.copy(enabled = enabled))
                        }
                    )
                }
            }
        }
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.group_chat_new_agent),
                onClick = {
                    agentToEdit = null
                    showAgentEditor = true
                },
                trailing = {
                    Icon(
                        imageVector = FeatherIcons.Plus,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            )
        }
    }

    if (showDefaultModelSheet) {
        GroupAgentModelSheet(
            providers = providers,
            currentProviderId = settings.defaultProviderId.orEmpty(),
            currentModel = settings.defaultModel.orEmpty(),
            onSelect = { providerId, model ->
                viewModel.updateSettings { it.copy(defaultProviderId = providerId, defaultModel = model) }
                showDefaultModelSheet = false
            },
            onClear = {
                viewModel.updateSettings { it.copy(defaultProviderId = null, defaultModel = null) }
                showDefaultModelSheet = false
            },
            onDismiss = { showDefaultModelSheet = false }
        )
    }

    if (showAgentEditor) {
        AgentEditorSheet(
            initial = agentToEdit,
            skills = skills,
            providers = providers,
            onDismiss = {
                showAgentEditor = false
                agentToEdit = null
            },
            onSave = { profile ->
                viewModel.saveAgent(profile) {
                    showAgentEditor = false
                    agentToEdit = null
                }
            },
            onDelete = if (agentToEdit != null && agentToEdit?.builtin == false) {
                { profile ->
                    viewModel.deleteAgent(profile.id)
                    showAgentEditor = false
                    agentToEdit = null
                }
            } else null
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReplyModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    )
}
