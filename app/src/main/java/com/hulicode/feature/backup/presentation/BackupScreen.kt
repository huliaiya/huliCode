package com.hulicode.feature.backup.presentation
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.globalTopBarSurface

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import com.hulicode.core.ui.AppCheckbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AppSecondaryButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.FloatingTabBar
import com.hulicode.core.ui.FloatingTabItem
import com.hulicode.core.ui.SwipeToDeleteRow
import com.hulicode.core.ui.dialogTextFieldColors
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.backup.domain.AutoBackupSettings
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.ConflictPolicy
import com.hulicode.feature.backup.domain.ImportPreview
import com.hulicode.feature.backup.domain.RestoreCategory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.hulicode.feature.backup.domain.RestoreStats
import com.hulicode.feature.backup.domain.SessionImportPreview
import com.hulicode.feature.backup.domain.SessionImportResult
import com.hulicode.feature.backup.domain.WorkspaceBackupMeta
import com.hulicode.feature.backup.domain.remote.BackupTarget
import com.hulicode.feature.backup.domain.remote.BackupTargetType
import com.hulicode.core.plugin.PluginUiEntry
import com.hulicode.core.ui.pluginPageIcon
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsEmptyState
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.core.ui.FloatingTabBarClearance
import compose.icons.FeatherIcons
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Download
import compose.icons.feathericons.DownloadCloud
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Server
import compose.icons.feathericons.Upload
import compose.icons.feathericons.UploadCloud
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 备份与还原整页：底部悬浮 tab 分「本地备份 / 网络备份」两页。
 *
 * 本地页 = 导出数据范围配置 + 导出/导入；网络页 = 备份目标列表（卡片）+ 上传/恢复，新增入口在右上角。
 * 与「连接与同步」「Git」同款：Scaffold + TopAppBar + HorizontalPager + FloatingTabBar。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupScreen(
    viewModel: BackupViewModel,
    onNavigateBack: () -> Unit,
    pluginDataEntries: List<PluginUiEntry> = emptyList(),
    backupGrantedPluginIds: Set<String> = emptySet(),
    languageTag: String = ""
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val disabledPluginDataKeys by viewModel.disabledPluginDataKeys.collectAsStateWithLifecycle()
    val selectedPluginIds = remember(pluginDataEntries, backupGrantedPluginIds, disabledPluginDataKeys) {
        pluginDataEntries
            .filter { it.pluginId in backupGrantedPluginIds && it.key !in disabledPluginDataKeys }
            .map { it.pluginId }
            .toSet()
    }

    val exportOptions by viewModel.exportOptions.collectAsStateWithLifecycle()
    val targets by viewModel.targets.collectAsStateWithLifecycle()
    val networkState by viewModel.networkState.collectAsStateWithLifecycle()
    val backupProgress by viewModel.backupProgress.collectAsStateWithLifecycle()
    val autoBackupSettings by viewModel.autoBackupSettings.collectAsStateWithLifecycle()
    val autoBackupDirLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
            viewModel.saveAutoBackupSettings(autoBackupSettings.copy(directoryUri = uri.toString(), enabled = true))
        }
    }

    val pagerState = rememberPagerState(initialPage = 0) { 2 }
    val localScrollState = rememberScrollState()
    val networkScrollState = rememberScrollState()
    val tabsScrolling by remember {
        derivedStateOf { localScrollState.isScrollInProgress || networkScrollState.isScrollInProgress }
    }

    var password by remember { mutableStateOf("") }
    var pendingAction by remember { mutableStateOf<PendingAction?>(null) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingSessionImportUri by remember { mutableStateOf<Uri?>(null) }
    var retryKind by remember { mutableStateOf<PasswordRetryKind?>(null) }

    var editingTarget by remember { mutableStateOf<BackupTarget?>(null) }
    var showTargetSheet by remember { mutableStateOf(false) }
    var targetToDelete by remember { mutableStateOf<BackupTarget?>(null) }
    var uploadTarget by remember { mutableStateOf<BackupTarget?>(null) }
    var uploadPassword by remember { mutableStateOf("") }
    var restoreTarget by remember { mutableStateOf<BackupTarget?>(null) }
    var restoreName by remember { mutableStateOf<String?>(null) }
    var restorePassword by remember { mutableStateOf("") }
    var networkWorkingTextRes by remember { mutableStateOf(R.string.backup_net_loading) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            // 从 ViewModel 读：SAF 选择器导致 Activity 重建后仍保留用户填的口令与选项
            val pw = viewModel.pendingExportPassword
            val opts = viewModel.pendingExportOptions
            val pluginIds = viewModel.pendingExportPluginIds
            viewModel.pendingExportPassword = ""
            scope.launch {
                val os = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openOutputStream(uri) }.getOrNull()
                }
                if (os != null) {
                    viewModel.export(pw, opts, os, pluginIds)
                } else {
                    Toast.makeText(context, context.getString(R.string.backup_write_failed, uri.toString()), Toast.LENGTH_LONG).show()
                    viewModel.reset()
                }
            }
        } else {
            viewModel.reset()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            pendingAction = null
            return@rememberLauncherForActivityResult
        }
        pendingImportUri = uri
    }

    val sessionsExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            val pw = viewModel.pendingSessionsExportPassword
            viewModel.pendingSessionsExportPassword = ""
            scope.launch {
                val os = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openOutputStream(uri) }.getOrNull()
                }
                if (os != null) {
                    viewModel.exportSessions(pw, os)
                } else {
                    Toast.makeText(context, context.getString(R.string.backup_write_failed, uri.toString()), Toast.LENGTH_LONG).show()
                    viewModel.reset()
                }
            }
        } else {
            viewModel.reset()
        }
    }

    val sessionsImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            pendingAction = null
            pendingSessionImportUri = null
            return@rememberLauncherForActivityResult
        }
        pendingSessionImportUri = uri
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            TopAppBar(
 modifier = Modifier.globalTopBarSurface(),
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                title = { Text(stringResource(R.string.settings_backup)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (pagerState.currentPage == 1) {
                        IconButton(onClick = {
                            editingTarget = null
                            showTargetSheet = true
                        }) {
                            Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.backup_net_add_target))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                if (page == 0) {
                    LocalBackupTab(
                        scrollState = localScrollState,
                        exportOptions = exportOptions,
                        onUpdateOptions = viewModel::updateExportOptions,
                        working = state is BackupState.Working,
                        onExport = { pendingAction = PendingAction.ExportPassword },
                        onImport = {
                            pendingAction = PendingAction.Import
                            importLauncher.launch(arrayOf("application/octet-stream", "application/gzip", "*/*"))
                        },
                        onExportSessions = { pendingAction = PendingAction.SessionsExportPassword },
                        onImportSessions = {
                            pendingAction = PendingAction.SessionsImportPassword
                            sessionsImportLauncher.launch(arrayOf("application/octet-stream", "application/gzip", "*/*"))
                        },
                        pluginDataEntries = pluginDataEntries,
                        backupGrantedPluginIds = backupGrantedPluginIds,
                        disabledPluginDataKeys = disabledPluginDataKeys,
                        languageTag = languageTag,
                        onTogglePluginData = viewModel::setPluginDataSelected,
                        autoBackupSettings = autoBackupSettings,
                        onUpdateAutoBackupSettings = viewModel::saveAutoBackupSettings,
                        onChooseAutoBackupDirectory = { autoBackupDirLauncher.launch(null) },
                        onRunAutoBackupNow = viewModel::runAutoBackupNow,
                        onSetAutoBackupPassword = viewModel::setAutoBackupPassword,
                        onClearAutoBackupPassword = viewModel::clearAutoBackupPassword
                    )
                } else {
                    NetworkBackupTab(
                        scrollState = networkScrollState,
                        targets = targets,
                        working = state is BackupState.Working || networkState is NetworkBackupState.Working,
                        onEdit = {
                            editingTarget = it
                            showTargetSheet = true
                        },
                        onDelete = { targetToDelete = it },
                        onUpload = {
                            uploadTarget = it
                            uploadPassword = ""
                        },
                        onRestore = {
                            networkWorkingTextRes = R.string.backup_net_loading
                            viewModel.loadRemoteBackups(it)
                        }
                    )
                }
            }

            FloatingTabBar(
                pagerState = pagerState,
                items = listOf(
                    FloatingTabItem(FeatherIcons.Download, stringResource(R.string.backup_tab_local)),
                    FloatingTabItem(FeatherIcons.UploadCloud, stringResource(R.string.backup_net_section))
                ),
                maskColor = settingsPageBackground(),
                isScrolling = tabsScrolling,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }

    // 导出：输口令（可留空）
    if (pendingAction == PendingAction.ExportPassword) {
        PasswordDialog(
            title = stringResource(R.string.backup_set_password),
            // 勾凭证/密钥时口令必填且须达最小长度：SAF 建文件前就拦下，
            // 避免文件已创建才报错、留下一个空备份文件。
            subtitle = stringResource(
                when {
                    exportOptions.includeCredentials -> R.string.backup_credentials_require_password
                    exportOptions.includeSecrets -> R.string.backup_secrets_require_password
                    else -> R.string.backup_export_no_secrets_hint
                }
            ),
            confirmText = stringResource(R.string.backup_export_btn),
            password = password,
            onPasswordChange = { password = it },
            onConfirm = {
                viewModel.pendingExportPassword = password
                viewModel.pendingExportOptions = exportOptions
                viewModel.pendingExportPluginIds = selectedPluginIds
                password = ""
                pendingAction = null
                exportLauncher.launch("hulicode-backup-${System.currentTimeMillis()}.tar.gz")
            },
            onDismiss = {
                password = ""
                pendingAction = null
            },
            confirmEnabled = viewModel.exportPasswordError(password, exportOptions) == null,
            requireConfirmation = true
        )
    }

    // 导入口令弹窗（SAF 选完文件后弹出）
    if (pendingAction == PendingAction.Import && pendingImportUri != null) {
        PasswordDialog(
            title = stringResource(R.string.backup_password_input),
            subtitle = stringResource(R.string.backup_password_optional_hint),
            confirmText = stringResource(R.string.backup_import_btn),
            password = password,
            onPasswordChange = { password = it },
            onConfirm = {
                val pw = password
                val uri = pendingImportUri
                password = ""
                pendingAction = null
                pendingImportUri = null
                if (uri != null) viewModel.import(uri, pw)
            },
            onDismiss = {
                password = ""
                pendingAction = null
                pendingImportUri = null
            }
        )
    }

    // 仅会话导出：输口令（可留空）
    if (pendingAction == PendingAction.SessionsExportPassword) {
        PasswordDialog(
            title = stringResource(R.string.backup_set_password),
            subtitle = stringResource(R.string.backup_sessions_export_password_hint),
            confirmText = stringResource(R.string.backup_export_btn),
            password = password,
            onPasswordChange = { password = it },
            onConfirm = {
                viewModel.pendingSessionsExportPassword = password
                password = ""
                pendingAction = null
                sessionsExportLauncher.launch("hulicode-sessions-${System.currentTimeMillis()}.tar.gz")
            },
            onDismiss = {
                password = ""
                pendingAction = null
            },
            confirmEnabled = password.isEmpty() ||
                BackupSecurity.isValidExportPassword(password.toCharArray()),
            requireConfirmation = true
        )
    }

    // 会话包导入口令弹窗（SAF 选完文件后弹出）
    if (pendingAction == PendingAction.SessionsImportPassword && pendingSessionImportUri != null) {
        PasswordDialog(
            title = stringResource(R.string.backup_password_input),
            subtitle = stringResource(R.string.backup_password_optional_hint),
            confirmText = stringResource(R.string.backup_sessions_import_btn),
            password = password,
            onPasswordChange = { password = it },
            onConfirm = {
                val pw = password
                val uri = pendingSessionImportUri
                password = ""
                pendingAction = null
                pendingSessionImportUri = null
                if (uri != null) viewModel.importSessions(uri, pw)
            },
            onDismiss = {
                password = ""
                pendingAction = null
                pendingSessionImportUri = null
            }
        )
    }

    // 目标编辑底部弹窗
    if (showTargetSheet) {
        BackupTargetSheet(
            initial = editingTarget,
            onDismiss = { showTargetSheet = false },
            onSave = { viewModel.saveTarget(it); showTargetSheet = false },
            onTest = { target, callback -> viewModel.testTarget(target, callback) }
        )
    }

    // 目标删除确认
    targetToDelete?.let { target ->
        AppAlertDialog(
            onDismissRequest = { targetToDelete = null },
            title = { Text(stringResource(R.string.common_delete)) },
            text = { Text(stringResource(R.string.backup_net_delete_target_confirm, target.name)) },
            confirmButton = {
                AppTextButton(onClick = {
                    viewModel.deleteTarget(target.id)
                    targetToDelete = null
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { AppTextButton(onClick = { targetToDelete = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    // 上传口令（云端上传必须加密：备份默认含解密后的 API Key / SSH 凭据，明文放到远端风险不可控）
    uploadTarget?.let { target ->
        PasswordDialog(
            title = stringResource(R.string.backup_set_password),
            subtitle = stringResource(R.string.backup_net_upload_password_hint),
            confirmText = stringResource(R.string.backup_net_upload),
            password = uploadPassword,
            onPasswordChange = { uploadPassword = it },
            onConfirm = {
                val t = uploadTarget
                val pw = uploadPassword
                uploadTarget = null
                uploadPassword = ""
                if (t != null && pw.isNotEmpty()) {
                    networkWorkingTextRes = R.string.backup_net_uploading
                    viewModel.uploadToTarget(t, pw, selectedPluginIds)
                }
            },
            onDismiss = { uploadTarget = null; uploadPassword = "" },
            confirmEnabled = BackupSecurity.isValidExportPassword(uploadPassword.toCharArray()),
            requireConfirmation = true
        )
    }

    // 云端恢复口令
    if (restoreTarget != null && restoreName != null) {
        PasswordDialog(
            title = stringResource(R.string.backup_password_input),
            subtitle = stringResource(R.string.backup_password_optional_hint),
            confirmText = stringResource(R.string.backup_import_btn),
            password = restorePassword,
            onPasswordChange = { restorePassword = it },
            onConfirm = {
                val t = restoreTarget
                val n = restoreName
                val pw = restorePassword
                restoreTarget = null
                restoreName = null
                restorePassword = ""
                if (t != null && n != null) viewModel.restoreFromRemote(t, n, pw)
            },
            onDismiss = { restoreTarget = null; restoreName = null; restorePassword = "" }
        )
    }

    // 上传完成提示
    LaunchedEffect(networkState) {
        val done = networkState as? NetworkBackupState.UploadDone
        if (done != null) {
            Toast.makeText(
                context,
                context.getString(R.string.backup_net_upload_done, done.targetName),
                Toast.LENGTH_SHORT
            ).show()
            viewModel.dismissNetworkState()
        }
    }

    if (networkState is NetworkBackupState.Working) {
        NetworkProgressDialog(networkWorkingTextRes, backupProgress)
    }

    val remoteList = networkState as? NetworkBackupState.RemoteList
    if (remoteList != null) {
        RemoteBackupDialog(
            targetName = remoteList.targetName,
            items = remoteList.items,
            onRestore = { item ->
                // 操作列表拉取时的目标快照，不按 id 查当前配置。
                val target = remoteList.target
                    ?: targets.firstOrNull { it.id == remoteList.targetId }
                if (target != null) {
                    restoreTarget = target
                    restoreName = item.name
                    restorePassword = ""
                } else {
                    viewModel.dismissNetworkState()
                }
            },
            onDelete = { item ->
                val target = remoteList.target
                    ?: targets.firstOrNull { it.id == remoteList.targetId }
                if (target != null) {
                    networkWorkingTextRes = R.string.backup_net_loading
                    viewModel.deleteRemoteBackup(target, item.name)
                } else {
                    viewModel.dismissNetworkState()
                }
            },
            onDismiss = { viewModel.dismissNetworkState() }
        )
    }

    val netError = networkState as? NetworkBackupState.Error
    if (netError != null) {
        ResultDialog(
            title = stringResource(R.string.backup_operation_failed),
            message = netError.message,
            onDismiss = { viewModel.dismissNetworkState() }
        )
    }

    // 导出完成 → 提示并复位
    LaunchedEffect(state) {
        if (state is BackupState.ExportDone) {
            Toast.makeText(context, context.getString(R.string.backup_exported), Toast.LENGTH_SHORT).show()
            viewModel.reset()
        }
        if (state is BackupState.SessionsExportDone) {
            Toast.makeText(context, context.getString(R.string.backup_sessions_exported), Toast.LENGTH_SHORT).show()
            viewModel.reset()
        }
        if (state !is BackupState.Error && retryKind != null) {
            retryKind = null
        }
    }

    if (state is BackupState.Working) {
        ProgressDialog(backupProgress)
    }

    when (val current = state) {
        is BackupState.Error -> {
            val retry = current.retryKind
            if (retry != null && retryKind == retry) {
                PasswordDialog(
                    title = stringResource(R.string.backup_password_input),
                    subtitle = stringResource(R.string.backup_password_optional_hint),
                    confirmText = stringResource(R.string.backup_import_btn),
                    password = password,
                    onPasswordChange = { password = it },
                    onConfirm = {
                        val pw = password
                        password = ""
                        retryKind = null
                        when (retry) {
                            PasswordRetryKind.IMPORT -> viewModel.retryImport(pw)
                            PasswordRetryKind.SESSION_IMPORT -> viewModel.retrySessionImport(pw)
                        }
                    },
                    onDismiss = {
                        password = ""
                        retryKind = null
                        viewModel.reset()
                    }
                )
            } else {
                ResultDialog(
                    title = stringResource(R.string.backup_operation_failed),
                    message = current.message,
                    onDismiss = {
                        retryKind = null
                        viewModel.reset()
                    },
                    actionText = if (retry != null) stringResource(R.string.backup_retry_password) else null,
                    onAction = if (retry != null) ({ retryKind = retry }) else null
                )
            }
        }
        is BackupState.ImportSuccess -> ResultDialog(
            title = stringResource(R.string.backup_import_done),
            message = buildImportSummary(context, current.stats),
            onDismiss = { viewModel.reset() }
        )
        is BackupState.SessionImportSuccess -> ResultDialog(
            title = stringResource(R.string.backup_session_import_done_title),
            message = buildSessionImportSummary(context, current.result),
            onDismiss = { viewModel.reset() }
        )
        is BackupState.SessionImportReady -> SessionImportConfirmDialog(
            preview = current.preview,
            onConfirm = { viewModel.confirmSessionImport() },
            onDismiss = { viewModel.cancelSessionImport() }
        )
        is BackupState.WorkspaceSelection -> WorkspaceRestoreDialog(
            workspaces = current.workspaces,
            onConfirm = { selected -> viewModel.confirmImportSelection(selected) },
            onDismiss = { viewModel.cancelImportSelection() }
        )
        is BackupState.RestorePreview -> RestorePreviewDialog(
            preview = current.preview,
            selected = current.selectedCategories,
            conflictPolicy = current.conflictPolicy,
            onToggleCategory = viewModel::setRestoreCategorySelected,
            onConflictPolicyChange = viewModel::setRestoreConflictPolicy,
            onConfirm = { viewModel.confirmRestore() },
            onDismiss = viewModel::cancelRestorePreview
        )
        else -> {}
    }
}

private enum class PendingAction { ExportPassword, Import, SessionsExportPassword, SessionsImportPassword }

/** 本地备份页：导出数据范围 + 导出/导入操作。 */
@Composable
private fun LocalBackupTab(
    scrollState: ScrollState,
    exportOptions: BackupOptions,
    onUpdateOptions: (BackupOptions) -> Unit,
    working: Boolean,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onExportSessions: () -> Unit,
    onImportSessions: () -> Unit,
    pluginDataEntries: List<PluginUiEntry>,
    backupGrantedPluginIds: Set<String>,
    disabledPluginDataKeys: Set<String>,
    languageTag: String,
    onTogglePluginData: (String, Boolean) -> Unit,
    autoBackupSettings: AutoBackupSettings,
    onUpdateAutoBackupSettings: (AutoBackupSettings) -> Unit,
    onChooseAutoBackupDirectory: () -> Unit,
    onRunAutoBackupNow: () -> Unit,
    onSetAutoBackupPassword: (String) -> Unit,
    onClearAutoBackupPassword: () -> Unit
) {
    var showAutoPasswordDialog by remember { mutableStateOf(false) }
    var autoPassword by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(scrollState)
            .padding(horizontal = Spacing.lg)
            .padding(bottom = FloatingTabBarClearance)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.backup_select_data))
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.common_ai_providers),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.providers,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(providers = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_remote),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.remoteConnections,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(remoteConnections = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_chat_history),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.chatHistory,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(chatHistory = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_mcp),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.mcpServers,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(mcpServers = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_permissions),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.permissionRules,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(permissionRules = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_app_settings),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.appSettings,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(appSettings = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_workspace),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.workspaceFiles,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(workspaceFiles = it)) }
                    )
                }
            )
            pluginDataEntries.forEach { entry ->
                SettingsDivider()
                val authorized = entry.pluginId in backupGrantedPluginIds
                SettingsRow(
                    icon = pluginPageIcon(entry.icon),
                    title = entry.title.resolve(languageTag),
                    subtitle = if (authorized) null else stringResource(R.string.plugins_backup_permission_required),
                    trailing = {
                        AppSwitch(
                            checked = authorized && entry.key !in disabledPluginDataKeys,
                            onCheckedChange = { onTogglePluginData(entry.key, it) },
                            enabled = authorized
                        )
                    }
                )
            }
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_model_parameters),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.modelParameters,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(modelParameters = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_skills),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.skills,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(skills = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_memory),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.memory,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(memory = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_prompts),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.prompts,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(prompts = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_plugins),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.plugins,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(plugins = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_group_chat),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.groupChat,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(groupChat = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_appearance_assets),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.appearanceAssets,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(appearanceAssets = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_backup_targets),
                subtitle = stringResource(R.string.backup_data_extra_secrets_hint),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.backupTargets,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(backupTargets = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_ssh_keys),
                subtitle = stringResource(R.string.backup_data_extra_secrets_hint),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.sshKeys,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(sshKeys = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_im_bridge),
                subtitle = stringResource(R.string.backup_data_extra_secrets_hint),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.imBridge,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(imBridge = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_session_attachments),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.sessionAttachments,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(sessionAttachments = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_backup_settings),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.backupSettings,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(backupSettings = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_include_secrets),
                subtitle = stringResource(R.string.backup_data_include_secrets_hint),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.includeSecrets,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(includeSecrets = it)) }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_data_credentials),
                subtitle = stringResource(R.string.backup_data_credentials_hint),
                trailing = {
                    AppSwitch(
                        checked = exportOptions.includeCredentials,
                        onCheckedChange = { onUpdateOptions(exportOptions.copy(includeCredentials = it)) }
                    )
                }
            )
            WorkspaceBackupHint()
        }

        SettingsGroupHeader(text = stringResource(R.string.backup_auto_backup_section))
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.backup_auto_backup_enabled),
                trailing = {
                    AppSwitch(
                        checked = autoBackupSettings.enabled,
                        onCheckedChange = { enabled ->
                            if (enabled && autoBackupSettings.directoryUri == null) onChooseAutoBackupDirectory()
                            else onUpdateAutoBackupSettings(autoBackupSettings.copy(enabled = enabled))
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_auto_backup_frequency),
                subtitle = if (autoBackupSettings.frequency == AutoBackupFrequency.DAILY)
                    stringResource(R.string.backup_auto_backup_daily)
                else stringResource(R.string.backup_auto_backup_weekly),
                enabled = autoBackupSettings.enabled,
                onClick = {
                    val next = if (autoBackupSettings.frequency == AutoBackupFrequency.DAILY)
                        AutoBackupFrequency.WEEKLY else AutoBackupFrequency.DAILY
                    onUpdateAutoBackupSettings(autoBackupSettings.copy(frequency = next))
                }
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.backup_auto_backup_keep),
                subtitle = autoBackupSettings.keepCount.toString(),
                enabled = autoBackupSettings.enabled,
                onClick = {
                    val next = if (autoBackupSettings.keepCount >= 30) 1 else autoBackupSettings.keepCount + 1
                    onUpdateAutoBackupSettings(autoBackupSettings.copy(keepCount = next))
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Folder,
                title = stringResource(R.string.backup_auto_backup_directory),
                subtitle = autoBackupSettings.directoryUri?.let { "✓" } ?: "",
                enabled = !working,
                onClick = onChooseAutoBackupDirectory
            )
            SettingsDivider()
            // 自动备份默认应加密：设置口令后加密写出；无口令必须明确
            // 确认明文风险后才运行，存量用户升级后在此二选一恢复运行。
            SettingsRow(
                title = stringResource(
                    if (autoBackupSettings.encrypted) {
                        R.string.backup_auto_backup_change_password
                    } else {
                        R.string.backup_auto_backup_set_password
                    }
                ),
                subtitle = stringResource(
                    when {
                        autoBackupSettings.encrypted ->
                            R.string.backup_auto_backup_encrypted_hint
                        autoBackupSettings.plaintextAcknowledged ->
                            R.string.backup_auto_backup_plaintext_hint
                        else -> R.string.backup_auto_backup_unprotected_hint
                    }
                ),
                enabled = !working,
                onClick = {
                    autoPassword = ""
                    showAutoPasswordDialog = true
                }
            )
            if (autoBackupSettings.encrypted) {
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.backup_auto_backup_clear_password),
                    subtitle = stringResource(R.string.backup_auto_backup_clear_password_hint),
                    enabled = !working,
                    onClick = onClearAutoBackupPassword
                )
            } else if (!autoBackupSettings.plaintextAcknowledged) {
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.backup_auto_backup_ack_plaintext),
                    subtitle = stringResource(R.string.backup_auto_backup_plaintext_hint),
                    enabled = !working,
                    onClick = {
                        onUpdateAutoBackupSettings(
                            autoBackupSettings.copy(plaintextAcknowledged = true)
                        )
                    }
                )
            }
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Download,
                title = stringResource(R.string.backup_auto_backup_run_now),
                subtitle = stringResource(R.string.backup_auto_backup_hint),
                enabled = !working && autoBackupSettings.enabled && autoBackupSettings.directoryUri != null,
                onClick = onRunAutoBackupNow
            )
        }
        if (showAutoPasswordDialog) {
            PasswordDialog(
                title = stringResource(R.string.backup_auto_backup_set_password),
                subtitle = stringResource(
                    R.string.backup_auto_backup_password_hint,
                    BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
                ),
                confirmText = stringResource(R.string.common_confirm),
                password = autoPassword,
                onPasswordChange = { autoPassword = it },
                confirmEnabled = BackupSecurity.isValidExportPassword(autoPassword.toCharArray()),
                requireConfirmation = true,
                onConfirm = {
                    onSetAutoBackupPassword(autoPassword)
                    autoPassword = ""
                    showAutoPasswordDialog = false
                },
                onDismiss = {
                    autoPassword = ""
                    showAutoPasswordDialog = false
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.backup_actions))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Download,
                title = stringResource(R.string.backup_export_title),
                subtitle = stringResource(R.string.backup_export_subtitle),
                enabled = !working,
                onClick = onExport
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Upload,
                title = stringResource(R.string.backup_import_title),
                subtitle = stringResource(R.string.backup_import_subtitle),
                enabled = !working,
                onClick = onImport
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.DownloadCloud,
                title = stringResource(R.string.backup_sessions_export_title),
                subtitle = stringResource(R.string.backup_sessions_export_subtitle),
                enabled = !working,
                onClick = onExportSessions
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.UploadCloud,
                title = stringResource(R.string.backup_sessions_import_title),
                subtitle = stringResource(R.string.backup_sessions_import_subtitle),
                enabled = !working,
                onClick = onImportSessions
            )
        }
    }
}

