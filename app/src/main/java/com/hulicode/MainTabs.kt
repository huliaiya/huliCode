package com.hulicode

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.core.plugin.PluginEntryContext
import com.hulicode.core.plugin.PluginUiEntry
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.ContentWidth
import com.hulicode.core.ui.ImageViewerState
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.core.util.ApkInstaller
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.component.FileTreeTab
import com.hulicode.feature.agent.presentation.component.FileTreeTabState
import com.hulicode.feature.agent.presentation.component.openSentAttachment
import com.hulicode.feature.settings.domain.model.NavBarStyle
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.workspace.presentation.WorkspaceViewModel
import com.hulicode.feature.workspace.presentation.component.WorkspaceChip
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Home
import compose.icons.feathericons.MessageCircle
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Users
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 底部导航五栏：首页 / 对话 / 群聊 / 文件 / 设置。对话 tab 落地页是选择对话页，详情页仍归对话 tab；群聊 tab 落地页是群聊列表，群聊详情仍归群聊 tab。 */
internal enum class MainTab(val route: String, val labelRes: Int, val icon: ImageVector) {
    HOME("home", R.string.main_tab_home, FeatherIcons.Home),
    CHAT("chat_picker", R.string.main_tab_chat, FeatherIcons.MessageCircle),
    GROUP_CHAT("group_chat", R.string.main_tab_group_chat, FeatherIcons.Users),
    FILES("files", R.string.main_tab_files, FeatherIcons.Folder),
    SETTINGS("settings", R.string.main_tab_settings, FeatherIcons.Settings);

    companion object {
        fun fromRoute(route: String?): MainTab? = when (route) {
            // 对话详情页不在 tab 路由表里，但底部栏仍高亮「对话」、点它回选择页。
            "chat" -> CHAT
            else -> entries.firstOrNull { it.route == route }
        }
    }
}

/** 对话是否运行中（决定对话 tab 小点）。 */
internal fun isChatRunning(states: Map<String, AgentUIState>): Boolean =
    states.values.any { it is AgentUIState.Loading || it is AgentUIState.Streaming }

/**
 * 悬浮胶囊栏宽度：居中收窄、不贴边（参考视频里约占屏宽七成多的小胶囊），
 * 大屏封顶避免拉成一条长栏，小屏至少留 16dp 两侧边距。
 */
internal fun floatingNavBarWidth(screenWidth: Dp): Dp =
    // 极窄容器（分屏/小窗 <32dp）时可用宽钳到 0，宽度绝不为负。
    // 五栏后适当放宽：每栏仍留得下图标+两字标签，小屏仍留两侧边距。
    minOf(
        (screenWidth * 0.86f).coerceIn(272.dp, 340.dp),
        (screenWidth - 32.dp).coerceAtLeast(0.dp)
    )

/** 底部导航栏：三种风格统一悬浮居中胶囊，材质/选中态按外观设置区分。 */
@Composable
internal fun MainBottomBar(
    current: MainTab?,
    chatRunning: Boolean,
    style: NavBarStyle,
    onSelect: (MainTab) -> Unit,
    backdrop: com.kyant.backdrop.Backdrop? = null
) {
    // 全局开关强制主底部导航材质：全局 MIUI 优先，其次全局液态玻璃。
    val effectiveStyle = when {
        com.hulicode.core.theme.LocalMiuiGlobal.current -> NavBarStyle.MIUI
        com.hulicode.core.theme.LocalLiquidGlassGlobal.current -> NavBarStyle.LIQUID_GLASS
        else -> style
    }
    when (effectiveStyle) {
        NavBarStyle.LIQUID_GLASS -> {
            // 真液态玻璃：Backdrop 库采样页面背景折射（见 LiquidGlassBottomBar）。
            // backdrop 由 AppNavigation 在内容层录入；为空时退回普通胶囊不假装玻璃。
            if (backdrop != null) {
                LiquidGlassBottomBar(
                    current = current,
                    chatRunning = chatRunning,
                    backdrop = backdrop,
                    onSelect = onSelect
                )
            } else {
                FloatingCapsuleBottomBar(current, chatRunning, miui = false, onSelect)
            }
        }
        NavBarStyle.DEFAULT ->
            FloatingCapsuleBottomBar(current, chatRunning, miui = false, onSelect)
        NavBarStyle.MIUI ->
            FloatingCapsuleBottomBar(current, chatRunning, miui = true, onSelect)
    }
}

