package com.hulicode.feature.credentials.presentation.component

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.GitPlatformIcon
import com.hulicode.core.ui.openUrl
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.feature.credentials.presentation.QuickLoginUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * GitLab / Gitee 一键授权弹层：未配置自有 OAuth 应用时引导注册并填 client_id
 * （Gitee 另填 client_secret，本机加密保存）；GitLab 显示设备码，Gitee 打开浏览器
 * 等回环回调并提供手动粘贴授权码兜底。手动令牌入口保留在凭据编辑页，不受影响。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OAuthQuickAuthSheet(
    state: QuickLoginUiState,
    onSaveConfig: (platformId: String, clientId: String, clientSecret: String, proxyUrl: String) -> Unit,
    onSubmitGiteeCode: (String) -> Unit,
    onCancel: () -> Unit,
    onRetry: (platformId: String) -> Unit,
    onSuccessDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val platformId = when (state) {
        is QuickLoginUiState.NeedsConfig -> state.platformId
        is QuickLoginUiState.RequestingCode -> state.platformId
        is QuickLoginUiState.Awaiting -> state.platformId
        is QuickLoginUiState.AwaitingBrowser -> state.platformId
        is QuickLoginUiState.Success -> state.platformId
        is QuickLoginUiState.Failed -> state.platformId
        QuickLoginUiState.Idle -> "gitlab"
    }
    val platformName = if (platformId == "gitee") "Gitee" else "GitLab"

    LaunchedEffect(state) {
        if (state is QuickLoginUiState.Success) {
            delay(if (state.replacedExistingToken) 4000 else 1400)
            onSuccessDismiss()
        }
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onCancel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = settingsPageBackground()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                GitPlatformIcon(platformId = platformId, boxSize = 36, modifier = Modifier.size(36.dp))
                Column {
                    Text(
                        text = stringResource(R.string.credential_oauth_title, platformName),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.credential_oauth_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            when (state) {
                is QuickLoginUiState.NeedsConfig -> {
                    var clientId by remember(state) { mutableStateOf(state.clientId) }
                    var clientSecret by remember(state) { mutableStateOf("") }
                    var proxyUrl by remember(state) { mutableStateOf(state.proxyUrl) }
                    Text(
                        text = stringResource(
                            if (platformId == "gitee") R.string.credential_oauth_setup_gitee
                            else R.string.credential_oauth_setup_gitlab
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (platformId == "gitee") {
                        Text(
                            text = stringResource(R.string.credential_oauth_redirect_uri, GitOAuth.GITEE_REDIRECT_URI),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("redirect-uri", GitOAuth.GITEE_REDIRECT_URI)))
                                }
                                Toast.makeText(context, context.getString(R.string.credential_oauth_copied), Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.credential_oauth_copy_redirect)) }
                    }
                    OutlinedButton(
                        onClick = { openUrl(context, GitOAuth.registerUrl(platformId)) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_register, platformName)) }
                    AppTextField(
                        value = clientId,
                        onValueChange = { clientId = it },
                        label = stringResource(R.string.credential_oauth_client_id),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (platformId == "gitee") {
                        AppTextField(
                            value = clientSecret,
                            onValueChange = { clientSecret = it },
                            label = stringResource(
                                if (state.hasSecret) R.string.credential_oauth_client_secret_saved
                                else R.string.credential_oauth_client_secret
                            ),
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (platformId == "gitee") {
                        AppTextField(
                            value = proxyUrl,
                            onValueChange = { proxyUrl = it },
                            label = stringResource(R.string.credential_oauth_proxy_url),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Button(
                        onClick = { onSaveConfig(platformId, clientId, clientSecret, proxyUrl) },
                        enabled = clientId.isNotBlank() &&
                            (platformId != "gitee" || clientSecret.isNotBlank() || state.hasSecret ||
                                (clientId.trim() == GitOAuth.DEFAULT_GITEE_CLIENT_ID &&
                                    GitOAuth.isValidProxyUrl(proxyUrl))),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_save_and_authorize)) }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                is QuickLoginUiState.RequestingCode -> {
                    Text(
                        text = stringResource(R.string.credential_device_requesting),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                is QuickLoginUiState.Awaiting -> {
                    Text(
                        text = stringResource(R.string.credential_device_instruction),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = state.userCode,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("device-code", state.userCode)))
                            }
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(state.verificationUri)))
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_device_authorize_and_open)) }
                    Text(
                        text = stringResource(R.string.credential_device_waiting),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                is QuickLoginUiState.AwaitingBrowser -> {
                    var pasted by remember(state) { mutableStateOf("") }
                    Text(
                        text = stringResource(R.string.credential_oauth_gitee_waiting),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { openUrl(context, state.authorizeUri) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_open_authorize, platformName)) }
                    AppTextField(
                        value = pasted,
                        onValueChange = { pasted = it },
                        label = stringResource(R.string.credential_oauth_paste_code),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(
                        onClick = { onSubmitGiteeCode(pasted) },
                        enabled = pasted.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_submit_code)) }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                is QuickLoginUiState.Success -> {
                    Text(
                        text = stringResource(R.string.credential_device_success, state.username),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (state.replacedExistingToken) {
                        Text(
                            text = stringResource(R.string.credential_oauth_replaced_pat),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                is QuickLoginUiState.Failed -> {
                    Text(
                        text = stringResource(R.string.credential_device_failed, state.message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Button(onClick = { onRetry(platformId) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_retry))
                    }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                QuickLoginUiState.Idle -> Unit
            }
        }
    }
}
