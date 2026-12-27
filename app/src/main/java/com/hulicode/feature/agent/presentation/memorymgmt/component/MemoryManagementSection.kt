package com.hulicode.feature.agent.presentation.memorymgmt.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.ModelSearchField
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.SwipeToDeleteRow
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryManagementLogic
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryManagementViewModel
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryTarget
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Database
import compose.icons.feathericons.Plus

private data class EditorRequest(val target: MemoryTarget, val initial: Memory?)
private data class DeleteRequest(val target: MemoryTarget, val memory: Memory)

/**
 * 设置页「记忆管理」：全局记忆一组，会话记忆按会话展开（即该会话工作区的项目级记忆）。
 * 查看 / 新增 / 编辑走 [MemoryEditorSheet]，左滑或编辑器内删除均先确认。
 */
@Composable
internal fun MemoryManagementSection(viewModel: MemoryManagementViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var expandedSessionIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editor by remember { mutableStateOf<EditorRequest?>(null) }
    var pendingDelete by remember { mutableStateOf<DeleteRequest?>(null) }

    LaunchedEffect(Unit) { viewModel.refresh() }

    val searching = query.isNotBlank()
    val globalTarget = MemoryTarget(MemoryScope.GLOBAL)
    val filteredGlobal = MemoryManagementLogic.filter(state.globalMemories, query)
    val visibleSessions = state.sessions.filter { session ->
        !searching ||
            MemoryManagementLogic.sessionMatches(session, query) ||
            MemoryManagementLogic.filter(
                state.projectMemoriesByWorkspace[session.workspacePath].orEmpty(), query
            ).isNotEmpty()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        ModelSearchField(
            query = query,
            onQueryChange = { query = it },
            placeholder = stringResource(R.string.memory_mgmt_search_hint),
            modifier = Modifier.padding(top = Spacing.sm)
        )

        if (state.loading) {
            CircularProgressIndicator(modifier = Modifier.padding(Spacing.lg))
            return@Column
        }

        // ── 全局记忆 ──
        SettingsGroupHeader(text = stringResource(R.string.memory_mgmt_global_title))
        Text(
            text = stringResource(R.string.memory_mgmt_global_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.md)
        )
        SettingsGroup {
            if (filteredGlobal.isEmpty()) {
                EmptyRow(
                    text = stringResource(
                        if (searching) R.string.memory_mgmt_empty_search else R.string.memory_mgmt_empty_global
                    )
                )
            } else {
                filteredGlobal.forEachIndexed { index, memory ->
                    if (index > 0) SettingsDivider()
                    MemoryRow(
                        memory = memory,
                        onClick = { editor = EditorRequest(globalTarget, memory) },
                        onDelete = { pendingDelete = DeleteRequest(globalTarget, memory) }
                    )
                }
            }
            if (!searching) {
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Plus,
                    title = stringResource(R.string.memory_mgmt_add_global),
                    onClick = { editor = EditorRequest(globalTarget, null) }
                )
            }
        }

        // ── 会话记忆 ──
        SettingsGroupHeader(text = stringResource(R.string.memory_mgmt_sessions_title))
        Text(
            text = stringResource(R.string.memory_mgmt_sessions_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.md)
        )
        if (visibleSessions.isEmpty()) {
            SettingsGroup {
                EmptyRow(
                    text = stringResource(
                        if (searching) R.string.memory_mgmt_empty_search else R.string.memory_mgmt_no_sessions
                    )
                )
            }
        } else {
            SettingsGroup {
                visibleSessions.forEachIndexed { index, session ->
                    if (index > 0) SettingsDivider()
                    val memories = state.projectMemoriesByWorkspace[session.workspacePath].orEmpty()
                    val filtered = if (MemoryManagementLogic.sessionMatches(session, query)) {
                        memories
                    } else {
                        MemoryManagementLogic.filter(memories, query)
                    }
                    val expanded = searching || session.id in expandedSessionIds
                    SessionRow(
                        session = session,
                        memoryCount = memories.size,
                        expanded = expanded,
                        onClick = {
                            expandedSessionIds = if (session.id in expandedSessionIds) {
                                expandedSessionIds - session.id
                            } else {
                                expandedSessionIds + session.id
                            }
                        }
                    )
                    if (expanded) {
                        val target = MemoryTarget(
                            scope = MemoryScope.PROJECT,
                            projectRoot = session.workspacePath,
                            sessionTitle = session.title
                        )
                        if (filtered.isEmpty()) {
                            SettingsDivider()
                            EmptyRow(
                                text = stringResource(
                                    when {
                                        session.workspacePath.isBlank() -> R.string.memory_mgmt_no_workspace
                                        searching -> R.string.memory_mgmt_empty_search
                                        else -> R.string.memory_mgmt_empty_session
                                    }
                                )
                            )
                        } else {
                            filtered.forEach { memory ->
                                SettingsDivider()
                                MemoryRow(
                                    memory = memory,
                                    onClick = { editor = EditorRequest(target, memory) },
                                    onDelete = { pendingDelete = DeleteRequest(target, memory) }
                                )
                            }
                        }
                        if (!searching && session.workspacePath.isNotBlank()) {
                            SettingsDivider()
                            SettingsRow(
                                icon = FeatherIcons.Plus,
                                title = stringResource(R.string.memory_mgmt_add_session),
                                onClick = { editor = EditorRequest(target, null) }
                            )
                        }
                    }
                }
            }
        }
    }

    editor?.let { request ->
        MemoryEditorSheet(
            target = request.target,
            initial = request.initial,
            existingNames = state.memoriesFor(request.target).map { it.name },
            onDismiss = { editor = null },
            onSave = { draft, onResult -> viewModel.save(request.target, draft, onResult) },
            onDelete = request.initial?.let { memory ->
                {
                    editor = null
                    pendingDelete = DeleteRequest(request.target, memory)
                }
            }
        )
    }

    pendingDelete?.let { request ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.memory_mgmt_delete_title)) },
            text = { Text(stringResource(R.string.memory_mgmt_delete_message, request.memory.name)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    viewModel.delete(request.target, request.memory)
                }) {
                    Text(
                        text = stringResource(R.string.common_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    state.errorRes?.let { errorRes ->
        AlertDialog(
            onDismissRequest = { viewModel.clearError() },
            text = { Text(stringResource(errorRes)) },
            confirmButton = {
                TextButton(onClick = { viewModel.clearError() }) {
                    Text(stringResource(R.string.common_confirm))
                }
            }
        )
    }
}

@Composable
private fun MemoryRow(memory: Memory, onClick: () -> Unit, onDelete: () -> Unit) {
    SwipeToDeleteRow(onDelete = onDelete) {
        SettingsRow(
            icon = FeatherIcons.Database,
            title = memory.name,
            subtitle = memory.description.takeIf { it.isNotBlank() },
            onClick = onClick
        )
    }
}

@Composable
private fun SessionRow(
    session: ChatSession,
    memoryCount: Int,
    expanded: Boolean,
    onClick: () -> Unit
) {
    SettingsRow(
        title = session.title.ifBlank { stringResource(R.string.storage_untitled_session) },
        subtitle = session.workspacePath.takeIf { it.isNotBlank() },
        onClick = onClick,
        trailing = {
            Text(
                text = stringResource(R.string.memory_mgmt_count, memoryCount),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.semanticColors.subtleText
            )
            Icon(
                imageVector = if (expanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    )
}

@Composable
private fun EmptyRow(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)
    )
}