/**
 * 默认 / MIUI 悬浮胶囊：居中窄胶囊悬在页面内容上，白雾面 + 柔和阴影，
 * 选中项落在整格灰色椭圆 pill 里（图标+标签同在 pill 内），未选中为深色图标。
 * MIUI 差异：pill 用主题色浅底、标签加粗。点击无涟漪灰黑覆盖，只做按压缩放。
 */
@Composable
private fun FloatingCapsuleBottomBar(
    current: MainTab?,
    chatRunning: Boolean,
    miui: Boolean,
    onSelect: (MainTab) -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .width(floatingNavBarWidth(maxWidth))
                .height(62.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceIn(1f, 1.3f))
                .shadow(
                    elevation = if (miui) 1.dp else 14.dp,
                    shape = RoundedCornerShape(50),
                    ambientColor = Color.Black.copy(alpha = 0.18f),
                    spotColor = Color.Black.copy(alpha = 0.18f)
                )
                .clip(RoundedCornerShape(50))
                .background(
                    com.hulicode.core.ui.navBarContainerColor(
                        if (miui) com.hulicode.core.ui.FloatingTabBarStyle.MIUI
                        else com.hulicode.core.ui.FloatingTabBarStyle.DEFAULT,
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
                    )
                )
                // MIUI 无描边靠明度分层，与子导航一致。
                .then(
                    if (miui) Modifier else Modifier.border(
                        width = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(50)
                    )
                )
                .padding(4.dp)
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MainTab.entries.forEach { tab ->
                val selected = tab == current
                val interaction = remember(tab) { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val pressScale by animateFloatAsState(
                    targetValue = if (pressed) 0.92f else 1f,
                    label = "capsule-tab-press"
                )
                val pillColor by animateColorAsState(
                    targetValue = when {
                        !selected -> Color.Transparent
                        miui -> com.hulicode.core.ui.navBarPillColor(
                            com.hulicode.core.ui.FloatingTabBarStyle.MIUI, selected = true
                        )
                        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                    },
                    label = "capsule-tab-pill"
                )
                // MIUI 选中 onSurface 加粗、未选中 40%（miuix 口径）。
                val contentColor = when {
                    miui && selected -> MaterialTheme.colorScheme.onSurface
                    miui -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = pressScale
                            scaleY = pressScale
                        }
                        .clip(RoundedCornerShape(50))
                        .background(pillColor)
                        .selectable(
                            selected = selected,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab
                        ) { onSelect(tab) }
                        .semantics(mergeDescendants = true) {},
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically)
                ) {
                    TabIcon(tab, chatRunning, size = 23, tint = contentColor, decorative = true)
                    Text(
                        stringResource(tab.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = when {
                            selected && miui -> FontWeight.Bold
                            selected -> FontWeight.SemiBold
                            else -> FontWeight.Normal
                        },
                        color = contentColor,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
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

/** 首页：容器/SSH 状态与最近会话。 */
@Composable
internal fun HomeScreen(
    settingsViewModel: SettingsViewModel,
    agentViewModel: AIAgentViewModel,
    reselectSignal: Int = 0,
    onOpenSession: (String) -> Unit = {}
) {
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
            contentPadding = PaddingValues(
                    start = Spacing.lg,
                    end = Spacing.lg,
                    top = Spacing.lg,
                    bottom = Spacing.lg + com.hulicode.core.ui.LocalBottomBarClearance.current
                ),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            item { HomeFreeModelCard() }
            item { HomeEnvironmentCard(settingsViewModel) }
            item { HomeRecentSessionsCard(agentViewModel, onOpenSession) }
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
            // 图片与视频/音频/PDF 统一进编辑器媒体预览（含外部打开/分享），
            // 不再走旧全屏 ImageViewer；ImageViewer 仅保留聊天附件/ Markdown 图片。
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
        AppAlertDialog(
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
