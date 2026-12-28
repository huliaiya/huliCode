package com.hulicode

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.ContentWidth
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Search
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 选择对话页的一行：会话 + 所属工作区名（跨工作区列表里用来区分同名会话）。 */
internal data class ChatPickerEntry(
    val session: ChatSession,
    val workspaceName: String
)

/**
 * 选择对话页的会话清单：全部工作区的根会话去重，置顶在前、其余按更新时间降序。
 * 搜索词按标题与工作区名过滤（不查消息正文，正文搜索仍在侧边栏）。
 */
internal fun chatPickerEntries(
    groups: List<WorkspaceSessionGroup>,
    query: String = ""
): List<ChatPickerEntry> {
    val keyword = query.trim().lowercase()
    return groups.asSequence()
        .flatMap { group -> group.sessions.asSequence().map { ChatPickerEntry(it, group.name) } }
        .filter { it.session.parentId == null }
        .distinctBy { it.session.id }
        .filter {
            keyword.isEmpty() ||
                it.session.title.lowercase().contains(keyword) ||
                it.workspaceName.lowercase().contains(keyword)
        }
        .sortedWith(
            compareByDescending<ChatPickerEntry> { it.session.isPinned }
                .thenByDescending { it.session.updatedAt }
        )
        .toList()
}

/**
 * 对话 tab 的落地页：选择已有对话或新建对话。
 * 点一行进对话详情（[onOpenSession] 负责切工作区与跳页），
 * 「新建对话」在当前工作区建新会话后进详情（[onNewSession]）。
 */
@Composable
internal fun ChatPickerScreen(
    workspaceGroups: List<WorkspaceSessionGroup>,
    currentSessionId: String?,
    agentStates: Map<String, AgentUIState>,
    sessionsLoading: Boolean,
    reselectSignal: Int = 0,
    onOpenSession: (ChatSession) -> Unit,
    onNewSession: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    val entries = remember(workspaceGroups, query) { chatPickerEntries(workspaceGroups, query) }
    val listState = rememberLazyListState()
    // 底部栏重选「对话」滚回顶部；记住初值避免恢复状态时误滚。
    var lastReselectSignal by remember { mutableStateOf(reselectSignal) }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal != lastReselectSignal) {
            lastReselectSignal = reselectSignal
            if (entries.isNotEmpty()) listState.animateScrollToItem(0)
        }
    }
    val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(settingsPageBackground())
            .statusBarsPadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = ContentWidth.readable)
                .fillMaxSize()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.main_tab_chat),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = onNewSession) {
                    Icon(
                        FeatherIcons.Plus,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(stringResource(R.string.chat_picker_new))
                }
            }
            AppTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = stringResource(R.string.chat_picker_search_hint),
                leadingIcon = {
                    Icon(
                        FeatherIcons.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                shape = RoundedCornerShape(Radius.pill),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
            )
            Spacer(Modifier.size(Spacing.md))
            when {
                sessionsLoading && entries.isEmpty() && query.isBlank() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
                entries.isEmpty() -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = Spacing.lg),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        stringResource(
                            if (query.isBlank()) R.string.chat_picker_empty_hint
                            else R.string.chat_picker_no_results
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = Spacing.lg,
                        end = Spacing.lg,
                        bottom = Spacing.lg
                    ),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    items(entries, key = { it.session.id }) { entry ->
                        val session = entry.session
                        val isCurrent = session.id == currentSessionId
                        val state = agentStates[session.id]
                        val running = state is AgentUIState.Loading || state is AgentUIState.Streaming
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.lg))
                                .background(
                                    MaterialTheme.colorScheme.surface.copy(
                                        alpha = if (isCurrent) 0.92f else 0.72f
                                    )
                                )
                                .clickable { onOpenSession(session) }
                                .padding(horizontal = Spacing.md, vertical = Spacing.md),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (running) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.error)
                                        )
                                        Spacer(Modifier.width(Spacing.sm))
                                    }
                                    Text(
                                        session.title.ifBlank {
                                            stringResource(R.string.home_recent_session_untitled)
                                        },
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (isCurrent) {
                                            FontWeight.SemiBold
                                        } else {
                                            FontWeight.Normal
                                        },
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (isCurrent) {
                                        Spacer(Modifier.width(Spacing.sm))
                                        Text(
                                            stringResource(R.string.chat_picker_current),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                Spacer(Modifier.size(Spacing.xs))
                                Text(
                                    listOf(
                                        entry.workspaceName,
                                        dateFormat.format(Date(session.updatedAt)),
                                        if (running) {
                                            stringResource(R.string.chat_picker_running)
                                        } else {
                                            ""
                                        }
                                    ).filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                FeatherIcons.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