/** 网络备份页：备份目标卡片列表（新增在右上角）。 */
@Composable
private fun NetworkBackupTab(
    scrollState: ScrollState,
    targets: List<BackupTarget>,
    working: Boolean,
    onEdit: (BackupTarget) -> Unit,
    onDelete: (BackupTarget) -> Unit,
    onUpload: (BackupTarget) -> Unit,
    onRestore: (BackupTarget) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(scrollState)
            .padding(horizontal = Spacing.lg)
            .padding(bottom = FloatingTabBarClearance)
    ) {
        if (targets.isEmpty()) {
            // 空态与 MCP / 凭据页统一：图标 + 标题 + 提示，新增入口收在右上角「+」。
            SettingsEmptyState(
                icon = FeatherIcons.UploadCloud,
                title = stringResource(R.string.backup_net_no_target),
                hint = stringResource(R.string.backup_net_no_target_hint),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 48.dp)
            )
        } else {
            SettingsGroupHeader(text = stringResource(R.string.backup_net_targets))
            SettingsGroup {
                targets.forEachIndexed { index, target ->
                    if (index > 0) SettingsDivider()
                    BackupTargetCard(
                        target = target,
                        working = working,
                        onEdit = { onEdit(target) },
                        onDelete = { onDelete(target) },
                        onUpload = { onUpload(target) },
                        onRestore = { onRestore(target) }
                    )
                }
            }
        }
    }
}

