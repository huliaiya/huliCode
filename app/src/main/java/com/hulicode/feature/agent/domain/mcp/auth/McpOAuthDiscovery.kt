package com.hulicode.feature.agent.domain.mcp.auth

import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import javax.inject.Inject

/**
 * MCP OAuth 的元数据发现：从 401 指向的受保护资源元数据（RFC 9728）里取出授权服务器，
 * 再按 RFC 8414 或 OIDC Discovery 拉取授权服务器元数据。
 *
 * 规范要求客户端同时支持 RFC 8414 与 OIDC 两种发现方式，因此对同一个 issuer 会依次尝试
 * 多个 well-known 位置，取第一个 issuer 校验通过的。
 */
class McpOAuthDiscovery @Inject constructor(
    private val client: OkHttpClient
) {
    companion object {
        private const val TAG = "McpOAuthDiscovery"
        private const val MAX_METADATA_BYTES = 256 * 1024
        private val DEFAULT_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * 候选的 well-known 地址。RFC 8414 把 `.well-known/oauth-authorization-server` 插在
         * host 与 issuer 路径之间；OIDC Discovery 则把 `.well-known/openid-configuration`
         * 插在 host 后（带路径）或直接追加在 issuer 之后。三种都给出，逐一尝试。
         */
        fun wellKnownUrls(issuer: String): List<String> {
            val uri = runCatching { URI(issuer) }.getOrNull()
            val scheme = uri?.scheme
            val host = uri?.host
            if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
                return listOf("${issuer.trimEnd('/')}/.well-known/oauth-authorization-server")
            }
            val authority = buildString {
                append(scheme).append("://").append(host)
                if (uri.port != -1) append(':').append(uri.port)
            }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return listOf(
                "$authority/.well-known/oauth-authorization-server$path",
                "$authority/.well-known/openid-configuration$path",
                "${issuer.trimEnd('/')}/.well-known/openid-configuration"
            ).distinct()
        }

        /**
         * RFC 9728 标准位置：把 `.well-known/oauth-protected-resource` 插在 host 与 resource 路径之间。
         * 用于 server 匿名可用、不在 401 里给 resource_metadata 但仍支持登录的情形。
         */
        fun wellKnownResourceMetadataUrls(resource: String): List<String> {
            val uri = runCatching { URI(resource) }.getOrNull()
            val scheme = uri?.scheme
            val host = uri?.host
            if (scheme.isNullOrBlank() || host.isNullOrBlank()) return emptyList()
            val authority = buildString {
                append(scheme).append("://").append(host)
                if (uri.port != -1) append(':').append(uri.port)
            }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return listOf("$authority/.well-known/oauth-protected-resource$path").distinct()
        }

        /**
         * OAuth 端点安全校验：必须 https（本机回环 http 除外）、有主机名、无 userinfo。
         * 元数据由远程 server 声明，http 端点会把 code/refresh_token/client_secret 明文外发。
         */
        fun isSecureEndpoint(url: String?): Boolean {
            if (url.isNullOrBlank() || url.any { it.isWhitespace() || it.isISOControl() }) return false
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            if (uri.userInfo != null) return false
            return when (uri.scheme?.lowercase()) {
                "https" -> true
                "http" -> host == "localhost" || host == "127.0.0.1" || host == "::1"
                else -> false
            }
        }

        /** issuer 比对：scheme 与 host 大小写不敏感（RFC 3986 §6.2.1），其余部分保持原样。 */
        fun issuerMatches(expected: String, actual: String): Boolean {
            if (expected == actual) return true
            return normalizeIssuer(expected) == normalizeIssuer(actual)
        }

        private fun normalizeIssuer(value: String): String = runCatching {
            val u = URI(value)
            val scheme = u.scheme?.lowercase() ?: return@runCatching value
            val host = u.host?.lowercase() ?: return@runCatching value
            buildString {
                append(scheme).append("://").append(host)
                if (u.port != -1) append(':').append(u.port)
                append(u.rawPath.orEmpty())
                u.rawQuery?.let { append('?').append(it) }
            }
        }.getOrDefault(value)
    }

    suspend fun fetchProtectedResourceMetadata(url: String): ProtectedResourceMetadata =
        withContext(Dispatchers.IO) {
            val body = get(url)
            runCatching { DEFAULT_JSON.decodeFromString(ProtectedResourceMetadata.serializer(), body) }.getOrElse {
                throw McpOAuthException("解析受保护资源元数据失败（$url）：${it.message}", it)
            }
        }

    /**
     * 从 resource 本身按 RFC 9728 标准位置取受保护资源元数据。server 匿名可用、不在 401 里
     * 给 resource_metadata 但仍支持登录时（例如 Context7）走这条。
     */
    suspend fun fetchProtectedResourceMetadataForResource(resource: String): ProtectedResourceMetadata =
        withContext(Dispatchers.IO) {
            var lastError: Throwable? = null
            for (candidate in wellKnownResourceMetadataUrls(resource)) {
                try {
                    val body = get(candidate)
                    return@withContext runCatching {
                        DEFAULT_JSON.decodeFromString(ProtectedResourceMetadata.serializer(), body)
                    }.getOrElse {
                        throw McpOAuthException("解析受保护资源元数据失败（$candidate）：${it.message}", it)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "受保护资源元数据候选失败: $candidate", e)
                    lastError = e
                }
            }
            throw McpOAuthException(
                "无法获取受保护资源元数据（$resource）：${lastError?.message ?: "无可用端点"}",
                lastError
            )
        }

    suspend fun fetchAuthorizationServerMetadata(issuer: String): AuthorizationServerMetadata =
        withContext(Dispatchers.IO) {
            var lastError: Throwable? = null
            for (candidate in wellKnownUrls(issuer)) {
                try {
                    val body = get(candidate)
                    val metadata = DEFAULT_JSON.decodeFromString(AuthorizationServerMetadata.serializer(), body)
                    if (!issuerMatches(issuer, metadata.issuer)) {
                        FileLogger.w(TAG, "issuer 不匹配，跳过 $candidate：期望 $issuer，实际 ${metadata.issuer}")
                        continue
                    }
                    return@withContext metadata
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "授权服务器元数据候选失败: $candidate", e)
                    lastError = e
                }
            }
            throw McpOAuthException(
                "无法获取授权服务器元数据（$issuer）：${lastError?.message ?: "所有 well-known 端点均不可用"}",
                lastError
            )
        }

    private fun get(url: String): String {
        if (!isSecureEndpoint(url)) throw McpOAuthException("拒绝不安全的 OAuth 元数据地址: $url")
        val request = Request.Builder().url(url).get().header("Accept", "application/json").build()
        // 禁止 https->http 降级重定向；元数据响应限量防内存耗尽。
        val noDowngrade = client.newBuilder().followSslRedirects(false).build()
        noDowngrade.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw McpOAuthException("HTTP ${resp.code} 请求 $url 失败")
            val body = resp.body ?: throw McpOAuthException("$url 响应体为空")
            if (body.contentLength() > MAX_METADATA_BYTES) throw McpOAuthException("OAuth 元数据过大")
            val bytes = readCappedBytes(body.byteStream(), MAX_METADATA_BYTES)
            if (bytes.size > MAX_METADATA_BYTES) throw McpOAuthException("OAuth 元数据过大")
            return String(bytes, Charsets.UTF_8)
        }
    }
}

/** 限量读取响应体（最多 [maxBytes] 字节，超出部分只多读 1 字节供调用方判定超限）。 */
internal fun readCappedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var remaining = maxBytes + 1
    while (remaining > 0) {
        val n = input.read(buffer, 0, minOf(buffer.size, remaining))
        if (n < 0) break
        out.write(buffer, 0, n)
        remaining -= n
    }
    return out.toByteArray()
}
