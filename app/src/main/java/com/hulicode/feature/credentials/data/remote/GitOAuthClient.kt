package com.hulicode.feature.credentials.data.remote

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.feature.credentials.domain.GitLabDeviceCode
import com.hulicode.feature.credentials.domain.GitOAuthPort
import com.hulicode.feature.credentials.domain.OAuthPollResult
import com.hulicode.feature.credentials.domain.OAuthTokens
import com.hulicode.feature.credentials.domain.model.GitOAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * GitLab / Gitee 一键授权客户端。
 *
 * - GitLab：Device Authorization Grant（17.9+ 正式可用），POST `/oauth/authorize_device`
 *   申请设备码、轮询 `/oauth/token`，全程只需 client_id、无 client_secret。
 * - Gitee：官方只有授权码模式且换 token 必须带 client_secret（无设备码、无 PKCE 公共客户端），
 *   secret 由用户在本机填写加密保存；回调走本机回环固定端口，另支持手动粘贴授权码兜底。
 *
 * 与其它网络组件一致，OkHttpClient 挂 [AppProxy.okHttpAuthenticator] 随全局代理走。
 */
@Singleton
class GitOAuthClient @Inject constructor() : GitOAuthPort {

    private companion object {
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        const val MAX_CALLBACK_ATTEMPTS = 32
        const val CALLBACK_READ_TIMEOUT_MS = 5_000
        const val MAX_REQUEST_LINE_CHARS = 8_192
        /** 代换返回这些业务错误时不回退直连（回退也必然失败）。 */
        val PROXY_TERMINAL_ERRORS = setOf("invalid_grant", "invalid_code", "invalid_refresh_token")
        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder().proxyAuthenticator(AppProxy.okHttpAuthenticator).addSensitiveRedirectProtection()
                .followRedirects(false).followSslRedirects(false).build()
        }
    }

    // ---------- GitLab 设备码 ----------

    override suspend fun requestGitLabDeviceCode(clientId: String): GitLabDeviceCode = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("scope", GitOAuth.GITLAB_SCOPE)
            .build()
        val obj = postForm("https://gitlab.com/oauth/authorize_device", form)
        obj.errorCode()?.let { throw IllegalStateException(it) }
        val verificationUri = obj.string("verification_uri_complete").ifBlank { obj.string("verification_uri") }
        check(GitOAuth.isTrustedVerificationUri("gitlab", verificationUri)) { "untrusted_verification_uri" }
        GitLabDeviceCode(
            deviceCode = obj.string("device_code"),
            userCode = obj.string("user_code"),
            verificationUri = verificationUri,
            expiresInSeconds = obj.longOrNull("expires_in")?.toInt() ?: 300,
            intervalSeconds = obj.longOrNull("interval")?.toInt() ?: 5
        )
    }

    override suspend fun pollGitLabToken(clientId: String, deviceCode: String): OAuthPollResult = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("device_code", deviceCode)
            .add("grant_type", DEVICE_GRANT_TYPE)
            .build()
        val obj = postForm("https://gitlab.com/oauth/token", form)
        obj.tokensOrNull()?.let { return@withContext OAuthPollResult.Success(it) }
        when (obj.errorCode()) {
            "authorization_pending" -> OAuthPollResult.Pending
            "slow_down" -> OAuthPollResult.SlowDown
            "expired_token", "token_expired" -> OAuthPollResult.Expired
            "access_denied" -> OAuthPollResult.Denied
            else -> OAuthPollResult.Error(obj.errorCode() ?: "unknown_error")
        }
    }

    // ---------- Gitee 授权码 ----------

    override suspend fun exchangeGiteeCode(
        clientId: String, clientSecret: String, code: String, proxyUrl: String
    ): OAuthTokens =
        withContext(Dispatchers.IO) {
            // 代换优先：Worker 存内置应用 Secret，本机无需填 Secret。
            // 代换不可用（网络/5xx/未配置）且本机有 Secret 时回退直连；
            // invalid_grant 等业务错误不回退（授权码已消费/无效，直连同样失败）。
            val proxy = GitOAuth.proxyEndpoint(proxyUrl, "/gitee/token")
                ?.takeIf { clientId == GitOAuth.DEFAULT_GITEE_CLIENT_ID }
            if (proxy != null) {
                val viaProxy = runCatching {
                    val obj = postJson(proxy, JsonObject().apply {
                        addProperty("code", code)
                        addProperty("redirect_uri", GitOAuth.GITEE_REDIRECT_URI)
                    })
                    obj.tokensOrNull() ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
                }
                viaProxy.getOrNull()?.let { return@withContext it }
                val err = viaProxy.exceptionOrNull()?.message.orEmpty()
                if (clientSecret.isBlank() || err in PROXY_TERMINAL_ERRORS) {
                    throw IllegalStateException(err.ifBlank { "proxy_unavailable" })
                }
            }
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("client_id", clientId)
                .add("client_secret", clientSecret)
                .add("redirect_uri", GitOAuth.GITEE_REDIRECT_URI)
                .build()
            val obj = postForm("https://gitee.com/oauth/token", form)
            obj.tokensOrNull() ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
        }

    // ---------- 刷新 ----------

    /**
     * 用 refresh token 换新 access token；GitLab 无需 secret，Gitee 需带 secret。
     * [endpoint] 必须由 [GitOAuth.refreshEndpoint] 校验后传入（官方 host 或
     * 本机配置信任的自建 GitLab 实例），本方法不再自行拼官方地址，
     * 避免自建实例的 refresh token 被发到 gitlab.com（或反之）。
     */
    override suspend fun refresh(
        platformId: String,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
        endpoint: String,
        proxyUrl: String
    ): OAuthTokens =
        withContext(Dispatchers.IO) {
            if (platformId == "gitee" && clientId == GitOAuth.DEFAULT_GITEE_CLIENT_ID) {
                val proxy = GitOAuth.proxyEndpoint(proxyUrl, "/gitee/refresh")
                if (proxy != null) {
                    val viaProxy = runCatching {
                        val obj = postJson(proxy, JsonObject().apply {
                            addProperty("refresh_token", refreshToken)
                        })
                        obj.tokensOrNull()
                            ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
                    }
                    viaProxy.getOrNull()?.let { tokens ->
                        return@withContext if (tokens.refreshToken.isBlank()) {
                            tokens.copy(refreshToken = refreshToken)
                        } else tokens
                    }
                    val err = viaProxy.exceptionOrNull()?.message.orEmpty()
                    if (clientSecret.isBlank() || err in PROXY_TERMINAL_ERRORS) {
                        throw IllegalStateException(err.ifBlank { "proxy_unavailable" })
                    }
                }
            }
            val builder = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .add("client_id", clientId)
            val url = when (platformId) {
                "gitee" -> {
                    builder.add("client_secret", clientSecret)
                    endpoint
                }
                "gitlab" -> endpoint
                else -> throw IllegalStateException("unsupported_oauth_platform")
            }
            require(url.startsWith("https://")) { "oauth_refresh_endpoint_not_https" }
            val obj = postForm(url, builder.build())
            val tokens = obj.tokensOrNull() ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
            // 服务端未轮换 refresh token 时保留旧的。
            if (tokens.refreshToken.isBlank()) tokens.copy(refreshToken = refreshToken) else tokens
        }

    // ---------- 用户信息 ----------

    override suspend fun fetchUsername(platformId: String, accessToken: String): String = withContext(Dispatchers.IO) {
        val req = when (platformId) {
            // 令牌走 Authorization 头，不进 URL（URL 会进代理/服务端访问日志）。
            "gitee" -> Request.Builder()
                .url("https://gitee.com/api/v5/user")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $accessToken")
                .build()
            "gitlab" -> Request.Builder()
                .url("https://gitlab.com/api/v4/user")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $accessToken")
                .build()
            else -> throw IllegalStateException("unsupported_oauth_platform")
        }
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val obj = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
            listOf("login", "username", "name")
                .firstNotNullOfOrNull { obj.string(it).takeIf { v -> v.isNotBlank() } }
                ?: throw IllegalStateException("username_not_found")
        }
    }

    // ---------- Gitee 回环回调 ----------

    /**
     * 在 127.0.0.1 固定端口等一次 Gitee 回调，校验 state 后返回授权码。
     * 端口被占/超时/拒绝授权时抛错，界面另有手动粘贴授权码兜底。
     */
    override suspend fun awaitGiteeCallback(expectedState: String, timeoutMs: Long): String =
        withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + timeoutMs
            val server = ServerSocket()
            // 取消时关掉监听与当前连接：阻塞 accept/read 不响应协程取消，
            // 不关 socket 会让固定端口被占满整个超时（5 分钟），重启授权必失败。
            val currentSocket = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
            // invokeOnCancellation/DisposableHandle.dispose 为 internal API，改用公开的
            // invokeOnCompletion：仅取消时关 socket；正常完成时 server 已关，重复关无害。
            currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    runCatching { currentSocket.get()?.close() }
                    runCatching { server.close() }
                }
            }
            try {
                server.use {
                    server.reuseAddress = true
                    server.bind(
                        InetSocketAddress(
                            InetAddress.getByName("127.0.0.1"),
                            GitOAuth.GITEE_CALLBACK_PORT
                        ),
                        8
                    )
                    var attempts = 0
                    // 循环接受连接：无关请求（favicon、端口扫描、伪造 state）只回 400 并继续等，
                    // 单个杂散连接不能打死授权流程（回环 DoS）；总尝试次数与总时长双上限。
                    while (true) {
                        if (!isActive) throw CancellationException("gitee callback cancelled")
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0 || attempts >= MAX_CALLBACK_ATTEMPTS) {
                            throw IllegalStateException("callback_timeout")
                        }
                        server.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        val socket = try {
                            server.accept()
                        } catch (e: java.net.SocketTimeoutException) {
                            throw IllegalStateException("callback_timeout")
                        } catch (e: java.net.SocketException) {
                            if (!isActive) throw CancellationException("gitee callback cancelled")
                            throw e
                        }
                        attempts++
                        currentSocket.set(socket)
                        val code = try {
                            socket.use { handleCallbackConnection(it, expectedState) }
                        } catch (e: Exception) {
                            if (!isActive) throw CancellationException("gitee callback cancelled")
                            throw e
                        } finally {
                            currentSocket.set(null)
                        }
                        if (code != null) return@withContext code
                    }
                    @Suppress("UNREACHABLE_CODE")
                    throw IllegalStateException("callback_timeout")
                }
            } finally {
                runCatching { server.close() }
            }
        }

    /**
     * 处理一条回环连接：合法回调（路径对 + state 常量时间匹配 + 有 code）返回 code；
     * 授权被拒（error 参数且 state 匹配）抛错终止；其余一律返回 null 继续等待。
     */
    private fun handleCallbackConnection(socket: java.net.Socket, expectedState: String): String? {
        // 单连接读超时 + 请求行长度上限，防慢速连接占住回环端口。
        socket.soTimeout = CALLBACK_READ_TIMEOUT_MS
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val requestLine = runCatching { readCappedLine(reader, MAX_REQUEST_LINE_CHARS) }.getOrNull().orEmpty()
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")
        val params = query.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else
                runCatching {
                    URLDecoder.decode(part.substring(0, idx), "UTF-8") to
                        URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                }.getOrNull()
        }.toMap()
        val stateOk = GitOAuth.stateMatches(expectedState, params["state"])
        val code = params["code"]?.takeIf { it.isNotBlank() }
        val ok = path == GitOAuth.GITEE_CALLBACK_PATH && stateOk && code != null
        val page = if (ok) {
            "<html><body><h3>Authorization complete. Return to HuliCode.</h3></body></html>"
        } else {
            "<html><body><h3>Authorization failed. Return to HuliCode and retry.</h3></body></html>"
        }
        val bytes = page.toByteArray(Charsets.UTF_8)
        runCatching {
            socket.getOutputStream().apply {
                write(
                    ("HTTP/1.1 ${if (ok) "200 OK" else "400 Bad Request"}\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.UTF_8)
                )
                write(bytes)
                flush()
            }
        }
        if (ok) return code
        // 只有 state 匹配的 error 才是用户在 Gitee 页拒绝授权，终止等待；伪造 error 不终止。
        if (path == GitOAuth.GITEE_CALLBACK_PATH && stateOk) {
            params["error"]?.let { throw IllegalStateException(it) }
        }
        return null
    }

    private fun readCappedLine(reader: BufferedReader, maxChars: Int): String {
        val sb = StringBuilder()
        while (sb.length < maxChars) {
            val c = reader.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    // ---------- 内部 ----------

    private fun postForm(url: String, form: FormBody): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(form)
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            return runCatching { JsonParser.parseString(body).asJsonObject }
                .getOrElse { throw IllegalStateException("http_${resp.code}") }
        }
    }

    private fun postJson(url: String, json: JsonObject): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code >= 500) throw IllegalStateException("proxy_http_${resp.code}")
            return runCatching { JsonParser.parseString(body).asJsonObject }
                .getOrElse { throw IllegalStateException("http_${resp.code}") }
        }
    }

    private fun JsonObject.string(key: String): String =
        get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asLong }.getOrNull() }

    private fun JsonObject.errorCode(): String? = string("error").takeIf { it.isNotBlank() }

    private fun JsonObject.tokensOrNull(): OAuthTokens? {
        val access = string("access_token").takeIf { it.isNotBlank() } ?: return null
        return OAuthTokens(
            accessToken = access,
            refreshToken = string("refresh_token"),
            expiresInSeconds = longOrNull("expires_in")
        )
    }
}
