package com.hulicode.feature.agent.presentation.memorymgmt.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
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
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.ModelSearchField
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.SwipeToDeleteRow
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryIssue
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.memory.MemoryStoreIssue
import com.hulicode.feature.agent.domain.memory.OrphanMemoryStore
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryManagementLogic
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryManagementViewModel
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryTarget
import com.hulicode.feature.agent.presentation.memorymgmt.SessionMemoryInfo
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Database
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2

private data class EditorRequest(val target: MemoryTarget, val initial: Memory?)
private data class DeleteRequest(val target: MemoryTarget, val memory: Memory)

/**
 * 设置页「记忆管理」：全局记忆一组，会话记忆按会话展开（行内标注后端与
 * 有效记忆库路径/工作树），孤儿私有库一组可见可清理。
 * 查看 / 新增 / 编辑走 [MemoryEditorSheet]，左滑或编辑器内删除均先确认；
 * 库目录有问题（链接/已删）时只提示不提供新增，绝不复活已删目录。
 */
@Composable
internal fun MemoryManagementSection(viewModel: MemoryManagementViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var expandedSessionIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var expandedOrphanDirs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editor by remember { mutableStateOf<EditorRequest?>(null) }
    var pendingDelete by remember { mutableStateOf<DeleteRequest?>(null) }
    var pendingOrphanDelete by remember { mutableStateOf<OrphanMemoryStore?>(null) }

    LaunchedEffect(Unit) { viewModel.refresh() }

    val searching = query.isNotBlank()
    val globalTarget = MemoryTarget(MemoryScope.GLOBAL)
    val filteredGlobal = MemoryManagementLogic.filter(state.globalMemories, query)
    val visibleSessions = state.sessions.filter { session ->
        val info = state.infoFor(session)
        !searching ||
            MemoryManagementLogic.sessionMatches(
                session, query,
                backendName = info?.backendName.orEmpty(),
                effectiveRoot = info?.effectiveRoot.orEmpty()
            ) ||
            MemoryManagementLogic.filter(state.memoriesFor(session), query).isNotEmpty()
    }
    val visibleOrphans = state.orphanStores.filter {
        MemoryManagementLogic.orphanMatches(it, query)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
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
            if (state.globalStoreIssue != null) {
                EmptyRow(text = storeIssueText(state.globalStoreIssue))
            } else if (filteredGlobal.isEmpty()) {
                EmptyRow(
                    text = stringResource(
                        if (searching) {
                            R.string.memory_mgmt_empty_search
                        } else {
                            R.string.memory_mgmt_empty_global
                        }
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
            if (!searching && state.globalStoreIssue == null) {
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
                        if (searching) {
                            R.string.memory_mgmt_empty_search
                        } else {
                            R.string.memory_mgmt_no_sessions
                        }
                    )
                )
            }
        } else {
            SettingsGroup {
                visibleSessions.forEachIndexed { index, session ->
                    if (index > 0) SettingsDivider()
                    val info = state.infoFor(session)
                    val memories = state.memoriesFor(session)
                    val filtered = if (
                        MemoryManagementLogic.sessionMatches(
                            session, query,
                            backendName = info?.backendName.orEmpty(),
                            effectiveRoot = info?.effectiveRoot.orEmpty()
                        )
                    ) {
                        memories
                    } else {
                        MemoryManagementLogic.filter(memories, query)
                    }
                    val expanded = searching || session.id in expandedSessionIds
                    SessionRow(
                        session = session,
                        info = info,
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
                        val target = state.targetFor(session)
                        when {
                            session.workspacePath.isBlank() -> {
                                SettingsDivider()
                                EmptyRow(
                                    text = stringResource(R.string.memory_mgmt_no_workspace)
                                )
                            }
                            target == null -> {
                                SettingsDivider()
                                EmptyRow(
                                    text = stringResource(
                                        R.string.memory_mgmt_backend_unavailable
                                    )
                                )
                            }
                            info?.storeIssue != null -> {
                                SettingsDivider()
                                EmptyRow(text = storeIssueText(info.storeIssue))
                            }
                            filtered.isEmpty() -> {
                                SettingsDivider()
                                EmptyRow(
                                    text = stringResource(
                                        if (searching) {
                                            R.string.memory_mgmt_empty_search
                                        } else {
                                            R.string.memory_mgmt_empty_session
                                        }
                                    )
                                )
                            }
                            else -> {
                                filtered.forEach { memory ->
                                    SettingsDivider()
                                    MemoryRow(
                                        memory = memory,
                                        onClick = {
                                            editor = EditorRequest(target, memory)
                                        },
                                        onDelete = {
                                            pendingDelete = DeleteRequest(target, memory)
                                        }
                                    )
                                }
                            }
                        }
                        if (!searching && target != null && info?.storeIssue == null) {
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

        // ── 孤儿记忆库 ──
        if (visibleOrphans.isNotEmpty() || !searching) {
            SettingsGroupHeader(text = stringResource(R.string.memory_mgmt_orphan_title))
            Text(
                text = stringResource(R.string.memory_mgmt_orphan_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md)
            )
            SettingsGroup {
                if (visibleOrphans.isEmpty()) {
                    EmptyRow(text = stringResource(R.string.memory_mgmt_orphan_empty))
                } else {
                    visibleOrphans.forEachIndexed { index, store ->
                        if (index > 0) SettingsDivider()
                        val expanded = searching || store.dirName in expandedOrphanDirs
                        SettingsRow(
                            icon = FeatherIcons.Database,
                            title = store.dirName,
                            subtitle = if (store.isSymlink) {
                                stringResource(R.string.memory_mgmt_orphan_symlink)
                            } else {
                                null
                            },
                            onClick = {
                                expandedOrphanDirs =
                                    if (store.dirName in expandedOrphanDirs) {
                                        expandedOrphanDirs - store.dirName
                                    } else {
                                        expandedOrphanDirs + store.dirName
                                    }
                            },
                            trailing = {
                                Text(
                                    text = stringResource(
                                        R.string.memory_mgmt_count, store.memories.size
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.semanticColors.subtleText
                                )
                                Icon(
                                    imageVector = if (expanded) {
                                        FeatherIcons.ChevronDown
                                    } else {
                                        FeatherIcons.ChevronRight
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        )
                        if (expanded) {
                            MemoryManagementLogic.filter(store.memories, query)
                                .forEach { memory ->
                                    SettingsDivider()
                                    SettingsRow(
                                        icon = FeatherIcons.Database,
                                        title = memory.name,
                                        subtitle = memorySubtitle(memory)
                                    )
                                }
                            SettingsDivider()
                            SettingsRow(
                                icon = FeatherIcons.Trash2,
                                title = stringResource(
                                    R.string.memory_mgmt_orphan_delete_title
                                ),
                                onClick = { pendingOrphanDelete = store }
                            )
                        }
                    }
                }
            }
        }
    }

    editor?.let { request ->
        // 以最新状态解析初始记忆：清理重复/外部修改后编辑器看到新快照；
        // 条目已消失时保留打开时快照，保存会走冲突/不存在判定。
        val initial = request.initial?.let { snapshot ->
            state.memoriesFor(request.target)
                .firstOrNull { MemorySource.matchesName(it.name, snapshot.name) }
                ?: snapshot
        }
        MemoryEditorSheet(
            target = request.target,
            initial = initial,
            existingNames = state.memoriesFor(request.target).map { it.name },
            restoredDraft = viewModel.draftFor(request.target, initial?.name),
            onDismiss = { editor = null },
            onSave = { draft, onResult -> viewModel.save(request.target, draft, onResult) },
            onDraftChange = { draft -> viewModel.saveDraft(request.target, draft) },
            onDiscardDraft = { viewModel.clearDraft(request.target, initial?.name) },
            onDelete = initial?.let { memory ->
                {
                    editor = null
                    pendingDelete = DeleteRequest(request.target, memory)
                }
            },
            onDeleteDuplicates = initial
                ?.takeIf { it.duplicateFileNames.isNotEmpty() }
                ?.let { memory ->
                    { viewModel.deleteDuplicates(request.target, memory) }
                }
        )
    }

    pendingDelete?.let { request ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.memory_mgmt_delete_title)) },
            text = {
                Text(
                    if (request.memory.duplicateFileNames.isEmpty()) {
                        stringResource(
                            R.string.memory_mgmt_delete_message, request.memory.name
                        )
                    } else {
                        stringResource(
                            R.string.memory_mgmt_delete_message_duplicates,
                            request.memory.name,
                            request.memory.duplicateFileNames.size
                        )
                    }
                )
            },
            confirmButton = {
                AppTextButton(onClick = {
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
                AppTextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    pendingOrphanDelete?.let { store ->
        AppAlertDialog(
            onDismissRequest = { pendingOrphanDelete = null },
            title = { Text(stringResource(R.string.memory_mgmt_orphan_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.memory_mgmt_orphan_delete_message,
                        store.dirName,
                        store.memories.size
                    )
                )
            },
            confirmButton = {
                AppTextButton(onClick = {
                    pendingOrphanDelete = null
                    viewModel.deleteOrphanStore(store)
                }) {
                    Text(
                        text = stringResource(R.string.common_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                AppTextButton(onClick = { pendingOrphanDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    state.errorRes?.let { errorRes ->
        AppAlertDialog(
            onDismissRequest = { viewModel.clearError() },
            text = { Text(stringResource(errorRes)) },
            confirmButton = {
                AppTextButton(onClick = { viewModel.clearError() }) {
                    Text(stringResource(R.string.common_confirm))
                }
            }
        )
    }
}

@Composable
private fun storeIssueText(issue: MemoryStoreIssue?): String = stringResource(
    when (issue) {
        MemoryStoreIssue.ROOT_SYMLINK -> R.string.memory_mgmt_store_symlink
        MemoryStoreIssue.ROOT_NOT_DIRECTORY -> R.string.memory_mgmt_store_not_directory
        MemoryStoreIssue.BASE_MISSING, null -> R.string.memory_mgmt_store_base_missing
    }
)

@Composable
private fun memorySubtitle(memory: Memory): String? {
    val parts = mutableListOf<String>()
    if (memory.description.isNotBlank()) parts += memory.description
    memory.issue?.let { issue ->
        parts += stringResource(
            when (issue) {
                MemoryIssue.SYMLINK -> R.string.memory_mgmt_issue_symlink
                MemoryIssue.OVERSIZED -> R.string.memory_mgmt_issue_oversized
                MemoryIssue.INVALID_FRONTMATTER ->
                    R.string.memory_mgmt_issue_invalid_frontmatter
                MemoryIssue.INVALID_ENCODING -> R.string.memory_mgmt_issue_invalid_encoding
                MemoryIssue.UNREADABLE -> R.string.memory_mgmt_issue_unreadable
            }
        )
    }
    if (memory.duplicateFileNames.isNotEmpty()) {
        parts += stringResource(
            R.string.memory_mgmt_duplicate_count, memory.duplicateFileNames.size
        )
    }
    return parts.joinToString(" · ").takeIf { it.isNotBlank() }
}

@Composable
private fun MemoryRow(memory: Memory, onClick: () -> Unit, onDelete: () -> Unit) {
    SwipeToDeleteRow(onDelete = onDelete) {
        SettingsRow(
            icon = FeatherIcons.Database,
            title = memory.name,
            subtitle = memorySubtitle(memory),
            onClick = onClick
        )
    }
}

@Composable
private fun SessionRow(
    session: ChatSession,
    info: SessionMemoryInfo?,
    memoryCount: Int,
    expanded: Boolean,
    onClick: () -> Unit
) {
    val subtitle = when {
        session.workspacePath.isBlank() -> null
        info == null -> session.workspacePath
        else -> {
            val rootLabel = if (info.isWorktree) {
                "${info.effectiveRoot}（${stringResource(R.string.memory_mgmt_worktree)}）"
            } else {
                info.effectiveRoot
            }
            stringResource(
                R.string.memory_mgmt_session_detail, info.backendName, rootLabel
            )
        }
    }
    SettingsRow(
        title = session.title.ifBlank { stringResource(R.string.storage_untitled_session) },
        subtitle = subtitle,
        onClick = onClick,
        trailing = {
            Text(
                text = stringResource(R.string.memory_mgmt_count, memoryCount),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.semanticColors.subtleText
            )
            Icon(
                imageVector = if (expanded) {
                    FeatherIcons.ChevronDown
                } else {
                    FeatherIcons.ChevronRight
                },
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
