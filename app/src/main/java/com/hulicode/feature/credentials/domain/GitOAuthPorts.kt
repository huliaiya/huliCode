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
    val intervalSeconds: Int
)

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
    suspend fun exchangeGiteeCode(
        clientId: String, clientSecret: String, code: String, proxyUrl: String = ""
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
    suspend fun awaitGiteeCallback(expectedState: String, timeoutMs: Long = 5 * 60 * 1000L): String
}

/** GitHub App 设备码流端口，实现见 data.remote.GitHubDeviceFlowClient。 */
interface GitHubDeviceFlowPort {
    suspend fun requestDeviceCode(): GitHubDeviceCode
    suspend fun pollAccessToken(deviceCode: String): GitHubTokenPollResult
    suspend fun refreshAccessToken(refreshToken: String): OAuthTokens
    suspend fun fetchUserLogin(accessToken: String): String
    suspend fun isAppInstalled(accessToken: String): Boolean
}
