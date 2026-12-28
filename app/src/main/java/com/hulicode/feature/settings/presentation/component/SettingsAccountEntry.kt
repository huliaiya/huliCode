package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.decodeSampledBitmap
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.settings.data.notification.QuotaResetNotifier
import com.hulicode.feature.settings.data.repository.HuliAccountProfile
import com.hulicode.feature.settings.data.repository.HuliAccountProfileStore
import com.hulicode.feature.settings.domain.service.DEFAULT_HULI_GATEWAY_URL
import com.hulicode.feature.settings.domain.service.HuliGatewayClient
import com.hulicode.feature.settings.domain.service.HuliGatewayException
import com.hulicode.feature.settings.domain.service.findHuliGatewayProvider
import com.hulicode.core.net.addCleartextPolicy
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.User
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 设置页最顶部的账号入口：未登录显示「登录账号」，已登录显示头像 + 名称/邮箱 + 今日额度。
 * 点击跳转独立账号页面（选登录方式、改头像/名字、额度、退出）；无跳转回调时回落登录弹层。
 * 登录态以公益站供应商里的账号令牌为准，展示资料走本机缓存并在进入设置页时刷新。
 */
@Composable
internal fun SettingsAccountEntry(
    providers: List<AIProviderConfig>,
    onSaveProvider: (AIProviderConfig) -> Unit,
    modifier: Modifier = Modifier,
    onOpenAccount: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val store = remember(context) { HuliAccountProfileStore(context) }
    val client = remember { HuliGatewayClient() }
    val gatewayProvider = remember(providers) {
        findHuliGatewayProvider(providers, DEFAULT_HULI_GATEWAY_URL, HULI_PUBLIC_BASE_URL)
    }
    val token = gatewayProvider?.apiKey?.takeIf { it.isNotBlank() }
    var profile by remember { mutableStateOf<HuliAccountProfile?>(null) }
    var resumeTick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { resumeTick++; onPauseOrDispose { } }
    var showSheet by remember { mutableStateOf(false) }
    // 头像文件变更（上传/删除）后靠这个计数触发重读。
    var avatarVersion by remember { mutableStateOf(0) }

    val latestToken by rememberUpdatedState(token)
    val latestGatewayProvider by rememberUpdatedState(gatewayProvider)
    LaunchedEffect(token, resumeTick) {
        if (token == null) {
            profile = null
            return@LaunchedEffect
        }
        // 冷启动 providers 异步加载：token 晚到时先回填缓存资料，
        // 否则 me() 成功前（或非 401 失败时）会误显示未登录。
        profile = store.load(token)
        if (!client.isConfigured) return@LaunchedEffect
        // 快速切号：旧令牌的请求被取消后 runCatching 会吞取消异常，
        // 必须显式重抛并核对令牌仍是最新，否则旧账号资料覆盖新账号。
        runCatching { client.me(token) }
            .onSuccess { me ->
                currentCoroutineContext().ensureActive()
                if (latestToken != token) return@onSuccess
                store.save(me.account, me.quota, token)
                profile = store.load(token)
            }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (latestToken != token) return@onFailure
                // 只有 401 是令牌失效；403 可能是额度/权限限制，误判会把已登录
                // 账号显示成未登录。403 时保留缓存资料展示。
                if (error is HuliGatewayException && error.httpStatus == 401) {
                    // 令牌已被撤销/失效：清资料缓存并取消额度重置通知排程，
                    // 不能午夜还按旧额度发通知（重新登录后按开关恢复）。
                    profile = null
                    store.clear()
                    QuotaResetNotifier.onLoggedOut(context)
                    // 同步清持久令牌：只清 UI/缓存会让供应商里留着失效
                    // 令牌继续被调用，与未登录显示不一致。
                    latestGatewayProvider?.let { provider ->
                        onSaveProvider(
                            provider.copy(
                                apiKey = "",
                                multiKeyEnabled = false,
                                apiKeys = emptyList()
                            )
                        )
                    }
                }
            }
    }

    val loggedIn = token != null && profile != null
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable { if (onOpenAccount != null) onOpenAccount() else showSheet = true }
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (loggedIn) {
            AccountAvatar(
                profile = profile!!,
                store = store,
                version = avatarVersion,
                size = 48.dp
            )
        } else {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    FeatherIcons.User,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (loggedIn) {
                    profile!!.label.ifBlank { stringResource(R.string.huli_account_entry_title) }
                } else {
                    stringResource(R.string.huli_account_login_entry)
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = when {
                    !loggedIn -> stringResource(R.string.huli_account_login_entry_desc)
                    profile!!.quota != null && profile!!.quota!!.dailyLimit > 0 -> stringResource(
                        R.string.huli_gateway_quota_line,
                        java.text.NumberFormat.getIntegerInstance().format(profile!!.quota!!.usedToday),
                        java.text.NumberFormat.getIntegerInstance().format(profile!!.quota!!.dailyLimit),
                        profile!!.quota!!.remaining
                    )
                    profile!!.email.isNotBlank() && profile!!.email != profile!!.label ->
                        profile!!.email
                    else -> stringResource(R.string.huli_gateway_logged_in_title)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (loggedIn && profile!!.quota != null &&
                profile!!.quota!!.dailyTokenLimit > 0
            ) {
                Text(
                    text = stringResource(
                        R.string.huli_gateway_token_quota_line,
                        java.text.NumberFormat.getIntegerInstance().format(profile!!.quota!!.tokensUsedToday),
                        java.text.NumberFormat.getIntegerInstance().format(profile!!.quota!!.dailyTokenLimit),
                        profile!!.quota!!.tokensRemaining
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (loggedIn) {
                Text(
                    text = stringResource(
                        if (profile!!.githubBound) {
                            R.string.huli_gateway_github_bound
                        } else {
                            R.string.huli_gateway_github_unbound
                        }
                    ) + " · " + stringResource(
                        if (profile!!.emailBound) {
                            R.string.huli_gateway_email_bound
                        } else {
                            R.string.huli_gateway_email_unbound
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (loggedIn && profile!!.email.isNotBlank() &&
                profile!!.email != profile!!.label && profile!!.quota != null
            ) {
                Text(
                    text = profile!!.email,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Icon(
            FeatherIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }

    if (showSheet) {
        HuliGatewayLoginSheet(
            existingProvider = gatewayProvider,
            onLoginSuccess = { config ->
                onSaveProvider(config)
                // 登录与绑定确认都先落资料再回调：绑定后令牌可能不变
                // （LaunchedEffect(token) 不会重跑），靠这里重读缓存刷新
                // 绑定状态与合并后额度。
                profile = store.load(config.apiKey)
                avatarVersion++
            },
            onLoggedOut = { cleared ->
                cleared?.let { onSaveProvider(it) }
                profile = null
                avatarVersion++
            },
            onDismiss = {
                showSheet = false
                profile = if (token != null) store.load(token) else null
                avatarVersion++
            }
        )
    }
}

/**
 * 账号头像：GitHub 登录显示 GitHub 头像（远程下载解码），邮箱登录显示本机上传的头像文件；
 * 都没有时显示名称首字占位。
 */
@Composable
internal fun AccountAvatar(
    profile: HuliAccountProfile,
    store: HuliAccountProfileStore,
    version: Int,
    size: Dp,
    modifier: Modifier = Modifier
) {
    var bitmap by remember(profile.accountId, profile.email, profile.avatarUrl, version) {
        mutableStateOf<ImageBitmap?>(null)
    }
    LaunchedEffect(profile.accountId, profile.email, profile.avatarUrl, version) {
        bitmap = withContext(Dispatchers.IO) {
            // 本地上传头像优先于 GitHub 头像（绑定后仍显示用户自己上传的）。
            val local = if (store.hasLocalAvatar(profile)) {
                decodeSampledBitmap(store.localAvatarFile(profile).absolutePath, 256)
            } else {
                null
            }
            // 远程头像只下载白名单地址（https + githubusercontent.com），
            // 污染地址指向内网/localhost 时不发请求。
            local ?: profile.avatarUrl
                .takeIf { HuliGatewayClient.isTrustedAvatarUrl(it) }
                ?.let { url ->
                runCatching {
                    val request = Request.Builder().url(url).build()
                    AVATAR_CLIENT.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val body = response.body ?: return@use null
                        // 先看声明长度，再流式读取并在超限时中止：
                        // body.bytes() 会把超大响应整份读进内存才发现超限。
                        if (body.contentLength() > MAX_REMOTE_AVATAR_BYTES) return@use null
                        val bytes = body.byteStream().use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > MAX_REMOTE_AVATAR_BYTES) return@use null
                                out.write(buffer, 0, read)
                            }
                            out.toByteArray()
                        }
                        bytes?.let { decodeSampledBitmap(it, 256) }
                    }
                }.getOrNull()
            } ?: if (store.hasLocalAvatar(profile)) {
                decodeSampledBitmap(store.localAvatarFile(profile).absolutePath, 256)
            } else {
                null
            }
        }
    }
    val image = bitmap
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.size(size).clip(CircleShape)
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = profile.label.take(1).uppercase().ifBlank { "?" },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

private const val MAX_REMOTE_AVATAR_BYTES = 4 * 1024 * 1024

private val AVATAR_CLIENT: OkHttpClient by lazy {
    OkHttpClient.Builder().addCleartextPolicy()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        // 禁重定向：白名单地址 302 到内网也不能跟随。
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
}
