package com.hulicode.feature.credentials.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.GitPlatformIcon
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.presentation.CredentialViewModel
import com.hulicode.feature.git.domain.model.GitPlatform
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check

/**
 * 提交署名与仓库地址：显示当前会话仓库实际生效的 user.name / user.email / remote.origin.url，
 * 支持全局与单仓库两级署名（单仓库优先），可从已保存的平台账号一键带入用户名与邮箱。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitUserIdentityCard(
    state: CredentialViewModel.UiState,
    onSave: (name: String, email: String, scopeLocal: Boolean, repoUrl: String) -> Unit,
    onFillFromCredential: (GitCredential) -> Unit
) {
    val initialScopeLocal = remember(state.sessionRepoPath, state.repoBound) {
        state.repoBound && (state.localUserName.isNotBlank() || state.localUserEmail.isNotBlank())
    }
    var scopeLocal by remember(state.sessionRepoPath, state.repoBound) { mutableStateOf(initialScopeLocal) }
    var name by remember(state.sessionRepoPath, scopeLocal, state.effectiveUserName, state.localUserName, state.globalUserName) {
        mutableStateOf(
            if (scopeLocal) state.localUserName.ifBlank { state.effectiveUserName }
            else state.globalUserName.ifBlank { state.effectiveUserName }
        )
    }
    var email by remember(state.sessionRepoPath, scopeLocal, state.effectiveUserEmail, state.localUserEmail, state.globalUserEmail) {
        mutableStateOf(
            if (scopeLocal) state.localUserEmail.ifBlank { state.effectiveUserEmail }
            else state.globalUserEmail.ifBlank { state.effectiveUserEmail }
        )
    }
    var repoUrl by remember(state.sessionRepoPath, state.repoUrl) { mutableStateOf(state.repoUrl) }
    var showCredentialPicker by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        SettingsGroupHeader(stringResource(R.string.git_identity_title))
        Text(
            text = stringResource(R.string.git_identity_save_scope_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (state.sessionRepoPath != null) {
            Text(
                text = state.sessionRepoPath,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 当前生效值与两级配置回显
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            shape = RoundedCornerShape(Radius.md),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(Spacing.sm), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (state.effectiveUserName.isNotBlank() || state.effectiveUserEmail.isNotBlank()) {
                    Text(
                        text = stringResource(
                            R.string.git_identity_effective,
                            state.effectiveUserName.ifBlank { stringResource(R.string.git_identity_not_configured) },
                            state.effectiveUserEmail.ifBlank { stringResource(R.string.git_identity_not_configured) }
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                } else {
                    Text(
                        text = stringResource(R.string.git_identity_effective_missing),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    text = "${stringResource(R.string.git_identity_local_name)}: ${state.localUserName.ifBlank { stringResource(R.string.git_identity_not_configured) }} · ${stringResource(R.string.git_identity_local_email)}: ${state.localUserEmail.ifBlank { stringResource(R.string.git_identity_not_configured) }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "${stringResource(R.string.git_identity_global_name)}: ${state.globalUserName.ifBlank { stringResource(R.string.git_identity_not_configured) }} · ${stringResource(R.string.git_identity_global_email)}: ${state.globalUserEmail.ifBlank { stringResource(R.string.git_identity_not_configured) }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 作用域切换：当前仓库 / 全局
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            listOf(
                true to R.string.git_identity_repo_scope,
                false to R.string.git_identity_global_scope
            ).forEach { (local, labelRes) ->
                val selected = scopeLocal == local
                val enabled = local.not() || state.repoBound
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(Radius.pill),
                    modifier = Modifier.clickable(enabled = enabled) {
                        scopeLocal = local
                        name = if (local) state.localUserName.ifBlank { state.effectiveUserName } else state.globalUserName.ifBlank { state.effectiveUserName }
                        email = if (local) state.localUserEmail.ifBlank { state.effectiveUserEmail } else state.globalUserEmail.ifBlank { state.effectiveUserEmail }
                    }
                ) {
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }

        if (state.credentials.isNotEmpty()) {
            AppTextButton(onClick = { showCredentialPicker = true }) {
                Text(stringResource(R.string.git_identity_fill_from_credential))
            }
        }

        AppTextField(
            value = name,
            onValueChange = { name = it },
            label = if (scopeLocal) stringResource(R.string.git_identity_local_name) else stringResource(R.string.git_identity_global_name),
            modifier = Modifier.fillMaxWidth()
        )
        AppTextField(
            value = email,
            onValueChange = { email = it },
            label = if (scopeLocal) stringResource(R.string.git_identity_local_email) else stringResource(R.string.git_identity_global_email),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth()
        )

        SettingsGroupHeader(stringResource(R.string.git_repo_url_title))
        if (state.repoBound) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                val platformId = state.repoPlatformId
                if (platformId != null) {
                    GitPlatformIcon(platformId = platformId, boxSize = 22, modifier = Modifier.size(22.dp))
                    Text(
                        text = stringResource(R.string.git_identity_remote_platform, state.repoPlatformName ?: GitPlatform.GENERIC.displayName),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            AppTextField(
                value = repoUrl,
                onValueChange = { repoUrl = it },
                label = stringResource(R.string.git_remote_url),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            Text(
                text = stringResource(R.string.git_identity_repo_url_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(Spacing.xs))

        AppPrimaryButton(
            onClick = { onSave(name.trim(), email.trim(), scopeLocal, repoUrl.trim()) },
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.common_save),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }

    if (showCredentialPicker) {
        AdaptiveModalBottomSheet(
            onDismissRequest = { showCredentialPicker = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            // 凭据/敏感内容：容器强制全不透明，不透下层文字。
            sensitiveContent = true
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.xl),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.git_identity_fill_credential_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                state.credentials.forEach { cred ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showCredentialPicker = false
                                name = cred.username
                                if (cred.email.isNotBlank()) email = cred.email
                                onFillFromCredential(cred)
                            }
                            .padding(vertical = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GitPlatformIcon(platformId = cred.platformId, boxSize = 30, modifier = Modifier.size(30.dp))
                        Spacer(Modifier.width(Spacing.sm))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(cred.username, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "${cred.platform.displayName} · ${cred.host}" + if (cred.email.isNotBlank()) " · ${cred.email}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
