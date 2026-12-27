package com.hulicode.feature.agent.domain.mcp.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * OAuth 相关数据模型。字段名对齐 RFC 9728 / RFC 8414 / RFC 6749 的线格式，
 * 用 @SerialName 映射下划线命名，避免解析时逐字段手工取值。
 */

/** RFC 9728 受保护资源元数据（MCP server 在 401 里指向的文档）。 */
@Serializable
data class ProtectedResourceMetadata(
    val resource: String? = null,
    @SerialName("authorization_servers") val authorizationServers: List<String> = emptyList(),
    @SerialName("scopes_supported") val scopesSupported: List<String> = emptyList(),
    @SerialName("bearer_methods_supported") val bearerMethodsSupported: List<String> = emptyList()
)

/** RFC 8414 / OIDC Discovery 授权服务器元数据（只取实现需要的子集）。 */
@Serializable
data class AuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint") val authorizationEndpoint: String? = null,
    @SerialName("token_endpoint") val tokenEndpoint: String? = null,
    @SerialName("registration_endpoint") val registrationEndpoint: String? = null,
    @SerialName("scopes_supported") val scopesSupported: List<String> = emptyList(),
    @SerialName("code_challenge_methods_supported") val codeChallengeMethodsSupported: List<String> = emptyList(),
    @SerialName("token_endpoint_auth_methods_supported") val tokenEndpointAuthMethodsSupported: List<String> = emptyList(),
    @SerialName("authorization_response_iss_parameter_supported") val authorizationResponseIssParameterSupported: Boolean = false
)

/** 一次 401/403 响应里 `WWW-Authenticate: Bearer` 挑战携带的信息。 */
data class BearerChallenge(
    val resourceMetadataUrl: String? = null,
    val scope: String? = null,
    val error: String? = null,
    val errorDescription: String? = null
)

/** 已获得的 OAuth 客户端身份，绑定到具体授权服务器（issuer）。 */
data class OAuthClientRegistration(
    val issuer: String,
    val clientId: String,
    val clientSecret: String? = null,
    val redirectUri: String,
    /** 是否经动态客户端注册获得；只有动态注册的客户端可被同 issuer 的其他 server 复用。 */
    val dynamic: Boolean = false
)

/**
 * 一个 MCP server 的授权绑定：令牌只对这组 (issuer, resource URL, client_id) 有效。
 * [tokenEndpoint] 是授权时钉住的令牌端点，刷新时元数据若把端点换到其他 origin
 * 一律拒绝发送 refresh_token（防元数据被改后凭据外发）。
 */
data class McpServerAuthBinding(
    val issuer: String,
    val resourceUrl: String,
    val clientId: String,
    val tokenEndpoint: String? = null
)

/**
 * 规范化 MCP resource URL 供绑定比对：scheme/host 小写、去掉默认端口与 fragment、
 * 路径去掉尾随斜杠；路径与 query 原样保留（同 host 不同租户路径是不同资源）。
 * 非 http/https 或无 host 返回 null。
 */
internal fun normalizeMcpResourceUrl(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase() ?: return null
    if (uri.userInfo != null) return null
    val port = uri.port.takeIf {
        it > 0 && !(scheme == "https" && it == 443) && !(scheme == "http" && it == 80)
    }
    return buildString {
        append(scheme).append("://")
        if (host.contains(':')) append('[').append(host).append(']') else append(host)
        if (port != null) append(':').append(port)
        append(uri.rawPath.orEmpty().trimEnd('/'))
        uri.rawQuery?.let { append('?').append(it) }
    }
}

/** 两个 URL 是否同 origin（scheme/host/有效端口一致），供令牌端点钉住校验。 */
internal fun sameOrigin(a: String?, b: String?): Boolean {
    fun origin(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        return "$scheme://$host:$port"
    }
    val oa = origin(a) ?: return false
    return oa == origin(b)
}

/** 一次授权换取的令牌。 */
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochSeconds: Long? = null,
    val scope: String? = null
) {
    /** 是否已过期（提前 [skewSeconds] 视为过期，避免边界重试）。 */
    fun isExpired(nowEpochSeconds: Long, skewSeconds: Long = 30): Boolean =
        expiresAtEpochSeconds != null && nowEpochSeconds >= expiresAtEpochSeconds - skewSeconds
}

/** 运行时的一次授权会话（仅内存，不落盘）。 */
data class OAuthAuthorizationSession(
    val issuer: String,
    val state: String,
    val codeVerifier: String,
    val resource: String,
    val scope: String?,
    val redirectUri: String
)
