package com.hulicode.feature.agent.presentation.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.ChevronRotationStyle
import com.hulicode.core.ui.ExpandableChevronIcon
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SwipeToDeleteRow
import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.session.external.ExternalSessionGroup
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSummary
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.ChatSearchHit
import com.hulicode.feature.agent.presentation.ChatSearchState
import com.hulicode.feature.agent.presentation.ExternalSessionUiMapper
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.workspace.domain.model.WorkspaceSidebarPreferences
import com.hulicode.feature.workspace.presentation.component.WorkspaceSidebarDialog

/** Tab0 会话列表的渲染参数：工作区来源、外部会话源、选择态、滚动状态与回调。 */
internal class SessionListTabState(
    val workspaceGroups: List<WorkspaceSessionGroup>,
    val sidebarPreferences: WorkspaceSidebarPreferences,
    val expandedSessionGroups: Set<SidebarSessionGroupPreference>,
    val currentWorkspaceRef: WorkspaceRef?,
    val sessionsLoading: Boolean,
    val externalSessionGroups: List<ExternalSessionGroup>,
    val currentExternalSessionId: String?,
    val onSelectExternalSession: (ExternalSessionSummary) -> Unit,
    val onLongClickExternalSession: (ExternalSessionSummary) -> Unit,
    val currentSessionId: String?,
    val agentStates: Map<String, AgentUIState>,
    val awaitingPermissionSessionIds: Set<String>,
    val subSessionsByParent: Map<String, List<ChatSession>>,
    val listState: LazyListState,
    val searchQuery: String,
    val searchState: ChatSearchState,
    val selectionMode: Boolean,
    val selectedSessionIds: List<String>,
    val onToggleSelectSession: (ChatSession) -> Unit,
    val onSelect: (ChatSession) -> Unit,
    val onNewSessionInWorkspace: (WorkspaceSessionGroup) -> Unit,
    val onWorkspaceDialog: (WorkspaceSidebarDialog) -> Unit,
    val onWorkspacesCollapsedChange: (List<WorkspaceRef>, Boolean) -> Unit,
    val onWorkspaceOrderChange: (List<WorkspaceRef>) -> Unit,
    val onLongClick: (ChatSession) -> Unit,
    val onOpenSearchHit: (ChatSearchHit) -> Unit,
    /** 左滑置顶/取消置顶（本地会话）。 */
    val onTogglePin: (ChatSession) -> Unit = {},
    /** 左滑删除请求（本地会话）：由调用方走既有二次确认，不直接删。 */
    val onDeleteRequest: (ChatSession) -> Unit = {},
    /** 左滑置顶/取消置顶（外部会话）。 */
    val onTogglePinExternalSession: (ExternalSessionSummary) -> Unit = {},
    /** 左滑删除请求（外部会话）：由调用方走既有二次确认。 */
    val onDeleteExternalRequest: (ExternalSessionSummary) -> Unit = {},
)

/**
 * Tab0：会话列表。搜索词非空时列表区切换为跨会话搜索结果。
 */
@Composable
internal fun SessionListTab(state: SessionListTabState) {
    if (state.searchQuery.isBlank()) {
        SessionListContent(state)
    } else {
        ChatSearchResults(state = state.searchState, onOpenHit = state.onOpenSearchHit)
    }
}

/**
 * Tab0 的会话列表本体：本地会话按置顶 / 今天 / 昨天 / 7天内 / 30天内 / 更早按月分组，
 * 不再按工作区目录折叠；插件提供的外部会话源仍按来源分组展示。
 */
