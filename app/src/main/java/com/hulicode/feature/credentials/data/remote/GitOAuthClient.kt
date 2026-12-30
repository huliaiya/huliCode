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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

// GitLab / Gitee 一键授权客户端。
//
// - GitLab：Device Authorization Grant（17.9+ 正式可用），POST `/oauth/authorize_device`
// 申请设备码、轮询 `/oauth/token`，全程只需 client_id、无 client_secret。
// - Gitee：官方只有授权码模式且换 token 必须带 client_secret（无设备码、无 PKCE 公共客户端），
// secret 由用户在本机填写加密保存，或经代换 Worker 换取；回调走本机回环固定端口，
// 手动粘贴完整回调链接只作回环不可用时的兜底。
//
// 网络抖动（连接被重置、超时、上游 5xx）在这里统一退避重试：代换 Worker 的
// workers.dev 域名在部分网络下会被重置，一次失败就判死会让用户反复重走授权。
// 与其它网络组件一致，OkHttpClient 挂 [AppProxy.okHttpAuthenticator] 随全局代理走。
@Singleton
class GitOAuthClient @Inject constructor() : GitOAuthPort {

    private companion object {
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

        // 回环连接总上限：只防刷连接耗资源，达到上限也不终止等待（见 acceptLoop）。
        const val MAX_CALLBACK_CONNECTIONS = 512
        const val CALLBACK_READ_TIMEOUT_MS = 5_000L
        const val MAX_REQUEST_LINE_CHARS = 8_192
        const val MAX_HEADER_CHARS = 16_384

        // 端口被占时先重试这么久：上一轮授权刚取消/完成时 socket 可能还没释放完。
        const val BIND_RETRY_WINDOW_MS = 3_000L

        // 代换返回这些业务错误时不回退直连（回退也必然失败）。
        // authorization_code_request_invalid_grant 是 Gitee 透传的
        // invalid_grant 变体（旧版 Worker 原样透传上游错误码）。
        val PROXY_TERMINAL_ERRORS = setOf(
            "invalid_grant", "invalid_code", "invalid_refresh_token",
            "authorization_code_request_invalid_grant"
        )

        // 可退避重试的错误码（网络类 IOException 另行判断）；业务错误与限流不在内。
        val RETRYABLE_ERRORS = setOf(
            "upstream_unavailable", "upstream_timeout", "upstream_error",
            "proxy_unavailable", "rate_limit_unavailable", "network_unavailable"
        )

        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                .addSensitiveRedirectProtection()
                .followRedirects(false).followSslRedirects(false)
                // 默认 10 秒在弱网/代理下偏紧：连接被重置多发生在握手阶段，
                // 放宽到 15/25 秒再配合退避重试，成功率明显好于快速失败。
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS)
                .build()
        }

        // 代换/换 token 单次尝试的短超时：弱网下连接挂死时尽快失败，
        // 好轮换到另一入口重试，而不是一次卡满 45 秒让用户以为死了。
        val FAST_CLIENT: OkHttpClient by lazy {
            SHARED_CLIENT.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .build()
        }

        // 直连客户端（绕开全局代理）：全局代理节点连不上代换域名/Gitee 时，
        // 同一路由重试多少次都救不回来（代理 selector 只给一条路由，
        // OkHttp 不会自动回退直连），授权整单判网络失败。重试时与代理
        // 路由交替，任一路由通即可；但直连会向官方/代换域名暴露真实 IP，
        // 故受设置开关控制（AppProxy.gitOAuthDirectFallbackAllowed，
        // 默认开并在设置页明示风险，关时只走代理）。系统级 VPN 不受此影响。
        val DIRECT_SELECTOR: ProxySelector = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
        }

        val DIRECT_FAST_CLIENT: OkHttpClient by lazy {
            FAST_CLIENT.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .proxySelector(DIRECT_SELECTOR)
                .proxyAuthenticator(Authenticator.NONE)
                .build()
        }

        val DIRECT_SHARED_CLIENT: OkHttpClient by lazy {
            SHARED_CLIENT.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .proxySelector(DIRECT_SELECTOR)
                .proxyAuthenticator(Authenticator.NONE)
                .build()
        }
    }

    // ---------- GitLab 设备码 ----------

    override suspend fun requestGitLabDeviceCode(clientId: String): GitLabDeviceCode =
        withContext(Dispatchers.IO) {
            withNetworkRetry { client ->
                val form = FormBody.Builder()
                    .add("client_id", clientId)
                    .add("scope", GitOAuth.GITLAB_SCOPE)
                    .build()
                val obj = postForm("https://gitlab.com/oauth/authorize_device", form, client)
                obj.errorCode()?.let { throw IllegalStateException(it) }
                val verificationUri = obj.string("verification_uri_complete")
                    .ifBlank { obj.string("verification_uri") }
                check(GitOAuth.isTrustedVerificationUri("gitlab", verificationUri)) {
                    "untrusted_verification_uri"
                }
                GitLabDeviceCode(
                    deviceCode = obj.string("device_code"),
                    userCode = obj.string("user_code"),
                    verificationUri = verificationUri,
                    expiresInSeconds = obj.longOrNull("expires_in")?.toInt() ?: 300,
                    intervalSeconds = obj.longOrNull("interval")?.toInt() ?: 5
                )
            }
        }

    override suspend fun pollGitLabToken(
        clientId: String, deviceCode: String
    ): OAuthPollResult = withContext(Dispatchers.IO) {
        // 轮询本身由上层按间隔重试，这里不再叠加重试，避免打乱 slow_down 节奏。
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("device_code", deviceCode)
            .add("grant_type", DEVICE_GRANT_TYPE)
            .build()
        val obj = try {
            postForm("https://gitlab.com/oauth/token", form)
        } catch (e: IOException) {
            // 代理路由不通时直连再试一次（开关关时只走代理，原样抛错）：
            // 轮询间隔由上层控制，这里多一次尝试不打乱 slow_down 节奏。
            if (!AppProxy.gitOAuthDirectFallbackAllowed()) throw e
            postForm("https://gitlab.com/oauth/token", form, DIRECT_FAST_CLIENT)
        }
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
        clientId: String,
        clientSecret: String,
        code: String,
        proxyUrl: String,
        localSecret: String,
        state: String
    ): OAuthTokens = withContext(Dispatchers.IO) {
        // 代换优先：Worker 存内置应用 Secret，本机无需填 Secret。
        // 代换先退避重试（连接重置多为瞬时），仍不可用且本机有 Secret 时回退直连；
        // invalid_grant 等业务错误不回退（授权码已消费/无效，直连同样失败）。
        val proxy = GitOAuth.proxyEndpoint(proxyUrl, "/gitee/token")
            ?.takeIf { clientId == GitOAuth.DEFAULT_GITEE_CLIENT_ID }
        if (proxy != null) {
            // 无本机秘密不走代换：回环 code 可能已被抢占端口的本机应用窃取，
            // 无秘密的代换请求与窃取者无区别。秘密由上层每次授权随机生成。
            check(localSecret.isNotBlank() && state.isNotBlank()) { "local_secret_required" }
            try {
                return@withContext withProxyRetry(proxyUrl) { base, client ->
                    val obj = postProxyWithIntent(base, "/gitee/token", localSecret, state, client) {
                        addProperty("code", code)
                        addProperty("redirect_uri", GitOAuth.GITEE_REDIRECT_URI)
                    }
                    obj.tokensOrNull()
                        ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (clientSecret.isBlank() || e.message in PROXY_TERMINAL_ERRORS) throw e
                // 本机有 Secret：代换不可用时直连兜底，不让 Worker 故障挡住授权。
            }
        }
        withNetworkRetry(attempts = if (proxy != null) 2 else 3) { client ->
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("client_id", clientId)
                .add("client_secret", clientSecret)
                .add("redirect_uri", GitOAuth.GITEE_REDIRECT_URI)
                .build()
            val obj = postForm("https://gitee.com/oauth/token", form, client)
            obj.tokensOrNull() ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
        }
    }

    // ---------- 刷新 ----------

    // 用 refresh token 换新 access token；GitLab 无需 secret，Gitee 需带 secret。
    // [endpoint] 必须由 [GitOAuth.refreshEndpoint] 校验后传入（官方 host 或
    // 本机配置信任的自建 GitLab 实例），本方法不再自行拼官方地址，
    // 避免自建实例的 refresh token 被发到 gitlab.com（或反之）。
    override suspend fun refresh(
        platformId: String,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
        endpoint: String,
        proxyUrl: String
    ): OAuthTokens = withContext(Dispatchers.IO) {
        if (platformId == "gitee" && clientId == GitOAuth.DEFAULT_GITEE_CLIENT_ID) {
            val proxy = GitOAuth.proxyEndpoint(proxyUrl, "/gitee/refresh")
            if (proxy != null) {
                try {
                    val tokens = withProxyRetry(proxyUrl) { base, client ->
                        // 刷新同样登记一次性意图并带本机秘密，Worker 校验后才代换。
                        val obj = postProxyWithIntent(
                            base, "/gitee/refresh", GitOAuth.randomToken(32), "", client
                        ) {
                            addProperty("refresh_token", refreshToken)
                        }
                        obj.tokensOrNull()
                            ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
                    }
                    return@withContext if (tokens.refreshToken.isBlank()) {
                        tokens.copy(refreshToken = refreshToken)
                    } else tokens
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (clientSecret.isBlank() || e.message in PROXY_TERMINAL_ERRORS) throw e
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
        val form = builder.build()
        val tokens = withNetworkRetry(attempts = 3) { client ->
            val obj = postForm(url, form, client)
            obj.tokensOrNull() ?: throw IllegalStateException(obj.errorCode() ?: "unknown_error")
        }
        // 服务端未轮换 refresh token 时保留旧的。
        if (tokens.refreshToken.isBlank()) tokens.copy(refreshToken = refreshToken) else tokens
    }

    // ---------- 用户信息 ----------

    override suspend fun fetchUsername(
        platformId: String, accessToken: String
    ): String = withContext(Dispatchers.IO) {
        // 令牌走 Authorization 头，不进 URL（URL 会进代理/服务端访问日志）。
        val url = when (platformId) {
            "gitee" -> "https://gitee.com/api/v5/user"
            "gitlab" -> "https://gitlab.com/api/v4/user"
            else -> throw IllegalStateException("unsupported_oauth_platform")
        }
        // GET 幂等，可多重试几次：刚换到令牌就因一次连接重置判失败最伤体验。
        withNetworkRetry(
            attempts = 4, proxied = SHARED_CLIENT, direct = DIRECT_SHARED_CLIENT
        ) { client ->
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $accessToken")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("http_${resp.code}")
                val obj = parseJsonObject(resp.readBoundedString())
                    ?: throw IllegalStateException("http_${resp.code}")
                listOf("login", "username", "name")
                    .firstNotNullOfOrNull { obj.string(it).takeIf { v -> v.isNotBlank() } }
                    ?: throw IllegalStateException("username_not_found")
            }
        }
    }

    // ---------- Gitee 回环回调 ----------

    // 在回环固定端口等一次 Gitee 回调，校验 state 后返回授权码。
    //
    // 关键时序：[onListening] 在真正 bind 成功后才回调，上层收到后才打开浏览器。
    // 若先打开浏览器再 bind，已登录 Gitee 时授权页会瞬间重定向回 127.0.0.1，
    // 回调撞上还没监听的端口，浏览器直接报连接被重置/拒绝，授权码就丢了。
    //
    // 同时监听 127.0.0.1 与 ::1：回调地址写死 127.0.0.1 本不需要 IPv6，
    // 但个别浏览器/代理会把回环改写成 localhost 再解析，localhost 在部分
    // 设备上先解析到 ::1，只听 IPv4 时同样会连接被拒绝。::1 绑定失败不致命。
    //
    // 每条连接独立处理：浏览器的预连接、favicon 或杂散连接不能占住 accept
    // 循环拖死真正的回调。端口被占先重试几秒（上一轮 socket 未释放完），
    // 仍被占抛 callback_port_in_use；超时抛 callback_timeout，
    // 上层据此把手动粘贴兜底展开，而不是无声地停在等待态。
    override suspend fun awaitGiteeCallback(
        expectedState: String, timeoutMs: Long, onListening: () -> Unit
    ): String = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val ipv4 = bindWithRetry("127.0.0.1", deadline)
        val ipv6 = runCatching { bindOnce("::1") }.getOrNull()
        val servers = listOfNotNull(ipv4, ipv6)
        try {
            onListening()
            coroutineScope {
                val result = CompletableDeferred<String>()
                val closed = AtomicBoolean(false)
                val sockets = ConcurrentHashMap.newKeySet<Socket>()
                val connections = AtomicInteger(0)
                // 阻塞 accept/read 不响应协程取消：取消时关掉监听与在途连接，
                // 否则固定端口会被占满整个超时，重启授权必失败。
                currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        closed.set(true)
                        servers.forEach { runCatching { it.close() } }
                        sockets.forEach { runCatching { it.close() } }
                    }
                }
                try {
                    servers.forEach { server ->
                        launch(Dispatchers.IO) {
                            acceptLoop(
                                this, server, deadline, expectedState,
                                result, closed, sockets, connections
                            )
                        }
                    }
                    val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                    withTimeoutOrNull(remaining) { result.await() }
                        ?: throw IllegalStateException("callback_timeout")
                } finally {
                    closed.set(true)
                    servers.forEach { runCatching { it.close() } }
                    sockets.forEach { runCatching { it.close() } }
                }
            }
        } finally {
            servers.forEach { runCatching { it.close() } }
        }
    }

    private suspend fun bindWithRetry(host: String, deadlineMs: Long): ServerSocket {
        val startedAt = System.currentTimeMillis()
        var backoffMs = 150L
        while (true) {
            try {
                return bindOnce(host)
            } catch (e: BindException) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed + backoffMs > BIND_RETRY_WINDOW_MS ||
                    System.currentTimeMillis() + backoffMs > deadlineMs
                ) {
                    throw IllegalStateException("callback_port_in_use", e)
                }
                delay(backoffMs)
                currentCoroutineContext().ensureActive()
                backoffMs = (backoffMs * 2).coerceAtMost(1_200L)
            }
        }
    }

    private fun bindOnce(host: String): ServerSocket = ServerSocket().apply {
        reuseAddress = true
        bind(
            InetSocketAddress(InetAddress.getByName(host), GitOAuth.GITEE_CALLBACK_PORT),
            32
        )
    }

    private fun acceptLoop(
        scope: CoroutineScope,
        server: ServerSocket,
        deadlineMs: Long,
        expectedState: String,
        result: CompletableDeferred<String>,
        closed: AtomicBoolean,
        sockets: MutableSet<Socket>,
        connections: AtomicInteger
    ) {
        while (!closed.get() && !result.isCompleted) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) return
            // accept 带短超时轮询，好在拿到结果/取消/超时后及时退出。
            server.soTimeout = remaining.coerceIn(1L, 1_000L).toInt()
            val socket = try {
                server.accept()
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: SocketException) {
                return
            } catch (e: IOException) {
                if (closed.get()) return else continue
            }
            if (connections.incrementAndGet() > MAX_CALLBACK_CONNECTIONS) {
                // 杂散连接刷满上限只拒绝新连接，不终止授权等待。
                runCatching { socket.close() }
                continue
            }
            sockets.add(socket)
            scope.launch(Dispatchers.IO) {
                try {
                    val code = handleCallbackConnection(socket, expectedState)
                    if (code != null) result.complete(code)
                } catch (e: IllegalStateException) {
                    // state 匹配的 error 回调（用户在 Gitee 页拒绝授权）才终止等待。
                    result.completeExceptionally(e)
                } catch (e: Exception) {
                    // 单条连接读失败/被重置只丢弃该连接，继续等真正的回调。
                } finally {
                    sockets.remove(socket)
                    runCatching { socket.close() }
                }
            }
        }
    }

    // 处理一条回环连接：合法回调（GET + 路径精确匹配 + state 常量时间匹配 +
    // 有 code、无重复参数）返回 code；授权被拒（error 且 state 匹配）抛错终止；
    // 预连接（空请求）静默关闭；其余回 400 并返回 null 继续等待。
    //
    // 必须把请求头读完再回响应：只读请求行就关 socket 时，接收缓冲里还有
    // 未读的请求头，内核会发 RST，浏览器表现为「连接被重置」且可能丢弃响应页。
    private fun handleCallbackConnection(socket: Socket, expectedState: String): String? {
        val connDeadline = System.currentTimeMillis() + CALLBACK_READ_TIMEOUT_MS
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val requestLine = runCatching {
            readCappedLine(socket, reader, MAX_REQUEST_LINE_CHARS, connDeadline)
        }.getOrNull().orEmpty()
        if (requestLine.isBlank()) return null
        drainHeaders(socket, reader, connDeadline)

        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0).orEmpty()
        val target = parts.getOrNull(1).orEmpty()
        val path = target.substringBefore('?')
        if (path == "/favicon.ico") {
            writeResponse(socket, 204, "No Content", "")
            return null
        }
        val query = target.substringAfter('?', "")
        val pairs = query.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else runCatching {
                URLDecoder.decode(part.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(part.substring(idx + 1), "UTF-8")
            }.getOrNull()
        }
        // 重复参数是参数污染，整条拒绝，不取首/尾任一。
        val params = if (pairs.size == pairs.distinctBy { it.first }.size) {
            pairs.toMap()
        } else {
            emptyMap()
        }
        val stateOk = GitOAuth.stateMatches(expectedState, params["state"])
        val code = params["code"]?.takeIf { it.isNotBlank() }
        val error = params["error"]?.takeIf { it.isNotBlank() }
        val ok = method == "GET" && path == GitOAuth.GITEE_CALLBACK_PATH &&
            stateOk && code != null && error == null
        writeResponse(
            socket,
            if (ok) 200 else 400,
            if (ok) "OK" else "Bad Request",
            callbackPage(ok)
        )
        if (ok) return code
        if (method == "GET" && path == GitOAuth.GITEE_CALLBACK_PATH && stateOk && error != null) {
            throw IllegalStateException(error)
        }
        return null
    }

    private fun callbackPage(ok: Boolean): String {
        val title = if (ok) "授权完成 · Authorization complete" else "授权未完成 · Authorization incomplete"
        val body = if (ok) {
            "正在返回 HuliCode 保存凭据。若页面没有自动关闭，请切回 HuliCode。" +
                "<br>Returning to HuliCode to save your credential. " +
                "If this page stays open, switch back to HuliCode."
        } else {
            "请切回 HuliCode 重新发起授权。" +
                "<br>Please switch back to HuliCode and start authorization again."
        }
        // Custom Tab 里 window.close 可能生效；普通浏览器忽略即可，不影响流程。
        val script = if (ok) {
            "<script>setTimeout(function(){window.close();},800);</script>"
        } else {
            ""
        }
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<title>HuliCode</title></head>" +
            "<body style=\"font-family:sans-serif;padding:32px 24px;line-height:1.7\">" +
            "<h3>$title</h3><p>$body</p>$script</body></html>"
    }

    private fun writeResponse(socket: Socket, status: Int, reason: String, page: String) {
        val bytes = page.toByteArray(Charsets.UTF_8)
        runCatching {
            socket.getOutputStream().apply {
                write(
                    ("HTTP/1.1 $status $reason\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Cache-Control: no-store\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.UTF_8)
                )
                write(bytes)
                flush()
            }
            // 先半关写方向再短暂排空读方向，避免关 socket 时未读数据触发 RST
            // 把刚写出的响应页冲掉（浏览器报连接被重置）。
            runCatching { socket.shutdownOutput() }
            socket.soTimeout = 250
            val input = socket.getInputStream()
            val buf = ByteArray(1024)
            var drained = 0
            while (drained < 4096) {
                val n = runCatching { input.read(buf) }.getOrDefault(-1)
                if (n < 0) break
                drained += n
            }
        }
    }

    // 读完请求头（空行结束），总量与总时长双上限，防慢速连接占住处理协程。
    private fun drainHeaders(socket: Socket, reader: BufferedReader, deadlineMs: Long) {
        var total = 0
        while (total < MAX_HEADER_CHARS) {
            val line = runCatching {
                readCappedLine(socket, reader, MAX_HEADER_CHARS - total, deadlineMs)
            }.getOrNull() ?: return
            if (line.isEmpty()) return
            total += line.length + 2
        }
    }

    // 限长读一行，且整条连接有总时限：每次读前按剩余时间重设 soTimeout，
    // 逐字慢滴（每字都赶在单次读超时前）也不能把连接拖过 [deadlineMs]。
    private fun readCappedLine(
        socket: Socket, reader: BufferedReader, maxChars: Int, deadlineMs: Long
    ): String {
        val sb = StringBuilder()
        while (sb.length < maxChars) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) break
            socket.soTimeout = remaining.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val c = reader.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    // ---------- 网络重试 ----------

    // 瞬时网络失败退避重试：连接重置/超时/DNS 抖动（IOException）与上游 5xx
    // 类错误码重试，业务错误（invalid_grant 等）与限流立即抛出。
    // 授权码是一次性的：若请求其实已被服务端处理只是响应丢了，重试会拿到
    // invalid_grant，由上层映射成「重新发起授权」的友好文案，不会误报成功。
    // 最终仍是 IOException 时归一化为 network_unavailable，界面不再直出
    // 「Connection reset」这类英文原始报错。
    private suspend fun <T> withNetworkRetry(
        attempts: Int = 3,
        proxied: OkHttpClient = FAST_CLIENT,
        direct: OkHttpClient = DIRECT_FAST_CLIENT,
        block: (OkHttpClient) -> T
    ): T {
        var last: Exception? = null
        repeat(attempts) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                // 代理与直连交替：全局代理不通时第二次尝试就换直连，
                // 不在同一条死路由上把重试次数耗光。直连重试开关关时
                // 全部走代理，绝不静默绕代理暴露真实 IP。
                val useDirect = attempt % 2 == 1 &&
                    AppProxy.gitOAuthDirectFallbackAllowed()
                return block(if (useDirect) direct else proxied)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (!isRetryable(e) || attempt == attempts - 1) throw normalize(e)
                val backoffMs = (500L shl attempt).coerceAtMost(4_000L) +
                    Random.nextLong(0L, 250L)
                delay(backoffMs)
            }
        }
        throw normalize(last ?: IllegalStateException("unknown_error"))
    }

    /**
     * 代换双入口轮换重试：自有域名与 workers.dev 交替尝试（意图登记与
     * 代换必须同入口，故整步按入口重试），共 6 次、退避封顶 3 秒。
     * workers.dev 在部分移动网络会被重置、单入口重试救不回来；
     * 业务错误（invalid_grant 等）立即抛出不轮换。
     */
    private suspend fun <T> withProxyRetry(
        proxyUrl: String,
        block: (String, OkHttpClient) -> T
    ): T {
        val bases = GitOAuth.proxyBaseUrls(proxyUrl)
        check(bases.isNotEmpty()) { "proxy_not_configured" }
        var last: Exception? = null
        repeat(6) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                // 每轮先两入口走代理、下一轮两入口直连、再下一轮回代理：
                // 入口与路由两个维度都轮换，单入口被重置或代理不通
                // 都不会把 6 次重试耗在同一条死路上。意图登记与代换
                // 同入口同路由（整步一起重试）。
                val client = if ((attempt / bases.size) % 2 == 0 ||
                    !AppProxy.gitOAuthDirectFallbackAllowed()
                ) {
                    FAST_CLIENT
                } else {
                    DIRECT_FAST_CLIENT
                }
                return block(bases[attempt % bases.size], client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (!isRetryable(e) || attempt == 5) throw normalize(e)
                delay(
                    (400L shl (attempt / bases.size)).coerceAtMost(3_000L) +
                        Random.nextLong(0L, 250L)
                )
            }
        }
        throw normalize(last ?: IllegalStateException("unknown_error"))
    }

    private fun isRetryable(e: Exception): Boolean {
        if (e is IOException) return true
        val code = e.message.orEmpty()
        // legacy_proxy_outdated：当前入口是无意图旧版，轮换另一入口
        // 重试（双入口版本不一致时旧入口不能拖死整单、更不能绕意图）。
        return code in RETRYABLE_ERRORS ||
            code == "legacy_proxy_outdated" ||
            code.startsWith("http_5") || code.startsWith("proxy_http_5")
    }

    private fun normalize(e: Exception): Exception =
        if (e is IOException) IllegalStateException("network_unavailable", e) else e

    // ---------- 内部 ----------

    /**
     * 代换两步：先向 Worker 登记一次性意图（只发本机秘密与 state 的摘要，
     * Worker 存摘要+过期时刻），再带 intent_id + 本机秘密原文 + state 请求
     * 代换；Worker 校验摘要一致且意图未用/未过期后消费意图才换令牌。
     * 窃取回环 code 的本机应用没有本机秘密，无法通过校验。
     */
    private fun postProxyWithIntent(
        proxyUrl: String,
        path: String,
        localSecret: String,
        state: String,
        client: OkHttpClient = FAST_CLIENT,
        fill: JsonObject.() -> Unit
    ): JsonObject {
        val intentEndpoint = GitOAuth.proxyEndpoint(proxyUrl, "/gitee/intent")
            ?: throw IllegalStateException("proxy_not_configured")
        val endpoint = GitOAuth.proxyEndpoint(proxyUrl, path)
            ?: throw IllegalStateException("proxy_not_configured")
        val intent = try {
            postJson(intentEndpoint, client, JsonObject().apply {
                addProperty("secret_hash", GitOAuth.localSecretHash(localSecret))
                if (state.isNotBlank()) addProperty("state_hash", GitOAuth.localSecretHash(state))
            })
        } catch (e: IllegalStateException) {
            // 旧版 Worker 无意图接口且 404 正文非 JSON 时 postJson 抛
            // http_404；与 JSON not_found 一样走旧版兼容回退（见下）。
            if (!GitOAuth.isLegacyProxyIntentMissing(e.message)) throw e
            if (!GitOAuth.isLegacyProxyFallbackAllowed()) {
                throw IllegalStateException("legacy_proxy_outdated")
            }
            return postJson(endpoint, client, JsonObject().apply { fill() })
        }
        if (GitOAuth.isLegacyProxyIntentMissing(intent.errorCode())) {
            // 当前入口仍是旧版 Worker（无 /gitee/intent）：回退已关闭，
            // 拒绝无意图代换，由 withProxyRetry 轮换另一入口重试。
            if (!GitOAuth.isLegacyProxyFallbackAllowed()) {
                throw IllegalStateException("legacy_proxy_outdated")
            }
            return postJson(endpoint, client, JsonObject().apply { fill() })
        }
        val intentId = intent.string("intent_id").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException(intent.errorCode() ?: "intent_failed")
        return postJson(endpoint, client, JsonObject().apply {
            fill()
            addProperty("intent_id", intentId)
            addProperty("local_secret", localSecret)
            if (state.isNotBlank()) addProperty("state", state)
        })
    }

    private fun postForm(
        url: String, form: FormBody, client: OkHttpClient = FAST_CLIENT
    ): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(form)
            .build()
        client.newCall(req).execute().use { resp ->
            return parseJsonObject(resp.readBoundedString())
                ?: throw IllegalStateException("http_${resp.code}")
        }
    }

    private fun postJson(
        url: String, client: OkHttpClient, json: JsonObject
    ): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            val obj = parseJsonObject(resp.readBoundedString())
            if (resp.code >= 500) {
                // 优先透出 Worker 的具体错误码（upstream_unavailable 等，可重试判定用）。
                throw IllegalStateException(obj?.errorCode() ?: "proxy_http_${resp.code}")
            }
            return obj ?: throw IllegalStateException("http_${resp.code}")
        }
    }

    private fun parseJsonObject(body: String): JsonObject? =
        runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()

    private fun JsonObject.string(key: String): String =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }
            ?.let { runCatching { it.asString }.getOrNull() }.orEmpty()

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
