package com.hulicode.feature.credentials.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import com.hulicode.core.ui.AppSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.FloatingTabBar
import com.hulicode.core.ui.FloatingTabItem
import com.hulicode.core.ui.GitPlatformIcon
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.SwipeToDeleteRow
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.presentation.CredentialViewModel
import com.hulicode.feature.credentials.presentation.QuickLoginUiState
import com.hulicode.core.ui.SectionHeader
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.core.ui.FloatingTabBarClearance
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Github
import compose.icons.feathericons.Key
import compose.icons.feathericons.Plus
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.User

/**
 * 凭据与署名独立页：底部悬浮 tab 切换「署名」与「凭据」两个标签页。
 * [credentialsOnly] 为 true 时（聊天页三点菜单「凭证」入口）只显示凭证页，
 * 不显示署名页与底部 tab；Git 页等其他入口保持双标签原样。
 * 顶栏「+」新增凭据，编辑/新增态用 [CredentialEditorSheet] 弹出。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CredentialScreen(
    viewModel: CredentialViewModel,
    onNavigateBack: () -> Unit,
    credentialsOnly: Boolean = false,
    titleRes: Int? = null
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // 每次进入重新读远程状态：用户可能在终端改过项目级/全局署名，或连接已切换服务器。
    LaunchedEffect(Unit) {
        viewModel.refreshIdentity()
        viewModel.refreshAutoInjectState()
    }

    // toast → Snackbar 一次性消费。
    LaunchedEffect(state.toast) {
        state.toast?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeToast()
        }
    }

    // 两个标签页的滚动状态提升到页面层，聚合出「是否正在滚动」用于底部 tab 栏滚动弱化。
    val identityScrollState = rememberScrollState()
    val credentialListState = rememberLazyListState()
    val pagerState = rememberPagerState(initialPage = 0) { credentialPageCount(credentialsOnly) }
    val tabsScrolling by remember {
        derivedStateOf {
            identityScrollState.isScrollInProgress || credentialListState.isScrollInProgress
        }
    }

    // editingCredential != null -> 编辑现有；editingPlatform != null -> 新增；否则列表态。
    var editingCredential by remember { mutableStateOf<GitCredential?>(null) }
    var editingPlatform by remember { mutableStateOf<com.hulicode.feature.git.domain.model.GitPlatform?>(null) }
    var showAddSheet by remember { mutableStateOf(false) }
    var editingGeneric by remember { mutableStateOf<GenericCredential?>(null) }
    var addingGeneric by remember { mutableStateOf(false) }
    val quickLoginState by viewModel.quickLogin.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleRes ?: if (credentialsOnly) R.string.git_tab_credentials else R.string.git_credentials_and_identity)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { showAddSheet = true }) {
                        Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.credential_add))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState, modifier = Modifier.padding(bottom = maxOf(FloatingTabBarClearance, LocalBottomBarClearance.current))) }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { tab ->
                when {
                    !credentialsOnly && tab == 0 -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .imePadding()
                            .verticalScroll(identityScrollState)
                            .padding(horizontal = Spacing.lg)
                            // 底部留出悬浮 tab 栏高度：滚动时内容可滚过 tab 区域被蒙版渐隐，
                            // 滚到底时最后一项停在 tab 上方不被遮挡。
                            .padding(bottom = FloatingTabBarClearance)
                    ) {
                        GitUserIdentityCard(
                            state = state,
                            onSave = { name, email, scopeLocal, repoUrl ->
                                viewModel.saveUserIdentity(name, email, scopeLocal, repoUrl)
                            },
                            onFillFromCredential = {}
                        )
                        if (state.isRemote) {
                            Spacer(Modifier.height(Spacing.md))
                            SettingsGroup {
                                SettingsRow(
                                    icon = FeatherIcons.Key,
                                    title = stringResource(R.string.credential_auto_inject_title),
                                    subtitle = stringResource(R.string.credential_auto_inject_scope_hint),
                                    trailing = {
                                        AppSwitch(
                                            checked = state.autoInjectEnabled,
                                            onCheckedChange = viewModel::setAutoInject
                                        )
                                    }
                                )
                            }
                        }
                    }
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize().imePadding(),
                        state = credentialListState,
                        contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, bottom = if (credentialsOnly) Spacing.lg + LocalBottomBarClearance.current else FloatingTabBarClearance),
                        verticalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        item(key = "generic-header") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(modifier = Modifier.weight(1f)) {
                                    SectionHeader(stringResource(R.string.generic_credential_section))
                                }
                                TextButton(onClick = { addingGeneric = true }) {
                                    Text(stringResource(R.string.generic_credential_add))
                                }
                            }
                        }
                        if (state.genericCredentials.isEmpty()) {
                            item(key = "generic-empty") {
                                SettingsGroup {
                                    Text(
                                        text = stringResource(R.string.generic_credential_empty),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp)
                                    )
                                }
                            }
                        } else {
                            item(key = "generic-group") {
                                SettingsGroup {
                                    state.genericCredentials.forEachIndexed { index, cred ->
                                        if (index > 0) SettingsDivider()
                                        GenericCredentialItem(
                                            credential = cred,
                                            onEdit = { editingGeneric = cred },
                                            onDelete = { viewModel.deleteGenericCredential(cred.id) }
                                        )
                                    }
                                }
                            }
                        }
                        item(key = "git-header") {
                            SectionHeader(stringResource(R.string.git_credentials_count, state.credentials.size))
                        }
                        if (state.credentials.isEmpty()) {
                            item(key = "git-empty") {
                                SettingsGroup {
                                    Text(
                                        text = stringResource(R.string.credential_empty_desc),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp)
                                    )
                                }
                            }
                        } else {
                            item(key = "credential-group") {
                                SettingsGroup {
                                    state.credentials.forEachIndexed { index, cred ->
                                        if (index > 0) SettingsDivider()
                                        CredentialItem(
                                            credential = cred,
                                            onEdit = { editingCredential = cred },
                                            onDelete = { viewModel.deleteCredential(cred.id) },
                                            onReverify = { viewModel.reverifyCredential(cred.id) },
                                            onSetDefault = { viewModel.setDefaultCredential(cred.id) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!credentialsOnly) FloatingTabBar(
                pagerState = pagerState,
                items = listOf(
                    FloatingTabItem(FeatherIcons.User, stringResource(R.string.git_tab_identity)),
                    FloatingTabItem(FeatherIcons.Key, stringResource(R.string.git_tab_credentials))
                ),
                maskColor = settingsPageBackground(),
                isScrolling = tabsScrolling,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }

    val editing = editingCredential
    if (editing != null) {
        CredentialEditorSheet(
            platform = editing.platform,
            initial = editing,
            testing = state.testingCredential,
            testResult = state.testResult,
            onTest = viewModel::testCredential,
            onClearTest = viewModel::clearTestResult,
            onStartGitHubLogin = viewModel::startGitHubLogin,
            onStartOAuthLogin = viewModel::startOAuthLogin,
            onGenerateSshKey = viewModel::generateSshKey,
            onDismiss = { editingCredential = null; viewModel.clearTestResult() },
            onSave = { credential, verified -> viewModel.saveCredential(credential, verified); editingCredential = null; viewModel.clearTestResult() }
        )
    }

    val addingPlatform = editingPlatform
    if (addingPlatform != null) {
        CredentialEditorSheet(
            platform = addingPlatform,
            initial = null,
            testing = state.testingCredential,
            testResult = state.testResult,
            onTest = viewModel::testCredential,
            onClearTest = viewModel::clearTestResult,
            onStartGitHubLogin = viewModel::startGitHubLogin,
            onStartOAuthLogin = viewModel::startOAuthLogin,
            onGenerateSshKey = viewModel::generateSshKey,
            onDismiss = { editingPlatform = null; viewModel.clearTestResult() },
            onSave = { credential, verified -> viewModel.saveCredential(credential, verified); editingPlatform = null; viewModel.clearTestResult() }
        )
    }

    if (showAddSheet) {
        CredentialAddSheet(
            onPickPlatform = { platform ->
                showAddSheet = false
                viewModel.clearTestResult()
                editingPlatform = platform
            },
            onDismiss = { showAddSheet = false }
        )
    }

    if (addingGeneric) {
        GenericCredentialDialog(
            initial = null,
            onConfirm = { viewModel.saveGenericCredential(it); addingGeneric = false },
            onDismiss = { addingGeneric = false }
        )
    }
    editingGeneric?.let { cred ->
        GenericCredentialDialog(
            initial = cred,
            onConfirm = { viewModel.saveGenericCredential(it); editingGeneric = null },
            onDismiss = { editingGeneric = null }
        )
    }

    // 一键授权进行中（请求/等待/成功/失败）时展示登录弹层：GitHub 走原设备码弹层，
    // GitLab/Gitee 走通用 OAuth 弹层（含未配置自有应用时的注册引导）。
    if (quickLoginState !is QuickLoginUiState.Idle) {
        val oauthPlatformId = when (val st = quickLoginState) {
            is QuickLoginUiState.NeedsConfig -> st.platformId
            is QuickLoginUiState.RequestingCode -> st.platformId
            is QuickLoginUiState.Awaiting -> st.platformId
            is QuickLoginUiState.AwaitingBrowser -> st.platformId
            is QuickLoginUiState.Success -> st.platformId
            is QuickLoginUiState.Failed -> st.platformId
            QuickLoginUiState.Idle -> "github"
        }
        if (oauthPlatformId == "github") {
            GitHubDeviceFlowSheet(
                state = quickLoginState,
                onCancel = { viewModel.cancelQuickLogin() },
                onRetry = { viewModel.startGitHubLogin() },
                onSuccessDismiss = { viewModel.consumeQuickLoginResult() }
            )
        } else {
            OAuthQuickAuthSheet(
                state = quickLoginState,
                onSaveConfig = viewModel::saveOAuthConfigAndStart,
                onSubmitGiteeCode = viewModel::submitGiteeCode,
                onCancel = { viewModel.cancelQuickLogin() },
                onRetry = viewModel::startOAuthLogin,
                onSuccessDismiss = { viewModel.consumeQuickLoginResult() }
            )
        }
    }

    // 远程模式下首次进入该服务器：询问是否需要 hulicode 自动注入凭证
    if (state.showAutoInjectPrompt) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissAutoInjectPrompt(false) },
            title = { Text(stringResource(R.string.credential_auto_inject_prompt_title)) },
            text = { Text(stringResource(R.string.credential_auto_inject_prompt_body)) },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissAutoInjectPrompt(true) }) {
                    Text(stringResource(R.string.credential_auto_inject_enable))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissAutoInjectPrompt(false) }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun CredentialItem(
    credential: GitCredential,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReverify: () -> Unit,
    onSetDefault: () -> Unit
) {
    SwipeToDeleteRow(
        onDelete = onDelete,
        onClick = onEdit
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GitPlatformIcon(
                platformId = credential.platformId,
                boxSize = 40,
                modifier = Modifier.size(40.dp)
            )
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = credential.host + if (credential.port != null && credential.port != 443 && credential.port != 80) ":${credential.port}" else "",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    HostBadge(platformName = credential.platform.displayName)
                }
                Text(
                    text = credential.username + " · " + authTypeLabel(credential) + if (credential.token.isNotBlank()) " · ${credential.maskedToken}" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (credential.secretUnreadable) {
                    Text(
                        text = stringResource(R.string.credential_secret_unreadable),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    TextButton(onClick = onDelete) {
                        Text(stringResource(R.string.credential_secret_clear), style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text(
                    text = verifyStatusLabel(credential),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (credential.lastVerifiedOk == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(onClick = onSetDefault) {
                Text(stringResource(R.string.credential_set_default), style = MaterialTheme.typography.labelSmall)
            }
            IconButton(onClick = onReverify) {
                Icon(
                    FeatherIcons.RefreshCw,
                    contentDescription = stringResource(R.string.credential_reverify),
                    tint = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.size(18.dp)
                )
            }
            Icon(
                imageVector = FeatherIcons.ChevronRight,
                contentDescription = stringResource(R.string.common_edit),
                tint = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun authTypeLabel(credential: GitCredential): String = when (credential.authType) {
    com.hulicode.feature.credentials.domain.model.GitCredentialAuthType.SSH -> stringResource(R.string.credential_auth_ssh)
    com.hulicode.feature.credentials.domain.model.GitCredentialAuthType.OAUTH -> stringResource(R.string.credential_auth_oauth)
    else -> stringResource(R.string.credential_auth_token)
}

@Composable
private fun verifyStatusLabel(credential: GitCredential): String = when {
    credential.lastVerifiedAt == null -> stringResource(R.string.credential_last_verified_never)
    credential.lastVerifiedOk == true -> stringResource(R.string.credential_last_verified_ok)
    else -> stringResource(R.string.credential_last_verified_failed, credential.lastVerifiedMessage.orEmpty())
}

@Composable
private fun HostBadge(platformName: String) {
    val color = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(Radius.pill))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text = platformName,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1
        )
    }
}

@Composable
private fun GenericCredentialItem(
    credential: GenericCredential,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    SwipeToDeleteRow(onDelete = onDelete, onClick = onEdit) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                FeatherIcons.Key,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = credential.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = listOf(
                        credential.server,
                        credential.username,
                        genericCredentialTypeLabel(credential.type),
                        credential.maskedSecret
                    ).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (credential.note.isNotBlank()) {
                    Text(
                        text = credential.note,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = FeatherIcons.ChevronRight,
                contentDescription = stringResource(R.string.common_edit),
                tint = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** 凭证页页数：仅凭证模式只有凭证一页，双标签模式署名+凭证两页。 */
internal fun credentialPageCount(credentialsOnly: Boolean): Int = if (credentialsOnly) 1 else 2
