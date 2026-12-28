package com.hulicode.feature.credentials.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.RemoteSshConnection
import com.hulicode.feature.agent.domain.session.ActiveSessionStore
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.credentials.data.CredentialInjectSettingsRepository
import com.hulicode.feature.credentials.domain.GitHubDeviceFlowPort
import com.hulicode.feature.credentials.domain.GitHubTokenPollResult
import com.hulicode.feature.credentials.data.OAuthAppConfigStore
import com.hulicode.feature.credentials.data.OAuthTokenRefresher
import kotlinx.coroutines.flow.first
import com.hulicode.feature.credentials.domain.GitOAuthPort
import com.hulicode.feature.credentials.domain.OAuthPollResult
import com.hulicode.feature.credentials.domain.OAuthTokens
import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.feature.credentials.domain.model.OAuthAppConfig
import com.hulicode.feature.credentials.domain.model.CredentialVerifier
import com.hulicode.feature.credentials.domain.model.CredentialVerifyError
import com.hulicode.feature.credentials.domain.model.CredentialVerifyResult
import com.hulicode.feature.credentials.domain.model.SshKeyGenerator
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitCredentialAuthType
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository
import com.hulicode.feature.git.domain.GitRepository
import com.hulicode.feature.git.domain.model.GitRemoteUrlParser
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 快速登录（设备码流）界面状态。 */
sealed interface QuickLoginUiState {
    data object Idle : QuickLoginUiState
    // 申请设备码中；[exchanging] 为 true 时是 Gitee 已拿到授权码、正在换令牌。
    data class RequestingCode(
        val platformId: String = "github", val exchanging: Boolean = false
    ) : QuickLoginUiState
    /** 未配置自有 OAuth 应用（GitLab/Gitee）：界面引导注册并填 client_id（Gitee 另需 secret）。 */
    data class NeedsConfig(
        val platformId: String, val clientId: String, val hasSecret: Boolean,
        val proxyUrl: String = ""
    ) : QuickLoginUiState
    data class Awaiting(
        val userCode: String,
        val verificationUri: String,
        val platformId: String = "github",
        /** 预填了设备码的验证链接（GitHub）：打开即只需确认，不用粘贴。 */
        val verificationUriComplete: String = ""
    ) : QuickLoginUiState
    // Gitee 授权码：回环端口已监听、浏览器已打开，等待自动回调完成授权。
    // [callbackUnavailable] 为 true 表示回环监听失败/超时，界面才展开
    // 手动粘贴回调链接的兜底入口（正常路径不打扰用户）。
    data class AwaitingBrowser(
        val platformId: String,
        val authorizeUri: String,
        val callbackUnavailable: Boolean = false
    ) : QuickLoginUiState
    data class Success(
        val username: String,
        val needsInstall: Boolean,
        val platformId: String = "github",
        /** 本次授权覆盖了同账号此前手动保存的 PAT/令牌时为 true，界面需提示用户。 */
        val replacedExistingToken: Boolean = false,
        /** App 只选了部分仓库：已有仓库可用，新建仓库默认不在安装范围内。 */
        val limitedInstallSelection: Boolean = false,
        /** 安装缺失的写权限展示名（如 Contents），非空时建仓/push 会被挡。 */
        val missingInstallPermissions: List<String> = emptyList(),
        /** 安装设置页（改范围/接受新权限）；为空时界面用默认安装页。 */
        val installSettingsUrl: String = ""
    ) : QuickLoginUiState {
        /** 授权配置有短板、需要留在弹层引导补齐（不自动收起）。 */
        val needsInstallAttention: Boolean
            get() = needsInstall || limitedInstallSelection ||
                missingInstallPermissions.isNotEmpty()
    }
    data class Failed(val message: String, val platformId: String = "github") : QuickLoginUiState
}

sealed interface CredentialTestUiResult {
    data class Success(val message: String?, val username: String?) : CredentialTestUiResult
    data class Failure(val error: CredentialVerifyError?, val message: String?) : CredentialTestUiResult
}

/**
 * 凭据页 UI 编排：凭据 CRUD、连接测试、署名(user.name/email) 与远程地址配置。
 *
 * 提交署名读写走 `git config`（[GitRepository.setUserIdentity] / [getUserName] / [getUserEmail]）：
 * **优先项目级**（当前工作区 ~/workspace/.git/config），无则退全局（持久挂载 /root/.hulicode/.gitconfig）。
 * UI 与终端敲 `git config user.name` 读到的是同一份署名——优先项目级、无则退全局，无两套源头竞争。
 */
