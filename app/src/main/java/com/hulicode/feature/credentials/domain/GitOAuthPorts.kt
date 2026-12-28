package com.hulicode.feature.credentials.domain

/**
 * Git 平台 OAuth 的领域端口与结果类型：presentation 只依赖本文件，
 * 网络实现在 data.remote（架构规则 R2：presentation 不得触碰 data 实现细节）。
 */

/** OAuth 令牌结果（access + refresh + 过期秒数）。 */
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String = "",
    val expiresInSeconds: Long? = null
)

/** GitLab 设备码申请结果。 */
data class GitLabDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int
)

/** 设备码轮询结果（GitLab 与 GitHub 同为 RFC 8628 语义）。 */
sealed interface OAuthPollResult {
    data class Success(val tokens: OAuthTokens) : OAuthPollResult
    data object Pending : OAuthPollResult
    data object SlowDown : OAuthPollResult
    data object Expired : OAuthPollResult
    data object Denied : OAuthPollResult
    data class Error(val code: String) : OAuthPollResult
}

/** GitHub 设备码流返回的设备授权信息。 */
data class GitHubDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int,
    /**
     * 预填了 user_code 的验证链接（verification_uri_complete）：
     * 打开即只需点确认，不用再复制粘贴 8 位码。服务端没给时由客户端按
     * 官方格式拼出；为空表示只能走手动输入。
     */
    val verificationUriComplete: String = ""
)

/**
 * hulicode-app 在当前账号的安装体检结果：授权成功不等于能建仓/push，
 * 还要看 App 是否安装、仓库范围与细粒度权限是否齐全。
 */
data class GitHubInstallationStatus(
    val installed: Boolean,
    /** "all" = 全部仓库；"selected" = 只选了部分仓库（新仓默认不在范围内）。 */
    val repositorySelection: String = "",
    /** 安装已授予的细粒度权限，如 contents -> write。 */
    val permissions: Map<String, String> = emptyMap(),
    /** 安装设置页（改仓库范围/接受新权限），查不到时为空。 */
    val htmlUrl: String = ""
) {
    /** 只选了部分仓库：已有仓库能用，但 AI 新建的仓库默认 push 不了。 */
    val limitedSelection: Boolean get() = installed && repositorySelection != "all"

    /**
     * 缺失的写权限（展示名）：push 需 Contents、改工作流需 Workflows、
     * 建仓需 Repository creation（最小权限）或 Administration 任一。
     */
    fun missingWritePermissions(): List<String> {
        if (!installed) return emptyList()
        val missing = mutableListOf<String>()
        if (permissions["contents"] != "write") missing += "Contents"
        if (permissions["workflows"] != "write") missing += "Workflows"
        if (permissions["repository_creation"] != "write" &&
            permissions["administration"] != "write"
        ) {
            missing += "Repository creation"
        }
        return missing
    }

    /** 安装、范围、权限全齐：建仓与 push 不会因授权配置被挡。 */
    val isHealthy: Boolean
        get() = installed && !limitedSelection && missingWritePermissions().isEmpty()
}

/** 轮询 GitHub access token 的结果。 */
sealed interface GitHubTokenPollResult {
    data class Success(
        val accessToken: String,
        /** GitHub App user token 的 refresh token（开启 expiring tokens 时返回）；保存后可自动刷新。 */
        val refreshToken: String = "",
        val expiresInSeconds: Long? = null
    ) : GitHubTokenPollResult

    /** 用户尚未完成授权，按间隔继续轮询。 */
    data object Pending : GitHubTokenPollResult

    /** 轮询过快，需延长间隔后继续。 */
    data object SlowDown : GitHubTokenPollResult

    /** 设备码过期，需重新申请。 */
    data object Expired : GitHubTokenPollResult

    /** 用户拒绝授权。 */
    data object Denied : GitHubTokenPollResult

    data class Error(val code: String) : GitHubTokenPollResult
}

/** GitHub App 的 slug（安装页 URL 用），与 App 名称对应。 */
const val GITHUB_APP_SLUG = "hulicode-app"

/** GitHub App 安装页：用户在此选择要授权的仓库。 */
const val GITHUB_APP_INSTALL_URL = "https://github.com/apps/$GITHUB_APP_SLUG/installations/new"

/** GitLab / Gitee 一键授权端口，实现见 data.remote.GitOAuthClient。 */
interface GitOAuthPort {
    suspend fun requestGitLabDeviceCode(clientId: String): GitLabDeviceCode
    suspend fun pollGitLabToken(clientId: String, deviceCode: String): OAuthPollResult
    /**
     * [localSecret] 为本次授权的本机一次性秘密、[state] 为授权 state：
     * 经代换 Worker 换令牌时先登记秘密摘要意图，代换请求带秘密与 state，
     * Worker 校验后才带 client_secret 向 Gitee 换取（防回环端口被本机
     * 恶意应用抢占窃取 code 后直接经无鉴权代换口换 token）。
     */
    suspend fun exchangeGiteeCode(
        clientId: String,
        clientSecret: String,
        code: String,
        proxyUrl: String = "",
        localSecret: String = "",
        state: String = ""
    ): OAuthTokens
    /** [endpoint] 须先经 GitOAuth.refreshEndpoint 校验（官方或本机信任的自建实例）。 */
    suspend fun refresh(
        platformId: String,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
        endpoint: String,
        proxyUrl: String = ""
    ): OAuthTokens

    suspend fun fetchUsername(platformId: String, accessToken: String): String

    // 等 Gitee 回环回调并返回授权码。[onListening] 在回环端口真正监听成功后
    // 才回调，上层必须等它触发后再打开浏览器：已登录时授权页会瞬间重定向，
    // 先开浏览器会让回调撞上未监听的端口（浏览器报连接被重置，授权码丢失）。
    // 端口被占抛 callback_port_in_use，超时抛 callback_timeout，
    // 用户拒绝授权抛 Gitee 的 error 码（如 access_denied）。
    suspend fun awaitGiteeCallback(
        expectedState: String,
        timeoutMs: Long = 10 * 60 * 1000L,
        onListening: () -> Unit = {}
    ): String
}

/** GitHub App 设备码流端口，实现见 data.remote.GitHubDeviceFlowClient。 */
interface GitHubDeviceFlowPort {
    suspend fun requestDeviceCode(): GitHubDeviceCode
    suspend fun pollAccessToken(deviceCode: String): GitHubTokenPollResult
    suspend fun refreshAccessToken(refreshToken: String): OAuthTokens
    suspend fun fetchUserLogin(accessToken: String): String
    suspend fun isAppInstalled(accessToken: String): Boolean

    /**
     * 安装体检（范围 + 权限）；网络/服务端异常时返回 null 表示未知，
     * 上层按已安装处理、不误报。默认实现只判装没装，真实实现覆盖之。
     */
    suspend fun fetchInstallationStatus(accessToken: String): GitHubInstallationStatus? =
        GitHubInstallationStatus(installed = isAppInstalled(accessToken))
}
