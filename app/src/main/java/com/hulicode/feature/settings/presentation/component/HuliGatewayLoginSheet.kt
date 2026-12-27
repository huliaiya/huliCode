package com.hulicode.feature.settings.presentation.component

import android.content.ClipData
import android.util.Patterns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.settings.domain.service.HuliGatewayClient
import com.hulicode.feature.settings.domain.service.HuliGatewayMe
import com.hulicode.feature.settings.domain.service.HuliGatewaySession
import com.hulicode.feature.settings.domain.service.HuliGitHubDeviceCode
import com.hulicode.feature.settings.domain.service.HuliGitHubPollResult
import com.hulicode.feature.settings.data.repository.HuliAccountProfile
import com.hulicode.feature.settings.data.repository.HuliAccountProfileStore
import com.hulicode.feature.settings.domain.service.buildHuliGatewayProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Huli 公益站账号登录弹层：GitHub 设备码 / 邮箱验证码二选一，登录成功自动拉模型组装供应商。
 *
 * - 网关未配置（[HuliGatewayClient.isConfigured] 为假）时只显示「尚未开通」，不发请求。
 * - 打开时若已有公益站供应商带令牌，先调 auth/me 显示已登录态与今日额度；令牌失效回落未登录态。
 * - [onLoginSuccess] 交回组装好的供应商配置：添加流程直接 saveProvider 落库，
 *   编辑页则回填表单字段、随编辑页自动保存。
 * - 退出登录调网关 logout 后经 [onLoggedOut] 交回清掉 apiKey 的配置（保留配置与模型，
 *   不删除供应商）；服务端注销失败也清本地令牌，避免本机留着已想退出的凭据。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun HuliGatewayLoginSheet(
    existingProvider: AIProviderConfig?,
    onLoginSuccess: (AIProviderConfig) -> Unit,
    onLoggedOut: (AIProviderConfig?) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val client = remember { HuliGatewayClient() }
    val profileStore = remember(context) { HuliAccountProfileStore(context) }
    var avatarVersion by remember { mutableStateOf(0) }
    val publicName = stringResource(R.string.provider_huli_public_name)
    val latestExisting by rememberUpdatedState(existingProvider)
    val latestOnLoginSuccess by rememberUpdatedState(onLoginSuccess)
    val latestOnLoggedOut by rememberUpdatedState(onLoggedOut)

    var checking by remember { mutableStateOf(client.isConfigured) }
    var me by remember { mutableStateOf<HuliGatewayMe?>(null) }
    var currentToken by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var device by remember { mutableStateOf<HuliGitHubDeviceCode?>(null) }
    var pollJob by remember { mutableStateOf<Job?>(null) }
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }

    fun showError(message: String?) {
        errorText = context.getString(
            R.string.huli_gateway_error,
            message?.takeIf { it.isNotBlank() } ?: "unknown_error"
        )
    }

    // 登录成功收尾：拉模型组装供应商并交回调用方，再查一次 me 展示账号与额度。
    suspend fun finishLogin(session: HuliGatewaySession) {
        val modelsResult = runCatching { client.fetchModelIds(session.token) }
        val models = modelsResult.getOrElse { latestExisting?.models.orEmpty() }
        val config = buildHuliGatewayProvider(
            existing = latestExisting,
            publicName = publicName,
            gatewayUrl = client.gatewayUrl,
            token = session.token,
            modelIds = models
        )
        latestOnLoginSuccess(config)
        currentToken = session.token
        device = null
        codeSent = false
        code = ""
        me = runCatching { client.me(session.token) }
            .getOrElse { HuliGatewayMe(session.account, null) }
        profileStore.save(me!!.account, me!!.quota)
        avatarVersion++
        modelsResult.exceptionOrNull()?.let { showError(it.message) }
        Toast.makeText(
            context,
            if (models.isEmpty()) {
                context.getString(R.string.huli_gateway_login_success_no_models)
            } else {
                context.getString(R.string.huli_gateway_login_success, models.size)
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    fun startGitHubLogin() {
        if (busy) return
        busy = true
        errorText = null
        pollJob?.cancel()
        pollJob = scope.launch {
            try {
                val deviceCode = client.requestGitHubDeviceCode()
                device = deviceCode
                runCatching { uriHandler.openUri(deviceCode.verificationUri) }
                var intervalSeconds = deviceCode.intervalSeconds.coerceAtLeast(1)
                val deadline = System.currentTimeMillis() + deviceCode.expiresInSeconds * 1000L
                while (System.currentTimeMillis() < deadline) {
                    delay(intervalSeconds * 1000L)
                    // 用户去浏览器授权时可能切后台或瞬时断网：异常视为瞬时不可用，继续轮询到过期。
                    val result = runCatching {
                        client.pollGitHubDeviceToken(deviceCode.deviceCode)
                    }.getOrNull()
                    when (result) {
                        null, HuliGitHubPollResult.Pending -> Unit
                        HuliGitHubPollResult.SlowDown -> intervalSeconds += 5
                        is HuliGitHubPollResult.Success -> {
                            val session = client.githubLogin(result.accessToken)
                            finishLogin(session)
                            return@launch
                        }
                        HuliGitHubPollResult.Expired -> {
                            device = null
                            errorText = context.getString(R.string.huli_gateway_github_expired)
                            return@launch
                        }
                        HuliGitHubPollResult.Denied -> {
                            device = null
                            errorText = context.getString(R.string.huli_gateway_github_denied)
                            return@launch
                        }
                        is HuliGitHubPollResult.Error -> {
                            device = null
                            showError(result.message)
                            return@launch
                        }
                    }
                }
                device = null
                errorText = context.getString(R.string.huli_gateway_github_expired)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                device = null
                showError(e.message)
            } finally {
                busy = false
            }
        }
    }

    fun cancelGitHubLogin() {
        pollJob?.cancel()
        pollJob = null
        device = null
        busy = false
    }

    fun sendEmailCode() {
        if (busy) return
        val target = email.trim()
        if (!Patterns.EMAIL_ADDRESS.matcher(target).matches()) {
            errorText = context.getString(R.string.huli_gateway_email_invalid)
            return
        }
        busy = true
        errorText = null
        scope.launch {
            try {
                client.requestEmailCode(target)
                codeSent = true
                Toast.makeText(
                    context,
                    context.getString(R.string.huli_gateway_code_sent, target),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 含网关未配置邮件服务的 501，message 由服务端给出。
                showError(e.message)
            } finally {
                busy = false
            }
        }
    }

    fun verifyEmailCode() {
        if (busy) return
        if (code.isBlank()) {
            errorText = context.getString(R.string.huli_gateway_code_required)
            return
        }
        busy = true
        errorText = null
        scope.launch {
            try {
                val session = client.verifyEmail(email.trim(), code.trim())
                finishLogin(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e.message)
            } finally {
                busy = false
            }
        }
    }

    fun refreshQuota() {
        val token = currentToken ?: return
        if (busy) return
        busy = true
        errorText = null
        scope.launch {
            try {
                me = client.me(token)
                profileStore.save(me!!.account, me!!.quota)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e.message)
            } finally {
                busy = false
            }
        }
    }

    fun logout() {
        if (busy) return
        busy = true
        errorText = null
        val token = currentToken
        scope.launch {
            try {
                if (!token.isNullOrBlank()) {
                    // 服务端注销失败也继续清本地令牌：用户已明确要退出。
                    runCatching { client.logout(token) }
                }
                val cleared = latestExisting?.copy(apiKey = "", multiKeyEnabled = false)
                profileStore.clear()
                latestOnLoggedOut(cleared)
                me = null
                currentToken = null
                device = null
                codeSent = false
                code = ""
                Toast.makeText(
                    context,
                    R.string.huli_gateway_logged_out,
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                busy = false
            }
        }
    }

    // 打开时已有令牌先查 me：成功显示已登录态，失败（令牌失效或旧手动 Key）回落未登录态。
    LaunchedEffect(Unit) {
        if (!client.isConfigured) {
            checking = false
            return@LaunchedEffect
        }
        val token = existingProvider?.apiKey?.takeIf { it.isNotBlank() }
        if (token == null) {
            checking = false
            return@LaunchedEffect
        }
        runCatching { client.me(token) }
            .onSuccess {
                me = it
                currentToken = token
                profileStore.save(it.account, it.quota)
            }
            .onFailure { showError(it.message) }
        checking = false
    }

    DisposableEffect(Unit) {
        onDispose { pollJob?.cancel() }
    }

    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        val account = me?.account
        if (uri != null && account != null) {
            val profile = HuliAccountProfile(
                accountId = account.id,
                displayName = account.displayName,
                email = account.email,
                avatarUrl = account.avatarUrl,
                provider = account.provider
            )
            scope.launch {
                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    profileStore.saveLocalAvatar(profile, uri)
                }
                if (saved) {
                    avatarVersion++
                    Toast.makeText(context, R.string.huli_account_avatar_saved, Toast.LENGTH_SHORT).show()
                } else {
                    showError(context.getString(R.string.huli_account_avatar_failed))
                }
            }
        }
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.9f)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = stringResource(R.string.huli_gateway_login_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            errorText?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }

            when {
                !client.isConfigured -> {
                    Text(
                        text = stringResource(R.string.huli_gateway_not_configured),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.huli_gateway_not_configured_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                checking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.huli_gateway_checking_login),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                me != null -> {
                    val account = me!!.account
                    val accountLabel = account.displayName.ifBlank {
                        account.email.ifBlank { account.id }
                    }
                    Text(
                        text = stringResource(R.string.huli_gateway_logged_in_title),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        AccountAvatar(
                            profile = HuliAccountProfile(
                                accountId = account.id,
                                displayName = account.displayName,
                                email = account.email,
                                avatarUrl = account.avatarUrl,
                                provider = account.provider
                            ),
                            store = profileStore,
                            version = avatarVersion,
                            size = 56.dp
                        )
                        Column {
                            if (accountLabel.isNotBlank()) {
                                Text(
                                    text = accountLabel,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (account.email.isNotBlank() && account.email != accountLabel) {
                                Text(
                                    text = account.email,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (!account.provider.equals("github", ignoreCase = true)) {
                        // 邮箱登录没有远程头像：可上传本地头像（只存本机，不进备份）。
                        val avatarProfile = HuliAccountProfile(
                            accountId = account.id,
                            email = account.email,
                            provider = account.provider
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            OutlinedButton(
                                onClick = { avatarPicker.launch("image/*") },
                                enabled = !busy,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    stringResource(
                                        if (profileStore.hasLocalAvatar(avatarProfile)) {
                                            R.string.huli_account_avatar_change
                                        } else {
                                            R.string.huli_account_avatar_upload
                                        }
                                    )
                                )
                            }
                            if (profileStore.hasLocalAvatar(avatarProfile)) {
                                TextButton(
                                    onClick = {
                                        profileStore.deleteLocalAvatar(avatarProfile)
                                        avatarVersion++
                                    },
                                    enabled = !busy
                                ) {
                                    Text(
                                        text = stringResource(R.string.huli_account_avatar_delete),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                        Text(
                            text = stringResource(R.string.huli_account_avatar_local_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    me!!.quota?.let { quota ->
                        Text(
                            text = stringResource(
                                R.string.huli_gateway_quota_line,
                                quota.usedToday,
                                quota.dailyLimit,
                                quota.remaining
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (quota.resetAt.isNotBlank()) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_quota_reset,
                                    quota.resetAt
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { refreshQuota() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.huli_gateway_refresh_quota))
                    }
                    Text(
                        text = stringResource(R.string.huli_gateway_logout_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = { logout() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.huli_gateway_logout),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                device != null -> {
                    val deviceCode = device!!
                    Text(
                        text = stringResource(R.string.huli_gateway_github_code_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = deviceCode.userCode,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(
                                        ClipEntry(
                                            ClipData.newPlainText("huli-gateway", deviceCode.userCode)
                                        )
                                    )
                                }
                                Toast.makeText(
                                    context,
                                    R.string.huli_gateway_code_copied,
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.common_copy))
                        }
                        Button(
                            onClick = {
                                runCatching { uriHandler.openUri(deviceCode.verificationUri) }
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.huli_gateway_open_browser))
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.huli_gateway_waiting_github),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { cancelGitHubLogin() }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                else -> {
                    Text(
                        text = stringResource(R.string.huli_gateway_login_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { startGitHubLogin() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(Spacing.sm))
                        }
                        Text(
                            stringResource(
                                if (busy) R.string.huli_gateway_logging_in
                                else R.string.huli_gateway_github_login
                            )
                        )
                    }

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.huli_gateway_email_login),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    AppTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = stringResource(R.string.huli_gateway_email_label),
                        placeholder = stringResource(R.string.huli_gateway_email_hint),
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
                    )
                    OutlinedButton(
                        onClick = { sendEmailCode() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            stringResource(
                                if (codeSent) R.string.huli_gateway_resend_code
                                else R.string.huli_gateway_send_code
                            )
                        )
                    }
                    if (codeSent) {
                        AppTextField(
                            value = code,
                            onValueChange = { code = it },
                            label = stringResource(R.string.huli_gateway_code_label),
                            placeholder = stringResource(R.string.huli_gateway_code_hint),
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        Button(
                            onClick = { verifyEmailCode() },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                stringResource(
                                    if (busy) R.string.huli_gateway_logging_in
                                    else R.string.huli_gateway_verify_login
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}
