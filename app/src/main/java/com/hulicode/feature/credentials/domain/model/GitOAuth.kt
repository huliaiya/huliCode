package com.hulicode.feature.credentials.domain.model

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * GitLab / Gitee 一键授权的纯逻辑：平台 OAuth 配置默认值、授权 URL 拼接、回调解析与 PKCE 工具。
 *
 * GitLab 内置自有 OAuth 应用 hulicode 的 client_id 作为默认值（公开标识，用户仍可在设置改成自己的），
 * 走设备码流、无需 secret。Gitee 官方只支持授权码且换 token 必须带 client_secret，
 * Gitee 内置自有应用 hulicode 的 client_id 作为默认值，用户只需把该应用的
 * Client Secret 填入本机加密保存即可一键授权；也可改成自己注册的应用 ID+Secret。
 * 绝不把 client_secret 写进代码。
 */
object GitOAuth {

    /** 内置默认 client_id（留空 = 未配置，界面引导用户注册自己的应用后填入）。 */
    const val DEFAULT_GITLAB_CLIENT_ID = "42703f956f715756eb13731b39f04a409c4f72cb5512ec042f928e68b1709111"
    const val DEFAULT_GITEE_CLIENT_ID = "2cc0f688fa57ef3538c0f5633feaf7b0654f2af0f3d3c68f0df74891004ee20f"

    /**
     * Gitee OAuth 代换 Worker 地址（cloudflare/gitee-oauth-proxy，已部署）。
     * 代换可用时换 token 不需本机填 Secret；不可用时回退本机 Secret 流程。
     * 双入口：自有域名优先（workers.dev 在部分移动网络会被重置），
     * workers.dev 兜底；换 token 时两入口轮换重试，单入口抖动不判死。
     */
    const val DEFAULT_GITEE_PROXY_URL = "https://gitee-oauth.huliaiya.icu"
    const val FALLBACK_GITEE_PROXY_URL =
        "https://hulicode-gitee-oauth.huli-1ec.workers.dev"

    /**
     * 代换地址是否可用：只认内置官方 Worker 基址（可带尾斜杠）。
     * 任意 HTTPS 地址都接受等于把授权码/refresh token 发给任意服务器，
     * 配置被备份/外部改写时即可窃取令牌；自建代换不再支持。
     */
    fun isValidProxyUrl(url: String): Boolean =
        url.trim().trimEnd('/') in setOf(
            DEFAULT_GITEE_PROXY_URL, FALLBACK_GITEE_PROXY_URL
        )

    /** 代换入口轮换顺序（自有域名优先）；配置无效返回空表。 */
    fun proxyBaseUrls(url: String): List<String> =
        if (isValidProxyUrl(url)) {
            listOf(DEFAULT_GITEE_PROXY_URL, FALLBACK_GITEE_PROXY_URL)
        } else {
            emptyList()
        }

