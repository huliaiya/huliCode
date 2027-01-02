package com.hulicode.feature.agent.presentation.component

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.dialogTextFieldColors
import com.hulicode.feature.onboarding.domain.OnboardingStep
import com.hulicode.feature.onboarding.presentation.onboardingTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.FloatingSelectionBar
import com.hulicode.core.ui.SegmentedTabs
import com.hulicode.core.ui.drawerContainerColor
import com.hulicode.core.ui.globalCardSurface
import com.hulicode.core.ui.liquidGlassSurface
import com.hulicode.core.ui.SelectionActionDangerButton
import com.hulicode.core.ui.rememberSaveableListSelectionState
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.ExternalSessionUiMapper
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.domain.session.external.ExternalSessionGroup
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSummary
import com.hulicode.feature.agent.presentation.ChatSearchHit
import com.hulicode.feature.agent.presentation.ChatSearchState
import com.hulicode.feature.agent.presentation.BrowseClipboard
import com.hulicode.feature.agent.presentation.FileBrowseState
import com.hulicode.feature.agent.presentation.FileTreeNode
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import com.hulicode.core.plugin.PluginUiEntry
import com.hulicode.core.ui.pluginPageIcon
import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.workspace.domain.model.WorkspaceSidebarPreferences
import com.hulicode.feature.workspace.presentation.component.WorkspaceSidebarDialog
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Globe
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Users
import androidx.compose.ui.res.stringResource
import com.hulicode.R
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale

@Composable
internal fun DrawerProgressIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = ProgressIndicatorDefaults.CircularStrokeWidth
) {
    if (chatAnimationsEnabled()) {
        CircularProgressIndicator(modifier = modifier, color = color, strokeWidth = strokeWidth)
    } else {
        CircularProgressIndicator(
            progress = { 0.75f },
            modifier = modifier,
            color = color,
            strokeWidth = strokeWidth
        )
    }
}

private val DrawerPluginListMaxHeight = 240.dp

