package com.hulicode.feature.credentials.data.remote

import com.hulicode.core.net.AppProxy
import com.hulicode.feature.credentials.domain.GITHUB_APP_SLUG
import com.hulicode.feature.credentials.domain.GitHubDeviceCode
import com.hulicode.feature.credentials.domain.GitHubDeviceFlowPort
import com.hulicode.feature.credentials.domain.GitHubInstallationStatus
import com.hulicode.feature.credentials.domain.GitHubTokenPollResult
import com.hulicode.feature.credentials.domain.OAuthTokens
import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.core.net.addCleartextPolicy
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/**
 * GitHub App 设备码流（Device Authorization Grant）客户端：无浏览器场景下，让用户在浏览器
 * 输入设备码完成授权，再换取 user access token。GitHub App 不传 scope，权限由 App 注册时的
 * 细粒度权限决定，用户安装时可选择授权的仓库。
 *
 * 参考 https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-a-user-access-token-for-a-github-app#using-the-device-flow-to-generate-a-user-access-token
 * 与其它网络组件一致，OkHttpClient 挂 [AppProxy.okHttpAuthenticator]，随全局代理配置走。
 */
@Singleton
class GitHubDeviceFlowClient @Inject constructor() : GitHubDeviceFlowPort {

    private companion object {
        /**
         * GitHub App 的 client_id（设备码流不需要 client_secret）。
         * 该 App 必须在设置里启用 Device Flow；权限由 App 注册的细粒度权限决定。
         */
        const val GITHUB_APP_CLIENT_ID = "Iv23lirqBv55N7kHJNZR"

        const val DEVICE_CODE_URL = "https://github.com/login/device/code"
        const val ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
        const val USER_API_URL = "https://api.github.com/user"
        const val USER_INSTALLATIONS_URL = "https://api.github.com/user/installations?per_page=100"
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder().addCleartextPolicy()
                .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                .followRedirects(false).followSslRedirects(false)
                .build()
        }
    }

    /**
     * 申请设备码与用户验证码。失败（如 client_id 无效、未启用设备流）时抛出携带 GitHub 错误码的异常。
     */
    override suspend fun requestDeviceCode(): GitHubDeviceCode = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", GITHUB_APP_CLIENT_ID)
            .build()
        val req = Request.Builder()
            .url(DEVICE_CODE_URL)
            .header("Accept", "application/json")
            .post(form)
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val obj = parseObject(resp.readBoundedString())
                ?: throw IllegalStateException("invalid_response")
            obj.str("error").takeIf { it.isNotBlank() }?.let { throw IllegalStateException(it) }
            val verificationUri = obj.str("verification_uri")
            check(GitOAuth.isTrustedVerificationUri("github", verificationUri)) { "untrusted_verification_uri" }
            val deviceCode = obj.str("device_code")
            val userCode = obj.str("user_code")
            if (deviceCode.isBlank() || userCode.isBlank()) {
                throw IllegalStateException("invalid_response")
            }
            // 预填码链接：优先用服务端 verification_uri_complete（须过信任校验），
            // 没给/不可信时按官方格式自己拼，打开浏览器即只需点确认、不用粘贴。
            val completeFromServer = obj.str("verification_uri_complete")
            val verificationUriComplete = when {
                completeFromServer.isNotBlank() &&
                    GitOAuth.isTrustedVerificationUri("github", completeFromServer) ->
                    completeFromServer
                verificationUri.isNotBlank() ->
                    verificationUri.trimEnd('/') + "?user_code=" +
                        java.net.URLEncoder.encode(userCode, "UTF-8")
                else -> ""
            }
            GitHubDeviceCode(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = verificationUri,
                expiresInSeconds = obj.intOr("expires_in", 900),
                intervalSeconds = obj.intOr("interval", 5),
                verificationUriComplete = verificationUriComplete
            )
        }
    }

    /** 轮询用户是否已完成授权；成功时返回 access token，未完成返回 [GitHubTokenPollResult.Pending]。 */
    override suspend fun pollAccessToken(deviceCode: String): GitHubTokenPollResult = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", GITHUB_APP_CLIENT_ID)
            .add("device_code", deviceCode)
            .add("grant_type", DEVICE_GRANT_TYPE)
            .build()
        val req = Request.Builder()
            .url(ACCESS_TOKEN_URL)
            .header("Accept", "application/json")
            .post(form)
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val obj = parseObject(resp.readBoundedString())
                ?: return@withContext GitHubTokenPollResult.Error("invalid_response")
            obj.str("access_token").takeIf { it.isNotBlank() }?.let {
                return@withContext GitHubTokenPollResult.Success(
                    accessToken = it,
                    refreshToken = obj.str("refresh_token"),
                    expiresInSeconds = obj.longOrNull("expires_in")
                )
            }
            when (val error = obj.str("error")) {
                "authorization_pending" -> GitHubTokenPollResult.Pending
                "slow_down" -> GitHubTokenPollResult.SlowDown
                "expired_token", "token_expired" -> GitHubTokenPollResult.Expired
                "access_denied" -> GitHubTokenPollResult.Denied
                else -> GitHubTokenPollResult.Error(error.ifBlank { "unknown_error" })
            }
        }
    }

    /** 用 refresh token 换新 access token（GitHub App 设备码流无需 client_secret）。 */
    override suspend fun refreshAccessToken(refreshToken: String): OAuthTokens = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", GITHUB_APP_CLIENT_ID)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        val req = Request.Builder()
            .url(ACCESS_TOKEN_URL)
            .header("Accept", "application/json")
            .post(form)
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val obj = parseObject(resp.readBoundedString())
                ?: throw IllegalStateException("invalid_response")
            val access = obj.str("access_token").takeIf { it.isNotBlank() }
                ?: throw IllegalStateException(obj.str("error").ifBlank { "refresh_failed" })
            OAuthTokens(
                accessToken = access,
                refreshToken = obj.str("refresh_token").ifBlank { refreshToken },
                expiresInSeconds = obj.longOrNull("expires_in")
            )
        }
    }

    /** 用 access token 拉取登录用户名（凭据的用户名部分）。 */
    override suspend fun fetchUserLogin(accessToken: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(USER_API_URL)
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $accessToken")
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val login = parseObject(resp.readBoundedString())?.str("login").orEmpty()
            if (login.isBlank()) throw IllegalStateException("username_not_found")
            login
        }
    }

    /**
     * 判断当前用户是否已安装本 GitHub App（决定是否需要在登录后引导去安装）。
     * 仅授权而未安装时，令牌没有仓库访问权，需引导用户到安装页选择仓库。
     */
    override suspend fun isAppInstalled(accessToken: String): Boolean =
        fetchInstallationStatus(accessToken)?.installed ?: false

    /**
     * 安装体检：一次拉全安装状态——装没装、仓库范围（all/selected）、
     * 已授予的细粒度权限、安装设置页。授权后立刻体检，范围受限或缺权限时
     * 当场引导用户补齐，而不是等 AI 建仓/push 时才 403。
     * 网络/服务端异常返回 null（未知），上层不误报。
     */
    override suspend fun fetchInstallationStatus(
        accessToken: String
    ): GitHubInstallationStatus? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(USER_INSTALLATIONS_URL)
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $accessToken")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val installations = parseObject(resp.readBoundedString())
                ?.get("installations")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return@withContext null
            val mine = installations
                .mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
                .firstOrNull { obj ->
                    obj.str("app_slug") == GITHUB_APP_SLUG &&
                        obj.get("suspended_at")?.isJsonNull != false
                }
                ?: return@withContext GitHubInstallationStatus(installed = false)
            val permissions = mine.get("permissions")
                ?.takeIf { it.isJsonObject }?.asJsonObject
                ?.entrySet()
                ?.mapNotNull { (key, value) ->
                    value.takeIf { it.isJsonPrimitive }
                        ?.let { runCatching { it.asString }.getOrNull() }
                        ?.let { key to it }
                }
                ?.toMap()
                .orEmpty()
            GitHubInstallationStatus(
                installed = true,
                repositorySelection = mine.str("repository_selection"),
                permissions = permissions,
                htmlUrl = mine.str("html_url")
            )
        }
    }

    /** 非 JSON/非对象响应归一化为 null，不把解析异常抛给上层。 */
    private fun parseObject(body: String): com.google.gson.JsonObject? =
        runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()

    private fun com.google.gson.JsonObject.str(key: String): String =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }
            ?.let { runCatching { it.asString }.getOrNull() }.orEmpty()

    private fun com.google.gson.JsonObject.intOr(key: String, fallback: Int): Int =
        get(key)?.takeIf { !it.isJsonNull }
            ?.let { runCatching { it.asInt }.getOrNull() } ?: fallback

    private fun com.google.gson.JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { !it.isJsonNull }
            ?.let { runCatching { it.asLong }.getOrNull() }
}