    /** 本机一次性秘密的 SHA-256 十六进制摘要（代换意图登记用，只发摘要）。 */
    fun localSecretHash(secret: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 代换端点：基址去尾斜杠后拼路径；基址无效返回 null。 */
    fun proxyEndpoint(baseUrl: String, path: String): String? =
        if (isValidProxyUrl(baseUrl)) baseUrl.trim().trimEnd('/') + path else null

    /**
     * 意图登记接口不存在（旧版 Worker 未部署 /gitee/intent，返回 404）。
     *
     * 线上 Worker 仍是意图机制上线前的旧版时，新版 App 先登记意图必吃
     * 404，授权整单失败。此时回退旧版无意图代换（旧版 Worker 本就接受
     * 无意图请求，回退不新增服务端暴露面）；Worker 升级到带意图版本后
     * 登记成功、不再触发回退，届时应删除回退路径。
     */
    fun isLegacyProxyIntentMissing(errorCode: String?): Boolean =
        errorCode == "not_found" || errorCode == "http_404"

    /**
     * 旧版无意图代换回退已关闭：带意图的 Worker 已部署（双入口
     * /health 应核对 version 一致、legacy_exchange_allowed=false）。
     * 旧入口若仍无 /gitee/intent，一律拒绝无意图代换并轮换另一
     * 入口重试（见 GitOAuthClient.withProxyRetry），绝不因单入口
     * 是旧版就整体绕过意图校验。期限常量保留仅供历史测试/排查，
     * 开关为 false 时永不放行。
     */
    const val LEGACY_PROXY_FALLBACK_ENABLED = false
    const val LEGACY_PROXY_FALLBACK_DEADLINE_MS = 1801440000000L

    fun isLegacyProxyFallbackAllowed(nowMs: Long = System.currentTimeMillis()): Boolean =
        LEGACY_PROXY_FALLBACK_ENABLED && nowMs < LEGACY_PROXY_FALLBACK_DEADLINE_MS

    const val GITLAB_HOST = "gitlab.com"
    const val GITEE_HOST = "gitee.com"

    /**
     * GitLab 设备码申请的 scope：只申请 git 读写仓库 + 读账号信息，
     * 不再申请全量 `api`（含删项目/改设置等远超 git 操作的权限）。
     * 应用注册时勾选过 api 也可只请求子集；新注册应用只需勾选这三项。
     */
    const val GITLAB_SCOPE = "read_user read_repository write_repository"

    /** Gitee 授权 scope：仓库、PR 与用户信息。应用注册时需勾选对应权限。 */
    const val GITEE_SCOPE = "projects pull_requests user_info"

    /** Gitee 回调地址（本机回环固定端口）：注册 Gitee 应用时回调地址必须原样填这个。 */
    const val GITEE_REDIRECT_URI = "http://127.0.0.1:53682/oauth/gitee/callback"
    const val GITEE_CALLBACK_PORT = 53682
    const val GITEE_CALLBACK_PATH = "/oauth/gitee/callback"

    /** 注册自己 OAuth 应用的官方入口。 */
    const val GITLAB_REGISTER_URL = "https://gitlab.com/-/user_settings/applications"
    const val GITEE_REGISTER_URL = "https://gitee.com/oauth/applications"

    fun defaultClientId(platformId: String): String = when (platformId) {
        "gitlab" -> DEFAULT_GITLAB_CLIENT_ID
        "gitee" -> DEFAULT_GITEE_CLIENT_ID
        else -> ""
    }

    fun registerUrl(platformId: String): String = when (platformId) {
        "gitlab" -> GITLAB_REGISTER_URL
        "gitee" -> GITEE_REGISTER_URL
        else -> ""
    }

    /** Gitee 授权页 URL（授权码模式，带 state 防 CSRF）。 */
    fun giteeAuthorizeUrl(clientId: String, state: String): String =
        "https://$GITEE_HOST/oauth/authorize" +
            "?client_id=${enc(clientId)}" +
            "&redirect_uri=${enc(GITEE_REDIRECT_URI)}" +
            "&response_type=code" +
            "&scope=${enc(GITEE_SCOPE)}" +
            "&state=${enc(state)}"

    /** 随机 state / code_verifier（URL 安全字符）。 */
    fun randomToken(bytes: Int = 24): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
    }