@Composable
private fun SessionListContent(state: SessionListTabState) {
    if (state.sessionsLoading && state.workspaceGroups.isEmpty() && state.externalSessionGroups.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }
    val localSessions = remember(state.workspaceGroups) {
        state.workspaceGroups.asSequence()
            .flatMap { it.sessions.asSequence() }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<ChatSession> { it.isPinned }.thenByDescending { it.updatedAt })
            .toList()
    }
    if (localSessions.isEmpty() && state.externalSessionGroups.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                stringResource(R.string.chat_no_sessions_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md)
            )
        }
        return
    }
    val now = remember(localSessions) { System.currentTimeMillis() }
    val timeGroups = remember(localSessions, now) { buildSessionGroups(localSessions, now) }
    var expandedIds by rememberSaveable(
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet<String>()) }
    var expandedTimeGroups by rememberSaveable(
        state.expandedSessionGroups,
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet<String>()) }
    var collapsedTimeGroups by rememberSaveable(
        state.expandedSessionGroups,
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet<String>()) }
    var collapsedExternalGroups by rememberSaveable(
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet<String>()) }

    LazyColumn(
        state = state.listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = if (state.selectionMode) 80.dp else 0.dp)
    ) {
        state.externalSessionGroups.forEach { extGroup ->
            val groupKey = "external:${extGroup.pluginId}"
            val expanded = groupKey !in collapsedExternalGroups
            item(key = "group-$groupKey", contentType = "group-header") {
                ExternalSessionGroupHeader(
                    text = extGroup.pluginName.ifBlank { extGroup.pluginId },
                    count = extGroup.sessions.size,
                    expanded = expanded,
                    loading = extGroup.loading,
                    onClick = {
                        collapsedExternalGroups = if (expanded) collapsedExternalGroups + groupKey
                        else collapsedExternalGroups - groupKey
                    }
                )
            }
            if (expanded) {
                itemsIndexed(
                    items = extGroup.sessions,
                    key = { _, extSession -> "ext-${extSession.id}" },
                    contentType = { _, _ -> "session" }
                ) { index, extSession ->
                    val previousPinned = index > 0 && extGroup.sessions[index - 1].isPinned
                    Column(modifier = Modifier.padding(start = Spacing.md)) {
                        // 置顶卡片有独立圆角背景，相邻置顶之间不再画分割线，并留出呼吸间距，避免视觉上粘叠。
                        if (index > 0 && !(extSession.isPinned && previousPinned)) SettingsDivider()
                        Box(modifier = Modifier.padding(vertical = if (extSession.isPinned) Spacing.xs else 0.dp)) {
                            val extState = state.agentStates[extSession.id]
                            val isExecuting = extSession.running ||
                                extState is AgentUIState.Loading ||
                                extState is AgentUIState.Streaming
                            SwipeSessionRow(
                                pinned = extSession.isPinned,
                                swipeEnabled = true,
                                onTogglePin = { state.onTogglePinExternalSession(extSession) },
                                onDeleteRequest = { state.onDeleteExternalRequest(extSession) }
                            ) {
                            ChatSessionRow(
                                session = ExternalSessionUiMapper.toChatSession(
                                    extSession,
                                    stringResource(R.string.storage_untitled_session)
                                ),
                                selected = !state.selectionMode && state.currentExternalSessionId == extSession.id,
                                isExecuting = isExecuting,
                                awaitingPermission = extSession.id in state.awaitingPermissionSessionIds,
                                pinned = extSession.isPinned,
                                selectionMode = false,
                                checked = false,
                                onCheckedChange = {},
                                onClick = { state.onSelectExternalSession(extSession) },
                                onLongClick = { state.onLongClickExternalSession(extSession) }
                            )
                            }
                        }
                    }
                }
            }
        }
        timeGroups.forEach { group ->
            val expanded = when {
                group.groupKey in expandedTimeGroups -> true
                group.groupKey in collapsedTimeGroups -> false
                else -> SidebarSessionGroupPreference.fromGroupKey(group.groupKey)
                    ?.let { it in state.expandedSessionGroups } ?: false
            }
            item(key = "time-group-${group.groupKey}", contentType = "time-group-header") {
                CollapsibleSessionGroupHeader(
                    text = sessionGroupLabel(group.groupKey, group.sessions.first()),
                    count = group.sessions.size,
                    expanded = expanded,
                    onClick = {
                        if (expanded) {
                            collapsedTimeGroups = collapsedTimeGroups + group.groupKey
                            expandedTimeGroups = expandedTimeGroups - group.groupKey
                        } else {
                            expandedTimeGroups = expandedTimeGroups + group.groupKey
                            collapsedTimeGroups = collapsedTimeGroups - group.groupKey
                        }
                    }
                )
            }
            if (expanded) {
                itemsIndexed(
                    items = group.sessions,
                    key = { _, session -> session.id },
                    contentType = { _, _ -> "session" }
                ) { index, session ->
                    val previousPinned = index > 0 && group.sessions[index - 1].isPinned
                    Column(modifier = Modifier.padding(start = Spacing.md)) {
                        // 置顶卡片有独立圆角背景，相邻置顶之间不再画分割线，并留出呼吸间距，避免视觉上粘叠。
                        if (index > 0 && !(session.isPinned && previousPinned)) SettingsDivider()
                        val sessionState = state.agentStates[session.id]
                        val isExecuting = sessionState is AgentUIState.Loading || sessionState is AgentUIState.Streaming
                        val subSessions = state.subSessionsByParent[session.id].orEmpty()
                        val expandedSubAgents = session.id in expandedIds
                        Box(modifier = Modifier.padding(vertical = if (session.isPinned) Spacing.xs else 0.dp)) {
                            SwipeSessionRow(
                                pinned = session.isPinned,
                                swipeEnabled = !state.selectionMode,
                                onTogglePin = { state.onTogglePin(session) },
                                onDeleteRequest = { state.onDeleteRequest(session) }
                            ) {
                            ChatSessionRow(
                                session = session,
                                selected = !state.selectionMode && state.currentExternalSessionId == null && session.id == state.currentSessionId,
                                isExecuting = isExecuting,
                                awaitingPermission = session.id in state.awaitingPermissionSessionIds,
                                pinned = session.isPinned,
                                selectionMode = state.selectionMode,
                                checked = session.id in state.selectedSessionIds,
                                onCheckedChange = { state.onToggleSelectSession(session) },
                                onClick = {
                                    if (state.selectionMode) {
                                        state.onToggleSelectSession(session)
                                    } else {
                                        state.onSelect(session)
                                    }
                                },
                                onLongClick = {
                                    if (state.selectionMode) {
                                        state.onToggleSelectSession(session)
                                    } else {
                                        state.onLongClick(session)
                                    }
                                },
                                trailing = if (subSessions.isEmpty()) null else {
                                    {
                                        SubAgentExpandToggle(
                                            expanded = expandedSubAgents,
                                            count = subSessions.size,
                                            onToggle = {
                                                expandedIds = if (expandedSubAgents) {
                                                    expandedIds - session.id
                                                } else {
                                                    expandedIds + session.id
                                                }
                                            }
                                        )
                                    }
                                }
                            )
                            }
                        }
                        AnimatedVisibility(
                            visible = expandedSubAgents,
                            enter = expandVertically(expandFrom = androidx.compose.ui.Alignment.Top) + fadeIn(),
                            exit = shrinkVertically(shrinkTowards = androidx.compose.ui.Alignment.Top) + fadeOut()
                        ) {
                            Column {
                                subSessions.forEach { sub ->
                                    val subState = state.agentStates[sub.id]
                                    Row(modifier = Modifier.padding(start = Spacing.lg)) {
                                        ChatSessionRow(
                                            session = sub,
                                            selected = !state.selectionMode && state.currentExternalSessionId == null && sub.id == state.currentSessionId,
                                            isExecuting = subState is AgentUIState.Loading ||
                                                subState is AgentUIState.Streaming,
                                            awaitingPermission = sub.id in state.awaitingPermissionSessionIds,
                                            pinned = false,
                                            selectionMode = state.selectionMode,
                                            checked = sub.id in state.selectedSessionIds,
                                            onCheckedChange = { state.onToggleSelectSession(sub) },
                                            onClick = {
                                                if (state.selectionMode) {
                                                    state.onToggleSelectSession(sub)
                                                } else {
                                                    state.onSelect(sub)
                                                }
                                            },
                                            onLongClick = {
                                                if (state.selectionMode) {
                                                    state.onToggleSelectSession(sub)
                                                } else {
                                                    state.onLongClick(sub)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun LazyListLayoutInfo.hasCollapsedWorkspaceLayout(headerKey: String, collapsedItemCount: Int): Boolean =
    totalItemsCount == collapsedItemCount && visibleItemsInfo.any { it.key == headerKey }

/** 会话行尾的子代理展开开关：显示数量与箭头，自己消费点击，不触发整行选中。 */
@Composable
private fun SubAgentExpandToggle(
    expanded: Boolean,
    count: Int,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .clickable(onClick = onToggle)
            .padding(horizontal = Spacing.sm, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ExpandableChevronIcon(
            expanded = expanded,
            style = ChevronRotationStyle.RIGHT_DOWN,
            contentDescription = stringResource(
                if (expanded) R.string.drawer_collapse_subagents else R.string.drawer_expand_subagents
            ),
            size = 16.dp,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 会话行左滑容器：左滑露出「置顶/取消置顶 + 删除」双钮，删除走调用方既有二次确认。
 * 多选模式（swipeEnabled=false）不挂手势、原样渲染；前景透明保侧栏玻璃材质，
 * 置顶行自身 globalCardSurface 随表层一起滑动。滑开后点表层先收回不误选。
 */
@Composable
private fun SwipeSessionRow(
    pinned: Boolean,
    swipeEnabled: Boolean,
    onTogglePin: () -> Unit,
    onDeleteRequest: () -> Unit,
    content: @Composable () -> Unit
) {
    if (!swipeEnabled) {
        content()
        return
    }
    SwipeToDeleteRow(
        onDelete = onDeleteRequest,
        transparentForeground = true,
        onSecondaryAction = onTogglePin,
        secondaryLabel = stringResource(
            if (pinned) R.string.chat_unpin_session else R.string.chat_pin_session
        ),
        secondaryIcon = Icons.Outlined.PushPin
    ) {
        content()
    }
}