@HiltViewModel
class CredentialViewModel @Inject constructor(
    private val credentialRepository: CredentialRepository,
    private val genericCredentialRepository: GenericCredentialRepository,
    private val gitRepository: GitRepository,
    private val injectSettings: CredentialInjectSettingsRepository,
    private val remoteSshConnection: RemoteSshConnection,
    private val workspaceRepository: WorkspaceRepository,
    private val gitHubDeviceFlow: GitHubDeviceFlowPort,
    private val gitOAuthClient: GitOAuthPort,
    private val oauthAppConfigStore: OAuthAppConfigStore,
    private val oauthRefresher: OAuthTokenRefresher,
    private val credentialVerifier: CredentialVerifier,
    private val activeSessionStore: ActiveSessionStore,
    private val sessionUseCase: SessionUseCase,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private companion object {
        const val TAG = "CredentialViewModel"

        /** slow_down 后每次增加的轮询间隔（秒）。 */
        const val SLOW_DOWN_STEP_SECONDS = 5

        /** 快速登录写入凭据的固定主机。 */
        const val GITHUB_HOST = "github.com"

        /** 轮询阶段需立即终止的协议错误码；其余（含网络异常）按瞬时错误继续重试到设备码过期。 */
        val TERMINAL_POLL_ERRORS = setOf(
            "incorrect_client_credentials",
            "device_flow_disabled",
            "unsupported_grant_type",
            "incorrect_device_code"
        )

        /** 拿到令牌后拉取用户名的重试次数与间隔，避开瞬时断网。 */
        const val USER_FETCH_ATTEMPTS = 5
        const val USER_FETCH_RETRY_DELAY_MS = 3000L

        /** Gitee 授权 state 有效期（与回环等待超时一致）。 */
        const val GITEE_STATE_TTL_MS = 10 * 60 * 1000L
    }

    data class UiState(
        val credentials: List<GitCredential> = emptyList(),
        val genericCredentials: List<GenericCredential> = emptyList(),
        /** 容器 git config 当前 user.name，作编辑框初值。 */
        val userName: String = "",
        /** 容器 git config 当前 user.email，作编辑框初值。 */
        val userEmail: String = "",
        /** 容器 `git config --global` 实际 user.name，回显「git 实际值」（与 userName 同源）。 */
        val globalUserName: String = "",
        /** 容器 git config 当前 remote.origin.url，作仓库地址编辑框初值。 */
        val repoUrl: String = "",
        /** 远程模式下「自动注入凭证到远程服务器」开关状态（按服务器独立记忆）。 */
        val autoInjectEnabled: Boolean = false,
        /** 远程模式下该服务器是否首次进入（未询问过），UI 据此弹确认框。 */
        val showAutoInjectPrompt: Boolean = false,
        /** 当前是否远程模式（决定开关是否显示）。 */
        val isRemote: Boolean = false,
        /** 当前会话绑定的仓库路径。 */
        val sessionRepoPath: String? = null,
        /** 当前会话是否已绑定有效仓库。 */
        val repoBound: Boolean = false,
        val localUserName: String = "",
        val localUserEmail: String = "",
        val globalUserEmail: String = "",
        val effectiveUserName: String = "",
        val effectiveUserEmail: String = "",
        val repoPlatformId: String? = null,
        val repoPlatformName: String? = null,
        val testingCredential: Boolean = false,
        val testResult: CredentialTestUiResult? = null,
        val toast: String? = null
    )

    // 非反应式来源的状态：git config 读出的署名、仓库地址、注入开关、toast。credentials 走文件仓储 Flow。
    private val _extra = MutableStateFlow(Extra())
    private data class Extra(
        val userName: String = "",
        val userEmail: String = "",
        val globalUserName: String = "",
        val localUserName: String = "",
        val localUserEmail: String = "",
        val globalUserEmail: String = "",
        val effectiveUserName: String = "",
        val effectiveUserEmail: String = "",
        val repoUrl: String = "",
        val repoPlatformId: String? = null,
        val repoPlatformName: String? = null,
        val sessionRepoPath: String? = null,
        val repoBound: Boolean = false,
        val autoInjectEnabled: Boolean = false,
        val showAutoInjectPrompt: Boolean = false,
        val isRemote: Boolean = false,
        val testingCredential: Boolean = false,
        val testResult: CredentialTestUiResult? = null,
        val toast: String? = null
    )

    val state: StateFlow<UiState> = combine(
        credentialRepository.getAll(), genericCredentialRepository.getAll(), _extra
    ) { creds, genericCreds, extra ->
        UiState(
            credentials = creds,
            genericCredentials = genericCreds,
            userName = extra.effectiveUserName,
            userEmail = extra.effectiveUserEmail,
            globalUserName = extra.globalUserName,
            repoUrl = extra.repoUrl,
            autoInjectEnabled = extra.autoInjectEnabled,
            showAutoInjectPrompt = extra.showAutoInjectPrompt,
            isRemote = extra.isRemote,
            sessionRepoPath = extra.sessionRepoPath,
            repoBound = extra.repoBound,
            localUserName = extra.localUserName,
            localUserEmail = extra.localUserEmail,
            globalUserEmail = extra.globalUserEmail,
            effectiveUserName = extra.effectiveUserName,
            effectiveUserEmail = extra.effectiveUserEmail,
            repoPlatformId = extra.repoPlatformId,
            repoPlatformName = extra.repoPlatformName,
            testingCredential = extra.testingCredential,
            testResult = extra.testResult,
            toast = extra.toast
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, UiState())

    private val _quickLogin = MutableStateFlow<QuickLoginUiState>(QuickLoginUiState.Idle)
    val quickLogin: StateFlow<QuickLoginUiState> = _quickLogin.asStateFlow()

    /** 设备码轮询协程；取消或重开时替换。 */
    private var pollJob: Job? = null

    /**
     * 快速登录代次：每次发起/取消都递增。阻塞网络调用不响应取消，
     * 旧协程返回后靠代次守卫丢弃结果，避免取消后状态「复活」成成功/失败。
     */
    private var quickLoginGeneration: Int = 0

    private fun nextQuickLoginGeneration(): Int {
        pollJob?.cancel()
        pollJob = null
        return ++quickLoginGeneration
    }

    private fun setQuickLogin(generation: Int, state: QuickLoginUiState) {
        if (generation == quickLoginGeneration) _quickLogin.value = state
    }

    /** 自动注入开关的注入/撤销串行化：连点时后一次操作等前一次完成，避免并发 SFTP 互相打架。 */
    private val autoInjectMutex = Mutex()

    init {
        refreshIdentity()
        refreshAutoInjectState()
        viewModelScope.launch {
            activeSessionStore.current
                .flatMapLatest { id -> if (id.isNullOrBlank()) flowOf(null) else sessionUseCase.observeSession(id) }
                .map { it?.repoPath?.trim()?.takeIf { p -> p.isNotBlank() } }
                .distinctUntilChanged()
                .collectLatest { repoPath ->
                    gitRepository.setSessionRepoPath(repoPath)
                    refreshIdentity()
                    syncInjectionIfEnabled()
                }
        }
    }

    /** 从当前会话仓库的 git config 读取署名（仓库级 + 全局）与真实远程地址。 */
    fun refreshIdentity() {
        viewModelScope.launch {
            runCatching {
                val localName = gitRepository.getLocalUserName()
                val localEmail = gitRepository.getLocalUserEmail()
                val globalName = gitRepository.getGlobalUserName()
                val globalEmail = gitRepository.getGlobalUserEmail()
                val effectiveName = gitRepository.getUserName()
                val effectiveEmail = gitRepository.getUserEmail()
                val repoUrl = gitRepository.getRepoUrl()
                val parsed = GitRemoteUrlParser.parse(repoUrl)
                val bound = state.value.sessionRepoPath?.isNotBlank() == true || gitRepository.sessionRepoPath != null
                _extra.update {
                    it.copy(
                        userName = effectiveName,
                        userEmail = effectiveEmail,
                        localUserName = localName,
                        localUserEmail = localEmail,
                        globalUserName = globalName,
                        globalUserEmail = globalEmail,
                        effectiveUserName = effectiveName,
                        effectiveUserEmail = effectiveEmail,
                        repoUrl = repoUrl,
                        repoPlatformId = parsed?.platform?.id,
                        repoPlatformName = parsed?.platform?.displayName,
                        repoBound = bound,
                        sessionRepoPath = gitRepository.sessionRepoPath
                    )
                }
            }.onFailure { FileLogger.w(TAG, "读取 git 署名失败: ${it.message}") }
        }
    }

    fun saveCredential(credential: GitCredential, verified: Boolean = false) {
        viewModelScope.launch {
            try {
                val saved = if (verified) {
                    credential.copy(lastVerifiedAt = System.currentTimeMillis(), lastVerifiedOk = true, lastVerifiedMessage = null)
                } else credential
                credentialRepository.save(saved)
                syncInjectionIfEnabled() // 凭据变更后重新同步到已开启注入的远程服务器
                toast(context.getString(R.string.credential_toast_saved))
            } catch (e: Exception) {
                FileLogger.e(TAG, "保存凭据失败", e)
                toast(context.getString(R.string.credential_toast_save_failed, e.message))
            }
        }
    }

    fun saveGenericCredential(credential: GenericCredential) {
        viewModelScope.launch {
            try {
                genericCredentialRepository.save(credential)
                toast(context.getString(R.string.credential_toast_saved))
            } catch (e: Exception) {
                FileLogger.e(TAG, "保存通用凭据失败", e)
                toast(context.getString(R.string.credential_toast_save_failed, e.message))
            }
        }
    }

    fun deleteGenericCredential(id: String) {
        viewModelScope.launch {
            try {
                genericCredentialRepository.delete(id)
                toast(context.getString(R.string.credential_toast_deleted))
            } catch (e: Exception) {
                FileLogger.e(TAG, "删除通用凭据失败", e)
                toast(context.getString(R.string.credential_toast_save_failed, e.message))
            }
        }
    }

    fun deleteCredential(id: String) {
        viewModelScope.launch {
            credentialRepository.delete(id)
            syncInjectionIfEnabled() // 删凭据后从远程注入文件移除，否则远程仍能用旧凭据
            toast(context.getString(R.string.credential_toast_deleted))
        }
    }

    /** 测试凭据连接：令牌是否有效、权限是否足够、网络是否可达。 */
    fun testCredential(credential: GitCredential) {
        if (_extra.value.testingCredential) return
        _extra.update { it.copy(testingCredential = true, testResult = null) }
        viewModelScope.launch {
            val result = credentialVerifier.verify(credential)
            _extra.update {
                it.copy(
                    testingCredential = false,
                    testResult = if (result.ok) {
                        CredentialTestUiResult.Success(result.message, result.username)
                    } else {
                        CredentialTestUiResult.Failure(result.error, result.message)
                    }
                )
            }
        }
    }

    fun clearTestResult() = _extra.update { it.copy(testResult = null, testingCredential = false) }

    /** 重新验证已保存凭据并记录最近验证状态。 */
    fun reverifyCredential(id: String) {
        viewModelScope.launch {
            var credential = credentialRepository.findById(id) ?: return@launch
            _extra.update { it.copy(testingCredential = true, testResult = null) }
            credential = refreshOAuthIfExpired(credential)
            val result = credentialVerifier.verify(credential)
            credentialRepository.markVerified(id, result.ok, if (result.ok) null else result.message)
            _extra.update {
                it.copy(
                    testingCredential = false,
                    testResult = if (result.ok) CredentialTestUiResult.Success(result.message, result.username)
                    else CredentialTestUiResult.Failure(result.error, result.message)
                )
            }
            toast(
                if (result.ok) context.getString(R.string.credential_last_verified_ok)
                else context.getString(R.string.credential_last_verified_failed, result.message.orEmpty())
            )
        }
    }

    fun setDefaultCredential(id: String) {
        viewModelScope.launch {
            credentialRepository.setDefault(id)
            syncInjectionIfEnabled()
        }
    }

    /** 生成 SSH 密钥对（IO 线程），回调私钥 PEM 与 OpenSSH 公钥。 */
    fun generateSshKey(onResult: (privateKey: String, publicKey: String) -> Unit) {
        viewModelScope.launch {
            val pair = runCatching { withContext(Dispatchers.IO) { SshKeyGenerator.generate() } }.getOrNull()
            if (pair == null) {
                toast(context.getString(R.string.credential_toast_save_failed, "SSH key generation failed"))
                return@launch
            }
            onResult(pair.first, pair.second)
        }
    }

    // ---------- 远程自动注入开关 ----------

    /** 当前远程服务器标识（host:port 哈希）；本地模式/未连接时为 null。 */
    private fun currentServerKey(): String? {
        val cfg = remoteSshConnection.config ?: return null
        return injectSettings.serverKey(cfg.host, cfg.port, cfg.username)
    }

    /** 按当前服务器刷新开关状态与「是否首次询问」。进入凭据页/连接变化时调用。 */
    fun refreshAutoInjectState() {
        val key = currentServerKey()
        _extra.update {
            it.copy(
                isRemote = key != null,
                autoInjectEnabled = key?.let { k -> injectSettings.isAutoInjectEnabled(k) } ?: false,
                showAutoInjectPrompt = key?.let { k -> !injectSettings.hasAsked(k) } ?: false
            )
        }
    }

    /**
     * 用户切换开关：先乐观翻转 UI，再后台串行注入/撤销。
     * 注入/撤销要走 SFTP 往返（连接慢时可达数秒），等网络完成才动开关会让人以为没点中而反复点；
     * 乐观更新即时反馈，真实结果由落盘后的 refreshAutoInjectState 回读纠正（失败会回滚并 toast）。
     */
    fun setAutoInject(enabled: Boolean) {
        val key = currentServerKey() ?: return
        _extra.update { it.copy(autoInjectEnabled = enabled) }
        viewModelScope.launch {
            autoInjectMutex.withLock {
                applyAutoInjectLocked(key, enabled)
            }
        }
    }

    /** 首次询问弹窗选择后调用：立即标记已询问并关闭弹窗，注入/撤销在后台串行完成。 */
    fun dismissAutoInjectPrompt(enabled: Boolean) {
        val key = currentServerKey() ?: return
        injectSettings.markAsked(key)
        _extra.update { it.copy(showAutoInjectPrompt = false) }
        viewModelScope.launch {
            autoInjectMutex.withLock {
                applyAutoInjectLocked(key, enabled)
            }
        }
    }

    /** 注入/撤销并落盘结果 + 刷新开关状态；调用方需持有 [autoInjectMutex]。 */
    private suspend fun applyAutoInjectLocked(key: String, enabled: Boolean) {
        val applied = applyInjection(enabled)
        injectSettings.setAutoInject(key, enabled && applied)
        if (enabled && !applied) {
            toast(context.getString(R.string.credential_toast_auto_inject_failed))
        }
        refreshAutoInjectState()
    }

    /** 开启时上传远程注入配置（只含当前仓库平台的凭据 + includeIf 限定的 gitconfig），关闭时撤销。 */
    private suspend fun applyInjection(enabled: Boolean): Boolean {
        if (!enabled) {
            return remoteSshConnection.removeGitCredentialConfig()
        }
        val workspaceRoot = workspaceRepository.currentPath()
            .takeIf { it.isNotBlank() && it != "/" }
            ?: remoteSshConnection.config?.remoteWorkspacePath.orEmpty()
        val repoUrl = runCatching { gitRepository.getRemoteUrl("origin") }.getOrDefault("")
        val ref = GitRemoteUrlParser.parse(repoUrl)
        return remoteSshConnection.uploadGitCredentialConfig(
            workspaceRoot = workspaceRoot,
            platformId = ref?.platform?.id,
            host = ref?.hostKey
        )
    }

    /** 凭据增删后若当前服务器已开启注入，重新同步到远程。 */
    private suspend fun syncInjectionIfEnabled() {
        val key = currentServerKey() ?: return
        autoInjectMutex.withLock {
            if (injectSettings.isAutoInjectEnabled(key) && !applyInjection(true)) {
                FileLogger.w(TAG, "凭据已变更，但远程注入同步失败")
            }
        }
    }

    /** 保存提交署名与仓库地址：scopeLocal=true 写仓库级、false 写全局；repoUrl 写入当前仓库 remote.origin.url。 */
    fun saveUserIdentity(name: String, email: String, scopeLocal: Boolean, repoUrl: String) {
        viewModelScope.launch {
            try {
                gitRepository.setUserIdentity(name, email, local = scopeLocal)
                if (state.value.repoBound) {
                    runCatching { gitRepository.setRemote("origin", repoUrl.trim()) }
                        .onFailure { FileLogger.w(TAG, "保存 remote.origin.url 失败: ${it.message}") }
                }
                refreshIdentity()
                toast(context.getString(R.string.credential_toast_identity_saved))
            } catch (e: Exception) {
                FileLogger.e(TAG, "保存署名失败", e)
                toast(context.getString(R.string.credential_toast_save_failed, e.message))
            }
        }
    }

    /** 兼容旧签名（自动作用域：已有仓库级配置写仓库级，否则写全局）。 */
    fun saveUserIdentity(name: String, email: String, repoUrl: String) {
        val local = _extra.value.localUserName.isNotBlank() || _extra.value.localUserEmail.isNotBlank()
        saveUserIdentity(name, email, local, repoUrl)
    }

    fun consumeToast() = _extra.update { it.copy(toast = null) }

    private fun toast(msg: String) = _extra.update { it.copy(toast = msg) }

    // ---------- 快速登录（GitHub 设备码流） ----------

    /** 发起 GitHub 快速登录：申请设备码后进入等待授权态并开始轮询。 */
    fun startGitHubLogin() {
        val generation = nextQuickLoginGeneration()
        _quickLogin.value = QuickLoginUiState.RequestingCode()
        pollJob = viewModelScope.launch {
            val device = try {
                gitHubDeviceFlow.requestDeviceCode()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.e(TAG, "申请 GitHub 设备码失败", e)
                setQuickLogin(generation, QuickLoginUiState.Failed(mapDeviceCodeError(e.message)))
                return@launch
            }
            setQuickLogin(
                generation,
                QuickLoginUiState.Awaiting(
                    device.userCode, device.verificationUri,
                    verificationUriComplete = device.verificationUriComplete
                )
            )

            var interval = device.intervalSeconds.coerceAtLeast(1)
            val deadline = System.currentTimeMillis() + device.expiresInSeconds * 1000L
            while (System.currentTimeMillis() < deadline) {
                delay(interval * 1000L)
                // 用户去浏览器授权时 App 可能被切到后台、瞬时断网：异常一律视为瞬时不可用，
                // 继续轮询直到设备码过期，不因此终止流程。
                val result = runCatching { gitHubDeviceFlow.pollAccessToken(device.deviceCode) }.getOrNull()
                when (result) {
                    null -> Unit
                    is GitHubTokenPollResult.Success -> {
                        onGitHubToken(result, generation)
                        return@launch
                    }
                    GitHubTokenPollResult.Pending -> Unit
                    GitHubTokenPollResult.SlowDown -> interval += SLOW_DOWN_STEP_SECONDS
                    GitHubTokenPollResult.Expired -> {
                        setQuickLogin(
                            generation,
                            QuickLoginUiState.Failed(
                                context.getString(R.string.credential_device_expired)
                            )
                        )
                        return@launch
                    }
                    GitHubTokenPollResult.Denied -> {
                        setQuickLogin(
                            generation,
                            QuickLoginUiState.Failed(
                                context.getString(R.string.credential_device_denied)
                            )
                        )
                        return@launch
                    }
                    is GitHubTokenPollResult.Error -> {
                        // 仅明确的协议错误才终止；未知错误（含服务端 5xx）按瞬时错误继续轮询。
                        if (result.code in TERMINAL_POLL_ERRORS) {
                            setQuickLogin(generation, QuickLoginUiState.Failed(result.code))
                            return@launch
                        }
                    }
                }
            }
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(context.getString(R.string.credential_device_expired))
            )
        }
    }

    /** 拿到 access token 后拉取用户名并写入 github.com 凭据（refresh/过期一并保存供自动刷新）。 */
    private suspend fun onGitHubToken(result: GitHubTokenPollResult.Success, generation: Int) {
        val accessToken = result.accessToken
        val login = fetchLoginWithRetry(accessToken)
        if (login == null) {
            FileLogger.e(TAG, "GitHub 登录后拉取用户名失败")
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(
                    context.getString(R.string.credential_device_unknown_error)
                )
            )
            return
        }
        // 用户已取消/重启授权时旧代次结果直接丢弃，不落盘凭据。
        if (generation != quickLoginGeneration) return
        val replacedPat = hasExistingManualToken(GITHUB_HOST, login)
        if (generation != quickLoginGeneration) return
        try {
            val now = System.currentTimeMillis()
            credentialRepository.save(
                GitCredential(
                    id = "$GITHUB_HOST#$login",
                    host = GITHUB_HOST,
                    username = login,
                    token = accessToken,
                    platformId = "github",
                    authType = GitCredentialAuthType.OAUTH,
                    lastVerifiedAt = now,
                    lastVerifiedOk = true,
                    oauthRefreshToken = result.refreshToken,
                    oauthExpiresAt = GitOAuth.expiresAt(now, result.expiresInSeconds)
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "GitHub 登录后写入凭据失败", e)
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(
                    e.message ?: context.getString(R.string.credential_device_unknown_error)
                )
            )
            return
        }
        // 授权后立刻体检安装：没装/只选部分仓库/缺写权限都会让建仓/push 被挡，
        // 当场在成功页引导补齐。体检失败（null=未知）按健康处理，避免误报打扰。
        val install = runCatching { gitHubDeviceFlow.fetchInstallationStatus(accessToken) }
            .getOrNull()
        runCatching { syncInjectionIfEnabled() }
        setQuickLogin(generation, githubSuccessState(login, replacedPat, install))
        if (install != null && !install.isHealthy) {
            pollInstallState(accessToken, login, replacedPat, generation)
        }
    }

    /** 由安装体检结果组装成功态；[install] 为 null（未知）时不提示任何短板。 */
    private fun githubSuccessState(
        login: String,
        replacedPat: Boolean,
        install: com.hulicode.feature.credentials.domain.GitHubInstallationStatus?
    ): QuickLoginUiState.Success = QuickLoginUiState.Success(
        username = login,
        needsInstall = install != null && !install.installed,
        replacedExistingToken = replacedPat,
        limitedInstallSelection = install?.limitedSelection == true,
        missingInstallPermissions = install?.missingWritePermissions().orEmpty(),
        installSettingsUrl = install?.htmlUrl.orEmpty()
    )

    /**
     * 安装有短板时后台轮询体检：用户去浏览器装好/改选 All repositories/
     * 接受新权限回来后，成功页的引导提示自动更新直至消失，不必重新授权。
     * 最多轮询约 5 分钟。
     */
    private fun pollInstallState(accessToken: String, login: String, replacedPat: Boolean, generation: Int) {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            repeat(60) {
                delay(5_000)
                if (generation != quickLoginGeneration) return@launch
                val install = runCatching {
                    gitHubDeviceFlow.fetchInstallationStatus(accessToken)
                }.getOrNull() ?: return@repeat
                setQuickLogin(generation, githubSuccessState(login, replacedPat, install))
                if (install.isHealthy) return@launch
            }
        }
    }

    /** 拉取用户名：网络抖动时重试若干次，避免刚拿到令牌就因瞬时断网判失败。 */
    private suspend fun fetchLoginWithRetry(accessToken: String): String? {
        repeat(USER_FETCH_ATTEMPTS) { attempt ->
            try {
                return gitHubDeviceFlow.fetchUserLogin(accessToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 瞬时网络失败重试，取消不吞。
            }
            if (attempt < USER_FETCH_ATTEMPTS - 1) delay(USER_FETCH_RETRY_DELAY_MS)
        }
        return null
    }

    /** 取消快速登录：递增代次使在途结果失效，停止轮询/回环等待并复位状态。 */
    fun cancelQuickLogin() {
        nextQuickLoginGeneration()
        clearGiteePending()
        _quickLogin.value = QuickLoginUiState.Idle
    }

    /** 消费成功态：收起设备码弹层并复位（凭据列表由仓储 Flow 自动刷新）。 */
    fun consumeQuickLoginResult() {
        if (_quickLogin.value is QuickLoginUiState.Success) _quickLogin.value = QuickLoginUiState.Idle
    }


    // ---------- 一键授权（GitLab 设备码 / Gitee 授权码） ----------

    /** Gitee 进行中的授权 state（回环回调与手动粘贴共用校验）。 */
    private var giteeState: String? = null

    /** 本次 Gitee 授权的本机一次性秘密（代换意图校验用，不落盘）。 */
    private var giteeLocalSecret: String? = null

    /** Gitee state 生成时刻：手动粘贴兜底同样受过期约束，不无限有效。 */
    private var giteeStateIssuedAtMs: Long = 0L

    private fun clearGiteePending() {
        giteeState = null
        giteeLocalSecret = null
        giteeStateIssuedAtMs = 0L
    }

    private fun giteeStateExpired(): Boolean =
        giteeState == null ||
            System.currentTimeMillis() - giteeStateIssuedAtMs > GITEE_STATE_TTL_MS

    /** 发起 GitLab/Gitee 一键授权：未配置自有 OAuth 应用时先进入配置引导态。 */
    fun startOAuthLogin(platformId: String) {
        val config = oauthAppConfigStore.load(platformId)
        if (!config.isReady) {
            nextQuickLoginGeneration()
            _quickLogin.value = QuickLoginUiState.NeedsConfig(
                platformId = platformId,
                clientId = config.clientId,
                hasSecret = config.clientSecret.isNotBlank(),
                proxyUrl = config.proxyUrl
            )
            return
        }
        when (platformId) {
            "gitlab" -> startGitLabLogin(config)
            "gitee" -> startGiteeLogin(config)
        }
    }

    /** 保存用户填写的 OAuth 应用配置并立即发起授权。 */
    fun saveOAuthConfigAndStart(
        platformId: String, clientId: String, clientSecret: String, proxyUrl: String = ""
    ) {
        val existing = oauthAppConfigStore.load(platformId)
        // client_id 变了就不能沿用旧 secret：secret 与 client_id 必须成对，
        // 错配会把旧应用的 secret 发给新应用的换 token 请求。
        val secret = clientSecret.trim().ifBlank {
            if (clientId.trim() == existing.clientId) existing.clientSecret else ""
        }
        try {
            oauthAppConfigStore.save(
                OAuthAppConfig(platformId, clientId.trim(), secret, proxyUrl.trim())
            )
        } catch (e: Exception) {
            FileLogger.e(TAG, "保存 OAuth 应用配置失败", e)
            _quickLogin.value = QuickLoginUiState.Failed(
                e.message ?: context.getString(R.string.credential_device_unknown_error), platformId
            )
            return
        }
        startOAuthLogin(platformId)
    }

    private fun startGitLabLogin(config: OAuthAppConfig) {
        val generation = nextQuickLoginGeneration()
        _quickLogin.value = QuickLoginUiState.RequestingCode("gitlab")
        pollJob = viewModelScope.launch {
            val device = try {
                gitOAuthClient.requestGitLabDeviceCode(config.clientId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.e(TAG, "申请 GitLab 设备码失败", e)
                setQuickLogin(
                    generation,
                    QuickLoginUiState.Failed(mapOAuthError(e.message), "gitlab")
                )
                return@launch
            }
            setQuickLogin(
                generation,
                QuickLoginUiState.Awaiting(device.userCode, device.verificationUri, "gitlab")
            )
            var interval = device.intervalSeconds.coerceAtLeast(1)
            val deadline = System.currentTimeMillis() + device.expiresInSeconds * 1000L
            while (System.currentTimeMillis() < deadline) {
                delay(interval * 1000L)
                val result = runCatching { gitOAuthClient.pollGitLabToken(config.clientId, device.deviceCode) }.getOrNull()
                when (result) {
                    null -> Unit
                    is OAuthPollResult.Success -> {
                        onOAuthTokens("gitlab", config, result.tokens, generation)
                        return@launch
                    }
                    OAuthPollResult.Pending -> Unit
                    OAuthPollResult.SlowDown -> interval += SLOW_DOWN_STEP_SECONDS
                    OAuthPollResult.Expired -> {
                        setQuickLogin(
                            generation,
                            QuickLoginUiState.Failed(
                                context.getString(R.string.credential_device_expired), "gitlab"
                            )
                        )
                        return@launch
                    }
                    OAuthPollResult.Denied -> {
                        setQuickLogin(
                            generation,
                            QuickLoginUiState.Failed(
                                context.getString(R.string.credential_device_denied), "gitlab"
                            )
                        )
                        return@launch
                    }
                    is OAuthPollResult.Error -> {
                        if (result.code in TERMINAL_POLL_ERRORS || result.code == "invalid_client") {
                            setQuickLogin(
                                generation,
                                QuickLoginUiState.Failed(mapOAuthError(result.code), "gitlab")
                            )
                            return@launch
                        }
                    }
                }
            }
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(
                    context.getString(R.string.credential_device_expired), "gitlab"
                )
            )
        }
    }

    private fun startGiteeLogin(config: OAuthAppConfig) {
        val generation = nextQuickLoginGeneration()
        val state = GitOAuth.randomToken(32)
        giteeState = state
        giteeLocalSecret = GitOAuth.randomToken(32)
        giteeStateIssuedAtMs = System.currentTimeMillis()
        val authorizeUri = GitOAuth.giteeAuthorizeUrl(config.clientId, state)
        // 先停在准备态，等回环端口真正监听成功（onListening）才进等待态并
        // 由界面自动打开浏览器。先开浏览器再监听时，已登录 Gitee 的授权页
        // 会瞬间重定向回 127.0.0.1，回调撞上未监听端口报连接被重置。
        _quickLogin.value = QuickLoginUiState.RequestingCode("gitee")
        pollJob = viewModelScope.launch {
            val code = try {
                gitOAuthClient.awaitGiteeCallback(state) {
                    setQuickLogin(
                        generation,
                        QuickLoginUiState.AwaitingBrowser("gitee", authorizeUri)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.message == "access_denied") {
                    setQuickLogin(
                        generation,
                        QuickLoginUiState.Failed(
                            context.getString(R.string.credential_device_denied), "gitee"
                        )
                    )
                } else {
                    // 端口被占/等待超时不判死：仍可打开浏览器授权，
                    // 界面展开手动粘贴回调链接的兜底入口。
                    FileLogger.w(TAG, "Gitee 回环回调不可用，转手动粘贴兜底: ${e.message}")
                    setQuickLogin(
                        generation,
                        QuickLoginUiState.AwaitingBrowser(
                            "gitee", authorizeUri, callbackUnavailable = true
                        )
                    )
                }
                return@launch
            }
            exchangeGiteeCode(config, code, generation)
        }
    }

    /** 手动粘贴授权码/完整回调 URL 完成 Gitee 授权（回环回调不可用时兜底）。 */
    fun submitGiteeCode(input: String) {
        val parsed = GitOAuth.parseCallbackCode(input)
        if (parsed == null) {
            _quickLogin.value = QuickLoginUiState.Failed(context.getString(R.string.credential_oauth_code_invalid), "gitee")
            return
        }
        val (code, state) = parsed
        // 必须粘贴带 state 的完整回调 URL 且与本次授权 state 匹配。
        // 裸 code 无 state 可校验，接受它等于绕过 CSRF 防护（攻击者可诱导粘贴其 code
        // 把受害者账号绑到攻击者凭据上），一律拒绝。
        if (state == null || giteeStateExpired() ||
            !GitOAuth.stateMatches(giteeState!!, state)
        ) {
            clearGiteePending()
            _quickLogin.value = QuickLoginUiState.Failed(context.getString(R.string.credential_oauth_state_mismatch), "gitee")
            return
        }
        val generation = nextQuickLoginGeneration()
        _quickLogin.value = QuickLoginUiState.RequestingCode("gitee", exchanging = true)
        pollJob = viewModelScope.launch {
            exchangeGiteeCode(oauthAppConfigStore.load("gitee"), code, generation)
        }
    }

    private suspend fun exchangeGiteeCode(config: OAuthAppConfig, code: String, generation: Int) {
        setQuickLogin(
            generation, QuickLoginUiState.RequestingCode("gitee", exchanging = true)
        )
        try {
            val tokens = gitOAuthClient.exchangeGiteeCode(
                config.clientId, config.clientSecret, code, config.proxyUrl,
                localSecret = giteeLocalSecret.orEmpty(),
                state = giteeState.orEmpty()
            )
            // state 与本机秘密一次性使用，换到令牌后立即清除。
            clearGiteePending()
            onOAuthTokens("gitee", config, tokens, generation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "Gitee 授权码换 token 失败", e)
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(mapOAuthError(e.message), "gitee")
            )
        }
    }

    /** 拿到令牌后拉用户名、验证并保存凭据（refresh token 与过期时刻一并加密保存）。 */
    private suspend fun onOAuthTokens(
        platformId: String,
        config: OAuthAppConfig,
        tokens: OAuthTokens,
        generation: Int
    ) {
        // fetchUsername 内部已退避重试；这里只区分取消与真实失败，
        // 失败文案走 mapOAuthError，不再一律报「未知错误」。
        val username = try {
            gitOAuthClient.fetchUsername(platformId, tokens.accessToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "OAuth 拉取用户名失败 platform=$platformId", e)
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(mapOAuthError(e.message), platformId)
            )
            return
        }
        if (username.isBlank()) {
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(
                    context.getString(R.string.credential_device_unknown_error), platformId
                )
            )
            return
        }
        val host = if (platformId == "gitee") GitOAuth.GITEE_HOST else GitOAuth.GITLAB_HOST
        val credential = GitCredential(
            id = "$host#$username",
            host = host,
            username = username,
            token = tokens.accessToken,
            platformId = platformId,
            authType = GitCredentialAuthType.OAUTH,
            oauthRefreshToken = tokens.refreshToken,
            oauthExpiresAt = GitOAuth.expiresAt(System.currentTimeMillis(), tokens.expiresInSeconds),
            oauthClientId = config.clientId
        )
        val verify = credentialVerifier.verify(credential)
        // 网络不通时不丢令牌：授权码已消费、重走授权代价大，令牌本身
        // 是刚从官方换到的，先保存为未验证，网络恢复后可在凭据页复测。
        val verifyNetworkFailed =
            !verify.ok && verify.error == CredentialVerifyError.NETWORK
        if (!verify.ok && !verifyNetworkFailed) {
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(
                    verify.message
                        ?: context.getString(R.string.credential_device_unknown_error),
                    platformId
                )
            )
            return
        }
        // 用户已取消/重启授权时旧代次结果直接丢弃，不落盘凭据。
        if (generation != quickLoginGeneration) return
        val replacedPat = hasExistingManualToken(host, username)
        if (generation != quickLoginGeneration) return
        try {
            credentialRepository.save(
                if (verifyNetworkFailed) {
                    credential.copy(lastVerifiedOk = null)
                } else {
                    credential.copy(
                        lastVerifiedAt = System.currentTimeMillis(),
                        lastVerifiedOk = true
                    )
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "一键授权后写入凭据失败", e)
            setQuickLogin(
                generation,
                QuickLoginUiState.Failed(
                    e.message ?: context.getString(R.string.credential_device_unknown_error),
                    platformId
                )
            )
            return
        }
        runCatching { syncInjectionIfEnabled() }
        setQuickLogin(
            generation,
            QuickLoginUiState.Success(
                username, needsInstall = false, platformId = platformId,
                replacedExistingToken = replacedPat
            )
        )
    }

    /** OAuth access token 已过期且有 refresh token 时先刷新并保存，再验证。 */
    private suspend fun refreshOAuthIfExpired(credential: GitCredential): GitCredential {
        val refreshed = oauthRefresher.refreshIfExpired(credential)
        if (refreshed.token != credential.token) runCatching { syncInjectionIfEnabled() }
        return refreshed
    }

    /** 同 host+username 已有手动保存的 PAT/令牌（非 OAuth）时，授权覆盖前需提示用户。 */
    private suspend fun hasExistingManualToken(host: String, username: String): Boolean =
        runCatching {
            credentialRepository.getAll().first().any {
                it.host == host && it.username == username &&
                    it.authType == GitCredentialAuthType.TOKEN && it.token.isNotBlank()
            }
        }.getOrDefault(false)

    // 把 OAuth 错误码映射为友好文案。原始异常消息（如 Connection reset）
    // 绝不直出界面：认不出的码一律落到通用文案，细节只进日志。
    private fun mapOAuthError(code: String?): String = when {
        code == "invalid_client" || code == "incorrect_client_credentials" ->
            context.getString(R.string.credential_oauth_bad_client)
        code == "invalid_grant" || code == "invalid_code" || code == "invalid_refresh_token" ||
            code == "authorization_code_request_invalid_grant" ->
            context.getString(R.string.credential_oauth_invalid_grant)
        code == "access_denied" ->
            context.getString(R.string.credential_device_denied)
        code == "rate_limited" ->
            context.getString(R.string.credential_oauth_rate_limited)
        code == "callback_port_in_use" ->
            context.getString(R.string.credential_oauth_port_in_use)
        code == "callback_timeout" ->
            context.getString(R.string.credential_oauth_callback_timeout)
        code == "network_unavailable" || code == "upstream_unavailable" ||
            code == "upstream_timeout" || code == "upstream_error" ||
            code == "proxy_unavailable" || code == "rate_limit_unavailable" ||
            code == "proxy_not_configured" || code == "rate_limit_backend_required" ||
            code.orEmpty().startsWith("http_5") ||
            code.orEmpty().startsWith("proxy_http_5") ->
            context.getString(R.string.credential_oauth_network_unavailable)
        else -> context.getString(R.string.credential_device_unknown_error)
    }

    /** 把设备码申请阶段返回的错误码映射为用户可读文案。 */
    private fun mapDeviceCodeError(code: String?): String = when (code) {
        "device_flow_disabled" -> context.getString(R.string.credential_device_flow_disabled)
        "incorrect_client_credentials" -> context.getString(R.string.credential_device_bad_client)
        else -> code ?: context.getString(R.string.credential_device_unknown_error)
    }
}
