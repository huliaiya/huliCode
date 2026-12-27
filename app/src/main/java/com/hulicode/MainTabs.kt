package com.hulicode

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.core.plugin.PluginEntryContext
import com.hulicode.core.plugin.PluginUiEntry
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.ContentWidth
import com.hulicode.core.ui.ImageSource
import com.hulicode.core.ui.ImageViewerRequest
import com.hulicode.core.ui.ImageViewerState
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.core.util.ApkInstaller
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import com.hulicode.feature.agent.presentation.component.FileTreeTab
import com.hulicode.feature.agent.presentation.component.FileTreeTabState
import com.hulicode.feature.agent.presentation.component.openSentAttachment
import com.hulicode.feature.settings.domain.model.NavBarStyle
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.presentation.component.SettingsAccountEntry
import com.hulicode.feature.workspace.presentation.WorkspaceViewModel
import com.hulicode.feature.workspace.presentation.component.WorkspaceChip
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Home
import compose.icons.feathericons.MessageCircle
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 底部导航四栏：首页 / 对话 / 文件 / 设置。 */
internal enum class MainTab(val route: String, val labelRes: Int, val icon: ImageVector) {
    HOME("home", R.string.main_tab_home, FeatherIcons.Home),
    CHAT("chat", R.string.main_tab_chat, FeatherIcons.MessageCircle),
    FILES("files", R.string.main_tab_files, FeatherIcons.Folder),
    SETTINGS("settings", R.string.main_tab_settings, FeatherIcons.Settings);

    companion object {
        fun fromRoute(route: String?): MainTab? = entries.firstOrNull { it.route == route }
    }
}

/** 对话是否运行中（决定对话 tab 小点）。 */
internal fun isChatRunning(states: Map<String, AgentUIState>): Boolean =
    states.values.any { it is AgentUIState.Loading || it is AgentUIState.Streaming }

/** 最近会话：跨工作区按更新时间倒序，去重后取前 [limit] 条。 */
internal data class RecentSession(val session: ChatSession, val group: WorkspaceSessionGroup)

internal fun selectRecentSessions(
    groups: List<WorkspaceSessionGroup>,
    limit: Int = 10
): List<RecentSession> =
    groups.flatMap { group -> group.sessions.map { RecentSession(it, group) } }
        .distinctBy { it.session.id }
        .sortedByDescending { it.session.updatedAt }
        .take(limit)

