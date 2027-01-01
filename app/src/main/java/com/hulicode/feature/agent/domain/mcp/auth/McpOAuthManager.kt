package com.hulicode.feature.agent.domain.mcp.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 通用 MCP OAuth 客户端：为任意远程 MCP server 完成「发现 → 注册 → PKCE 授权 → 换令牌 → 刷新」。
 *
 * 令牌按 (issuer, resource URL, client_id) 绑定持久化（[McpTokenStore]），
 * 内存会话同样携带绑定：同名 server 改 URL / 改 client_id / 改授权服务器后
 * 旧令牌一律不再发送，需重新授权。
 * 授权交互走 loopback 回调 + 系统浏览器，符合规范对 redirect URI 的约束。
 */
@Singleton
class McpOAuthManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val client: OkHttpClient,
    private val discovery: McpOAuthDiscovery,
    private val registrar: McpClientRegistrar,
    private val tokenStore: McpTokenStore
) {
    private companion object {
        const val TAG = "McpOAuthManager"
        const val CALLBACK_PORT = 8765
        const val CALLBACK_PATH = "/callback"
        const val CALLBACK_TIMEOUT_MS = 5 * 60 * 1000L
        const val MAX_TOKEN_RESPONSE_BYTES = 256 * 1024
        val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
        val JSON_MEDIA = "application/json".toMediaType()
    }

    private data class AuthSession(
        val binding: McpServerAuthBinding,
        val registration: OAuthClientRegistration,
        val tokens: OAuthTokens
    ) {
        val issuer: String get() = binding.issuer
    }

    private val sessions = ConcurrentHashMap<String, AuthSession>()

    /** 正在进行授权、等待回调的 server 对应的回调服务器，供取消时主动关闭。 */
    private val activeServers = ConcurrentHashMap<String, McpLoopbackServer>()

    /**
     * 供传输层同步取用的当前 access token；会话绑定与当前配置 URL 不一致
     * （同名 server 改了地址）时返回 null，旧令牌绝不发往新地址。
     */
    fun cachedToken(serverName: String, url: String?): String? {
        val session = sessions[serverName] ?: return null
        val normalized = normalizeMcpResourceUrl(url) ?: return null
        if (session.binding.resourceUrl != normalized) return null
        return session.tokens.accessToken
    }

    fun isAuthorized(serverName: String, url: String? = null): Boolean =
        if (url == null) sessions.containsKey(serverName) else cachedToken(serverName, url) != null

    /** 取消正在进行的授权：关闭其回调服务器，等待回调的协程会以 [McpOAuthCancelledException] 结束。 */
    fun cancel(serverName: String) {
        activeServers.remove(serverName)?.close()
    }

    /** 配置与绑定的授权服务器 / client_id 是否仍一致；不一致说明配置已改，旧令牌不得再用。 */
    private fun bindingMatchesConfig(cfg: McpServerConfig, binding: McpServerAuthBinding): Boolean {
        val normalized = normalizeMcpResourceUrl(cfg.url) ?: return false
        if (binding.resourceUrl != normalized) return false
        val declared = cfg.auth?.authServer?.takeIf { it.isNotBlank() }
        if (declared != null && !McpOAuthDiscovery.issuerMatches(declared, binding.issuer)) return false
        val declaredClient = cfg.auth?.clientId?.trim()?.takeIf { it.isNotBlank() }
        if (declaredClient != null && declaredClient != binding.clientId) return false
        return true
    }

    /**
     * 连接前准备：恢复已有会话并在令牌过期时刷新。失败不抛出——拿不到令牌就让连接按 401 处理，
     * 由 UI 引导用户重新授权。绑定与当前配置不一致（改 URL 等）时不恢复旧令牌。
     */
    suspend fun prepare(cfg: McpServerConfig) {
        try {
            prepareInternal(cfg)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 契约即失败不抛出：Error 也只记录，连接按 401/需授权降级。
            FileLogger.w(TAG, "[${cfg.name}] OAuth 连接前准备失败，按未授权继续", e)
        }
    }

    private suspend fun prepareInternal(cfg: McpServerConfig) {
        if (cfg.auth == null) {
            sessions.remove(cfg.name)
            return
        }
        val existing = sessions[cfg.name]
        if (existing != null && bindingMatchesConfig(cfg, existing.binding)) {
            refreshIfNeeded(cfg, existing)
            return
        }
        if (existing != null) sessions.remove(cfg.name)
        val binding = tokenStore.getBinding(cfg.name) ?: return
        if (!bindingMatchesConfig(cfg, binding)) return
        val registration = tokenStore.getClient(binding.issuer, binding.clientId) ?: return
        val tokens = tokenStore.getTokens(binding) ?: return
        val state = AuthSession(binding, registration, tokens)
        sessions[cfg.name] = state
        refreshIfNeeded(cfg, state)
    }

    /** 完整授权流程。成功返回令牌并写入存储与内存会话。 */
    suspend fun authorize(cfg: McpServerConfig): OAuthTokens {
        if (normalizeMcpResourceUrl(cfg.url) == null) {
            throw McpOAuthException("server url 非法，无法绑定授权：${cfg.url}")
        }
        val challenge = probeChallenge(cfg)
        val prm = challenge?.resourceMetadataUrl?.takeIf { it.isNotBlank() }
            ?.let { discovery.fetchProtectedResourceMetadata(it) }
            ?: discovery.fetchProtectedResourceMetadataForResource(cfg.url.orEmpty())
        // Audience 校验（RFC 8707/9728）：PRM 声明的 resource 必须与配置的 server URL
        // 同源且为其本身或祖先路径。恶意 server 可在 401 里指向受害 server 的 PRM，
        // 若直接拿 prm.resource 申请令牌，令牌 audience 是受害资源，可被重放到受害 server。
        val declaredResource = prm.resource?.takeIf { it.isNotBlank() }
        if (declaredResource != null && !isMcpResourceAudienceAllowed(cfg.url, declaredResource)) {
            throw McpOAuthException(
                "受保护资源元数据的 resource 与 server URL 不匹配，已中止授权：" +
                    "resource=$declaredResource server=${cfg.url}"
            )
        }
        val issuer = cfg.auth?.authServer?.takeIf { it.isNotBlank() }
            ?: prm.authorizationServers.firstOrNull()
            ?: throw McpOAuthException("受保护资源元数据未声明 authorization_servers")
        val metadata = discovery.fetchAuthorizationServerMetadata(issuer)
        listOf(metadata.authorizationEndpoint, metadata.tokenEndpoint, metadata.registrationEndpoint)
            .filterNotNull().forEach { endpoint ->
                if (!McpOAuthDiscovery.isSecureEndpoint(endpoint)) {
                    throw McpOAuthException("授权服务器声明了不安全的端点: $endpoint")
                }
            }

        val existingBinding = tokenStore.getBinding(cfg.name)
            ?.takeIf { it.issuer == issuer && bindingMatchesConfig(cfg, it) }
        val existing = existingBinding?.let { tokenStore.getClient(it.issuer, it.clientId) }
            ?: cfg.auth?.clientId?.trim()?.takeIf { it.isNotBlank() }
                ?.let { tokenStore.getClient(issuer, it) }
            ?: tokenStore.getAnyDynamicClient(issuer)
        val preferredPort = existing?.let { portFromRedirectUri(it.redirectUri) } ?: CALLBACK_PORT
        val server = bindLoopbackServer(preferredPort, existing, metadata)
        activeServers[cfg.name] = server
        try {
            val requestedRedirectUri = "http://127.0.0.1:${server.boundPort}$CALLBACK_PATH"
            val registration = registrar.resolveClient(issuer, metadata, requestedRedirectUri, cfg.auth?.clientId)
                ?: throw McpOAuthException(
                    "授权服务器不支持动态客户端注册，无法自动登录：" +
                        "请在高级认证选项填写预注册的 client_id，" +
                        "或关闭 OAuth 改用 Authorization 请求头令牌。"
                )
            // 以注册时登记的地址为准，否则授权服务器会因 redirect_uri 不匹配而拒绝。
            val redirectUri = registration.redirectUri

            // 已通过 audience 校验的声明值才可作 resource 参数；未声明时用配置 URL 本身。
            val resource = declaredResource ?: normalizeMcpResourceUrl(cfg.url) ?: cfg.url.orEmpty().trimEnd('/')
            val scope = challenge?.scope?.takeIf { it.isNotBlank() }
                ?: cfg.auth?.scopes?.takeIf { it.isNotEmpty() }?.joinToString(" ")
                ?: prm.scopesSupported.takeIf { it.isNotEmpty() }?.joinToString(" ")

            val verifier = McpPkce.generateCodeVerifier()
            val state = McpPkce.generateState()
            val authUrl = buildAuthorizationUrl(metadata, registration, redirectUri, resource, scope, verifier, state)

            return coroutineScope {
                val callbackDeferred = async(Dispatchers.IO) { server.awaitCallback(CALLBACK_TIMEOUT_MS, state) }
                // 调用方取消时阻塞的 accept 不会自行醒来：关回调服务器打断等待，
                // 否则 coroutineScope 要等满回调超时才返回（取消被吞）。
                val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                    if (cause is kotlinx.coroutines.CancellationException) server.close()
                }
                try {
                openBrowser(authUrl)
                val callback = callbackDeferred.await()

                if (!callback.error.isNullOrBlank()) {
                    throw McpOAuthException("授权被拒绝：${callback.error} ${callback.errorDescription.orEmpty()}".trim())
                }
                if (callback.state != state) {
                    throw McpOAuthException("state 校验失败，可能遭遇 CSRF，已中止")
                }
                // RFC 9207：授权服务器声明支持 iss 时必须比对记录的 issuer。
                if (metadata.authorizationResponseIssParameterSupported &&
                    (callback.iss == null || !McpOAuthDiscovery.issuerMatches(issuer, callback.iss))
                ) {
                    throw McpOAuthException("iss 校验失败：期望 $issuer，实际 ${callback.iss}")
                }
                val code = callback.code ?: throw McpOAuthException("授权回调缺少 code")

                val tokens = exchangeCode(metadata, registration, code, redirectUri, verifier, resource)
                val binding = McpServerAuthBinding(
                    issuer = issuer,
                    resourceUrl = normalizeMcpResourceUrl(cfg.url) ?: cfg.url.orEmpty(),
                    clientId = registration.clientId,
                    tokenEndpoint = metadata.tokenEndpoint
                )
                tokenStore.putTokens(binding, tokens)
                tokenStore.putBinding(cfg.name, binding)
                sessions[cfg.name] = AuthSession(binding, registration, tokens)
                FileLogger.i(TAG, "[${cfg.name}] OAuth 授权成功 issuer=$issuer")
                tokens
                } finally {
                    cancelHandle?.dispose()
                }
            }
        } finally {
            activeServers.remove(cfg.name)
            server.close()
        }
    }

    /** 退出登录：只清本 server 的绑定，不连带同 issuer 的其他 server。 */
    suspend fun logout(cfg: McpServerConfig) {
        tokenStore.clearBinding(cfg.name)
        sessions.remove(cfg.name)
    }

    /**
     * 服务端已回 401 时强制刷新（不看本地过期时间：令牌可能被撤销、
     * 或服务端时钟与本地偏差，prepare 的到期刷新永远不会触发，旧令牌
     * 会一直 401 到用户手动重新授权）。返回令牌是否确实变化，传输层
     * 据此重试原请求一次；无会话/无 refresh_token/刷新失败返回 false。
     * 调用方须持 McpManager 的 oauthMutex，与 prepare/authorize 串行。
     */
    suspend fun refreshAfterUnauthorized(cfg: McpServerConfig): Boolean {
        if (cfg.auth == null) return false
        val tokenBeforePrepare = cachedToken(cfg.name, cfg.url)
        // 会话可能还没恢复（进程重启后首个请求就 401）：先 prepare 恢复+到期刷新。
        prepare(cfg)
        val state = sessions[cfg.name] ?: return false
        if (!bindingMatchesConfig(cfg, state.binding)) return false
        // prepare 已因到期刷出新令牌：直接重试即可，不再强制刷第二次
        // （refresh token 轮换时二次刷新可能失败并误报无新令牌）。
        if (tokenBeforePrepare != null && state.tokens.accessToken != tokenBeforePrepare) {
            return true
        }
        val before = state.tokens.accessToken
        refreshIfNeeded(cfg, state, force = true)
        val after = sessions[cfg.name]?.tokens?.accessToken
        return !after.isNullOrBlank() && after != before
    }

    private suspend fun refreshIfNeeded(
        cfg: McpServerConfig,
        state: AuthSession,
        force: Boolean = false
    ) {
        if (!force && !state.tokens.isExpired(nowSeconds())) return
        val refreshToken = state.tokens.refreshToken ?: return
        val metadata = try {
            discovery.fetchAuthorizationServerMetadata(state.issuer)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "[${cfg.name}] 刷新令牌前获取元数据失败", e)
            return
        }
        // 令牌端点钉住校验：刷新时元数据把 token_endpoint 换到其他 origin 时
        // 拒绝发送 refresh_token/client_secret，需用户重新授权重新钉住。
        val pinned = state.binding.tokenEndpoint
        if (pinned.isNullOrBlank() || !sameOrigin(pinned, metadata.tokenEndpoint)) {
            FileLogger.w(
                TAG,
                "[${cfg.name}] 刷新令牌端点与授权时不一致（钉住=$pinned，元数据=${metadata.tokenEndpoint}），已拒绝刷新"
            )
            return
        }
        val refreshed = try {
            exchangeRefreshToken(metadata, state.registration, refreshToken, state.binding.resourceUrl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "[${cfg.name}] 刷新令牌失败", e)
            return
        }
        // RFC 6749 §6：刷新响应可能省略 refresh_token（表示继续使用旧值），不能把旧 refresh token 清空。
        val merged = refreshed.copy(
            refreshToken = refreshed.refreshToken ?: state.tokens.refreshToken,
            scope = refreshed.scope ?: state.tokens.scope
        )
        tokenStore.putTokens(state.binding, merged)
        // 刷新期间会话已被 logout 清除或被新授权替换时，不复活旧会话。
        if (sessions[cfg.name] === state) {
            sessions[cfg.name] = state.copy(tokens = merged)
        }
    }

    /**
     * 无令牌发一次 initialize 探测授权挑战。返回 null 表示 server 匿名可用（不要求授权），
     * 但这类 server 仍可能支持登录，调用方会改用 RFC 9728 标准位置继续发现。
     */
    private suspend fun probeChallenge(cfg: McpServerConfig): BearerChallenge? = withContext(Dispatchers.IO) {
        val url = cfg.url?.takeIf { it.isNotBlank() } ?: throw McpOAuthException("server 未配置 url")
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", "2025-06-18")
                putJsonObject("capabilities") { }
                putJsonObject("clientInfo") {
                    put("name", "hulicode-editor")
                    put("version", "1.0.0")
                }
            }
        }
        val body = JSON.encodeToString(JsonObject.serializer(), payload)
        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        client.newBuilder().followSslRedirects(false).build().newCall(request).execute().use { resp ->
            when {
                resp.code == 401 || resp.code == 403 -> WwwAuthenticateParser.parse(resp.header("WWW-Authenticate"))
                resp.isSuccessful -> null
                else -> throw McpOAuthException("server 返回 HTTP ${resp.code}，无法开始授权")
            }
        }
    }

    private suspend fun exchangeCode(
        metadata: AuthorizationServerMetadata,
        registration: OAuthClientRegistration,
        code: String,
        redirectUri: String,
        verifier: String,
        resource: String
    ): OAuthTokens {
        val endpoint = metadata.tokenEndpoint ?: throw McpOAuthException("授权服务器缺少 token_endpoint")
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("client_id", registration.clientId)
            .add("code_verifier", verifier)
            .add("resource", resource)
            .apply { registration.clientSecret?.let { add("client_secret", it) } }
            .build()
        return postToken(endpoint, form)
    }

    private suspend fun exchangeRefreshToken(
        metadata: AuthorizationServerMetadata,
        registration: OAuthClientRegistration,
        refreshToken: String,
        resource: String
    ): OAuthTokens {
        val endpoint = metadata.tokenEndpoint ?: throw McpOAuthException("授权服务器缺少 token_endpoint")
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", registration.clientId)
            // 刷新同样绑定 audience，避免授权服务器把新令牌签给其他资源。
            .add("resource", resource)
            .apply { registration.clientSecret?.let { add("client_secret", it) } }
            .build()
        return postToken(endpoint, form)
    }

    private suspend fun postToken(endpoint: String, form: FormBody): OAuthTokens = withContext(Dispatchers.IO) {
        if (!McpOAuthDiscovery.isSecureEndpoint(endpoint)) {
            throw McpOAuthException("拒绝向不安全的 token 端点发送凭据: $endpoint")
        }
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .post(form)
            .build()
        // 禁止重定向：307/308 会把含 code/refresh_token 的表单重放到新地址。
        val noRedirect = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        noRedirect.newCall(request).execute().use { resp ->
            val bytes = resp.body?.byteStream()?.let { readCappedBytes(it, MAX_TOKEN_RESPONSE_BYTES) } ?: ByteArray(0)
            if (bytes.size > MAX_TOKEN_RESPONSE_BYTES) throw McpOAuthException("令牌响应过大")
            val body = String(bytes, Charsets.UTF_8)
            if (!resp.isSuccessful) throw McpOAuthException("换取令牌失败：HTTP ${resp.code}")
            val obj = runCatching { JSON.parseToJsonElement(body).jsonObject }.getOrElse {
                throw McpOAuthException("令牌响应解析失败：${it.message}", it)
            }
            val accessToken = obj["access_token"]?.jsonPrimitive?.contentOrNull
                ?: throw McpOAuthException("令牌响应缺少 access_token")
            OAuthTokens(
                accessToken = accessToken,
                refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
                expiresAtEpochSeconds = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.let { nowSeconds() + it },
                scope = obj["scope"]?.jsonPrimitive?.contentOrNull
            )
        }
    }

    private fun buildAuthorizationUrl(
        metadata: AuthorizationServerMetadata,
        registration: OAuthClientRegistration,
        redirectUri: String,
        resource: String,
        scope: String?,
        verifier: String,
        state: String
    ): String {
        val base = metadata.authorizationEndpoint ?: throw McpOAuthException("授权服务器缺少 authorization_endpoint")
        val params = linkedMapOf(
            "response_type" to "code",
            "client_id" to registration.clientId,
            "redirect_uri" to redirectUri,
            "code_challenge" to McpPkce.codeChallengeS256(verifier),
            "code_challenge_method" to "S256",
            "state" to state,
            "resource" to resource
        )
        if (!scope.isNullOrBlank()) params["scope"] = scope
        val separator = if (base.contains('?')) "&" else "?"
        return base + separator + params.entries.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8")}"
        }
    }

    private fun openBrowser(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /**
     * 绑定回环端口。已有客户端注册时优先复用其登记端口，保证 redirect_uri 一致；
     * 端口不可用且授权服务器支持动态注册时清掉旧注册、改用随机端口重新注册；否则报错。
     */
    private suspend fun bindLoopbackServer(
        preferredPort: Int,
        existing: OAuthClientRegistration?,
        metadata: AuthorizationServerMetadata
    ): McpLoopbackServer {
        return try {
            McpLoopbackServer(preferredPort, CALLBACK_PATH).bind()
        } catch (e: IOException) {
            if (metadata.registrationEndpoint.isNullOrBlank()) {
                throw McpOAuthException("回调端口 $preferredPort 被占用且客户端不支持重新注册，请释放端口后重试", e)
            }
            FileLogger.w(TAG, "回调端口 $preferredPort 不可用，改用随机端口重新注册：${e.message}")
            // 只清这一份注册，不连带同 issuer 的其他 client_id。
            if (existing != null) tokenStore.clearClient(existing.issuer, existing.clientId)
            McpLoopbackServer(0, CALLBACK_PATH).bind()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "绑定 OAuth 回调端口失败", e)
            throw McpOAuthException("无法绑定 OAuth 回调端口: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun portFromRedirectUri(uri: String): Int? =
        runCatching { java.net.URI(uri).port.takeIf { it > 0 } }.getOrNull()

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000
}

/**
 * PRM 声明的 resource 是否可作为配置 server URL 的令牌 audience：
 * 规范化后完全相等，或同 origin 且 resource 路径是 server 路径的祖先
 * （部分 server 以 origin 或上级路径作 canonical resource，如
 * `https://mcp.example.com` 对应端点 `https://mcp.example.com/mcp`）。
 * 跨 origin、兄弟/子路径、带 query 的祖先声明一律拒绝，防令牌重放到其他资源。
 */
internal fun isMcpResourceAudienceAllowed(serverUrl: String?, declaredResource: String?): Boolean {
    val server = normalizeMcpResourceUrl(serverUrl) ?: return false
    val resource = normalizeMcpResourceUrl(declaredResource) ?: return false
    if (server == resource) return true
    if (!sameOrigin(server, resource)) return false
    val serverUri = runCatching { java.net.URI(server) }.getOrNull() ?: return false
    val resourceUri = runCatching { java.net.URI(resource) }.getOrNull() ?: return false
    // 祖先 resource 不得带 query；server 带 query（租户区分）时只认完全相等，
    // 否则无 query 的祖先声明会把 audience 扩大到同路径其他租户。
    if (!resourceUri.rawQuery.isNullOrEmpty()) return false
    if (!serverUri.rawQuery.isNullOrEmpty()) return false
    val resourcePath = resourceUri.rawPath.orEmpty().trimEnd('/')
    val serverPath = serverUri.rawPath.orEmpty().trimEnd('/')
    return resourcePath.isEmpty() || serverPath == resourcePath ||
        serverPath.startsWith("$resourcePath/")
}
