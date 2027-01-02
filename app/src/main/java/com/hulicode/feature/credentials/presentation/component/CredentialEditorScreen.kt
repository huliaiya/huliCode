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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AppSecondaryButton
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
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.GitPlatformIcon
import com.hulicode.core.ui.openUrl
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitCredentialAuthType
import com.hulicode.feature.credentials.presentation.CredentialTestUiResult
import com.hulicode.feature.credentials.domain.model.CredentialVerifyError
import com.hulicode.feature.git.domain.model.GitPlatform
import kotlinx.coroutines.launch
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff

/**
 * 凭据编辑 / 新增底部弹层：按平台预填域名，支持令牌（密码框可切换可见）、SSH 密钥（生成或导入）、
 * 保存前「测试连接」验证令牌与权限；令牌只显示末尾掩码。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CredentialEditorSheet(
    platform: GitPlatform,
    initial: GitCredential?,
    testing: Boolean,
    testResult: CredentialTestUiResult?,
    onTest: (GitCredential) -> Unit,
    onClearTest: () -> Unit,
    onStartGitHubLogin: () -> Unit,
    onStartOAuthLogin: (String) -> Unit = {},
    onGenerateSshKey: ((String, String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onSave: (GitCredential, Boolean) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    var host by remember(initial) { mutableStateOf(initial?.host ?: platform.defaultHost) }
    var port by remember(initial) { mutableStateOf(initial?.port?.toString().orEmpty()) }
    var username by remember(initial) { mutableStateOf(initial?.username.orEmpty()) }
    var email by remember(initial) { mutableStateOf(initial?.email.orEmpty()) }
    var authType by remember(initial) {
        mutableStateOf(
            when (initial?.authType) {
                GitCredentialAuthType.SSH -> GitCredentialAuthType.SSH
                else -> GitCredentialAuthType.TOKEN
            }
        )
    }
    var token by remember(initial) { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var sshPrivate by remember(initial) { mutableStateOf(initial?.sshPrivateKey.orEmpty()) }
    var sshPublic by remember(initial) { mutableStateOf(initial?.sshPublicKey.orEmpty()) }
    var privateVisible by remember { mutableStateOf(false) }
    var showImportKey by remember { mutableStateOf(initial?.sshPrivateKey.isNullOrBlank().not()) }

    val effectiveToken = token.ifBlank { initial?.token.orEmpty() }
    val effectiveHost = host.trim().lowercase()
    val effectivePort = port.trim().toIntOrNull()
    val canSave = effectiveHost.isNotBlank() && username.trim().isNotBlank() && when (authType) {
        GitCredentialAuthType.SSH -> sshPrivate.isNotBlank()
        else -> effectiveToken.isNotBlank()
    }
    val verified = testResult is CredentialTestUiResult.Success
    val canSubmit = canSave && verified

    fun credentialId(): String {
        initial?.let { return it.id }
        val hostKey = if (effectivePort != null && effectivePort != 443 && effectivePort != 80) "$effectiveHost:$effectivePort" else effectiveHost
        return "${platform.id}|$hostKey|${username.trim()}"
    }

    fun currentCredential(): GitCredential = GitCredential(
        id = credentialId(),
        host = effectiveHost,
        username = username.trim(),
        token = if (authType == GitCredentialAuthType.SSH) "" else effectiveToken,
        platformId = platform.id,
        port = effectivePort,
        email = email.trim(),
        authType = authType,
        sshPrivateKey = if (authType == GitCredentialAuthType.SSH) sshPrivate else "",
        sshPublicKey = if (authType == GitCredentialAuthType.SSH) sshPublic else "",
        lastVerifiedAt = initial?.lastVerifiedAt,
        lastVerifiedOk = initial?.lastVerifiedOk,
        lastVerifiedMessage = initial?.lastVerifiedMessage,
        oauthRefreshToken = initial?.oauthRefreshToken.orEmpty(),
        oauthExpiresAt = initial?.oauthExpiresAt,
        oauthClientId = initial?.oauthClientId.orEmpty()
    )

    fun tokenPageUrl(): String? {
        val path = platform.tokenCreatePath ?: return null
        if (effectiveHost.isBlank()) return null
        val scheme = if (effectivePort == 80) "http" else "https"
        val hostPart = if (effectivePort != null && effectivePort != 443 && effectivePort != 80) "$effectiveHost:$effectivePort" else effectiveHost
        return "$scheme://$hostPart$path"
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        // 凭据/敏感内容：容器强制全不透明，不透下层文字。
        sensitiveContent = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                GitPlatformIcon(platformId = platform.id, boxSize = 32, modifier = Modifier.size(32.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (initial == null) stringResource(R.string.credential_add) else stringResource(R.string.credential_edit),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = platform.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                text = stringResource(platformDescriptionRes(platform)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (platform == GitPlatform.GITHUB || platform == GitPlatform.GITLAB || platform == GitPlatform.GITEE) {
                AppSecondaryButton(
                    onClick = {
                        onDismiss()
                        if (platform == GitPlatform.GITHUB) onStartGitHubLogin()
                        else onStartOAuthLogin(platform.id)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.credential_quick_auth) + " (" + platform.displayName + ")")
                }
            }

            if (platform.hasTokenCreatePage) {
                val url = tokenPageUrl()
                AppSecondaryButton(
                    onClick = { url?.let { openUrl(context, it) } },
                    enabled = url != null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.credential_create_token))
                }
                Text(
                    text = stringResource(R.string.credential_create_token_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(Radius.md),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(Spacing.sm)) {
                    Text(
                        text = stringResource(R.string.credential_token_steps_title),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(platformTokenStepsRes(platform)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AppTextField(
                value = host,
                onValueChange = { host = it },
                label = stringResource(R.string.credential_host),
                placeholder = if (platform == GitPlatform.GITEA || platform == GitPlatform.GENERIC) {
                    stringResource(R.string.credential_host_hint_custom)
                } else platform.defaultHost,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            AppTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit) },
                label = stringResource(R.string.git_remote_port),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            AppTextField(
                value = username,
                onValueChange = { username = it },
                label = stringResource(R.string.credential_username_label),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            AppTextField(
                value = email,
                onValueChange = { email = it },
                label = stringResource(R.string.credential_email_label),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text(stringResource(R.string.credential_auth_type), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                listOf(
                    GitCredentialAuthType.TOKEN to R.string.credential_auth_token,
                    GitCredentialAuthType.SSH to R.string.credential_auth_ssh
                ).forEach { (type, labelRes) ->
                    val selected = authType == type
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(Radius.pill),
                        modifier = Modifier.clickable {
                            authType = type
                            onClearTest()
                        }
                    ) {
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            if (authType == GitCredentialAuthType.TOKEN) {
                if (initial != null && initial.token.isNotBlank() && token.isBlank()) {
                    Text(
                        text = stringResource(R.string.credential_token_masked, initial.maskedToken),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AppTextField(
                    value = token,
                    onValueChange = { token = it; onClearTest() },
                    label = stringResource(R.string.credential_token_label),
                    placeholder = stringResource(R.string.credential_token_hint),
                    singleLine = true,
                    visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { tokenVisible = !tokenVisible }) {
                            Icon(
                                if (tokenVisible) FeatherIcons.EyeOff else FeatherIcons.Eye,
                                contentDescription = if (tokenVisible) stringResource(R.string.common_hide) else stringResource(R.string.common_show)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AppSecondaryButton(
                        onClick = {
                            onGenerateSshKey { priv, pub ->
                                sshPrivate = priv
                                sshPublic = pub
                                showImportKey = true
                                onClearTest()
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.credential_ssh_generate)) }
                    AppSecondaryButton(
                        onClick = { showImportKey = !showImportKey },
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.credential_ssh_import)) }
                }
                if (sshPublic.isNotBlank()) {
                    Text(stringResource(R.string.credential_ssh_public_key), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(Radius.md),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(Spacing.sm)) {
                            Text(
                                text = sshPublic,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText("ssh-public", sshPublic)))
                                }
                            }) {
                                Icon(FeatherIcons.Copy, contentDescription = stringResource(R.string.git_copy_short_hash))
                            }
                        }
                    }
                }
                if (showImportKey || sshPrivate.isNotBlank()) {
                    AppTextField(
                        value = sshPrivate,
                        onValueChange = { sshPrivate = it; onClearTest() },
                        label = stringResource(R.string.credential_ssh_private_key),
                        singleLine = false,
                        minLines = 3,
                        visualTransformation = if (privateVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { privateVisible = !privateVisible }) {
                                Icon(
                                    if (privateVisible) FeatherIcons.EyeOff else FeatherIcons.Eye,
                                    contentDescription = if (privateVisible) stringResource(R.string.common_hide) else stringResource(R.string.common_show)
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            AppSecondaryButton(
                onClick = { onTest(currentCredential()) },
                enabled = canSave && !testing,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    stringResource(if (testing) R.string.credential_testing else R.string.credential_test_connection)
                )
            }
            if (testResult != null) {
                val (ok, message) = when (testResult) {
                    is CredentialTestUiResult.Success -> true to testResult.message.orEmpty()
                    is CredentialTestUiResult.Failure -> false to when (testResult.error) {
                        CredentialVerifyError.INVALID_TOKEN -> stringResource(R.string.credential_test_invalid_token)
                        CredentialVerifyError.FORBIDDEN -> stringResource(R.string.credential_test_forbidden)
                        CredentialVerifyError.NETWORK -> stringResource(R.string.credential_test_network, effectiveHost)
                        else -> stringResource(R.string.credential_test_unknown, testResult.message.orEmpty())
                    }
                }
                Text(
                    text = if (ok) stringResource(R.string.credential_test_success, message) else message,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            }

            AppPrimaryButton(
                onClick = {
                    onSave(currentCredential(), verified || authType == GitCredentialAuthType.SSH)
                    onDismiss()
                },
                enabled = canSubmit,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (initial != null) stringResource(R.string.common_save) else stringResource(R.string.common_add),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            }
            if (!verified) {
                Text(
                    text = stringResource(R.string.credential_test_required),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