/** 底部导航栏，按外观设置切换默认 / 液态玻璃 / MIUI 三种风格。 */
@Composable
internal fun MainBottomBar(
    current: MainTab?,
    chatRunning: Boolean,
    style: NavBarStyle,
    onSelect: (MainTab) -> Unit,
    backdrop: com.kyant.backdrop.Backdrop? = null
) {
    when (style) {
        NavBarStyle.DEFAULT -> NavigationBar {
            MainTab.entries.forEach { tab ->
                NavigationBarItem(
                    selected = tab == current,
                    onClick = { onSelect(tab) },
                    icon = { TabIcon(tab, chatRunning, decorative = true) },
                    label = { Text(stringResource(tab.labelRes)) }
                )
            }
        }
        NavBarStyle.LIQUID_GLASS -> {
            // 真液态玻璃：Backdrop 库采样页面背景折射（见 LiquidGlassBottomBar）。
            // backdrop 由 AppNavigation 在内容层录入；为空时退回默认栏不假装玻璃。
            if (backdrop != null) {
                LiquidGlassBottomBar(
                    current = current,
                    chatRunning = chatRunning,
                    backdrop = backdrop,
                    onSelect = onSelect
                )
            } else {
                NavigationBar {
                    MainTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = tab == current,
                            onClick = { onSelect(tab) },
                            icon = { TabIcon(tab, chatRunning, decorative = true) },
                            label = { Text(stringResource(tab.labelRes)) }
                        )
                    }
                }
            }
        }
        NavBarStyle.MIUI -> {
            // MIUI 风格：贴边白底、选中图标落在浅色胶囊里、标签加粗。
            Column(modifier = Modifier.background(MaterialTheme.colorScheme.surface)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(vertical = 6.dp)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    MainTab.entries.forEach { tab ->
                        val selected = tab == current
                        val interaction = remember(tab) { MutableInteractionSource() }
                        val pressed by interaction.collectIsPressedAsState()
                        val pressScale by animateFloatAsState(
                            targetValue = if (pressed) 0.9f else 1f,
                            label = "miui-tab-press"
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                // Tab 语义 + 选中态；无涟漪（indication=null），
                                // 避免整格灰黑覆盖，按压只叠缩放反馈。
                                .selectable(
                                    selected = selected,
                                    interactionSource = interaction,
                                    indication = null,
                                    role = Role.Tab
                                ) { onSelect(tab) }
                                .semantics(mergeDescendants = true) {}
                                .padding(vertical = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .graphicsLayer {
                                        scaleX = pressScale
                                        scaleY = pressScale
                                    }
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                        else Color.Transparent
                                    )
                                    .padding(horizontal = 16.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                TabIcon(tab, chatRunning, size = 24, decorative = true)
                            }
                            Text(
                                stringResource(tab.labelRes),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TabIcon(
    tab: MainTab,
    chatRunning: Boolean,
    size: Int = 22,
    tint: Color = Color.Unspecified,
    decorative: Boolean = false
) {
    Box {
        Icon(
            tab.icon,
            // Tab 已有文字标签时图标作装饰，避免读屏把名称念两遍。
            contentDescription = if (decorative) null else stringResource(tab.labelRes),
            tint = tint,
            modifier = Modifier.size(size.dp)
        )
        if (tab == MainTab.CHAT && chatRunning) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error)
            )
        }
    }
}

/** 首页：公益站账号/额度、新会话、最近会话快捷入口。 */
@Composable
internal fun HomeScreen(
    settingsViewModel: SettingsViewModel,
    workspaceGroups: List<WorkspaceSessionGroup>,
    onNewSession: () -> Unit,
    onOpenSession: (RecentSession) -> Unit,
    reselectSignal: Int = 0,
    onOpenAccount: (() -> Unit)? = null
) {
    val providers by settingsViewModel.providers.collectAsStateWithLifecycle()
    val recent = remember(workspaceGroups) { selectRecentSessions(workspaceGroups) }
    val listState = rememberLazyListState()
    // 底部栏重选「首页」滚回顶部；记住初值避免恢复状态时误滚。
    var lastReselectSignal by remember { mutableStateOf(reselectSignal) }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal != lastReselectSignal) {
            lastReselectSignal = reselectSignal
            listState.animateScrollToItem(0)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(settingsPageBackground())
            .statusBarsPadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .widthIn(max = ContentWidth.readable)
                .fillMaxSize(),
            contentPadding = PaddingValues(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            item {
                SettingsAccountEntry(
                    providers = providers,
                    onSaveProvider = settingsViewModel::saveProvider,
                    onOpenAccount = onOpenAccount
                )
            }
            item {
                Button(onClick = onNewSession, modifier = Modifier.fillMaxWidth()) {
                    Icon(FeatherIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(Spacing.xs))
                    Text(stringResource(R.string.home_new_session))
                }
            }
            item {
                Text(
                    stringResource(R.string.home_recent_sessions),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
            }
            if (recent.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.home_no_sessions),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(recent, key = { it.session.id }) { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { onOpenSession(item) }
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            item.session.title.ifBlank { stringResource(R.string.home_untitled_session) },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            item.group.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/** 文件页：复用侧栏文件树（浏览/打开/新建/重命名/删除/复制粘贴/上传），快捷管理当前工作区文件。 */
@Composable
internal fun FilesScreen(
    agentViewModel: AIAgentViewModel,
    workspaceViewModel: WorkspaceViewModel,
    scope: CoroutineScope,
    imageViewerState: ImageViewerState,
    openFile: (String, Int) -> Unit,
    fileTreePluginEntries: List<PluginUiEntry>,
    pluginLanguageTag: String,
    runPluginEntry: (PluginUiEntry, PluginEntryContext) -> Unit
) {
    val context = LocalContext.current
    val currentWorkspace by workspaceViewModel.current.collectAsStateWithLifecycle()
    val sidebarPreferences by workspaceViewModel.sidebarPreferences.collectAsStateWithLifecycle()
    val browseState by agentViewModel.fileBrowse.browseState.collectAsStateWithLifecycle()
    val expandedPaths by agentViewModel.fileBrowse.expandedPaths.collectAsStateWithLifecycle()
    val expandingPath by agentViewModel.fileBrowse.expandingPath.collectAsStateWithLifecycle()
    val fileOpPaths by agentViewModel.fileBrowse.fileOpPaths.collectAsStateWithLifecycle()
    val clipboard by agentViewModel.fileBrowse.browseClipboard.collectAsStateWithLifecycle()
    val pasteConflict by agentViewModel.fileBrowse.pasteConflict.collectAsStateWithLifecycle()

    // 进入文件页与切换工作区后都刷新文件树，避免停留在上一个工作区的内容。
    LaunchedEffect(currentWorkspace?.ref) { agentViewModel.refreshBrowse() }

    val openTreeEntry: (String) -> Unit = { path ->
        val name = path.trimEnd('/').substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        when {
            ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp") -> imageViewerState.show(
                ImageViewerRequest(listOf(ImageSource.ContainerPath(path)), name)
            )
            ext in setOf("apk", "apks", "xapk") -> scope.launch {
                openSentAttachment(
                    context,
                    AgentAttachment(
                        fileName = name,
                        containerPath = path,
                        localPath = "",
                        mimeType = ApkInstaller.APK_MIME_TYPE,
                        sizeBytes = 0L,
                        isImage = false
                    ),
                    agentViewModel.fileAccess
                )
            }
            else -> openFile(path, 0)
        }
    }
    fun toastFailed(res: Int) {
        android.widget.Toast.makeText(context, context.getString(res), android.widget.Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(settingsPageBackground())
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.main_tab_files),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.weight(1f))
            // 点当前工作区打开面板：切换工作区 / 新建内部工作区 / 添加外部工作区。
            WorkspaceChip(
                viewModel = workspaceViewModel,
                hasRunningSessions = { agentViewModel.requiresWorkspaceSwitchStop() },
                isWorkspaceBusy = { ws -> agentViewModel.isWorkspaceBusy(ws.ref, ws.path) },
                onSwitchConfirmed = { agentViewModel.stopForWorkspaceSwitchIfNeeded() }
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            FileTreeTab(
                FileTreeTabState(
                    workspaceName = currentWorkspace?.let {
                        sidebarPreferences.alias(it.ref) ?: it.name
                    }.orEmpty(),
                    browseState = browseState,
                    listState = rememberLazyListState(),
                    hScroll = rememberScrollState(),
                    expandedPaths = expandedPaths,
                    expandingPath = expandingPath,
                    fileOpPaths = fileOpPaths,
                    clipboard = clipboard,
                    onToggleExpand = { agentViewModel.fileBrowse.toggleExpand(it) },
                    onOpenFile = openTreeEntry,
                    onRefresh = { agentViewModel.refreshBrowse() },
                    onCreateFile = { parent, name ->
                        agentViewModel.fileBrowse.createBrowseFile(parent, name) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_create_failed)
                        }
                    },
                    onCreateFolder = { parent, name ->
                        agentViewModel.fileBrowse.createBrowseFolder(parent, name) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_create_failed)
                        }
                    },
                    onRenameEntry = { path, newName ->
                        agentViewModel.fileBrowse.renameBrowseEntry(path, newName) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_rename_failed)
                        }
                    },
                    onDeleteEntry = { path ->
                        agentViewModel.fileBrowse.deleteBrowseEntry(path) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_delete_failed)
                        }
                    },
                    onCopyEntry = { path, name -> agentViewModel.fileBrowse.copyBrowseEntry(path, name) },
                    onCutEntry = { path, name -> agentViewModel.fileBrowse.cutBrowseEntry(path, name) },
                    onPasteEntry = { targetDir, onResult ->
                        agentViewModel.fileBrowse.pasteBrowseEntry(targetDir, onResult)
                    },
                    onClearClipboard = { agentViewModel.fileBrowse.clearBrowseClipboard() },
                    onAddLocalFolder = { uri ->
                        agentViewModel.fileBrowse.addLocalFolder(uri) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_add_folder_failed)
                        }
                    },
                    onRemoveLocalFolder = { hostPath -> agentViewModel.fileBrowse.removeLocalFolder(hostPath) },
                    onUploadFiles = { dir, uris ->
                        agentViewModel.fileBrowse.uploadBrowseFiles(dir, uris) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_upload_failed)
                        }
                    },
                    onUploadFolder = { dir, uri ->
                        agentViewModel.fileBrowse.uploadBrowseFolder(dir, uri) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_upload_failed)
                        }
                    },
                    filePluginEntries = fileTreePluginEntries,
                    pluginLanguageTag = pluginLanguageTag,
                    onFilePluginEntry = { node, entry ->
                        runPluginEntry(
                            entry,
                            PluginEntryContext(path = node.path, isDirectory = node.entry.isDirectory)
                        )
                    }
                )
            )
        }
    }

    pasteConflict?.let { (_, targetPath) ->
        AlertDialog(
            onDismissRequest = { agentViewModel.fileBrowse.clearPasteConflict() },
            title = { Text(stringResource(R.string.file_browser_paste_conflict_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.file_browser_paste_conflict_message,
                        targetPath.substringAfterLast('/')
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { agentViewModel.fileBrowse.pasteBrowseEntryOverwrite() }) {
                    Text(stringResource(R.string.common_overwrite))
                }
            },
            dismissButton = {
                TextButton(onClick = { agentViewModel.fileBrowse.clearPasteConflict() }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
