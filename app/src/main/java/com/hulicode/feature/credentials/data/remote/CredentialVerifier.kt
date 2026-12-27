package com.hulicode.feature.credentials.data.remote

import com.google.gson.JsonParser
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.feature.credentials.domain.model.CredentialVerifyError
import com.hulicode.feature.credentials.domain.model.CredentialVerifier
import com.hulicode.feature.credentials.domain.model.CredentialVerifyResult
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitCredentialAuthType
import com.hulicode.feature.git.domain.model.GitPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 凭据连接测试实现：按平台调用对应「当前用户」接口验证令牌有效性，区分令牌错误（401）、
 * 权限不足（403）与网络不通（IOException / 超时）；没有公开用户接口的平台（Coding / 通用）
 * 退化为域名可达性检查，并在结果里如实说明未校验令牌权限。
 */
@Singleton
class CredentialVerifierImpl @Inject constructor() : CredentialVerifier {

    private companion object {
        val CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                .addSensitiveRedirectProtection()
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }
    }

    override suspend fun verify(credential: GitCredential): CredentialVerifyResult = withContext(Dispatchers.IO) {
        if (credential.authType == GitCredentialAuthType.SSH) return@withContext verifySsh(credential)
        val token = credential.token.trim()
        if (token.isBlank()) return@withContext CredentialVerifyResult(false, "令牌不能为空", error = CredentialVerifyError.INVALID_TOKEN)
        val base = baseUrl(credential)
        val platform = credential.platform
        val request = buildRequest(platform, base, credential, token)
        if (request == null) {
            return@withContext verifyReachable(base)
        }
        try {
            CLIENT.newCall(request).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> {
                        val username = parseUsername(body)
                        CredentialVerifyResult(true, message = username ?: "OK", username = username)
                    }
                    resp.code == 401 -> CredentialVerifyResult(false, "401 Unauthorized", error = CredentialVerifyError.INVALID_TOKEN)
                    resp.code == 403 -> CredentialVerifyResult(false, "403 Forbidden", error = CredentialVerifyError.FORBIDDEN)
                    else -> CredentialVerifyResult(false, "HTTP ${resp.code}", error = CredentialVerifyError.UNKNOWN)
                }
            }
        } catch (e: IOException) {
            CredentialVerifyResult(false, e.message ?: "network error", error = CredentialVerifyError.NETWORK)
        } catch (e: Exception) {
            CredentialVerifyResult(false, e.message ?: e.javaClass.simpleName, error = CredentialVerifyError.UNKNOWN)
        }
    }

    private fun baseUrl(credential: GitCredential): String {
        val host = credential.host.trim().lowercase().ifBlank { credential.platform.defaultHost }
        val port = credential.port
        val hostPart = if (port != null && port != 443 && port != 80) "$host:$port" else host
        val scheme = if (port == 80) "http" else "https"
        return "$scheme://$hostPart"
    }

    private fun buildRequest(platform: GitPlatform, base: String, credential: GitCredential, token: String): Request? {
        val builder = Request.Builder().header("Accept", "application/json")
        return when (platform) {
            GitPlatform.GITHUB -> {
                val url = if (credential.host.equals("github.com", ignoreCase = true) || credential.host.isBlank()) {
                    "https://api.github.com/user"
                } else "$base/api/v3/user"
                builder.url(url).header("Authorization", "Bearer $token").build()
            }
            // 令牌走 Authorization 头，不进 URL（URL 会进代理/服务端访问日志）。
            GitPlatform.GITEE -> builder
                .url("$base/api/v5/user")
                .header("Authorization", "Bearer $token")
                .build()
            GitPlatform.GITLAB -> builder
                .url("$base/api/v4/user")
                .header("Authorization", "Bearer $token")
                .build()
            GitPlatform.GITCODE -> builder
                .url("$base/api/v5/user")
                .header("Authorization", "Bearer $token")
                .build()
            GitPlatform.BITBUCKET -> {
                val user = credential.username.ifBlank { "x-token-auth" }
                builder.url("https://api.bitbucket.org/2.0/user")
                    .header("Authorization", Credentials.basic(user, token))
                    .build()
            }
            GitPlatform.GITEA -> builder
                .url("$base/api/v1/user")
                .header("Authorization", "token $token")
                .build()
            GitPlatform.CODING, GitPlatform.GENERIC -> null
        }
    }

    private fun verifyReachable(base: String): CredentialVerifyResult {
        return try {
            CLIENT.newCall(Request.Builder().url(base).build()).execute().use { resp ->
                CredentialVerifyResult(true, message = "网络可达（该平台无公开用户接口，未校验令牌权限）")
            }
        } catch (e: IOException) {
            CredentialVerifyResult(false, e.message ?: "network error", error = CredentialVerifyError.NETWORK)
        } catch (e: Exception) {
            CredentialVerifyResult(false, e.message ?: e.javaClass.simpleName, error = CredentialVerifyError.UNKNOWN)
        }
    }

    private fun verifySsh(credential: GitCredential): CredentialVerifyResult {
        val host = credential.host.trim().ifBlank { return CredentialVerifyResult(false, "主机不能为空", error = CredentialVerifyError.UNKNOWN) }
        val port = credential.port ?: 22
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 8000)
            }
            CredentialVerifyResult(true, message = "SSH 端口 $host:$port 可达")
        } catch (e: IOException) {
            CredentialVerifyResult(false, e.message ?: "network error", error = CredentialVerifyError.NETWORK)
        }
    }

    private fun parseUsername(body: String): String? = runCatching {
        val obj = JsonParser.parseString(body).asJsonObject
        listOf("login", "username", "name", "display_name")
            .firstNotNullOfOrNull { key -> obj.get(key)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } }
    }.getOrNull()
}