/**
 * 侧边栏内容：顶部 Tab 切换「会话」/「文件」，底部「设置」入口卡片。
 * Tab0 按置顶与时间分组展示当前执行后端的根会话，带子代理的会话行可就地展开；Tab1 为当前工作区的文件树。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDrawerContent(
    workspaceGroups: List<WorkspaceSessionGroup>,
    sidebarPreferences: WorkspaceSidebarPreferences,
    expandedSessionGroups: Set<SidebarSessionGroupPreference> = SidebarSessionGroupPreference.DEFAULT_EXPANDED,
    currentWorkspaceRef: WorkspaceRef? = null,
    sessionsLoading: Boolean = false,
    externalSessionGroups: List<ExternalSessionGroup> = emptyList(),
    currentExternalSessionId: String? = null,
    onSelectExternalSession: (ExternalSessionSummary) -> Unit = {},
    onDeleteExternalSession: (ExternalSessionSummary) -> Unit = {},
    onRenameExternalSession: (ExternalSessionSummary, String) -> Unit = { _, _ -> },
    onTogglePinExternalSession: (ExternalSessionSummary) -> Unit = {},
    currentSessionId: String?,
    agentStates: Map<String, AgentUIState>,
    awaitingPermissionSessionIds: Set<String> = emptySet(),
    onSelect: (ChatSession) -> Unit,
    onNewSessionInWorkspace: (WorkspaceSessionGroup) -> Unit,
    onWorkspaceDialog: (WorkspaceSidebarDialog) -> Unit,
    onWorkspacesCollapsedChange: (List<WorkspaceRef>, Boolean) -> Unit,
    onWorkspaceOrderChange: (List<WorkspaceRef>) -> Unit,
    onDelete: (ChatSession, Boolean) -> Unit,
    onDeleteSessions: ((Set<String>, Boolean) -> Unit)? = null,
    onRename: (ChatSession, String) -> Unit,
    onTogglePin: (ChatSession) -> Unit,
    onExport: (ChatSession) -> Unit,
    subSessionsByParent: Map<String, List<ChatSession>> = emptyMap(),
    browseState: FileBrowseState,
    expandedPaths: Set<String>,
    expandingPath: String? = null,
    fileOpPaths: Set<String> = emptySet(),
    clipboard: BrowseClipboard? = null,
    pasteConflict: Pair<String, String>? = null,
    onToggleExpand: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onRefreshBrowse: () -> Unit,
    onCreateFile: (String, String) -> Unit,
    onCreateFolder: (String, String) -> Unit,
    onRenameEntry: (String, String) -> Unit,
    onDeleteEntry: (String) -> Unit,
    onCopyEntry: (String, String) -> Unit,
    onCutEntry: (String, String) -> Unit,
    onPasteEntry: (String, (Boolean) -> Unit) -> Unit,
    onPasteOverwrite: () -> Unit,
    onCancelPasteOverwrite: () -> Unit,
    onClearClipboard: () -> Unit,
    workspaceName: String = "",
    onAddLocalFolder: (Uri) -> Unit = {},
    onRemoveLocalFolder: (String) -> Unit = {},
    onUploadFiles: (String, List<Uri>) -> Unit = { _, _ -> },
    onUploadFolder: (String, Uri) -> Unit = { _, _ -> },
    onNavigateToBrowser: (() -> Unit)? = null,
    onNavigateToGroupChat: (() -> Unit)? = null,
    onOpenWorkspaceSelector: (() -> Unit)? = null,
    onNavigateToSettings: () -> Unit,
    pluginEntries: List<PluginUiEntry> = emptyList(),
    pluginLanguageTag: String = "zh-CN",
    onPluginEntry: (PluginUiEntry) -> Unit = {},
    sessionPluginEntries: List<PluginUiEntry> = emptyList(),
    onSessionPluginEntry: (ChatSession, PluginUiEntry) -> Unit = { _, _ -> },
    filePluginEntries: List<PluginUiEntry> = emptyList(),
    onFilePluginEntry: (FileTreeNode, PluginUiEntry) -> Unit = { _, _ -> },
    searchQuery: String,
    searchState: ChatSearchState,
    onSearchQueryChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onOpenSearchHit: (ChatSearchHit) -> Unit,
    /** 编辑器左上角请求打开文件页；一次性递增/置空请求，不在重进时反复强制切 Tab。 */
    openFilesRequest: Int? = null,
    onOpenFilesRequestHandled: () -> Unit = {},
    selectedTab: Int = 0,
    onSelectTab: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val selection = rememberSaveableListSelectionState()
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ChatSession?>(null) }
    var pendingDeleteFinal by remember { mutableStateOf<ChatSession?>(null) }
    var pendingBatchDeleteFinal by remember { mutableStateOf<Set<String>?>(null) }
    var pendingRename by remember { mutableStateOf<ChatSession?>(null) }
    var menuSession by remember { mutableStateOf<ChatSession?>(null) }
    var pendingExternalDelete by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    var pendingExternalDeleteFinal by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    var pendingExternalRename by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    var menuExternalSession by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    // 插件分组默认折叠：数量不可控，展开只占固定高度、超出组内滚动，不挤压会话列表。
    var pluginsExpanded by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // 文件树与横向滚动状态提升到 Tab 容器外：切去「会话」再回来不重置展开后的滚动位置。
    val fileListState = rememberLazyListState()
    val fileHScroll = rememberScrollState()
    LaunchedEffect(openFilesRequest) {
        if (openFilesRequest != null) {
            onSelectTab(1)
            onOpenFilesRequestHandled()
        }
    }

    val allSessionIds: List<String> = remember(workspaceGroups, subSessionsByParent) {
        buildList {
            workspaceGroups.forEach { group ->
                group.sessions.forEach { s ->
                    add(s.id)
                    subSessionsByParent[s.id]?.forEach { sub -> add(sub.id) }
                }
            }
        }
    }
    LaunchedEffect(allSessionIds, selection.isActive) {
        selection.retainOnly(allSessionIds.toSet())
        if (selection.isActive && allSessionIds.isEmpty()) selection.exit()
    }
    LaunchedEffect(selectedTab) {
        if (selectedTab != 0 && selection.isActive) selection.exit()
    }

    // 抽屉不跟随键盘：搜索框在顶部，键盘弹出时只覆盖下半部，
    // 底部「AI 群聊/浏览器/设置」菜单固定在屏幕底部，不随 IME 上弹，
    // 会话列表高度也不被键盘压缩。底距只保留导航栏 inset。
    Column(
        modifier = modifier
            .fillMaxSize()
            .then(
                // 侧栏整体液态玻璃：采样静态背景折射 + 磨砂 tint 保可读；
                // 顶部会话/文件 SegmentedTabs 不动，保留现有好看效果。
                if (com.hulicode.core.theme.LocalMiuiGlobal.current) {
                    // 全局 MIUI 抽屉：主题微染不透明面。
                    Modifier.background(drawerContainerColor())
                } else if (com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
                    MaterialTheme.colorScheme.background.alpha < 1f
                ) {
                    // 抽屉直角轮廓用 0 圆角 RoundedCornerShape：RectangleShape
                    // 不是 CornerBasedShape，传给 Kyant lens 会崩（rc.9 真机）。
                    // 低 tint + 折射：Backdrop 采样的是不透明静态背景层
                    // （底色 + 背景图），采样面本身已盖住下层对话文字，
                    // 不需要高 tint 保可读。此前 tint 0.42+0.22×卡片透明度
                    // （默认 0.64）叠近白 surfaceContainerHigh，把背景图
                    // 洗成整块大白、看不出液态玻璃（真机反馈）；降到与
                    // 全局卡片同一量级，背景透出、边缘折射。无 Backdrop
                    // 时 liquidGlassSurface 兜底仍近不透明，不透字。
                    // 近不透明磨砂垫底 + 折射面单层合成：整高 drawBackdrop
                    // 采样失效时此前整面透明、下层正文透字重叠（rc.34
                    // 真机）；垫 drawerContainerColor 0.92 后采样失效也
                    // 只剩磨砂面，采样正常时壁纸仍从折射面透出。
                    Modifier.background(drawerContainerColor()).liquidGlassSurface(
                        RoundedCornerShape(0.dp),
                        tintAlpha = 0.14f + 0.12f * com.hulicode.core.theme.LocalCardAlpha.current,
                        allowTallRefraction = true,
                        strongRefraction = false,
                        // 直角贴屏抽屉高光会画整圈框线，只留弱反光（同右抽屉）。
                        highlightAlphaScale = 0.25f,
                        tintColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                } else {
                    Modifier.background(settingsPageBackground())
                }
            )
            .windowInsetsPadding(
                WindowInsets.systemBars.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Top
                )
            )
            .windowInsetsPadding(
                WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)
            )
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // 顶部 Tab 切换
        SegmentedTabs(
            selected = selectedTab,
            labels = listOf(
                stringResource(R.string.subagent_tab_sessions),
                stringResource(R.string.drawer_tab_files)
            ),
            onSelect = onSelectTab
        )

        if (selectedTab == 0) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChatSearchField(
                    query = searchQuery,
                    onQueryChange = onSearchQueryChange,
                    onClear = onClearSearch,
                    modifier = Modifier.weight(1f)
                )
                if (onOpenWorkspaceSelector != null) {
                    Surface(
                        onClick = onOpenWorkspaceSelector,
                        shape = RoundedCornerShape(Radius.mdLarge),
                        color = Color.Transparent,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(40.dp).globalCardSurface(
                            RoundedCornerShape(Radius.mdLarge),
                            MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                FeatherIcons.Folder,
                                stringResource(R.string.workspace_select),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                Surface(
                    onClick = { onWorkspaceDialog(WorkspaceSidebarDialog.Add) },
                    shape = RoundedCornerShape(Radius.mdLarge),
                    color = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(40.dp).globalCardSurface(
                        RoundedCornerShape(Radius.mdLarge),
                        MaterialTheme.colorScheme.primaryContainer,
                        tintColor = MaterialTheme.colorScheme.primary,
                        // 白色加号语义面：MIUI 中性覆盖会变浅灰底白图标
                        semanticSurface = true
                    )
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(FeatherIcons.Plus, stringResource(R.string.workspace_add), modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            when (selectedTab) {
                0 -> SessionListTab(
                    state = SessionListTabState(
                        workspaceGroups = workspaceGroups,
                        sidebarPreferences = sidebarPreferences,
                        expandedSessionGroups = expandedSessionGroups,
                        currentWorkspaceRef = currentWorkspaceRef,
                        sessionsLoading = sessionsLoading,
                        externalSessionGroups = externalSessionGroups,
                        currentExternalSessionId = currentExternalSessionId,
                        onSelectExternalSession = onSelectExternalSession,
                        onLongClickExternalSession = { menuExternalSession = it },
                        currentSessionId = currentSessionId,
                        agentStates = agentStates,
                        awaitingPermissionSessionIds = awaitingPermissionSessionIds,
                        subSessionsByParent = subSessionsByParent,
                        listState = listState,
                        searchQuery = searchQuery,
                        searchState = searchState,
                        selectionMode = selection.isActive,
                        selectedSessionIds = selection.selectedKeys,
                        onToggleSelectSession = { s -> selection.toggle(s.id) },
                        onSelect = onSelect,
                        onNewSessionInWorkspace = onNewSessionInWorkspace,
                        onWorkspaceDialog = onWorkspaceDialog,
                        onWorkspacesCollapsedChange = onWorkspacesCollapsedChange,
                        onWorkspaceOrderChange = onWorkspaceOrderChange,
                        onLongClick = { menuSession = it },
                        onOpenSearchHit = onOpenSearchHit,
                        onTogglePin = onTogglePin,
                        onDeleteRequest = { pendingDelete = it },
                        onTogglePinExternalSession = onTogglePinExternalSession,
                        onDeleteExternalRequest = { pendingExternalDelete = it }
                    )
                )
                1 -> FileTreeTab(
                    state = FileTreeTabState(
                        workspaceName = workspaceName,
                        browseState = browseState,
                        listState = fileListState,
                        hScroll = fileHScroll,
                        expandedPaths = expandedPaths,
                        expandingPath = expandingPath,
                        fileOpPaths = fileOpPaths,
                        clipboard = clipboard,
                        onToggleExpand = onToggleExpand,
                        onOpenFile = onOpenFile,
                        onRefresh = onRefreshBrowse,
                        onCreateFile = onCreateFile,
                        onCreateFolder = onCreateFolder,
                        onRenameEntry = onRenameEntry,
                        onDeleteEntry = onDeleteEntry,
                        onCopyEntry = onCopyEntry,
                        onCutEntry = onCutEntry,
                        onPasteEntry = onPasteEntry,
                        onClearClipboard = onClearClipboard,
                        onAddLocalFolder = onAddLocalFolder,
                        onRemoveLocalFolder = onRemoveLocalFolder,
                        onUploadFiles = onUploadFiles,
                        onUploadFolder = onUploadFolder,
                        filePluginEntries = filePluginEntries,
                        pluginLanguageTag = pluginLanguageTag,
                        onFilePluginEntry = onFilePluginEntry
                    )
                )
            }

            val allSelected = allSessionIds.isNotEmpty() && selection.selectedCount == allSessionIds.size
            FloatingSelectionBar(
                visible = selectedTab == 0 && selection.isActive,
                selectedCount = selection.selectedCount,
                allSelected = allSelected,
                onToggleSelectAll = {
                    if (allSelected) selection.clear() else selection.replaceAll(allSessionIds)
                },
                onExit = { selection.exit() },
                showCloseButton = true,
                selectedCountText = stringResource(R.string.chat_sessions_selected_count, selection.selectedCount),
                selectAllText = stringResource(
                    if (allSelected) R.string.provider_models_deselect_all else R.string.provider_models_select_all
                ),
                outerPadding = PaddingValues(bottom = Spacing.xs),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                SelectionActionDangerButton(
                    text = stringResource(R.string.common_batch_delete),
                    enabled = selection.selectedCount > 0,
                    onClick = { showBatchDeleteConfirm = true }
                )
            }
        }

        if (pluginEntries.isNotEmpty()) {
            CollapsibleSessionGroupHeader(
                text = stringResource(R.string.settings_plugins),
                count = pluginEntries.size,
                expanded = pluginsExpanded,
                onClick = { pluginsExpanded = !pluginsExpanded }
            )
            if (pluginsExpanded) {
                SettingsGroup {
                    Column(
                        modifier = Modifier
                            .heightIn(max = DrawerPluginListMaxHeight)
                            .verticalScroll(rememberScrollState())
                    ) {
                        pluginEntries.forEachIndexed { index, entry ->
                            if (index > 0) SettingsDivider()
                            SettingsRow(
                                icon = pluginPageIcon(entry.icon),
                                title = entry.title.resolve(pluginLanguageTag),
                                onClick = { onPluginEntry(entry) }
                            )
                        }
                    }
                }
            }
        }

        SettingsGroup {
            if (onNavigateToGroupChat != null) {
                SettingsRow(
                    icon = FeatherIcons.Users,
                    iconKey = "navigation.groupChat",
                    title = stringResource(R.string.group_chat_entry),
                    onClick = onNavigateToGroupChat
                )
                SettingsDivider()
            }
            if (onNavigateToBrowser != null) {
                SettingsRow(
                    icon = FeatherIcons.Globe,
                    iconKey = "navigation.browser",
                    title = stringResource(R.string.browser_title),
                    onClick = onNavigateToBrowser
                )
                SettingsDivider()
            }
            SettingsRow(
                icon = FeatherIcons.Settings,
                iconKey = "navigation.settings",
                title = stringResource(R.string.chat_settings),
                onClick = onNavigateToSettings,
                modifier = Modifier.onboardingTarget(OnboardingStep.ENTER_SETTINGS)
            )
        }
    }

    pasteConflict?.let { (_, targetPath) ->
        AppAlertDialog(
            onDismissRequest = onCancelPasteOverwrite,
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
                AppTextButton(onClick = onPasteOverwrite) { Text(stringResource(R.string.common_overwrite)) }
            },
            dismissButton = {
                AppTextButton(onClick = onCancelPasteOverwrite) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingDelete?.let { session ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.chat_delete_session)) },
            text = { Text(stringResource(R.string.chat_delete_session_confirm, session.title)) },
            confirmButton = {
                AppTextButton(onClick = {
                    pendingDelete = null
                    pendingDeleteFinal = session
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                AppTextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingDeleteFinal?.let { session ->
        SessionDeleteFinalConfirmDialog(
            sessions = listOf(session),
            onConfirm = { deleteRepo ->
                pendingDeleteFinal = null
                onDelete(session, deleteRepo)
            },
            onDismiss = { pendingDeleteFinal = null }
        )
    }

    menuSession?.let { session ->
        SessionActionSheet(
            session = session,
            onTogglePin = {
                menuSession = null
                onTogglePin(session)
            },
            onRename = {
                menuSession = null
                pendingRename = session
            },
            onExport = {
                menuSession = null
                onExport(session)
            },
            onBatchSelect = {
                menuSession = null
                selection.enterWith(session.id)
            },
            onDelete = {
                menuSession = null
                pendingDelete = session
            },
            pluginEntries = sessionPluginEntries,
            pluginLanguageTag = pluginLanguageTag,
            onPluginEntry = { entry -> onSessionPluginEntry(session, entry) },
            onDismiss = { menuSession = null }
        )
    }

    if (showBatchDeleteConfirm) {
        AppAlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text(stringResource(R.string.chat_batch_delete_title)) },
            text = {
                Text(stringResource(R.string.chat_batch_delete_confirm, selection.selectedCount))
            },
            confirmButton = {
                AppTextButton(onClick = {
                    showBatchDeleteConfirm = false
                    pendingBatchDeleteFinal = selection.selectedKeys.toSet()
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                AppTextButton(onClick = { showBatchDeleteConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    pendingBatchDeleteFinal?.let { toDelete ->
        val sessions = workspaceGroups.flatMap { it.sessions }.filter { it.id in toDelete }
        SessionDeleteFinalConfirmDialog(
            sessions = sessions,
            onConfirm = { deleteRepo ->
                pendingBatchDeleteFinal = null
                selection.exit()
                if (onDeleteSessions != null) {
                    onDeleteSessions(toDelete, deleteRepo)
                } else {
                    sessions.forEach { onDelete(it, deleteRepo) }
                }
            },
            onDismiss = { pendingBatchDeleteFinal = null }
        )
    }

    menuExternalSession?.let { ext ->
        SessionActionSheet(
            session = ExternalSessionUiMapper.toChatSession(ext, stringResource(R.string.storage_untitled_session)),
            onTogglePin = {
                menuExternalSession = null
                onTogglePinExternalSession(ext)
            },
            onRename = {
                menuExternalSession = null
                pendingExternalRename = ext
            },
            onExport = {},
            onBatchSelect = {},
            onDelete = {
                menuExternalSession = null
                pendingExternalDelete = ext
            },
            pluginEntries = emptyList(),
            pluginLanguageTag = pluginLanguageTag,
            onPluginEntry = {},
            onDismiss = { menuExternalSession = null },
            isExternal = true
        )
    }

    pendingExternalDelete?.let { ext ->
        AppAlertDialog(
            onDismissRequest = { pendingExternalDelete = null },
            title = { Text(stringResource(R.string.chat_delete_session)) },
            text = { Text(stringResource(R.string.chat_delete_session_confirm, ext.title)) },
            confirmButton = {
                AppTextButton(onClick = {
                    pendingExternalDelete = null
                    pendingExternalDeleteFinal = ext
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                AppTextButton(onClick = { pendingExternalDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingExternalDeleteFinal?.let { ext ->
        SessionDeleteFinalConfirmDialog(
            sessions = listOf(
                ExternalSessionUiMapper.toChatSession(ext, stringResource(R.string.storage_untitled_session))
            ),
            onConfirm = {
                pendingExternalDeleteFinal = null
                onDeleteExternalSession(ext)
            },
            onDismiss = { pendingExternalDeleteFinal = null }
        )
    }

    pendingExternalRename?.let { ext ->
        var renameText by remember(ext.id) { mutableStateOf(ext.title) }
        AppAlertDialog(
            onDismissRequest = { pendingExternalRename = null },
            title = { Text(stringResource(R.string.chat_rename_session)) },
            text = {
                AppTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = stringResource(R.string.chat_session_name),
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        onRenameExternalSession(ext, renameText)
                        pendingExternalRename = null
                    },
                    enabled = renameText.isNotBlank() && renameText != ext.title
                ) { Text(stringResource(R.string.common_rename)) }
            },
            dismissButton = {
                AppTextButton(onClick = { pendingExternalRename = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingRename?.let { session ->
        var renameText by remember(session.id) { mutableStateOf(session.title) }
        AppAlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text(stringResource(R.string.chat_rename_session)) },
            text = {
                AppTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = stringResource(R.string.chat_session_name),
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        onRename(session, renameText)
                        pendingRename = null
                    },
                    enabled = renameText.isNotBlank() && renameText != session.title
                ) { Text(stringResource(R.string.common_rename)) }
            },
            dismissButton = {
                AppTextButton(onClick = { pendingRename = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

/** 侧边栏会话分组：同一时间组（今天 / 昨天 / 7天内 / 30天内 / 月份）内的会话，按最后回复时间降序。 */
internal data class SessionGroup(
    val groupKey: String,
    val sessions: List<ChatSession>
)

/**
 * 按置顶与最后回复时间（updatedAt）降序的会话列表分组：置顶 / 今天 / 昨天 / 7天内 / 30天内 / 更早按月。
 */
internal fun buildSessionGroups(sessions: List<ChatSession>, now: Long): List<SessionGroup> {
    val ordered = sessions.sortedWith(
        compareByDescending<ChatSession> { it.isPinned }.thenByDescending { it.updatedAt }
    )
    val groups = mutableListOf<SessionGroup>()
    val pinned = ordered.filter { it.isPinned }
    if (pinned.isNotEmpty()) groups += SessionGroup("pinned", pinned)
    for (session in ordered) {
        if (session.isPinned) continue
        val groupKey = sessionGroupKey(session.updatedAt, now)
        val lastIndex = groups.lastIndex
        if (lastIndex >= 0 && groups[lastIndex].groupKey == groupKey) {
            groups[lastIndex] = groups[lastIndex].copy(sessions = groups[lastIndex].sessions + session)
        } else {
            groups += SessionGroup(groupKey, listOf(session))
        }
    }
    return groups
}

/** 返回会话所属分组 key；月份分组为 ISO 年月（如 2026-05），其余为固定字面量。 */
internal fun sessionGroupKey(updatedAt: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(updatedAt).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(day, today)
    return when {
        days <= 0L -> "today"
        days == 1L -> "yesterday"
        days <= 7L -> "7d"
        days <= 30L -> "30d"
        else -> YearMonth.from(day).toString()
    }
}

@Composable
internal fun sessionGroupLabel(groupKey: String, anchorSession: ChatSession): String = when (groupKey) {
    "pinned" -> stringResource(R.string.session_group_pinned)
    "today" -> stringResource(R.string.session_group_today)
    "yesterday" -> stringResource(R.string.session_group_yesterday)
    "7d" -> stringResource(R.string.session_group_last_7_days)
    "30d" -> stringResource(R.string.session_group_last_30_days)
    else -> SimpleDateFormat(
        stringResource(R.string.session_group_month_format),
        Locale.getDefault()
    ).format(Date(anchorSession.updatedAt))
}
