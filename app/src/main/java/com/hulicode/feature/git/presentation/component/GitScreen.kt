package com.hulicode.feature.git.presentation.component
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.globalTopBarSurface

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import com.hulicode.core.ui.AppSecondaryButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.GitStatusColors
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.dialogTextFieldColors
import com.hulicode.core.ui.FloatingTabBar
import com.hulicode.core.ui.FloatingTabItem
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.core.ui.GitPlatformIcon
import com.hulicode.core.ui.openUrl
import com.hulicode.feature.git.domain.model.GitPlatform
import com.hulicode.feature.git.domain.model.GitRemoteInfo
import com.hulicode.feature.git.domain.model.GitRemoteUrlParser
import com.hulicode.feature.git.domain.model.GitStatus
import com.hulicode.feature.git.domain.model.GitTab
import com.hulicode.feature.git.presentation.GitViewModel
import com.hulicode.core.ui.FloatingTabBarClearance
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.Download
import compose.icons.feathericons.Folder
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.GitCommit
import compose.icons.feathericons.Key
import compose.icons.feathericons.Link
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.X
import compose.icons.feathericons.Zap
import kotlinx.coroutines.launch

private fun maskGitUrl(raw: String): String =
    raw.replace(Regex("://[^/@\\s]+@"), "://" + "***@")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitScreen(
    viewModel: GitViewModel,
    onNavigateToCredentials: () -> Unit,
    onNavigateBack: () -> Unit,
    onOpenFile: ((String) -> Unit)? = null,
    embedded: Boolean = false
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // toast → Snackbar 一次性消费。
    LaunchedEffect(state.toast) {
        state.toast?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeToast()
        }
    }

    var showCommitDialog by remember { mutableStateOf(false) }
    var showPullConfirm by remember { mutableStateOf(false) }
    var showMasterRenameConfirm by remember { mutableStateOf(false) }
    var showRepoMenu by remember { mutableStateOf(false) }
    var showRemotesSheet by remember { mutableStateOf(false) }

    // 三个 tab 的滚动状态统一提升到页面层，聚合出「是否正在滚动」用于底部 tab 栏滚动弱化。
    val statusListState = rememberLazyListState()
    val branchesListState = rememberLazyListState()
    val logListState = rememberLazyListState()

    val pagerState = rememberPagerState { GitTab.entries.size }

    val tabsScrolling by remember {
        derivedStateOf {
            statusListState.isScrollInProgress ||
                branchesListState.isScrollInProgress ||
                logListState.isScrollInProgress
        }
    }

    // diff 视图：独立全屏页，不进入下方 GitScreen 的 Scaffold，避免双层顶栏。
    if (state.diffVisible) {
        DiffViewerScreen(
            diffData = state.diffData,
            filePath = state.diffPath,
            onBack = { viewModel.clearDiff() },
            onOpenInEditor = onOpenFile
        )
        return
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            TopAppBar(
 modifier = Modifier.globalTopBarSurface(),
                title = {
                    Column {
                        Text(stringResource(R.string.git_title))
                        val currentRepo = state.currentRepo
                        if (currentRepo != null) {
                            Row(
                                modifier = Modifier.clickable { showRepoMenu = true },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val platform = state.platform
                                if (platform != null) {
                                    GitPlatformIcon(
                                        platformId = platform.platform.id,
                                        boxSize = 16,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                }
                                Text(
                                    text = if (platform != null) "${repoDisplayName(currentRepo)} · ${platform.platform.displayName}" else repoDisplayName(currentRepo),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    FeatherIcons.ChevronDown,
                                    contentDescription = stringResource(R.string.git_switch_repo),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            if (embedded) FeatherIcons.X else FeatherIcons.ArrowLeft,
                            contentDescription = stringResource(
                                if (embedded) R.string.common_close else R.string.common_back
                            )
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showRemotesSheet = true }, enabled = !state.notARepo) {
                        Icon(FeatherIcons.Link, contentDescription = stringResource(R.string.git_remotes_title))
                    }
                    IconButton(onClick = onNavigateToCredentials) {
                        Icon(FeatherIcons.Key, contentDescription = stringResource(R.string.git_credentials_and_identity))
                    }
                    IconButton(onClick = { viewModel.refresh() }, enabled = !state.busy) {
                        Icon(FeatherIcons.RefreshCw, contentDescription = stringResource(R.string.git_refresh))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState, modifier = Modifier.padding(bottom = FloatingTabBarClearance)) }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                state.notARepo -> NotARepoState(
                    busy = state.busy,
                    sessionId = state.sessionId,
                    sessionWorkspaceRoot = state.sessionWorkspaceRoot,
                    onInit = viewModel::initRepo,
                    onClone = viewModel::cloneRepo,
                    onPickExisting = viewModel::showRepoPicker
                )
                else -> Column(modifier = Modifier.fillMaxSize()) {
                    RepoInfoBanner(
                        platform = state.platform,
                        currentBranch = state.currentBranch,
                        sharedRepoCount = state.sharedRepoCount,
                        onOpenUrl = { url -> openUrl(context, url) }
                    )
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize()
                    ) { page ->
                    when (GitTab.entries[page]) {
                        GitTab.STATUS -> StatusTab(
                            status = state.status,
                            busy = state.busy,
                            hasRemote = state.hasRemote,
                            hasIdentity = state.hasIdentity,
                            stashes = state.stashes,
                            stashesLoading = state.stashesLoading,
                            untrackedDirFiles = state.untrackedDirFiles,
                            untrackedDirLoading = state.untrackedDirLoading,
                            listState = statusListState,
                            onStage = viewModel::stage,
                            onUnstage = viewModel::unstage,
                            onStageAll = viewModel::stageAll,
                            onUnstageAll = viewModel::unstageAll,
                            onCommit = { showCommitDialog = true },
                            onPull = {
                                if (state.status?.hasChanges == true) showPullConfirm = true else viewModel.pull()
                            },
                            onPush = { viewModel.push(onPromptRenameMaster = { showMasterRenameConfirm = true }) },
                            onFileDiff = viewModel::loadWorktreeDiff,
                            onStagedFileDiff = viewModel::loadStagedDiff,
                            onUntrackedDiff = viewModel::loadUntrackedDiff,
                            onRevert = viewModel::revertFile,
                            onRevertAll = viewModel::revertAllUnstaged,
                            onDeleteUntracked = viewModel::deleteUntracked,
                            onToggleUntrackedDir = viewModel::toggleUntrackedDir,
                            onCopyPath = { path ->
                                scope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("git-path", path)))
                                    snackbarHostState.showSnackbar(context.getString(R.string.git_toast_path_copied))
                                }
                            },
                            onStashOpen = viewModel::loadStashes,
                            onStashSave = viewModel::stashSave,
                            onStashPop = viewModel::stashPop,
                            onStashApply = viewModel::stashApply,
                            onStashDrop = viewModel::stashDrop,
                            onStashClear = viewModel::stashClear,
                            onAbortMerge = viewModel::abortMerge,
                            onAddToGitignore = viewModel::addToGitignore
                        )
                        GitTab.BRANCHES -> BranchesTab(
                            branches = state.branches,
                            tags = state.tags,
                            branchesLoading = state.branchesLoading,
                            branchesLoaded = state.branchesLoaded,
                            checkoutLoading = state.checkoutLoading,
                            listState = branchesListState,
                            onLoadBranches = viewModel::loadBranches,
                            onCheckout = viewModel::checkoutBranch,
                            onCreateBranch = viewModel::createBranch,
                            onDeleteBranch = viewModel::deleteBranch,
                            onDeleteRemoteBranch = viewModel::deleteRemoteBranch,
                            onRenameBranch = viewModel::renameBranch,
                            onMergeBranch = viewModel::mergeBranch,
                            onCreateTag = viewModel::createTag,
                            onDeleteTag = viewModel::deleteTag
                        )
                        GitTab.LOG -> LogTab(
                            graph = state.graph,
                            commitFiles = state.commitFiles,
                            loadingCommit = state.loadingCommit,
                            graphLoadingMore = state.graphLoadingMore,
                            listState = logListState,
                            detailHash = state.commitDetailHash,
                            onOpenCommit = viewModel::openCommitDetail,
                            onCloseCommit = viewModel::closeCommitDetail,
                            onFileDiff = viewModel::loadCommitFileDiff,
                            onLoadMore = viewModel::loadMoreCommits,
                            onCreateBranchAtCommit = { name, hash -> viewModel.createBranch(name, hash, false) },
                            onCreateTagAtCommit = { name, hash -> viewModel.createTag(name, hash) },
                            onResetToCommit = { hash, mode -> viewModel.resetToCommit(hash, mode) },
                            commitWebUrl = { hash -> state.platform?.commitUrl(hash) },
                            onOpenUrl = { url -> openUrl(context, url) }
                        )
                    }
                }
                }
            }
        }

        // 底部渐变蒙版 + 悬浮 tab 组：内容可滚动到屏幕底部穿过 tab 栏，被渐变遮罩（同主页输入框）。
        // 仅仓库态显示：加载中/非仓库态时 HorizontalPager 未组合，点击 tab 无内容可切换。
        if (!state.loading && !state.notARepo) {
            FloatingTabBar(
                pagerState = pagerState,
                items = listOf(
                    FloatingTabItem(FeatherIcons.Activity, stringResource(R.string.git_tab_status)),
                    FloatingTabItem(FeatherIcons.GitBranch, stringResource(R.string.git_tab_branches)),
                    FloatingTabItem(FeatherIcons.GitCommit, stringResource(R.string.git_tab_commits))
                ),
                maskColor = settingsPageBackground(),
                isScrolling = tabsScrolling,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }
    }

    if (state.repoPickerVisible) {
        RepoPickerSheet(
            workspaceRoot = state.workspaceRoot,
            subdirs = state.subdirs,
            repos = state.pickerCandidates,
            scanning = state.pickerScanning,
            currentRepo = state.currentRepo,
            primaryRepo = state.sessionRepoPath,
            extraRepoPaths = state.extraRepoPaths,
            onSelect = viewModel::switchRepo,
            onToggleExtra = viewModel::toggleExtraRepo,
            onPromote = viewModel::promoteRepo,
            onDismiss = viewModel::hideRepoPicker
        )
    }

    if (showRepoMenu) {
        RepoMenuSheet(
            state = state,
            onDismiss = { showRepoMenu = false },
            onViewRepo = { path ->
                showRepoMenu = false
                viewModel.viewBoundRepo(path)
            },
            onChangeRepo = {
                showRepoMenu = false
                viewModel.showRepoPicker()
            },
            onManageRemotes = {
                showRepoMenu = false
                showRemotesSheet = true
            },
            onUnbind = {
                showRepoMenu = false
                viewModel.requestUnbind()
            }
        )
    }

    if (state.showUnbindConfirm) {
        AppAlertDialog(
            onDismissRequest = viewModel::dismissUnbind,
            title = { Text(stringResource(R.string.git_unbind_confirm_title)) },
            text = { Text(stringResource(R.string.git_unbind_confirm_desc, state.currentRepo ?: state.sessionRepoPath.orEmpty())) },
            confirmButton = {
                AppTextButton(onClick = { viewModel.confirmUnbind() }) {
                    Text(stringResource(R.string.git_unbind), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                AppTextButton(onClick = viewModel::dismissUnbind) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showRemotesSheet) {
        RemotesSheet(
            remotes = state.remotes,
            onAdd = {
                showRemotesSheet = false
                viewModel.showRemoteEditor(null)
            },
            onEdit = { remote ->
                showRemotesSheet = false
                viewModel.showRemoteEditor(remote)
            },
            onDelete = { remote -> viewModel.deleteRemote(remote.name) },
            onDismiss = { showRemotesSheet = false }
        )
    }

    if (state.remoteEditorVisible) {
        RemoteEditorDialog(
            initial = state.editingRemote,
            existingNames = state.remotes.map { it.name },
            onDismiss = viewModel::hideRemoteEditor,
            onSave = { name, url -> viewModel.saveRemote(name, url) }
        )
    }

    if (state.pushRemotePickerVisible) {
        AppAlertDialog(
            onDismissRequest = viewModel::hidePushRemotePicker,
            title = { Text(stringResource(R.string.git_push_choose_remote)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    state.remotes.forEach { remote ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { viewModel.choosePushRemote(remote.name) }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            GitPlatformIcon(platformId = remote.platform.id, boxSize = 28, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(Spacing.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(remote.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(maskGitUrl(remote.url), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                AppTextButton(onClick = viewModel::hidePushRemotePicker) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (state.accountPickerVisible) {
        AppAlertDialog(
            onDismissRequest = viewModel::hideAccountPicker,
            title = { Text(stringResource(R.string.credential_platform_match_pick, state.accountPickerHost)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    state.accountPickerCandidates.forEach { cred ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { viewModel.chooseAccount(cred.id) }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            GitPlatformIcon(platformId = cred.platformId, boxSize = 28, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(Spacing.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(cred.username, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    text = cred.host + (if (cred.token.isNotBlank()) " · ${cred.maskedToken}" else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                AppTextButton(onClick = viewModel::hideAccountPicker) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showPullConfirm) {
        AppAlertDialog(
            onDismissRequest = { showPullConfirm = false },
            title = { Text(stringResource(R.string.git_pull)) },
            text = { Text(stringResource(R.string.git_pull_dirty_confirm)) },
            confirmButton = {
                AppTextButton(onClick = {
                    showPullConfirm = false
                    viewModel.pull()
                }) { Text(stringResource(R.string.git_pull_continue)) }
            },
            dismissButton = {
                AppTextButton(onClick = { showPullConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showMasterRenameConfirm) {
        AppAlertDialog(
            onDismissRequest = { showMasterRenameConfirm = false },
            title = { Text(stringResource(R.string.git_push_master_confirm_title)) },
            text = { Text(stringResource(R.string.git_push_master_confirm_desc)) },
            confirmButton = {
                AppTextButton(onClick = {
                    showMasterRenameConfirm = false
                    viewModel.pushRenameMasterToMain()
                }) { Text(stringResource(R.string.git_push_rename_to_main)) }
            },
            dismissButton = {
                Row {
                    AppTextButton(onClick = { showMasterRenameConfirm = false }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    AppTextButton(onClick = {
                        showMasterRenameConfirm = false
                        viewModel.pushDirectly()
                    }) { Text(stringResource(R.string.git_push_keep_master)) }
                }
            }
        )
    }

    if (showCommitDialog) {
        CommitDialog(
            isGenerating = state.generatingCommitMessage,
            onDismiss = { showCommitDialog = false },
            onGenerateAiMessage = viewModel::generateCommitMessage,
            onConfirm = { msg, amend ->
                showCommitDialog = false
                viewModel.commit(msg, amend)
            }
        )
    }
}

@Composable
internal fun StatusMetric(label: String, count: Int, color: Color, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.semanticColors.mutedSurface,
        shape = RoundedCornerShape(Radius.md),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm)) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.titleMedium,
                color = color,
                fontFamily = FontFamily.Monospace,
                maxLines = 1
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

/**
 * 状态码 → 配色（容器色 + 前景色）。
 *
 * 与多数 Git 客户端约定一致：新增=绿、修改=琥珀、删除=红、重命名/复制=蓝、未跟踪=灰、
 * 冲突=紫红、类型变更=青。仅取首字符判定，porcelain 的 X/Y 两列统一映射。
 * 前景色根据背景亮度自适应，避免浅灰等高明度背景配白字导致对比度不足。
 */
private fun statusColor(code: String): Pair<Color, Color> {
    val bg = when (code.firstOrNull()) {
        'A' -> GitStatusColors.Added            // 新增
        'M' -> GitStatusColors.Modified         // 修改
        'D' -> GitStatusColors.Deleted          // 删除
        'R', 'C' -> GitStatusColors.Renamed     // 重命名/复制
        '?' -> GitStatusColors.Untracked        // 未跟踪
        'U' -> GitStatusColors.Conflict         // 冲突
        'T' -> GitStatusColors.TypeChanged      // 类型变更
        else -> GitStatusColors.Default         // 兜底
    }
    val fg = if (bg.luminance() > 0.45f) Color(0xFF0F172A) else Color.White
    return bg to fg
}

@Composable
internal fun StatusChip(text: String) {
    val (bg, fg) = statusColor(text)
    Surface(
        color = bg,
        shape = RoundedCornerShape(Radius.pill),
        modifier = Modifier.size(width = 32.dp, height = 20.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text.take(2),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = fg
            )
        }
    }
}

@Composable
internal fun EmptyState(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 非仓库态：文案 + 「初始化 Git 仓库」/「克隆远程仓库」/「选择已有仓库」按钮（成功后自动刷新进仓库态）。 */
@Composable
private fun NotARepoState(
    busy: Boolean,
    sessionId: String?,
    sessionWorkspaceRoot: String,
    onInit: () -> Unit,
    onClone: (String) -> Unit,
    onPickExisting: () -> Unit
) {
    var showCloneDialog by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        ) {
            Text(
                stringResource(R.string.git_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                stringResource(R.string.git_empty_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (sessionWorkspaceRoot.isNotBlank()) {
                Text(
                    text = sessionWorkspaceRoot,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (busy) {
                Spacer(Modifier.height(Spacing.sm))
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                Text(
                    stringResource(R.string.git_cloning_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppSecondaryButton(onClick = onInit, enabled = !sessionId.isNullOrBlank()) {
                        Icon(FeatherIcons.GitBranch, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.git_init_repo))
                    }
                    AppSecondaryButton(onClick = { showCloneDialog = true }, enabled = !sessionId.isNullOrBlank()) {
                        Icon(FeatherIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.git_clone_repo))
                    }
                }
                AppSecondaryButton(onClick = onPickExisting, enabled = !sessionId.isNullOrBlank()) {
                    Icon(FeatherIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(stringResource(R.string.git_pick_existing_repo))
                }
            }
        }
    }

    if (showCloneDialog) {
        CloneRepoDialog(
            targetHint = sessionWorkspaceRoot,
            onDismiss = { showCloneDialog = false },
            onConfirm = { url ->
                showCloneDialog = false
                onClone(url)
            }
        )
    }
}

/** 仓库路径 → 显示名（最后一段路径；根目录用完整路径）。 */
private fun repoDisplayName(path: String): String =
    path.trimEnd('/').substringAfterLast('/').ifBlank { path }

/** 显示名：工作区名/子目录名（如 default/git1）；工作区根本身只显示工作区名。 */
private fun repoDisplayPath(path: String, workspaceRoot: String): String {
    val rootName = workspaceRoot.trimEnd('/').substringAfterLast('/')
    val relative = path.removePrefix(workspaceRoot.trimEnd('/')).trimStart('/')
    return if (relative.isBlank()) rootName else "$rootName/$relative"
}

/**
 * 仓库选择弹窗：列出工作区根与其一层直接子目录，Git 仓库可点选，非 Git 目录灰显并标注。
 * 既用于多仓库切换（顶栏入口），也用于非仓库态「选择已有仓库」，能看到实际扫描范围。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RepoPickerSheet(
    workspaceRoot: String,
    subdirs: List<String>,
    repos: List<String>,
    scanning: Boolean,
    currentRepo: String?,
    primaryRepo: String?,
    extraRepoPaths: List<String>,
    onSelect: (String) -> Unit,
    onToggleExtra: (String) -> Unit,
    onPromote: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val entries = remember(workspaceRoot, repos, subdirs) {
        (repos + subdirs).distinct().ifEmpty { listOfNotNull(workspaceRoot.takeIf { it.isNotBlank() }) }
    }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.git_repo_selector_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.xs)
            )
            Text(
                text = stringResource(R.string.git_bind_multi_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md)
            )
            if (scanning) {
                Row(
                    modifier = Modifier.padding(vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.git_pick_existing_scanning),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.git_pick_existing_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.md)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    items(entries, key = { it }) { path ->
                        RepoPickerRow(
                            path = path,
                            workspaceRoot = workspaceRoot,
                            isRepo = path in repos,
                            isSelected = path == currentRepo,
                            isPrimary = path == primaryRepo,
                            isExtraBound = path in extraRepoPaths,
                            onClick = { onSelect(path) },
                            onToggleExtra = { onToggleExtra(path) },
                            onPromote = { onPromote(path) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RepoPickerRow(
    path: String,
    workspaceRoot: String,
    isRepo: Boolean,
    isSelected: Boolean,
    isPrimary: Boolean,
    isExtraBound: Boolean,
    onClick: () -> Unit,
    onToggleExtra: () -> Unit,
    onPromote: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .then(if (isRepo) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            FeatherIcons.Folder,
            contentDescription = null,
            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.md))
        Text(
            text = repoDisplayPath(path, workspaceRoot),
            style = MaterialTheme.typography.bodyLarge,
            color = when {
                isSelected -> MaterialTheme.colorScheme.primary
                isRepo -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!isRepo) {
            Text(
                text = stringResource(R.string.git_repo_not_repo),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else if (isPrimary) {
            Text(
                text = stringResource(R.string.git_primary_repo),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold
            )
        } else {
            if (isExtraBound) {
                AppTextButton(onClick = onPromote) {
                    Text(stringResource(R.string.git_promote_primary))
                }
            }
            AppTextButton(onClick = onToggleExtra) {
                Text(
                    stringResource(
                        if (isExtraBound) R.string.git_unbind_extra else R.string.git_bind_extra
                    )
                )
            }
        }
    }
}

@Composable
private fun CloneRepoDialog(
    targetHint: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var url by remember { mutableStateOf("") }
    val parsed = remember(url) { GitRemoteUrlParser.parse(url) }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.git_clone_dialog_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    text = stringResource(R.string.git_clone_desc_session),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.git_clone_platform_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (targetHint.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.git_clone_target_hint, targetHint),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AppTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = stringResource(R.string.git_clone_url_label),
                    placeholder = "https://gitee.com/owner/repo.git",
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = dialogTextFieldColors()
                )
                if (parsed != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        GitPlatformIcon(platformId = parsed.platform.id, boxSize = 24, modifier = Modifier.size(24.dp))
                        Text(
                            text = if (parsed.platform == GitPlatform.GENERIC) {
                                stringResource(R.string.git_remote_detected_generic, parsed.host)
                            } else {
                                stringResource(R.string.git_remote_detected, parsed.platform.displayName, "${parsed.owner}/${parsed.repoName}")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = {
                    val trimmed = url.trim()
                    if (trimmed.isNotEmpty()) onConfirm(trimmed)
                },
                enabled = url.trim().isNotEmpty()
            ) {
                Text(stringResource(R.string.git_action_clone))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@Composable
private fun CommitDialog(
    isGenerating: Boolean,
    onDismiss: () -> Unit,
    onGenerateAiMessage: ((String) -> Unit) -> Unit,
    onConfirm: (String, Boolean) -> Unit
) {
    var message by remember { mutableStateOf("") }
    var amend by remember { mutableStateOf(false) }
    val commitTypes = remember {
        listOf("feat", "fix", "refactor", "chore", "docs", "style", "perf", "test")
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.git_commit_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                // AI 生成按钮置于标题栏右侧，如同工具栏动作，轻量精致
                Surface(
                    color = if (isGenerating) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(Radius.pill),
                    modifier = Modifier.clickable(enabled = !isGenerating) {
                        onGenerateAiMessage { message = it }
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (isGenerating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 1.8.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.git_commit_generating),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            Icon(
                                FeatherIcons.Zap,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.git_commit_ai_generate),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                // 快捷前缀 Chip 胶囊列表（带微边框与圆角，选中/匹配当前前缀时高亮）
                val chipScrollState = rememberScrollState()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(chipScrollState),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    commitTypes.forEach { type ->
                        val isCurrentType = message.startsWith("$type:") || message.startsWith("$type(")
                        val chipBg = if (isCurrentType) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        val chipFg = if (isCurrentType) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant
                        val borderStroke = if (isCurrentType) null
                        else androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                        Surface(
                            color = chipBg,
                            shape = RoundedCornerShape(Radius.pill),
                            border = borderStroke,
                            modifier = Modifier.clickable {
                                val prefix = "$type: "
                                message = if (message.contains(": ")) {
                                    prefix + message.substringAfter(": ")
                                } else {
                                    prefix + message
                                }
                            }
                        ) {
                            Text(
                                text = type,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (isCurrentType) FontWeight.SemiBold else FontWeight.Normal,
                                color = chipFg,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }

                // 提交信息输入框
                AppTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = stringResource(R.string.git_commit_message),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    minLines = 3,
                    colors = dialogTextFieldColors()
                )

                // 底部轻量设置栏：amend 开关
                Surface(
                    color = MaterialTheme.semanticColors.mutedSurface,
                    shape = RoundedCornerShape(Radius.md),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { amend = !amend }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = stringResource(R.string.git_commit_amend),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        com.hulicode.core.ui.AppSwitch(
                            checked = amend,
                            onCheckedChange = { amend = it }
                        )
                    }
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = { if (message.isNotBlank()) onConfirm(message.trim(), amend) },
                enabled = message.isNotBlank() && !isGenerating
            ) { Text(stringResource(R.string.git_action_commit)) }
        },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun RepoInfoBanner(
    platform: com.hulicode.feature.git.domain.model.GitRemoteRef?,
    currentBranch: String,
    sharedRepoCount: Int,
    onOpenUrl: (String) -> Unit
) {
    if (platform == null && sharedRepoCount <= 0) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        if (sharedRepoCount > 0) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                shape = RoundedCornerShape(Radius.md),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.git_shared_repo_warning, sharedRepoCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 6.dp)
                )
            }
        }
        if (platform != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                GitPlatformIcon(platformId = platform.platform.id, boxSize = 22, modifier = Modifier.size(22.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = platform.platform.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${platform.owner}/${platform.repoName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                AppTextButton(onClick = { onOpenUrl(platform.repositoryUrl) }) {
                    Text(stringResource(R.string.git_open_in_browser), style = MaterialTheme.typography.labelSmall)
                }
                val branchUrl = platform.branchUrl(currentBranch)
                if (branchUrl != null && currentBranch.isNotBlank()) {
                    AppTextButton(onClick = { onOpenUrl(branchUrl) }) {
                        Text(stringResource(R.string.git_open_branch_in_browser), style = MaterialTheme.typography.labelSmall)
                    }
                }
                val mrUrl = platform.mergeRequestUrl(currentBranch, platform.platform.defaultBranch)
                if (mrUrl != null && currentBranch.isNotBlank() && currentBranch != platform.platform.defaultBranch) {
                    AppTextButton(onClick = { onOpenUrl(mrUrl) }) {
                        Text(stringResource(R.string.git_create_merge_request), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RepoMenuSheet(
    state: GitViewModel.GitUiState,
    onDismiss: () -> Unit,
    onViewRepo: (String) -> Unit,
    onChangeRepo: () -> Unit,
    onManageRemotes: () -> Unit,
    onUnbind: () -> Unit
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = state.currentRepo.orEmpty().substringAfterLast('/').ifBlank { stringResource(R.string.git_repo_selector_title) },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = state.currentRepo.orEmpty(),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val remote = state.remotes.firstOrNull { it.name == "origin" } ?: state.remotes.firstOrNull()
            if (remote != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    GitPlatformIcon(platformId = remote.platform.id, boxSize = 24, modifier = Modifier.size(24.dp))
                    Text(
                        text = "${remote.platformName} · ${maskGitUrl(remote.url)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (state.sharedRepoCount > 0) {
                Text(
                    text = stringResource(R.string.git_shared_repo_warning, state.sharedRepoCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
            // 本对话绑定的全部仓库：点任意一个切换 Git 页查看，主仓库有标记。
            val boundRepos = (listOfNotNull(state.sessionRepoPath) + state.extraRepoPaths).distinct()
            if (boundRepos.size > 1) {
                Text(
                    text = stringResource(R.string.git_bound_repos_title, boundRepos.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(color = MaterialTheme.semanticColors.mutedSurface, shape = RoundedCornerShape(Radius.md)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        boundRepos.forEach { repo ->
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { onViewRepo(repo) }
                                    .padding(Spacing.md),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = repoDisplayPath(repo, state.workspaceRoot),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (repo == state.currentRepo) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    fontWeight = if (repo == state.currentRepo) {
                                        FontWeight.SemiBold
                                    } else {
                                        FontWeight.Normal
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (repo == state.sessionRepoPath) {
                                    Text(
                                        text = stringResource(R.string.git_primary_repo),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Surface(color = MaterialTheme.semanticColors.mutedSurface, shape = RoundedCornerShape(Radius.md)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.git_add_bound_repo),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onChangeRepo).padding(Spacing.md)
                    )
                    Text(
                        text = stringResource(R.string.git_change_repo),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onChangeRepo).padding(Spacing.md)
                    )
                    Text(
                        text = stringResource(R.string.git_remotes_title),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onManageRemotes).padding(Spacing.md)
                    )
                    Text(
                        text = stringResource(R.string.git_unbind),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = onUnbind).padding(Spacing.md)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemotesSheet(
    remotes: List<GitRemoteInfo>,
    onAdd: () -> Unit,
    onEdit: (GitRemoteInfo) -> Unit,
    onDelete: (GitRemoteInfo) -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.git_remotes_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            if (remotes.isEmpty()) {
                Text(
                    text = stringResource(R.string.git_pick_repo_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(remotes, key = { it.name }) { remote ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            GitPlatformIcon(platformId = remote.platform.id, boxSize = 30, modifier = Modifier.size(30.dp))
                            Spacer(Modifier.width(Spacing.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(remote.name + " · " + remote.platformName, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = maskGitUrl(remote.url),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            AppTextButton(onClick = { onEdit(remote) }) {
                                Text(stringResource(R.string.common_edit), style = MaterialTheme.typography.labelSmall)
                            }
                            IconButton(onClick = { onDelete(remote) }) {
                                Icon(FeatherIcons.Trash2, contentDescription = stringResource(R.string.common_delete))
                            }
                        }
                    }
                }
            }
            AppSecondaryButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.git_remote_add))
            }
        }
    }
}

@Composable
private fun RemoteEditorDialog(
    initial: GitRemoteInfo?,
    existingNames: List<String>,
    onDismiss: () -> Unit,
    onSave: (name: String, url: String) -> Unit
) {
    val initialParsed = remember(initial) { initial?.let { GitRemoteUrlParser.parse(it.url) } }
    var name by remember(initial) { mutableStateOf(initial?.name ?: if ("origin" !in existingNames) "origin" else "mirror") }
    var platformId by remember(initial) { mutableStateOf(initialParsed?.platform?.id ?: "github") }
    var host by remember(initial) { mutableStateOf(initialParsed?.host ?: "github.com") }
    var port by remember(initial) { mutableStateOf(initialParsed?.port?.toString().orEmpty()) }
    var owner by remember(initial) { mutableStateOf(initialParsed?.owner.orEmpty()) }
    var repo by remember(initial) { mutableStateOf(initialParsed?.repoName.orEmpty()) }
    var url by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    val parsedUrl = remember(url) { GitRemoteUrlParser.parse(url) }
    val effectivePlatform = GitPlatform.entries.firstOrNull { it.id == platformId } ?: GitPlatform.GITHUB

    fun buildUrl(): String? {
        val p = GitPlatform.entries.firstOrNull { it.id == platformId } ?: GitPlatform.GENERIC
        val hostValue = host.trim().ifBlank { p.defaultHost }
        return GitRemoteUrlParser.buildHttpsUrl(p, hostValue, port.trim().toIntOrNull(), owner, repo)
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(if (initial == null) R.string.git_remote_add else R.string.git_remote_edit),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                AppTextField(
                    value = url,
                    onValueChange = { value ->
                        url = value
                        GitRemoteUrlParser.parse(value)?.let { ref ->
                            platformId = ref.platform.id
                            host = ref.host
                            port = ref.port?.toString().orEmpty()
                            owner = ref.owner
                            repo = ref.repoName
                        }
                    },
                    label = stringResource(R.string.git_remote_url_label),
                    placeholder = stringResource(R.string.git_remote_url_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                if (parsedUrl != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        GitPlatformIcon(platformId = parsedUrl.platform.id, boxSize = 22, modifier = Modifier.size(22.dp))
                        Text(
                            text = if (parsedUrl.platform == GitPlatform.GENERIC) {
                                stringResource(R.string.git_remote_detected_generic, parsedUrl.host)
                            } else {
                                stringResource(R.string.git_remote_detected, parsedUrl.platform.displayName, "${parsedUrl.owner}/${parsedUrl.repoName}")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Text(stringResource(R.string.git_remote_platform), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    GitPlatform.entries.forEach { platform ->
                        val selected = platformId == platform.id
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(Radius.pill),
                            modifier = Modifier.clickable {
                                platformId = platform.id
                                if (host.isBlank() || GitPlatform.entries.any { it.defaultHost == host }) {
                                    host = platform.defaultHost
                                }
                            }
                        ) {
                            Text(
                                text = platform.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.git_remote_name),
                    placeholder = stringResource(R.string.git_remote_name_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                if (effectivePlatform != GitPlatform.GENERIC) {
                    AppTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = stringResource(R.string.credential_host),
                        placeholder = effectivePlatform.defaultHost,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = dialogTextFieldColors()
                    )
                    AppTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        label = stringResource(R.string.git_remote_port),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = dialogTextFieldColors()
                    )
                }
                AppTextField(
                    value = owner,
                    onValueChange = { owner = it },
                    label = stringResource(R.string.git_remote_owner),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = repo,
                    onValueChange = { repo = it },
                    label = stringResource(R.string.git_remote_repo_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                AppTextButton(onClick = { buildUrl()?.let { url = it } }, enabled = owner.isNotBlank() && repo.isNotBlank()) {
                    Text(stringResource(R.string.git_remote_build_url))
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = { onSave(name.trim(), url.trim()) },
                enabled = url.isNotBlank() || (owner.isNotBlank() && repo.isNotBlank())
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}