    /** PKCE S256 code_challenge（GitLab 授权码+PKCE 备用工具，设备码流不需要）。 */
    fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * 从用户粘贴内容里提取授权码：可以是裸 code，也可以是完整回调 URL
     * （`http://127.0.0.1:53682/oauth/gitee/callback?code=...&state=...`）。
     * 返回 code 与 state（裸 code 时 state 为 null）；解析不到返回 null。
     */
    fun parseCallbackCode(input: String): Pair<String, String?>? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.contains("code=")) {
            // 裸授权码：不含空白与 URL 字符才认。
            return if (trimmed.none { it.isWhitespace() || it == '/' || it == '?' }) trimmed to null else null
        }
        val query = trimmed.substringAfter('?', trimmed).substringBefore('#')
        val params = query.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else dec(part.substring(0, idx)) to dec(part.substring(idx + 1))
        }.toMap()
        val code = params["code"]?.takeIf { it.isNotBlank() } ?: return null
        return code to params["state"]
    }

    /**
     * 设备码 verification_uri 白名单校验：必须是对应平台官方 https 域名，
     * 防服务端/中间人返回钓鱼地址诱导用户在假页面输入设备码。
     */
    fun isTrustedVerificationUri(platformId: String, uri: String): Boolean {
        val expectedHost = when (platformId) {
            "github" -> "github.com"
            "gitlab" -> GITLAB_HOST
            "gitee" -> GITEE_HOST
            else -> return false
        }
        val parsed = runCatching { java.net.URI(uri.trim()) }.getOrNull() ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) &&
            parsed.host.equals(expectedHost, ignoreCase = true) &&
            parsed.userInfo == null &&
            (parsed.port == -1 || parsed.port == 443)
    }

    /**
     * OAuth 平台与凭据 host 是否匹配：刷新/换 token 只对官方 host 的凭据进行。
     * 恶意备份可把 platformId=gitlab、host=evil 的凭据塞进来，若按平台刷新，
     * 新 access token 会被当作 evil 的凭据回填外发。
     */
    fun isExpectedHost(platformId: String, host: String): Boolean {
        val expected = when (platformId) {
            "github" -> "github.com"
            "gitlab" -> GITLAB_HOST
            "gitee" -> GITEE_HOST
            else -> return false
        }
        return host.trim().lowercase() == expected
    }

    private val HOST_REGEX = Regex(
        "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$"
    )

    /**
     * refresh token 的发送端点；null 表示不允许刷新。
     *
     * 官方 host 走官方端点。自建 GitLab 实例（host 非 gitlab.com）走该 host
     * 自己的 `/oauth/token`，但必须同时满足：凭据的 client_id 是用户在本机
     * OAuth 应用配置里填的自有应用（[locallyConfiguredClientId]，不随备份迁移），
     * 且不是内置默认 client_id。否则恶意备份把官方 refresh token 配上第三方
     * host 时，刷新会把 token 发到第三方；有本机配置作信任锚才能区分
     * 「用户自己的自建实例」与「备份塞入的第三方 host」。
     */
    fun refreshEndpoint(
        platformId: String,
        host: String,
        port: Int?,
        clientId: String,
        locallyConfiguredClientId: String
    ): String? {
        val normalizedHost = host.trim().lowercase()
        if (port != null && port !in 1..65535) return null
        return when (platformId) {
            "github" -> if (normalizedHost == "github.com" && (port == null || port == 443)) {
                "https://github.com/login/oauth/access_token"
            } else {
                null
            }
            "gitee" -> if (normalizedHost == GITEE_HOST && (port == null || port == 443)) {
                "https://$GITEE_HOST/oauth/token"
            } else {
                null
            }
            "gitlab" -> when {
                normalizedHost == GITLAB_HOST && (port == null || port == 443) ->
                    "https://$GITLAB_HOST/oauth/token"
                !HOST_REGEX.matches(normalizedHost) -> null
                clientId.isBlank() || clientId == DEFAULT_GITLAB_CLIENT_ID -> null
                locallyConfiguredClientId.isBlank() ||
                    locallyConfiguredClientId == DEFAULT_GITLAB_CLIENT_ID ||
                    clientId != locallyConfiguredClientId -> null
                else -> {
                    val portPart = if (port == null || port == 443) "" else ":$port"
                    "https://$normalizedHost$portPart/oauth/token"
                }
            }
            else -> null
        }
    }

    /** state 常量时间比较，防时序侧信道（回环回调校验用）。 */
    fun stateMatches(expected: String, actual: String?): Boolean =
        actual != null && MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8)
        )

    /** access token 过期时刻（毫秒）；expires_in 缺失/非正时返回 null（按不过期处理）。 */
    fun expiresAt(nowMs: Long, expiresInSeconds: Long?): Long? =
        expiresInSeconds?.takeIf { it > 0 }?.let { nowMs + it * 1000L }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun dec(value: String): String = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}

/** 用户在本机填写的 OAuth 应用配置（client_id 公开标识；secret 仅 Gitee 需要，加密保存）。 */
data class OAuthAppConfig(
    val platformId: String,
    val clientId: String = "",
    val clientSecret: String = "",
    /** Gitee 代换 Worker 基址；仅与内置默认 client_id 配套时有效。 */
    val proxyUrl: String = ""
) {
    /** 代换是否可用：地址有效且用的是内置默认应用（Worker 里存的是该应用 Secret）。 */
    val proxyUsable: Boolean
        get() = platformId == "gitee" && clientId == GitOAuth.DEFAULT_GITEE_CLIENT_ID &&
            GitOAuth.isValidProxyUrl(proxyUrl)

    /** 是否可发起授权：GitLab 只需 client_id；Gitee 需 Secret 或可用代换。 */
    val isReady: Boolean
        get() = clientId.isNotBlank() &&
            (platformId != "gitee" || clientSecret.isNotBlank() || proxyUsable)
}
