package com.hulicode.feature.credentials.presentation.component

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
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
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AppSecondaryButton
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
 * （Gitee 另填 client_secret，本机加密保存）；GitLab 显示设备码，Gitee 在回环
 * 端口监听就绪后自动打开浏览器（优先 Custom Tab）等自动回调，手动粘贴回调
 * 链接只作折叠的兜底。手动令牌入口保留在凭据编辑页，不受影响。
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
        containerColor = settingsPageBackground(),
        // 凭据/敏感内容：容器强制全不透明，不透下层文字。
        sensitiveContent = true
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
                        AppSecondaryButton(
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("redirect-uri", GitOAuth.GITEE_REDIRECT_URI)))
                                }
                                Toast.makeText(context, context.getString(R.string.credential_oauth_copied), Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.credential_oauth_copy_redirect)) }
                    }
                    AppSecondaryButton(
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
                    AppPrimaryButton(
                        onClick = { onSaveConfig(platformId, clientId, clientSecret, proxyUrl) },
                        enabled = clientId.isNotBlank() &&
                            (platformId != "gitee" || clientSecret.isNotBlank() || state.hasSecret ||
                                (clientId.trim() == GitOAuth.DEFAULT_GITEE_CLIENT_ID &&
                                    GitOAuth.isValidProxyUrl(proxyUrl))),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_save_and_authorize)) }
                    AppSecondaryButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                is QuickLoginUiState.RequestingCode -> {
                    Text(
                        text = stringResource(
                            when {
                                state.exchanging -> R.string.credential_oauth_exchanging
                                platformId == "gitee" -> R.string.credential_oauth_preparing
                                else -> R.string.credential_device_requesting
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    AppSecondaryButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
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
                    AppPrimaryButton(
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
                    AppSecondaryButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                is QuickLoginUiState.AwaitingBrowser -> {
                    var pasted by remember(state.authorizeUri) { mutableStateOf("") }
                    // 手动粘贴只是兜底：正常自动回调路径折叠隐藏，
                    // 回环不可用（端口被占/超时）时才自动展开。
                    var showPaste by remember(state.authorizeUri, state.callbackUnavailable) {
                        mutableStateOf(state.callbackUnavailable)
                    }
                    // 回环已监听才进到这个状态，自动打开授权页，用户不用再点一次；
                    // rememberSaveable 保证旋转/重组不重复拉起浏览器。
                    var autoOpenedUri by rememberSaveable { mutableStateOf("") }
                    LaunchedEffect(state.authorizeUri) {
                        if (autoOpenedUri != state.authorizeUri) {
                            autoOpenedUri = state.authorizeUri
                            if (!openAuthorizePage(context, state.authorizeUri)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.credential_oauth_no_browser),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.credential_oauth_gitee_waiting),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.callbackUnavailable) {
                        Text(
                            text = stringResource(R.string.credential_oauth_callback_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    AppPrimaryButton(
                        onClick = { openAuthorizePage(context, state.authorizeUri) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_open_authorize, platformName)) }
                    AppTextButton(
                        onClick = { openAuthorizePage(context, state.authorizeUri, preferCustomTab = false) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.credential_oauth_open_other_browser)) }
                    if (!showPaste) {
                        AppTextButton(
                            onClick = { showPaste = true },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.credential_oauth_paste_toggle)) }
                    } else {
                        Text(
                            text = stringResource(R.string.credential_oauth_paste_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        AppTextField(
                            value = pasted,
                            onValueChange = { pasted = it },
                            label = stringResource(R.string.credential_oauth_paste_code),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        AppSecondaryButton(
                            onClick = { onSubmitGiteeCode(pasted) },
                            enabled = pasted.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.credential_oauth_submit_code)) }
                    }
                    AppSecondaryButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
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
                    AppPrimaryButton(onClick = { onRetry(platformId) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_retry))
                    }
                    AppSecondaryButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                QuickLoginUiState.Idle -> Unit
            }
        }
    }
}

// 打开 OAuth 授权页：优先 Custom Tab（进程保持温热、授权后回环页可自动关闭，
// 回到应用更顺），无支持 Custom Tab 的浏览器时回退普通 ACTION_VIEW；
// [preferCustomTab] 为 false 时走系统默认浏览器/选择器，供用户换浏览器重试。
// 不引入 androidx.browser 依赖（不改构建配置），用 Custom Tabs 协议的
// 公开 Intent extra 手工构造：带 SESSION extra 的 ACTION_VIEW 即被浏览器
// 识别为 Custom Tab。返回是否成功拉起。
private fun openAuthorizePage(
    context: Context, url: String, preferCustomTab: Boolean = true
): Boolean {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    if (preferCustomTab) {
        customTabPackage(context)?.let { pkg ->
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(pkg)
                // Intent 没有 putExtra(String, IBinder) 重载，SESSION 须经 Bundle.putBinder 写入。
                putExtras(Bundle().apply {
                    putBinder("android.support.customtabs.extra.SESSION", null)
                })
                putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
                putExtra(
                    Intent.EXTRA_REFERRER,
                    Uri.parse("android-app://" + context.packageName)
                )
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
    }
    return runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }.isSuccess
}

// 选支持 Custom Tab 的浏览器包名：默认浏览器支持就用默认的（尊重用户选择），
// 否则取第一个支持的；都没有返回 null。包可见性靠 Manifest 的 queries 声明。
@Suppress("DEPRECATION")
private fun customTabPackage(context: Context): String? {
    val pm = context.packageManager
    val serviceIntent = Intent("android.support.customtabs.action.CustomTabsService")
    val supporters = runCatching {
        pm.queryIntentServices(serviceIntent, PackageManager.MATCH_ALL)
            .map { it.serviceInfo.packageName }
    }.getOrDefault(emptyList())
    if (supporters.isEmpty()) return null
    val defaultBrowser = runCatching {
        pm.resolveActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://gitee.com")),
            PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
    }.getOrNull()
    return defaultBrowser?.takeIf { it in supporters } ?: supporters.first()
}
