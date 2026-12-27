package com.hulicode.feature.credentials.domain.model

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * GitLab / Gitee 一键授权的纯逻辑：平台 OAuth 配置默认值、授权 URL 拼接、回调解析与 PKCE 工具。
 *
 * GitLab / Gitee 内置自有 OAuth 应用 hulicode 的 client_id 作为默认值（公开标识，用户仍可在设置改成自己的）。
 * 绝不把 client_secret 写进代码：GitLab 走设备码流
 * （无 secret）；Gitee 官方只支持授权码且换 token 必须带 client_secret，secret 只由用户在本机填写并加密保存。
 */
object GitOAuth {

    /** 内置默认 client_id（留空 = 未配置，界面引导用户注册自己的应用后填入；已填的为自有应用，用户可改）。 */
    const val DEFAULT_GITLAB_CLIENT_ID = "42703f956f715756eb13731b39f04a409c4f72cb5512ec042f928e68b1709111"
    const val DEFAULT_GITEE_CLIENT_ID = "2cc0f688fa57ef3538c0f5633feaf7b0654f2af0f3d3c68f0df74891004ee20f"

    const val GITLAB_HOST = "gitlab.com"
    const val GITEE_HOST = "gitee.com"

    /** GitLab 设备码申请的 scope：api 含仓库读写，read_user 读账号信息。应用注册时需勾选这些 scope。 */
    const val GITLAB_SCOPE = "api read_user read_repository write_repository"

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
    val clientSecret: String = ""
) {
    /** 是否已配置到可发起授权：GitLab 只需 client_id，Gitee 还需 client_secret。 */
    val isReady: Boolean
        get() = clientId.isNotBlank() && (platformId != "gitee" || clientSecret.isNotBlank())
}
