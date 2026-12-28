package com.hulicode.feature.settings.presentation.component

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Patterns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.runtime.produceState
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
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.settings.domain.service.HuliBindKind
import com.hulicode.feature.settings.domain.service.HuliBindPreview
import com.hulicode.feature.settings.domain.service.HuliBindUsage
import com.hulicode.feature.settings.domain.service.HuliGatewayAccount
import com.hulicode.feature.settings.domain.service.HuliGatewayBindResult
import com.hulicode.feature.settings.domain.service.HuliGatewayClient
import com.hulicode.feature.settings.domain.service.HuliGatewayException
import com.hulicode.feature.settings.domain.service.HuliGatewayMe
import com.hulicode.feature.settings.domain.service.HuliGatewayPublicConfig
import com.hulicode.feature.settings.domain.service.HuliGatewaySession
import com.hulicode.feature.settings.domain.service.HuliGitHubDeviceCode
import com.hulicode.feature.settings.domain.service.HuliGitHubPollResult
import com.hulicode.feature.settings.data.notification.QuotaResetNotifier
import com.hulicode.feature.settings.data.repository.HuliAccountProfile
import com.hulicode.feature.settings.data.repository.HuliAccountProfileStore
import com.hulicode.feature.settings.domain.service.DEFAULT_HULI_GATEWAY_URL
import com.hulicode.feature.settings.domain.service.buildHuliGatewayProvider
import com.hulicode.feature.settings.domain.service.findHuliGatewayProvider
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Huli 公益站账号登录弹层：GitHub 设备码 / 邮箱验证码二选一，登录成功自动拉模型组装供应商。
 *
 * - 网关未配置（[HuliGatewayClient.isConfigured] 为假）时只显示「尚未开通」，不发请求。
 * - 打开时若已有公益站供应商带令牌，先调 auth/me 显示已登录态与今日额度；令牌失效回落未登录态。
 * - [onLoginSuccess] 交回组装好的供应商配置：添加流程直接 saveProvider 落库，
 *   编辑页则回填表单字段、随编辑页自动保存。
 * - 双向绑定两步确认：已登录账号可绑 GitHub、GitHub 账号可绑邮箱；先预览
 *   两账号用量（邮箱冲突时用户选保留哪个邮箱），确认后才合并。普通 GitHub /
 *   邮箱登录不自动合并。绑定响应无新令牌时保留当前令牌，并刷新资料与额度。
 * - 退出登录调网关 logout 后经 [onLoggedOut] 交回清掉 apiKey 的配置（保留配置与模型，
 *   不删除供应商）；服务端注销失败也清本地令牌，避免本机留着已想退出的凭据。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun HuliGatewayAccountContent(
    existingProvider: AIProviderConfig?,
    onLoginSuccess: (AIProviderConfig) -> Unit,
    onLoggedOut: (AIProviderConfig?) -> Unit,
    onDismiss: () -> Unit,
    asPage: Boolean = false
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val client = remember { HuliGatewayClient() }
    val profileStore = remember(context) { HuliAccountProfileStore(context) }
    // 额度重置通知开关（默认关）：状态存本机，开启时按当前 reset_at 排程。
    var quotaResetNotifyEnabled by remember {
        mutableStateOf(QuotaResetNotifier.isEnabled(context))
    }
    var notificationsGranted by remember {
        mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
    LifecycleResumeEffect(Unit) {
        notificationsGranted =
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        quotaResetNotifyEnabled = QuotaResetNotifier.isEnabled(context)
        onPauseOrDispose { }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        notificationsGranted =
            NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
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
    // 轮询代次：取消后立刻重开时，旧任务的 finally/回调不得清掉新任务状态。
    var pollGeneration by remember { mutableStateOf(0) }
    // 刚登录成功落库的配置：退出时以它为准清令牌，不依赖父级 providers
    // 是否已刷新（刚登录立刻退出时 latestExisting 可能还是旧值/null）。
    var lastLoginConfig by remember { mutableStateOf<AIProviderConfig?>(null) }
    var bindingGitHub by remember { mutableStateOf(false) }
    // GitHub 已授权、正在换公益站令牌（网络失败自动重试期间保持等待态）。
    var exchangingGitHub by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }
    // 发码冷却倒计时：服务端 60 秒冷却，按钮同步禁用并显示剩余秒数，
    // 不再能一直点（点了也只会撞冷却）。按邮箱记，换邮箱可立即发新码。
    var emailCooldownFor by remember { mutableStateOf("") }
    var emailCooldownUntilMs by remember { mutableStateOf(0L) }
    var bindCooldownFor by remember { mutableStateOf("") }
    var bindCooldownUntilMs by remember { mutableStateOf(0L) }
    var cooldownNowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(emailCooldownUntilMs, bindCooldownUntilMs) {
        while (System.currentTimeMillis() <
            maxOf(emailCooldownUntilMs, bindCooldownUntilMs)
        ) {
            cooldownNowMs = System.currentTimeMillis()
            delay(250L)
        }
        cooldownNowMs = System.currentTimeMillis()
    }
    fun cooldownRemainingSeconds(forEmail: String, untilMs: Long, current: String): Int {
        if (untilMs <= cooldownNowMs) return 0
        if (!forEmail.equals(current.trim(), ignoreCase = true)) return 0
        return ((untilMs - cooldownNowMs + 999L) / 1000L).toInt()
    }
    // 双向绑定两步确认：待确认单预览 + 用户选定的保留账号（keep_account_id）。
    // 对方凭据只在发起请求时用一次，预览后靠 bind_id 确认，不在本机留存。
    var bindPreview by remember { mutableStateOf<HuliBindPreview?>(null) }
    var keepAccountId by remember { mutableStateOf<String?>(null) }
    // 普通 GitHub 登录 bind_hint：已验证邮箱已有邮箱账号、未自动合并时的提示邮箱。
    var bindHintEmail by remember { mutableStateOf("") }
    // 公开状态（注册/模型/维护开关）：打开时拉取，关闭时提前横幅提示；
    // 拉取失败保持 null（未知，不显示横幅，仍走服务端报错）。
    var publicConfig by remember { mutableStateOf<HuliGatewayPublicConfig?>(null) }
    // 首登建号提示：本次登录新建账号时建议绑定的另一边（github/email）。
    var newAccountBindSuggestion by remember { mutableStateOf("") }
    var showBindEmailForm by remember { mutableStateOf(false) }
    var bindEmail by remember { mutableStateOf("") }
    var bindEmailCode by remember { mutableStateOf("") }
    var bindEmailCodeSent by remember { mutableStateOf(false) }
    val emailCooldownRemaining =
        cooldownRemainingSeconds(emailCooldownFor, emailCooldownUntilMs, email)
    val bindCooldownRemaining =
        cooldownRemainingSeconds(bindCooldownFor, bindCooldownUntilMs, bindEmail)
    var editingName by remember { mutableStateOf("") }
    // 上次与服务端同步的名字 + 所属账号：缓存资料先到、网络 me 后到或额度刷新
    // 返回服务端改名时，只在用户没改过（editingName 仍等于同步值）或切账号时回填，
    // 不覆盖正在输入的名字。
    var editingNameAccountId by remember { mutableStateOf<String?>(null) }
    var syncedName by remember { mutableStateOf("") }
    LaunchedEffect(me?.account?.id, me?.account?.displayName) {
        val account = me?.account ?: return@LaunchedEffect
        if (editingNameAccountId != account.id) {
            editingNameAccountId = account.id
            editingName = account.displayName
            syncedName = account.displayName
        } else if (editingName == syncedName) {
            editingName = account.displayName
            syncedName = account.displayName
        }
    }

    fun showError(message: String?) {
        errorText = if (message == HuliGatewayClient.NETWORK_ERROR_CODE) {
            context.getString(R.string.huli_gateway_network_error)
        } else {
            context.getString(
                R.string.huli_gateway_error,
                message?.takeIf { it.isNotBlank() } ?: "unknown_error"
            )
        }
    }

    // 带错误码的映射：注册关闭/模型关闭/维护给本地化文案，
    // 不透传服务端中文（英文界面也正确）；其余走通用 showError。
    // 参数用 Throwable：runCatching 的 exceptionOrNull/onFailure 给的都是
    // Throwable，只收 Exception 会让那两处调用编译不过。
    fun showError(error: Throwable) {
        val code = (error as? HuliGatewayException)?.code
        errorText = when (code) {
            "registration_closed" ->
                context.getString(R.string.huli_gateway_registration_closed)
            "models_closed", "model_not_allowed" ->
                context.getString(R.string.huli_gateway_models_closed)
            "service_paused" ->
                context.getString(R.string.huli_gateway_service_paused)
            else -> null
        }
        if (errorText == null) showError(error.message)
    }

    fun clearBindPending() {
        bindPreview = null
        keepAccountId = null
    }

    // 绑定错误映射：邮箱不一致 / 已绑其他账号给双语提示，其余透传服务端 message。
    fun showBindError(error: Exception) {
        val gatewayError = error as? HuliGatewayException
        errorText = when (gatewayError?.code) {
            HuliGatewayClient.NETWORK_ERROR_CODE ->
                context.getString(R.string.huli_gateway_network_error)
            "verified_email_mismatch", "verified_email_required" ->
                context.getString(R.string.huli_gateway_bind_mismatch)
            "github_already_bound", "email_already_bound", "account_conflict" ->
                context.getString(R.string.huli_gateway_bind_already_bound_other)
            "bind_expired", "bind_cancelled", "bind_not_found", "bind_conflict",
            "bind_already_confirmed", "keep_account_required", "invalid_keep_account" ->
                context.getString(R.string.huli_gateway_bind_expired_or_changed)
            else -> null
        }
        if (errorText == null) showError(error)
    }

    // 登录成功收尾：拉模型组装供应商并交回调用方，再查一次 me 展示账号与额度。
    // 普通登录不自动合并账号，合并只走下面的双向绑定两步确认。
    suspend fun finishLogin(session: HuliGatewaySession) {
        val modelsResult = runCatching { client.fetchModelIds(session.token) }
        // 取消后不得再落库令牌（runCatching 会吞掉取消异常）。
        currentCoroutineContext().ensureActive()
        val models = modelsResult.getOrElse { latestExisting?.models.orEmpty() }
        val config = buildHuliGatewayProvider(
            existing = latestExisting,
            publicName = publicName,
            gatewayUrl = client.lastSuccessfulBaseUrl ?: client.gatewayUrl,
            token = session.token,
            modelIds = models
        )
        lastLoginConfig = config
        currentToken = session.token
        device = null
        codeSent = false
        code = ""
        bindHintEmail = session.bindHintEmail
        newAccountBindSuggestion =
            if (session.isNewAccount) session.bindSuggestion else ""
        clearBindPending()
        // 登录后强制刷新资料与额度，不吃旧缓存；先落资料再回调，
        // 设置页账号入口在 onLoginSuccess 里重读缓存即可显示最新状态。
        me = runCatching { client.me(session.token, forceRefresh = true) }
            .getOrElse { e -> if (e is CancellationException) throw e; HuliGatewayMe(session.account, null) }
        currentCoroutineContext().ensureActive()
        profileStore.save(me!!.account, me!!.quota, currentToken)
        QuotaResetNotifier.onQuotaRefreshed(context, me!!.quota?.resetAt)
        avatarVersion++
        latestOnLoginSuccess(config)
        modelsResult.exceptionOrNull()?.let { showError(it) }
        Toast.makeText(
            context,
            when {
                session.isNewAccount ->
                    context.getString(R.string.huli_gateway_new_account_created)
                models.isEmpty() ->
                    context.getString(R.string.huli_gateway_login_success_no_models)
                else ->
                    context.getString(R.string.huli_gateway_login_success, models.size)
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * 绑定确认成功收尾：响应无新 token 时保留当前令牌不覆盖；
     * 强制刷新资料与额度（合并后用量已相加），先落资料再回调，
     * 令牌不变时设置页入口也能靠回调重读缓存刷新绑定状态与额度。
     */
    suspend fun finishBind(
        kind: HuliBindKind,
        result: HuliGatewayBindResult,
        fallbackToken: String
    ) {
        val effectiveToken = HuliGatewayClient.effectiveBindToken(result, fallbackToken)
        // 保留对方账号时账号 id 变化：本机头像按账号隔离，合并前先把当前账号的
        // 本地头像迁到保留账号（保留账号已有本地头像时不覆盖）。
        val previousAccount = me?.account
        if (previousAccount != null && previousAccount.id.isNotBlank() &&
            previousAccount.id != result.account.id
        ) {
            runCatching {
                val from = profileStore.localAvatarFile(
                    HuliAccountProfile(
                        accountId = previousAccount.id,
                        email = previousAccount.email
                    )
                )
                val to = profileStore.localAvatarFile(
                    HuliAccountProfile(
                        accountId = result.account.id,
                        email = result.account.email
                    )
                )
                if (from.isFile && from.length() > 0 && !to.exists()) {
                    to.parentFile?.mkdirs()
                    from.copyTo(to)
                }
            }
        }
        val refreshed = runCatching { client.me(effectiveToken, forceRefresh = true) }
        currentCoroutineContext().ensureActive()
        me = refreshed.getOrElse { HuliGatewayMe(result.account, null) }
        profileStore.save(me!!.account, me!!.quota, effectiveToken)
        QuotaResetNotifier.onQuotaRefreshed(context, me!!.quota?.resetAt)
        val config = buildHuliGatewayProvider(
            existing = lastLoginConfig ?: latestExisting,
            publicName = publicName,
            gatewayUrl = client.lastSuccessfulBaseUrl ?: client.gatewayUrl,
            token = effectiveToken,
            modelIds = (lastLoginConfig ?: latestExisting)?.models.orEmpty()
        )
        lastLoginConfig = config
        currentToken = effectiveToken
        device = null
        bindHintEmail = ""
        newAccountBindSuggestion = ""
        showBindEmailForm = false
        bindEmailCode = ""
        bindEmailCodeSent = false
        clearBindPending()
        avatarVersion++
        latestOnLoginSuccess(config)
        Toast.makeText(
            context,
            context.getString(
                if (kind == HuliBindKind.GITHUB) {
                    R.string.huli_gateway_bind_success
                } else {
                    R.string.huli_gateway_bind_email_success
                }
            ),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 预览到手：已完成（旧式幂等响应）直接收尾，否则展示预览等用户确认。 */
    suspend fun handleBindPreview(
        preview: HuliBindPreview,
        fallbackToken: String
    ) {
        val completed = preview.completedResult
        if (completed != null) {
            finishBind(preview.kind, completed, fallbackToken)
            return
        }
        bindPreview = preview
        // 默认保留当前账号（当前登录不变），用户可在预览里改选保留对方账号。
        keepAccountId = preview.keepOptions.firstOrNull { it.isCurrentAccount }?.accountId
            ?: preview.keepOptions.firstOrNull()?.accountId
        device = null
    }

    /** 第二步确认：带 bind_id + 用户选定的保留账号调 auth/bind/confirm。 */
    fun confirmBind() {
        val preview = bindPreview ?: return
        val token = currentToken?.takeIf { it.isNotBlank() } ?: run {
            errorText = context.getString(R.string.huli_gateway_bind_requires_login)
            return
        }
        if (busy) return
        busy = true
        errorText = null
        val keepId = keepAccountId
        scope.launch {
            try {
                val result = client.confirmBind(token, preview, keepId)
                currentCoroutineContext().ensureActive()
                finishBind(preview.kind, result, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 待确认单已过期/取消/完成时预览作废，需重新发起（验证码已消费，一并清掉）；
                // 其它失败保留预览，用户可改选或重试。当前账号保持不变。
                val code = (e as? HuliGatewayException)?.code
                if (code in setOf(
                        "bind_expired", "bind_cancelled", "bind_not_found",
                        "bind_already_confirmed", "bind_conflict"
                    )
                ) {
                    clearBindPending()
                    bindEmailCode = ""
                    bindEmailCodeSent = false
                }
                showBindError(e)
            } finally {
                busy = false
            }
        }
    }

    /** 取消绑定：调 auth/bind/cancel 作废待确认单，两账号保持独立。 */
    fun cancelBindPreview() {
        val preview = bindPreview
        val token = currentToken?.takeIf { it.isNotBlank() }
        clearBindPending()
        // 绑邮箱验证码在预览时已消费，取消后重新绑定需重新发码。
        bindEmailCode = ""
        bindEmailCodeSent = false
        errorText = null
        if (preview != null && token != null) {
            scope.launch { runCatching { client.cancelBind(token, preview) } }
        }
    }

    /**
     * GitHub 已授权后换公益站令牌：网络瞬时失败保留授权结果自动重试，
     * 不让用户重新填授权码。网关换令牌要回源 GitHub，单次可能较慢，
     * 客户端内部已多线路重试，这里再隔几秒整轮重试几轮。
     */
    suspend fun <T> retryGitHubExchange(
        // 普通登录客户端内部已全入口×线路重试，外层只再整轮两次，
        // 免得响应丢失时反复打网关烧 GitHub 令牌小时限流；绑定预览
        // 严格模式单轮只试一个组合，靠外层多轮换组合（默认四轮）。
        delays: LongArray = longArrayOf(3_000L, 8_000L, 15_000L, 30_000L),
        block: suspend () -> T
    ): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!HuliGatewayClient.isRetryableGitHubExchangeError(e) ||
                    attempt >= delays.size
                ) throw e
                delay(delays[attempt++])
            }
        }
    }

    fun startGitHubLogin(bindToCurrent: Boolean = false) {
        if (busy) return
        // 绑定必须有当前账号令牌：预览/确认都带它作 Bearer，缺失时不发起设备码。
        val bindToken = if (bindToCurrent) {
            currentToken?.takeIf { it.isNotBlank() } ?: run {
                errorText = context.getString(R.string.huli_gateway_bind_requires_login)
                return
            }
        } else {
            null
        }
        val bindAccount = me?.account
        busy = true
        bindingGitHub = bindToCurrent
        errorText = null
        pollJob?.cancel()
        val generation = ++pollGeneration
        pollJob = scope.launch {
            try {
                val deviceCode = client.requestGitHubDeviceCode()
                if (generation != pollGeneration) return@launch
                device = deviceCode
                runCatching { uriHandler.openUri(deviceCode.verificationUri) }
                var intervalSeconds = deviceCode.intervalSeconds.coerceAtLeast(1)
                val deadline = System.currentTimeMillis() + deviceCode.expiresInSeconds * 1000L
                while (System.currentTimeMillis() < deadline) {
                    delay(intervalSeconds * 1000L)
                    // 用户去浏览器授权时可能切后台或瞬时断网：异常视为瞬时不可用，继续轮询到过期。
                    val result = try {
                        client.pollGitHubDeviceToken(deviceCode.deviceCode)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    if (generation != pollGeneration) return@launch
                    when (result) {
                        null, HuliGitHubPollResult.Pending -> Unit
                        HuliGitHubPollResult.SlowDown -> intervalSeconds += 5
                        is HuliGitHubPollResult.Success -> {
                            if (bindToCurrent && bindToken != null) {
                                // 绑定第一步：只预览不落绑，不再复用普通 GitHub 登录
                                // 按邮箱合并；邮箱冲突在预览里由用户选。
                                val preview = try {
                                    exchangingGitHub = true
                                    retryGitHubExchange {
                                        client.previewBindGithub(
                                            currentToken = bindToken,
                                            githubToken = result.accessToken,
                                            currentAccount = bindAccount
                                        )
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    if (generation == pollGeneration) {
                                        device = null
                                        clearBindPending()
                                        showBindError(e)
                                    }
                                    return@launch
                                }
                                currentCoroutineContext().ensureActive()
                                if (generation != pollGeneration) return@launch
                                handleBindPreview(preview, bindToken)
                            } else {
                                // 普通 GitHub 登录不自动合并，只登录 GitHub 对应账号。
                                exchangingGitHub = true
                                val session = retryGitHubExchange(
                                    delays = longArrayOf(5_000L, 15_000L)
                                ) {
                                    client.githubLogin(result.accessToken)
                                }
                                currentCoroutineContext().ensureActive()
                                if (generation != pollGeneration) return@launch
                                finishLogin(session)
                            }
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
                if (generation == pollGeneration) {
                    device = null
                    showError(e)
                }
            } finally {
                if (generation == pollGeneration) {
                    busy = false
                    bindingGitHub = false
                    exchangingGitHub = false
                }
            }
        }
    }

    fun cancelGitHubLogin() {
        pollGeneration++
        pollJob?.cancel()
        pollJob = null
        device = null
        busy = false
        bindingGitHub = false
        exchangingGitHub = false
    }

    fun sendEmailCode() {
        if (busy || emailCooldownRemaining > 0) return
        val target = email.trim()
        if (!Patterns.EMAIL_ADDRESS.matcher(target).matches()) {
            errorText = context.getString(R.string.huli_gateway_email_invalid)
            return
        }
        busy = true
        errorText = null
        scope.launch {
            try {
                val sendResult = client.requestEmailCode(target)
                codeSent = true
                emailCooldownFor = target
                emailCooldownUntilMs =
                    System.currentTimeMillis() + sendResult.cooldownSeconds * 1000L
                // 撞冷却未确认发码（邮件可能失败）：不报已发送，
                // 提示如未收到等冷却结束再重试；仍允许先填可能收到的码。
                Toast.makeText(
                    context,
                    if (sendResult.sentConfirmed) {
                        context.getString(R.string.huli_gateway_code_sent, target)
                    } else {
                        context.getString(
                            R.string.huli_gateway_code_cooldown_unconfirmed,
                            sendResult.cooldownSeconds
                        )
                    },
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 限流带短 Retry-After 时按钮同步倒计时，不让用户连点。
                val retryAfter = (e as? HuliGatewayException)?.retryAfterSeconds ?: 0
                if (retryAfter in 1..120) {
                    emailCooldownFor = target
                    emailCooldownUntilMs =
                        System.currentTimeMillis() + retryAfter * 1000L
                }
                // 含网关未配置邮件服务的 501，message 由服务端给出。
                showError(e)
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
                showError(e)
            } finally {
                busy = false
            }
        }
    }

    /** 绑邮箱发送验证码：走 auth/bind/email/request（带当前令牌，先做冲突预检）。 */
    fun sendBindEmailCode() {
        if (busy || bindCooldownRemaining > 0) return
        val token = currentToken?.takeIf { it.isNotBlank() } ?: run {
            errorText = context.getString(R.string.huli_gateway_bind_requires_login)
            return
        }
        val target = bindEmail.trim()
        if (!Patterns.EMAIL_ADDRESS.matcher(target).matches()) {
            errorText = context.getString(R.string.huli_gateway_email_invalid)
            return
        }
        busy = true
        errorText = null
        scope.launch {
            try {
                val sendResult = client.requestBindEmailCode(token, target)
                currentCoroutineContext().ensureActive()
                val alreadyBound = sendResult.alreadyBoundResult
                if (alreadyBound != null) {
                    // 目标邮箱就是当前账号邮箱：已绑定，直接刷新资料额度收尾。
                    finishBind(HuliBindKind.EMAIL, alreadyBound, token)
                } else {
                    bindEmailCodeSent = true
                    bindCooldownFor = target
                    bindCooldownUntilMs = System.currentTimeMillis() +
                        sendResult.cooldownSeconds * 1000L
                    // 同登录发码：撞冷却未确认时不报已发送。
                    Toast.makeText(
                        context,
                        if (sendResult.sentConfirmed) {
                            context.getString(R.string.huli_gateway_code_sent, target)
                        } else {
                            context.getString(
                                R.string.huli_gateway_code_cooldown_unconfirmed,
                                sendResult.cooldownSeconds
                            )
                        },
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val retryAfter = (e as? HuliGatewayException)?.retryAfterSeconds ?: 0
                if (retryAfter in 1..120) {
                    bindCooldownFor = target
                    bindCooldownUntilMs =
                        System.currentTimeMillis() + retryAfter * 1000L
                }
                showBindError(e)
            } finally {
                busy = false
            }
        }
    }

    /** 绑邮箱第一步：邮箱 + 验证码预览合并用量，确认后才落绑。 */
    fun previewBindEmail() {
        if (busy) return
        val token = currentToken?.takeIf { it.isNotBlank() } ?: run {
            errorText = context.getString(R.string.huli_gateway_bind_requires_login)
            return
        }
        val target = bindEmail.trim()
        if (!Patterns.EMAIL_ADDRESS.matcher(target).matches()) {
            errorText = context.getString(R.string.huli_gateway_email_invalid)
            return
        }
        if (bindEmailCode.isBlank()) {
            errorText = context.getString(R.string.huli_gateway_code_required)
            return
        }
        busy = true
        errorText = null
        val targetCode = bindEmailCode.trim()
        val currentAccount = me?.account
        scope.launch {
            try {
                val preview = client.previewBindEmail(
                    currentToken = token,
                    email = target,
                    code = targetCode,
                    currentAccount = currentAccount
                )
                currentCoroutineContext().ensureActive()
                handleBindPreview(preview, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                clearBindPending()
                showBindError(e)
            } finally {
                busy = false
            }
        }
    }

    fun saveDisplayName() {
        val token = currentToken?.takeIf { it.isNotBlank() } ?: return
        val name = editingName.trim()
        if (name.isEmpty() || name.length > 40) {
            errorText = context.getString(R.string.huli_account_name_invalid)
            return
        }
        if (busy) return
        busy = true
        errorText = null
        scope.launch {
            try {
                val updated = client.updateDisplayName(token, name)
                currentCoroutineContext().ensureActive()
                // 请求期间已退出/切换账号：旧账号结果不得回填复活已登录态。
                if (currentToken != token) return@launch
                me = me?.copy(account = updated)
                profileStore.save(updated, me?.quota, token)
                Toast.makeText(
                    context, R.string.huli_account_name_saved, Toast.LENGTH_SHORT
                ).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e)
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
                val refreshed = client.me(token, forceRefresh = true)
                if (currentToken != token) return@launch
                me = refreshed
                profileStore.save(me!!.account, me!!.quota, currentToken)
                QuotaResetNotifier.onQuotaRefreshed(context, me!!.quota?.resetAt)
                // 顺带同步模型开放清单：后台关/开模型后不用重登，
                // 刷新额度即对齐（被关模型移除、选中仍开放则保留）。
                val modelsResult = runCatching { client.fetchModelIds(token) }
                if (currentToken != token) return@launch
                val models = modelsResult.getOrNull()
                if (models != null) {
                    val config = buildHuliGatewayProvider(
                        existing = lastLoginConfig ?: latestExisting,
                        publicName = publicName,
                        gatewayUrl = client.lastSuccessfulBaseUrl
                            ?: client.gatewayUrl,
                        token = token,
                        modelIds = models
                    )
                    lastLoginConfig = config
                    latestOnLoginSuccess(config)
                    Toast.makeText(
                        context,
                        context.getString(
                            R.string.huli_gateway_models_synced, models.size
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        R.string.huli_gateway_models_sync_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                publicConfig = runCatching { client.fetchPublicConfig() }
                    .getOrNull() ?: publicConfig
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e)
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
                // apiKeys 一并清空：多 Key 列表里可能残留令牌副本。
                val cleared = (lastLoginConfig ?: latestExisting)?.copy(
                    apiKey = "",
                    multiKeyEnabled = false,
                    apiKeys = emptyList()
                )
                lastLoginConfig = null
                profileStore.clear()
                QuotaResetNotifier.onLoggedOut(context)
                latestOnLoggedOut(cleared)
                me = null
                currentToken = null
                device = null
                codeSent = false
                code = ""
                clearBindPending()
                bindHintEmail = ""
                newAccountBindSuggestion = ""
                showBindEmailForm = false
                bindEmailCode = ""
                bindEmailCodeSent = false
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

    // 打开时拉公开状态：注册关闭/模型关闭/维护提前横幅提示，
    // 新用户不用走完 GitHub 授权或发码才报错。失败按未知处理。
    LaunchedEffect(Unit) {
        if (!client.isConfigured) return@LaunchedEffect
        publicConfig = runCatching { client.fetchPublicConfig() }
            .getOrElse { e ->
                if (e is CancellationException) throw e
                null
            }
    }

    // 打开时已有令牌先查 me：成功显示已登录态。providers 冷启动异步加载，
    // existingProvider 可能先为 null 后到位，必须按 token 变化重查，
    // 否则已登录账号会被误判成未登录且不再恢复。非 401 失败（断网/5xx）
    // 回落本机缓存资料保持已登录态，只有 401 才认定令牌失效。
    val existingToken = existingProvider?.apiKey?.takeIf { it.isNotBlank() }
    val latestExistingToken by rememberUpdatedState(existingToken)
    LaunchedEffect(existingToken) {
        if (!client.isConfigured) {
            checking = false
            return@LaunchedEffect
        }
        val token = existingToken
        if (token == null) {
            // 持久令牌被外部清掉/供应商被删（token 由有到无）时同步清 UI，
            // 不能还显示已登录；刚登录未落库时 existingToken 未变化、
            // 本 effect 不重跑，不会误清。
            if (currentToken != null && lastLoginConfig?.apiKey != currentToken) {
                me = null
                currentToken = null
                clearBindPending()
                bindHintEmail = ""
                newAccountBindSuggestion = ""
            }
            checking = false
            return@LaunchedEffect
        }
        if (currentToken == token && me != null) {
            checking = false
            return@LaunchedEffect
        }
        checking = true
        // 快速切号：旧请求取消异常会被 runCatching 吞掉，必须重抛并
        // 核对令牌仍最新，旧账号结果不得覆盖新账号显示/资料缓存。
        runCatching { client.me(token) }
            .onSuccess {
                currentCoroutineContext().ensureActive()
                if (latestExistingToken != token) return@onSuccess
                me = it
                currentToken = token
                profileStore.save(it.account, it.quota, token)
                QuotaResetNotifier.onQuotaRefreshed(context, it.quota?.resetAt)
            }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (latestExistingToken != token) return@onFailure
                val status = (error as? HuliGatewayException)?.httpStatus
                val cached = profileStore.load(token)
                if (status != 401 && cached != null) {
                    me = HuliGatewayMe(
                        account = HuliGatewayAccount(
                            id = cached.accountId,
                            displayName = cached.displayName,
                            email = cached.email,
                            avatarUrl = cached.avatarUrl,
                            provider = cached.provider,
                            githubBound = cached.githubBound,
                            emailBound = cached.emailBound
                        ),
                        quota = cached.quota
                    )
                    currentToken = token
                } else if (status == 401) {
                    // 令牌失效：UI 回未登录的同时清掉持久令牌，
                    // 否则供应商里还留着失效令牌、重开页面反复 401，
                    // 与登录 UI 不一致。
                    profileStore.clear()
                    QuotaResetNotifier.onLoggedOut(context)
                    me = null
                    currentToken = null
                    lastLoginConfig = null
                    latestExisting?.let { existing ->
                        latestOnLoggedOut(
                            existing.copy(
                                apiKey = "",
                                multiKeyEnabled = false,
                                apiKeys = emptyList()
                            )
                        )
                    }
                } else if (currentToken != token) {
                    // 切到新令牌却查不到资料（断网且无缓存）：清掉旧账号
                    // 显示，不能拿旧账号冒充新令牌的登录态。
                    me = null
                    currentToken = null
                }
                showError(error)
            }
        if (latestExistingToken == token) checking = false
    }

    DisposableEffect(Unit) {
        onDispose {
            pollGeneration++
            pollJob?.cancel()
        }
    }

    // 选图发起时锁定账号：回调时账号已切换则丢弃，避免头像存到另一个账号名下。
    var pendingAvatarAccountId by remember { mutableStateOf<String?>(null) }
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        val account = me?.account?.takeIf { it.id == pendingAvatarAccountId }
        pendingAvatarAccountId = null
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

    val accountContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (asPage) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier.heightIn(
                            max = LocalConfiguration.current.screenHeightDp.dp * 0.9f
                        )
                    }
                )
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

                me != null && device == null -> {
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
                    if (newAccountBindSuggestion == "github" ||
                        newAccountBindSuggestion == "email"
                    ) {
                        Text(
                            text = stringResource(
                                if (newAccountBindSuggestion == "github") {
                                    R.string.huli_gateway_new_account_bind_github
                                } else {
                                    R.string.huli_gateway_new_account_bind_email
                                }
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    publicConfig?.let { config ->
                        if (!config.modelsEnabled) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_models_closed
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else if (!config.chatEnabled) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_service_paused
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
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
                                provider = account.provider,
                                githubBound = account.githubBound,
                                emailBound = account.emailBound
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
                    run {
                        // 本地上传头像优先于 GitHub 头像显示（只存本机，不进备份）。
                        val avatarProfile = HuliAccountProfile(
                            accountId = account.id,
                            email = account.email,
                            provider = account.provider
                        )
                        // 本地头像存在性是文件 IO：IO 线程查一次并缓存，不在组合期主线程反复执行。
                        val hasLocalAvatar by produceState(false, account.id, avatarVersion) {
                            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                profileStore.hasLocalAvatar(avatarProfile)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            OutlinedButton(
                                onClick = { pendingAvatarAccountId = account.id; avatarPicker.launch("image/*") },
                                enabled = !busy,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    stringResource(
                                        if (hasLocalAvatar) {
                                            R.string.huli_account_avatar_change
                                        } else {
                                            R.string.huli_account_avatar_upload
                                        }
                                    )
                                )
                            }
                            if (hasLocalAvatar) {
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
                    AppTextField(
                        value = editingName,
                        onValueChange = { editingName = it },
                        label = stringResource(R.string.huli_account_name_label),
                        placeholder = stringResource(R.string.huli_account_name_hint),
                        enabled = !busy
                    )
                    OutlinedButton(
                        onClick = { saveDisplayName() },
                        enabled = !busy &&
                            editingName.trim().isNotEmpty() &&
                            editingName.trim().length <= 40 &&
                            editingName.trim() != account.displayName.trim(),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.huli_account_name_save))
                    }
                    Text(
                        text = stringResource(
                            if (account.githubBound) {
                                R.string.huli_gateway_github_bound
                            } else {
                                R.string.huli_gateway_github_unbound
                            }
                        ) + " · " + stringResource(
                            if (account.emailBound) {
                                R.string.huli_gateway_email_bound
                            } else {
                                R.string.huli_gateway_email_unbound
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val preview = bindPreview
                    if (preview != null) {
                        // 两步确认第二步：预览合并用量，邮箱冲突时用户选保留哪个邮箱。
                        BindPreviewPanel(
                            preview = preview,
                            keepAccountId = keepAccountId,
                            onKeepAccountChange = { keepAccountId = it },
                            busy = busy,
                            onConfirm = { confirmBind() },
                            onCancel = { cancelBindPreview() }
                        )
                    } else {
                        if (!account.githubBound) {
                            Text(
                                text = stringResource(R.string.huli_gateway_bind_github_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = { startGitHubLogin(bindToCurrent = true) },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(stringResource(R.string.huli_gateway_bind_github))
                            }
                        }
                        if (!account.emailBound) {
                            if (bindHintEmail.isNotBlank()) {
                                Text(
                                    text = stringResource(
                                        R.string.huli_gateway_bind_hint,
                                        bindHintEmail
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            Text(
                                text = stringResource(R.string.huli_gateway_bind_email_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (!showBindEmailForm) {
                                OutlinedButton(
                                    onClick = {
                                        showBindEmailForm = true
                                        if (bindEmail.isBlank()) {
                                            bindEmail = bindHintEmail.ifBlank { account.email }
                                        }
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text(stringResource(R.string.huli_gateway_bind_email))
                                }
                            } else {
                                AppTextField(
                                    value = bindEmail,
                                    onValueChange = { bindEmail = it },
                                    label = stringResource(R.string.huli_gateway_email_label),
                                    placeholder = stringResource(R.string.huli_gateway_email_hint),
                                    enabled = !busy,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Email
                                    )
                                )
                                OutlinedButton(
                                    onClick = { sendBindEmailCode() },
                                    enabled = !busy && bindCooldownRemaining == 0,
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text(
                                        if (bindCooldownRemaining > 0) {
                                            stringResource(
                                                R.string.huli_gateway_resend_countdown,
                                                bindCooldownRemaining
                                            )
                                        } else {
                                            stringResource(
                                                if (bindEmailCodeSent) {
                                                    R.string.huli_gateway_resend_code
                                                } else {
                                                    R.string.huli_gateway_send_code
                                                }
                                            )
                                        }
                                    )
                                }
                                if (bindEmailCodeSent) {
                                    AppTextField(
                                        value = bindEmailCode,
                                        onValueChange = { bindEmailCode = it },
                                        label = stringResource(R.string.huli_gateway_code_label),
                                        placeholder = stringResource(
                                            R.string.huli_gateway_code_hint
                                        ),
                                        enabled = !busy,
                                        keyboardOptions = KeyboardOptions(
                                            keyboardType = KeyboardType.Number
                                        )
                                    )
                                    Button(
                                        onClick = { previewBindEmail() },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth().height(48.dp),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text(
                                            stringResource(
                                                R.string.huli_gateway_bind_email_preview
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                    me!!.quota?.let { quota ->
                        if (quota.dailyLimit > 0) Text(
                            text = stringResource(
                                R.string.huli_gateway_quota_line,
                                java.text.NumberFormat.getIntegerInstance().format(quota.usedToday),
                                java.text.NumberFormat.getIntegerInstance().format(quota.dailyLimit),
                                java.text.NumberFormat.getIntegerInstance().format(quota.remaining)
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (quota.dailyTokenLimit > 0) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_token_quota_line,
                                    java.text.NumberFormat.getIntegerInstance().format(quota.tokensUsedToday),
                                    java.text.NumberFormat.getIntegerInstance().format(quota.dailyTokenLimit),
                                    java.text.NumberFormat.getIntegerInstance().format(quota.tokensRemaining)
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (quota.resetAt.isNotBlank()) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_quota_reset,
                                    quota.localizedResetAt()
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.huli_quota_reset_notify_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.huli_quota_reset_notify_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        AppSwitch(
                            checked = quotaResetNotifyEnabled,
                            onCheckedChange = { enabled ->
                                quotaResetNotifyEnabled = enabled
                                QuotaResetNotifier.setEnabled(
                                    context, enabled, me?.quota?.resetAt
                                )
                                // 开启但没通知权限时通知会被系统静默丢弃：主动申请，
                                // 仍未授予则下方常驻引导行（与超级岛开关同一套处理）。
                                if (enabled && !notificationsGranted &&
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    ContextCompat.checkSelfPermission(
                                        context, Manifest.permission.POST_NOTIFICATIONS
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    notificationPermissionLauncher.launch(
                                        Manifest.permission.POST_NOTIFICATIONS
                                    )
                                }
                            }
                        )
                    }
                    if (quotaResetNotifyEnabled && !notificationsGranted) {
                        Text(
                            text = stringResource(
                                R.string.huli_quota_reset_notify_permission_desc
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.clickable {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(
                                                Settings.EXTRA_APP_PACKAGE,
                                                context.packageName
                                            )
                                    )
                                }
                            }
                        )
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
                            text = stringResource(
                                if (exchangingGitHub) {
                                    R.string.huli_gateway_github_exchanging
                                } else {
                                    R.string.huli_gateway_waiting_github
                                }
                            ),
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
                    // 注册关闭提前显示（按钮保持可用，已有账号正常登录）。
                    publicConfig?.let { config ->
                        if (!config.registrationEnabled) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_registration_closed
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (!config.modelsEnabled) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_models_closed
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else if (!config.chatEnabled) {
                            Text(
                                text = stringResource(
                                    R.string.huli_gateway_service_paused
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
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
                        enabled = !busy && emailCooldownRemaining == 0,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            if (emailCooldownRemaining > 0) {
                                stringResource(
                                    R.string.huli_gateway_resend_countdown,
                                    emailCooldownRemaining
                                )
                            } else {
                                stringResource(
                                    if (codeSent) R.string.huli_gateway_resend_code
                                    else R.string.huli_gateway_send_code
                                )
                            }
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

    if (asPage) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(settingsPageBackground())
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.sm)
            ) {
                IconButton(onClick = {
                    cancelGitHubLogin()
                    onDismiss()
                }) {
                    Icon(
                        FeatherIcons.ArrowLeft,
                        contentDescription = stringResource(R.string.common_back)
                    )
                }
                Text(
                    text = stringResource(R.string.huli_account_page_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Box(modifier = Modifier.weight(1f)) { accountContent() }
        }
    } else {
        AdaptiveModalBottomSheet(
            onDismissRequest = {
                cancelGitHubLogin()
                onDismiss()
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            accountContent()
        }
    }
}

/** 供应商添加/编辑流程里的登录弹层（账号入口已改为独立页面）。 */
@Composable
internal fun HuliGatewayLoginSheet(
    existingProvider: AIProviderConfig?,
    onLoginSuccess: (AIProviderConfig) -> Unit,
    onLoggedOut: (AIProviderConfig?) -> Unit,
    onDismiss: () -> Unit
) {
    HuliGatewayAccountContent(existingProvider, onLoginSuccess, onLoggedOut, onDismiss)
}

/** 独立账号页面：选登录方式，登录后改头像/名字、绑账号、看额度、退出。 */
@Composable
internal fun HuliAccountScreen(
    providers: List<AIProviderConfig>,
    onSaveProvider: (AIProviderConfig) -> Unit,
    onBack: () -> Unit
) {
    val gatewayProvider = remember(providers) {
        findHuliGatewayProvider(providers, DEFAULT_HULI_GATEWAY_URL, HULI_PUBLIC_BASE_URL)
    }
    HuliGatewayAccountContent(
        existingProvider = gatewayProvider,
        onLoginSuccess = onSaveProvider,
        onLoggedOut = { cleared -> cleared?.let { onSaveProvider(it) } },
        onDismiss = onBack,
        asPage = true
    )
}

/** 绑定预览面板：当前/对方账号与今日用量、合并后用量、保留账号选择与确认/取消。 */
@Composable
private fun BindPreviewPanel(
    preview: HuliBindPreview,
    keepAccountId: String?,
    onKeepAccountChange: (String) -> Unit,
    busy: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    HorizontalDivider()
    Text(
        text = stringResource(R.string.huli_gateway_bind_preview_title),
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
    BindPreviewAccountLine(
        title = stringResource(R.string.huli_gateway_bind_preview_current),
        account = preview.currentAccount,
        email = preview.currentEmail,
        usage = preview.currentUsage
    )
    if (preview.otherAccount != null || preview.otherUsage != null ||
        preview.otherEmail.isNotBlank()
    ) {
        BindPreviewAccountLine(
            title = stringResource(R.string.huli_gateway_bind_preview_other),
            account = preview.otherAccount,
            email = preview.otherEmail,
            usage = preview.otherUsage
        )
    } else {
        Text(
            text = stringResource(R.string.huli_gateway_bind_preview_no_other),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    preview.mergedUsage?.let { merged ->
        Text(
            text = stringResource(R.string.huli_gateway_bind_preview_merged) +
                "：" + bindUsageText(merged),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
    Text(
        text = stringResource(R.string.huli_gateway_bind_preview_merge_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (preview.hasEmailConflict || (preview.otherEmail.isNotBlank() &&
            preview.currentEmail.isNotBlank() &&
            !preview.otherEmail.equals(preview.currentEmail, ignoreCase = true)) ||
        (preview.requiresKeepChoice && preview.keepOptions.isNotEmpty())) {
        Text(
            text = stringResource(
                if (preview.hasEmailConflict) {
                    R.string.huli_gateway_bind_conflict_title
                } else {
                    R.string.huli_gateway_bind_keep_choice_title
                }
            ),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = stringResource(
                if (preview.hasEmailConflict) {
                    R.string.huli_gateway_bind_conflict_desc
                } else {
                    R.string.huli_gateway_bind_keep_choice_desc
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        preview.keepOptions.forEach { option ->
            val emailLabel = option.resultingEmail.ifBlank {
                stringResource(R.string.huli_gateway_bind_choice_no_email)
            }
            BindChoiceRow(
                selected = keepAccountId == option.accountId,
                label = stringResource(
                    if (option.isCurrentAccount) {
                        R.string.huli_gateway_bind_choice_keep_current
                    } else {
                        R.string.huli_gateway_bind_choice_use_other
                    },
                    emailLabel
                ),
                enabled = !busy,
                onClick = { onKeepAccountChange(option.accountId) }
            )
        }
    }
    Button(
        onClick = onConfirm,
        enabled = !busy &&
            (!preview.requiresKeepChoice ||
                (preview.keepOptions.isNotEmpty() && keepAccountId in preview.keepOptions.map { it.accountId })),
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
                if (preview.willMerge) {
                    R.string.huli_gateway_bind_confirm_merge
                } else {
                    R.string.huli_gateway_bind_confirm
                }
            )
        )
    }
    OutlinedButton(
        onClick = onCancel,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(44.dp),
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(stringResource(R.string.huli_gateway_bind_cancel_keep_separate))
    }
    HorizontalDivider()
}

@Composable
private fun BindPreviewAccountLine(
    title: String,
    account: HuliGatewayAccount?,
    email: String,
    usage: HuliBindUsage?
) {
    val label = account?.displayName?.ifBlank { account.email.ifBlank { account.id } }
        .orEmpty()
        .ifBlank { email }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(
            text = if (label.isBlank()) title else "$title：$label",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (email.isNotBlank() && email != label) {
            Text(
                text = email,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = bindUsageText(usage),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun BindChoiceRow(
    selected: Boolean,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick, enabled = enabled)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** 用量一行文案：只拼服务端给出的项，全缺失时显示「用量未知」。 */
@Composable
private fun bindUsageText(usage: HuliBindUsage?): String {
    if (usage == null || usage.isEmpty) {
        return stringResource(R.string.huli_gateway_bind_usage_unknown)
    }
    val parts = mutableListOf<String>()
    usage.todayRequests?.let {
        parts += stringResource(R.string.huli_gateway_bind_usage_today_requests, it)
    }
    usage.todayTokens?.let {
        parts += stringResource(R.string.huli_gateway_bind_usage_today_tokens, it)
    }
    usage.totalRequests?.let {
        parts += stringResource(R.string.huli_gateway_bind_usage_total_requests, it)
    }
    usage.totalTokens?.let {
        parts += stringResource(R.string.huli_gateway_bind_usage_total_tokens, it)
    }
    return parts.joinToString(" · ")
}