/** 备份目标卡片：图标方块 + 名称（类型徽章）+ 地址副标题 + 编辑箭头，底部上传/恢复操作，左滑删除。 */
@Composable
private fun BackupTargetCard(
    target: BackupTarget,
    working: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onUpload: () -> Unit,
    onRestore: () -> Unit
) {
    SwipeToDeleteRow(onDelete = onDelete, onClick = onEdit) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TargetIconBox(target.type)
                Spacer(Modifier.width(Spacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = target.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(Spacing.xs))
                        TargetTypeBadge(target.type)
                    }
                    Text(
                        text = targetSubtitle(target),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(
                        imageVector = FeatherIcons.ChevronRight,
                        contentDescription = stringResource(R.string.common_edit),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            SettingsDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AppSecondaryButton(
                    onClick = onUpload,
                    enabled = !working,
                    modifier = Modifier.weight(1f).height(32.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.backup_net_upload_short),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1
                    )
                }
                AppSecondaryButton(
                    onClick = onRestore,
                    enabled = !working,
                    modifier = Modifier.weight(1f).height(32.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.primary
                    )
                ) {
                    Text(
                        text = stringResource(R.string.backup_net_remote_restore),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun TargetIconBox(type: BackupTargetType) {
    val icon = when (type) {
        BackupTargetType.WEBDAV -> FeatherIcons.Server
        BackupTargetType.S3 -> FeatherIcons.UploadCloud
    }
    Box(
        modifier = Modifier
            .size(40.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp).align(Alignment.Center)
        )
    }
}

@Composable
private fun TargetTypeBadge(type: BackupTargetType) {
    val (text, color) = when (type) {
        BackupTargetType.WEBDAV -> stringResource(R.string.backup_net_type_webdav) to MaterialTheme.colorScheme.primary
        BackupTargetType.S3 -> stringResource(R.string.backup_net_type_s3) to MaterialTheme.colorScheme.tertiary
    }
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(Radius.pill))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(text = text, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
private fun RestorePreviewDialog(
    preview: ImportPreview,
    selected: Set<RestoreCategory>,
    conflictPolicy: ConflictPolicy,
    onToggleCategory: (RestoreCategory, Boolean) -> Unit,
    onConflictPolicyChange: (ConflictPolicy) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    // 高危/不可回滚类别二次确认：第一次点还原只展示警告，第二次才执行。
    var highRiskConfirmed by remember(selected) { mutableStateOf(false) }
    val selectedHighRisk = selected intersect preview.highRiskCategories
    val selectedNonRollbackable = selected intersect preview.nonRollbackableCategories
    val needsExtraConfirm =
        selectedHighRisk.isNotEmpty() || selectedNonRollbackable.isNotEmpty()
    val dateText = remember(preview.createdAt) {
        if (preview.createdAt > 0)
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(preview.createdAt))
        else "-"
    }
    val categoryLabelRes = mapOf(
        RestoreCategory.PROVIDERS to R.string.common_ai_providers,
        RestoreCategory.MODEL_PARAMETERS to R.string.backup_data_model_parameters,
        RestoreCategory.REMOTE_CONNECTIONS to R.string.backup_data_remote,
        RestoreCategory.MCP_SERVERS to R.string.backup_data_mcp,
        RestoreCategory.PERMISSION_RULES to R.string.backup_data_permissions,
        RestoreCategory.SKILLS to R.string.backup_data_skills,
        RestoreCategory.MEMORY to R.string.backup_data_memory,
        RestoreCategory.PROMPTS to R.string.backup_data_prompts,
        RestoreCategory.PLUGINS to R.string.backup_data_plugins,
        RestoreCategory.APP_SETTINGS to R.string.backup_data_app_settings,
        RestoreCategory.CREDENTIALS to R.string.backup_data_credentials,
        RestoreCategory.CHAT_HISTORY to R.string.backup_data_chat_history,
        RestoreCategory.WORKSPACE_FILES to R.string.backup_data_workspace,
        RestoreCategory.GROUP_CHAT to R.string.backup_data_group_chat,
        RestoreCategory.APPEARANCE_ASSETS to R.string.backup_data_appearance_assets,
        RestoreCategory.BACKUP_TARGETS to R.string.backup_data_backup_targets,
        RestoreCategory.SSH_KEYS to R.string.backup_data_ssh_keys,
        RestoreCategory.IM_BRIDGE to R.string.backup_data_im_bridge,
        RestoreCategory.SESSION_ATTACHMENTS to R.string.backup_data_session_attachments,
        RestoreCategory.BACKUP_SETTINGS to R.string.backup_data_backup_settings
    )
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_restore_preview_title)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(
                        R.string.backup_restore_preview_info,
                        dateText,
                        preview.appVersion.ifBlank { "-" },
                        preview.providerCount,
                        preview.modelCount,
                        preview.sessionCount
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    text = stringResource(
                        if (preview.includesSecrets) {
                            R.string.backup_restore_preview_secrets_included
                        } else {
                            R.string.backup_restore_preview_secrets_excluded
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (preview.includesSecrets) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
                if (preview.exportWarningCount > 0) {
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = stringResource(
                            R.string.backup_restore_preview_export_warnings,
                            preview.exportWarningCount
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (preview.credentialCount > 0) {
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = stringResource(
                            R.string.backup_restore_preview_credentials,
                            preview.credentialCount,
                            preview.genericCredentialCount,
                            preview.gitCredentialCount
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(Spacing.md))
                Text(stringResource(R.string.backup_restore_categories), style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(Spacing.xs))
                RestoreCategory.entries.forEach { category ->
                    if (category !in preview.availableCategories) return@forEach
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppCheckbox(
                            checked = category in selected,
                            onCheckedChange = { onToggleCategory(category, it) }
                        )
                        Text(
                            text = stringResource(categoryLabelRes.getValue(category)) +
                                if (category in preview.highRiskCategories) " ⚠" else "",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (category in preview.highRiskCategories) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    }
                }
                if (preview.mcpServerCount > 0) {
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        text = stringResource(R.string.backup_restore_mcp_disabled_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (needsExtraConfirm && highRiskConfirmed) {
                    Spacer(Modifier.height(Spacing.md))
                    Text(
                        text = stringResource(R.string.backup_restore_high_risk_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.error
                    )
                    if (selectedHighRisk.isNotEmpty()) {
                        val highRiskNames = mutableListOf<String>()
                        for (category in selectedHighRisk) {
                            highRiskNames += stringResource(categoryLabelRes.getValue(category))
                        }
                        Text(
                            text = stringResource(
                                R.string.backup_restore_high_risk_body,
                                highRiskNames.joinToString("、")
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (selectedNonRollbackable.isNotEmpty()) {
                        val names = mutableListOf<String>()
                        for (category in selectedNonRollbackable) {
                            names += stringResource(categoryLabelRes.getValue(category))
                        }
                        Text(
                            text = stringResource(
                                R.string.backup_restore_non_rollbackable_body,
                                names.joinToString("、")
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Spacer(Modifier.height(Spacing.md))
                Text(stringResource(R.string.backup_restore_conflict_policy), style = MaterialTheme.typography.labelLarge)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    listOf(ConflictPolicy.OVERWRITE to R.string.backup_restore_conflict_overwrite,
                        ConflictPolicy.MERGE to R.string.backup_restore_conflict_merge).forEach { (policy, label) ->
                        androidx.compose.material3.RadioButton(
                            selected = conflictPolicy == policy,
                            onClick = { onConflictPolicyChange(policy) }
                        )
                        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(Spacing.md))
                    }
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = {
                    if (needsExtraConfirm && !highRiskConfirmed) {
                        highRiskConfirmed = true
                    } else {
                        onConfirm()
                    }
                },
                enabled = selected.isNotEmpty()
            ) {
                Text(
                    stringResource(
                        if (needsExtraConfirm && highRiskConfirmed) {
                            R.string.backup_restore_high_risk_confirm
                        } else {
                            R.string.backup_restore_workspaces_confirm
                        }
                    )
                )
            }
        },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun WorkspaceBackupHint() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    ) {
        Icon(
            imageVector = FeatherIcons.AlertCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(Spacing.xs))
        Text(
            text = stringResource(R.string.backup_workspace_git_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun WorkspaceRestoreDialog(
    workspaces: List<WorkspaceBackupMeta>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var checked by remember { mutableStateOf(workspaces.associate { it.name to true }) }
    val anyChecked = checked.values.any { it }
    val allChecked = workspaces.isNotEmpty() && checked.values.all { it }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_restore_workspaces_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.backup_restore_workspaces_warning),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(Spacing.md))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AppCheckbox(
                        checked = allChecked,
                        onCheckedChange = { v -> checked = workspaces.associate { it.name to v } }
                    )
                    Text(
                        text = stringResource(R.string.backup_restore_workspaces_select_all),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                workspaces.forEach { ws ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        AppCheckbox(
                            checked = checked[ws.name] ?: false,
                            onCheckedChange = { v -> checked = checked + (ws.name to v) }
                        )
                        Text(
                            text = ws.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = stringResource(R.string.backup_restore_workspaces_files, ws.fileCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = { onConfirm(checked.filterValues { it }.keys) },
                enabled = anyChecked
            ) {
                Text(stringResource(R.string.backup_restore_workspaces_confirm))
            }
        },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

/** 会话包导入目标确认：展示当前实例与工作区、包内数据量与范围说明，提交前复核。 */
@Composable
private fun SessionImportConfirmDialog(
    preview: SessionImportPreview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_session_import_confirm_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.backup_session_import_target_workspace, preview.target.workspaceName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.backup_session_import_target_path, preview.target.workspacePath),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.backup_session_import_target_instance, preview.target.instanceId),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    text = stringResource(R.string.backup_session_import_pkg_sessions, preview.sessionCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.backup_session_import_pkg_messages, preview.messageCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.backup_session_import_pkg_todos, preview.todoCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    text = stringResource(R.string.backup_session_import_scope_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            AppTextButton(onClick = onConfirm) { Text(stringResource(R.string.backup_session_import_confirm)) }
        },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun PasswordDialog(
    title: String,
    subtitle: String,
    confirmText: String,
    password: String,
    onPasswordChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    requireConfirmation: Boolean = false
) {
    var visible by remember { mutableStateOf(false) }
    var confirmPassword by remember { mutableStateOf("") }
    val mismatch = requireConfirmation && confirmPassword != password
    val showMismatch = mismatch && (password.isNotEmpty() || confirmPassword.isNotEmpty())
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Spacing.sm))
                AppTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = stringResource(R.string.backup_password_label),
                    singleLine = true,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                imageVector = if (visible) FeatherIcons.Eye else FeatherIcons.EyeOff,
                                contentDescription = stringResource(if (visible) R.string.common_hide else R.string.common_show),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    isError = requireConfirmation && password.isNotEmpty() &&
                        !BackupSecurity.isValidExportPassword(password.toCharArray()),
                    supportingText = if (requireConfirmation && password.isNotEmpty() &&
                        !BackupSecurity.isValidExportPassword(password.toCharArray())
                    ) {
                        {
                            Text(
                                stringResource(
                                    R.string.backup_password_too_short,
                                    BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
                                )
                            )
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                if (requireConfirmation) {
                    Spacer(Modifier.height(Spacing.sm))
                    AppTextField(
                        value = confirmPassword,
                        onValueChange = { confirmPassword = it },
                        label = stringResource(R.string.backup_password_confirm_label),
                        singleLine = true,
                        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                        isError = showMismatch,
                        supportingText = if (showMismatch) {
                            { Text(stringResource(R.string.backup_password_mismatch)) }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                        colors = dialogTextFieldColors()
                    )
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = onConfirm,
                enabled = confirmEnabled && (!requireConfirmation || password == confirmPassword)
            ) { Text(confirmText) }
        },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun ProgressDialog(progress: Int?) {
    val percent = progress?.coerceIn(0, 100)
    val text = if (percent != null) {
        "${stringResource(R.string.backup_processing_data)} ${stringResource(R.string.backup_progress_percent, percent)}"
    } else {
        stringResource(R.string.backup_processing_data)
    }
    AppAlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.backup_processing)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                if (percent != null) {
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    if (percent == null) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                    Text(text)
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun NetworkProgressDialog(messageRes: Int, progress: Int?) {
    val percent = progress?.coerceIn(0, 100)
    val message = stringResource(messageRes)
    val text = if (percent != null) {
        "$message ${stringResource(R.string.backup_progress_percent, percent)}"
    } else {
        message
    }
    AppAlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.backup_processing)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                if (percent != null) {
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    if (percent == null) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                    Text(text)
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
private fun targetSubtitle(target: BackupTarget): String = when (target.type) {
    BackupTargetType.WEBDAV -> "${stringResource(R.string.backup_net_type_webdav)} · ${target.endpoint}"
    BackupTargetType.S3 ->
        "${stringResource(R.string.backup_net_type_s3)} · ${target.endpoint.trimEnd('/')}/${target.bucket}"
}

@Composable
private fun ResultDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    actionText: String? = null,
    onAction: (() -> Unit)? = null
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            if (actionText != null && onAction != null) {
                AppTextButton(onClick = onAction) { Text(actionText) }
            } else {
                AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_got_it)) }
            }
        },
        dismissButton = if (actionText != null) {
            { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
        } else null
    )
}

private fun buildImportSummary(context: android.content.Context, stats: RestoreStats): String = buildString {
    appendLine(context.getString(R.string.backup_restored_data))
    if (stats.providers > 0) appendLine(context.getString(R.string.backup_stat_providers, stats.providers))
    if (stats.remoteConnections > 0) appendLine(context.getString(R.string.backup_stat_remote_connections, stats.remoteConnections))
    if (stats.remoteMounts > 0) appendLine(context.getString(R.string.backup_stat_remote_mounts, stats.remoteMounts))
    if (stats.chatSessions > 0) appendLine(context.getString(R.string.backup_stat_chat_sessions, stats.chatSessions))
    if (stats.agentMessages > 0) appendLine(context.getString(R.string.backup_stat_chat_messages, stats.agentMessages))
    if (stats.todoItems > 0) appendLine(context.getString(R.string.backup_stat_todo_items, stats.todoItems))
    if (stats.mcpServers > 0) appendLine(context.getString(R.string.backup_stat_mcp_servers, stats.mcpServers))
    if (stats.globalPermissionRules > 0) appendLine(context.getString(R.string.backup_stat_permission_rules, stats.globalPermissionRules))
    if (stats.workspaceFiles > 0) appendLine(context.getString(R.string.backup_stat_workspace_files, stats.workspaceFiles))
    if (stats.modelParameters > 0) appendLine(context.getString(R.string.backup_stat_model_parameters, stats.modelParameters))
    if (stats.skills > 0) appendLine(context.getString(R.string.backup_stat_skills, stats.skills))
    if (stats.memoryFiles > 0) appendLine(context.getString(R.string.backup_stat_memory, stats.memoryFiles))
    if (stats.promptFiles > 0) appendLine(context.getString(R.string.backup_stat_prompt_files, stats.promptFiles))
    if (stats.plugins > 0) appendLine(context.getString(R.string.backup_stat_plugins, stats.plugins))
    if (stats.appSettingsRestored > 0) appendLine(context.getString(R.string.backup_stat_app_settings, stats.appSettingsRestored))
    if (stats.credentials > 0) appendLine(context.getString(R.string.backup_stat_credentials, stats.credentials))
    if (stats.groupChatFiles > 0) appendLine(context.getString(R.string.backup_stat_group_chat, stats.groupChatFiles))
    if (stats.appearanceAssets > 0) appendLine(context.getString(R.string.backup_stat_appearance_assets, stats.appearanceAssets))
    if (stats.backupTargets > 0) appendLine(context.getString(R.string.backup_stat_backup_targets, stats.backupTargets))
    if (stats.sshKeys > 0) appendLine(context.getString(R.string.backup_stat_ssh_keys, stats.sshKeys))
    if (stats.imBridgeAccounts > 0) appendLine(context.getString(R.string.backup_stat_im_bridge, stats.imBridgeAccounts))
    if (stats.sessionAttachments > 0) appendLine(context.getString(R.string.backup_stat_session_attachments, stats.sessionAttachments))
    if (stats.backupSettingsRestored > 0) appendLine(context.getString(R.string.backup_stat_backup_settings))
    if (stats.failures > 0) appendLine(context.getString(R.string.backup_stat_failures, stats.failures))
    append(context.getString(R.string.backup_settings_covered))
}

private fun buildSessionImportSummary(context: android.content.Context, result: SessionImportResult): String = buildString {
    appendLine(context.getString(R.string.backup_session_import_summary_header))
    appendLine(context.getString(R.string.backup_session_stat_sessions, result.sessions))
    if (result.skippedSessions > 0) {
        appendLine(context.getString(R.string.backup_session_stat_sessions_skipped, result.skippedSessions))
    }
    if (result.filteredOrphanSessions > 0) {
        appendLine(context.getString(R.string.backup_session_stat_orphans_filtered, result.filteredOrphanSessions))
    }
    appendLine(context.getString(R.string.backup_session_stat_messages, result.messages))
    appendLine(context.getString(R.string.backup_session_stat_todos, result.todoItems))
    append(context.getString(R.string.backup_session_import_attachment_hint))
}
