package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.core.util.BoundedLineReader
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.mcp.auth.WwwAuthenticateParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP「HTTP+SSE」旧版传输（2024-11-05 规范，用于只提供 SSE 的服务端）。
 *
 * 与 [StreamableHttpTransport] 的单端点 POST 不同：
 * 1. `GET <endpoint>` 建立长连接事件流（`Accept: text/event-stream`）；
 * 2. 服务端先下发 `event: endpoint`，`data` 是后续发消息的 URL（可能为相对路径）；
 * 3. 每条 JSON-RPC 消息 `POST` 到该 URL（通常返回 202），响应以 `event: message`
 *    的形式从第 1 步的事件流推回，按 id 路由到在途请求。
 *
 * 与 [StdioTransport] 一样支持并发请求（pending 表 + id 配对），但 server 主动发来的
 * 请求/通知当前不支持，记录后忽略。事件流断开时所有在途请求以异常收尾，避免永久挂起。
 */
class HttpSseTransport(
    private val endpoint: String,
    private val client: OkHttpClient,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val authorizationProvider: (() -> String?)? = null,
    /** 401 时强制刷新令牌；返回 true 表示已换新令牌，可重试一次。 */
    private val onUnauthorized: (suspend () -> Boolean)? = null,
    private val json: Json = DEFAULT_JSON
) : McpTransport {

    private companion object {
        const val TAG = "McpSseTransport"

        /** 等待服务端下发 endpoint 事件的上限：超过说明连的不是旧版 SSE 端点。 */
        const val CONNECT_TIMEOUT_MS = 30_000L

        /** 握手/列工具等待响应的上限，与 stdio 保持一致。 */
        const val REQUEST_TIMEOUT_MS = 120_000L

        /** tools/call 上限：长工具合法地跑数分钟，120 秒会误杀并断开事件流。 */
        const val TOOL_CALL_TIMEOUT_MS = 30L * 60_000L
        const val POST_TIMEOUT_MS = 30_000L

        val JSON_MEDIA = "application/json".toMediaType()

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private val startMutex = Mutex()
    private val idCounter = AtomicLong(0)

    /** 在途请求：所属事件流代次 + 待完成的响应，旧流收尾只失败自己那代。 */
    private class Pending(val generation: Long, val deferred: CompletableDeferred<JsonRpcResponse>)

    /** 已发出、等待响应的请求：id → 在途请求。 */
    private val pending = ConcurrentHashMap<Long, Pending>()

    /** 事件流代次：invalidate/close/流结束递增，旧流的事件一律丢弃。 */
    private val generation = AtomicLong(0)
    private val stateLock = Any()
    private val logThrottle = McpLogThrottle()

    @Volatile private var eventStreamCall: Call? = null
    /** 在途 POST call：close() 必须一并取消，不能只断事件流留 POST 继续执行。 */
    private val activePostCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var postUrl: String? = null
    @Volatile private var startError: Throwable? = null
    @Volatile private var closed = false
    @Volatile private var startedOnce = false
    private var startDeferred: CompletableDeferred<String>? = null

    override fun needsReconnect(): Boolean = !closed && startedOnce && postUrl == null

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
        return try {
            requestOnce(method, params)
        } catch (e: McpAuthRequiredException) {
            // POST/建流 401 = 处理前拒绝鉴权，原请求未执行，刷新后重试安全。
            if (closed || hasExplicitAuth() || !refreshAfter401()) throw e
            FileLogger.i(TAG, "[$method] 401 后已刷新令牌，重试一次")
            requestOnce(method, params)
        }
    }

    private fun hasExplicitAuth(): Boolean =
        extraHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }

    /** 401 刷新回调隔离：回调抛 Error/Exception 只记录并按刷新失败处理，取消重抛。 */
    private suspend fun refreshAfter401(): Boolean = runCatching { onUnauthorized?.invoke() == true }
        .getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            FileLogger.w(TAG, "401 令牌刷新回调失败", it)
            false
        }

    private suspend fun requestOnce(method: String, params: JsonObject?): JsonRpcResponse {
        val (gen, endpointUrl) = ensureEndpoint()
        val id = idCounter.incrementAndGet()
        val payload = JsonRpcRequest(id = id, method = method, params = params)
        val deferred = CompletableDeferred<JsonRpcResponse>()
        pending[id] = Pending(gen, deferred)
        // 代次竞态：ensureEndpoint 返回后、登记 pending 前事件流已死时，
        // failAllPending 已经跑完，本请求会无人收尾等满超时（tools/call 30 分钟）。
        // 登记后复查代次，失效立即失败，下一次调用重建流+重新握手。
        if (closed || generation.get() != gen || postUrl == null) {
            pending.remove(id)
            throw McpException(message = "SSE 连接已失效，请重试")
        }
        FileLogger.d(TAG, "→ [$method] id=$id")

        try {
            post(json.encodeToString(JsonRpcRequest.serializer(), payload), endpointUrl, method)
        } catch (e: kotlinx.coroutines.CancellationException) {
            pending.remove(id)
            throw e
        } catch (e: Throwable) {
            pending.remove(id)
            // POST 失败说明 endpoint 已失效（会话过期/流已死）：失效后下次重连，
            // 不再对着死 endpoint 反复 POST。鉴权失败除外，重连也解决不了。
            // 只失效本请求所属代次，旧请求失败不能误杀已重建的新流。
            if (e !is McpAuthRequiredException) invalidate(gen)
            throw e
        }

        val timeoutMs = if (method == "tools/call") TOOL_CALL_TIMEOUT_MS else REQUEST_TIMEOUT_MS
        val response = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            pending.remove(id)
            throw e
        }
        if (response == null) {
            pending.remove(id)
            // 半开事件流（NAT 静默断开、无 EOF）postUrl 仍非空会让每次调用
            // 都等满超时；超时即失效本代次整条流，下次调用重建+重新握手。
            invalidate(gen)
            throw McpException(message = "$method 等待 SSE 响应超时（${timeoutMs}ms）")
        }
        response.error?.let {
            throw McpException(rpcCode = it.code, message = "$method 返回错误 [${it.code}] ${it.message}")
        }
        return response
    }

    override suspend fun notify(method: String, params: JsonObject?) {
        val payload = JsonRpcNotification(method = method, params = params)
        FileLogger.d(TAG, "→ notify [$method]")
        try {
            post(json.encodeToString(JsonRpcNotification.serializer(), payload), ensureEndpoint().second, method)
        } catch (e: McpAuthRequiredException) {
            if (!closed && !hasExplicitAuth() && refreshAfter401()) {
                runCatching {
                    post(
                        json.encodeToString(JsonRpcNotification.serializer(), payload),
                        ensureEndpoint().second, method
                    )
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    FileLogger.w(TAG, "发送通知 $method 失败: ${it.message}")
                }
            } else {
                FileLogger.w(TAG, "发送通知 $method 失败: ${e.message}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "发送通知 $method 失败", e)
        }
    }

    /** 失效当前事件流：取消长连接并清 endpoint，下一次调用重新建流+握手。 */
    override fun invalidate() = invalidate(generation.get())

    /** 只失效 [gen] 代次；已重建新流时旧代次的失败不能误杀新流。 */
    private fun invalidate(gen: Long) {
        val call: Call?
        synchronized(stateLock) {
            if (closed || generation.get() != gen) return
            generation.incrementAndGet()
            call = eventStreamCall
            eventStreamCall = null
            postUrl = null
            startDeferred = null
        }
        runCatching { call?.cancel() }
        failAllPending("SSE 连接已失效", gen)
    }

    override fun close() {
        val call: Call?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            generation.incrementAndGet()
            call = eventStreamCall
            eventStreamCall = null
            postUrl = null
            startDeferred?.cancel()
            startDeferred = null
        }
        FileLogger.i(TAG, "关闭 SSE 传输")
        runCatching { call?.cancel() }
        activePostCalls.forEach { runCatching { it.cancel() } }
        failAllPending("SSE 连接已关闭")
        scope.cancel()
    }

    /**
     * 惰性建立事件流并等待 endpoint 事件；成功后缓存 postUrl，后续请求直接复用。
     * 用 [startMutex] 串行化，避免并发请求重复建立连接。
     * 返回所属代次与 endpoint，调用方把请求钉在这一代上。
     */
    private suspend fun ensureEndpoint(): Pair<Long, String> = startMutex.withLock {
        synchronized(stateLock) {
            postUrl?.let { return@withLock generation.get() to it }
        }
        if (closed) throw McpException(message = "SSE 传输已关闭")
        // 上一条事件流已死：清掉旧错误重新建连，而不是永久抛旧异常。
        startError = null
        startedOnce = true

        val gen = generation.get()
        val deferred = CompletableDeferred<String>()
        synchronized(stateLock) { startDeferred = deferred }
        openEventStream(gen, deferred)

        val url = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { deferred.await() }
        if (url == null) {
            // 只失效本代次：等待期间若已重建新流，不能把新流一并取消。
            invalidate(gen)
            throw McpException(message = "SSE 连接超时：未收到 endpoint 事件")
        }
        gen to url
    }

    private fun openEventStream(gen: Long, deferred: CompletableDeferred<String>, authRetried: Boolean = false) {
        scope.launch {
            var myCall: Call? = null
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .headers(buildHeaders("text/event-stream"))
                    .get()
                    .build()
                // 不跟随重定向，理由同 StreamableHttpTransport：自定义
                // headers 会随跨主机/降级重定向外泄。
                val call = client.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build().newCall(request)
                myCall = call
                val registered = synchronized(stateLock) {
                    if (closed || generation.get() != gen) false
                    else {
                        eventStreamCall = call
                        true
                    }
                }
                if (!registered) {
                    runCatching { call.cancel() }
                    return@launch
                }
                call.execute().use { resp ->
                    if (resp.code == 401) {
                        throw McpAuthRequiredException(WwwAuthenticateParser.parse(resp.header("WWW-Authenticate")))
                    }
                    if (!resp.isSuccessful) {
                        throw McpException(message = "SSE 连接返回 HTTP ${resp.code}: ${resp.message}")
                    }
                    val reader = resp.body?.charStream()?.let { BoundedLineReader(it, MAX_MCP_LINE_CHARS) }
                        ?: throw McpException(message = "SSE 响应体为空")
                    FileLogger.i(TAG, "SSE 事件流已建立: $endpoint")
                    while (!closed && generation.get() == gen) {
                        val event = readSseEvent(reader) ?: break
                        handleEvent(event, gen)
                    }
                }
                // 复位可重连：仅当仍是本代次时清状态并失败本代次在途请求，
                // 旧流收尾不能误清新流状态、误杀新流请求。
                val wasCurrent = synchronized(stateLock) {
                    if (!closed && generation.get() == gen && eventStreamCall === myCall) {
                        generation.incrementAndGet()
                        postUrl = null
                        eventStreamCall = null
                        if (startDeferred === deferred) startDeferred = null
                        true
                    } else false
                }
                if (wasCurrent) failAllPending("server 关闭了 SSE 事件流", gen)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (closed) return@launch
                // 建流 401：强制刷新一次后同代次重开，不把整次握手打成 NEEDS_AUTH
                // （令牌撤销/时钟偏差时到期刷新不会触发）。只重试一次防死循环。
                if (e is McpAuthRequiredException && !authRetried && !hasExplicitAuth() &&
                    generation.get() == gen && refreshAfter401()
                ) {
                    synchronized(stateLock) {
                        if (eventStreamCall === myCall) eventStreamCall = null
                    }
                    openEventStream(gen, deferred, authRetried = true)
                    return@launch
                }
                val wasCurrent = synchronized(stateLock) {
                    if (generation.get() == gen && (eventStreamCall === myCall || eventStreamCall == null)) {
                        generation.incrementAndGet()
                        postUrl = null
                        eventStreamCall = null
                        if (startDeferred === deferred) startDeferred = null
                        true
                    } else false
                }
                if (wasCurrent) {
                    FileLogger.w(TAG, "SSE 事件流异常结束", e)
                    deferred.completeExceptionally(e)
                    failAllPending("SSE 事件流中断: ${e.message}", gen)
                }
            }
        }
    }

    private fun handleEvent(event: SseEvent, gen: Long) {
        // 旧代次事件流的迟到事件不能写 postUrl、不能路由到新代次请求。
        if (generation.get() != gen) return
        val data = event.data.trim()
        if (data.isEmpty()) return

        val isEndpointEvent = event.type.equals("endpoint", ignoreCase = true) ||
            (postUrl == null && !event.type.equals("message", ignoreCase = true) && !data.startsWith("{"))
        if (isEndpointEvent) {
            val base = endpoint.toHttpUrlOrNull()
                ?: throw McpException(message = "MCP server url 非法: $endpoint")
            val resolved = base.resolve(data)
                ?: throw McpException(message = "SSE endpoint 事件地址非法: $data")
            // 只允许同源 endpoint（相对路径或同 scheme/host/port 的绝对地址）：
            // 跨源地址会把 Authorization / 自定义头带往任意主机（凭据外泄 + SSRF）。
            if (resolved.scheme != base.scheme || resolved.host != base.host || resolved.port != base.port) {
                throw McpException(message = "SSE endpoint 事件跨源被拒绝: $resolved")
            }
            val deferred = synchronized(stateLock) {
                if (generation.get() != gen) return
                postUrl = resolved.toString()
                val d = startDeferred
                startDeferred = null
                d
            }
            FileLogger.i(TAG, "收到 SSE endpoint: ${resolved}")
            deferred?.complete(resolved.toString())
            return
        }

        val obj = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return
        // 带 method 的是 server→client 的请求/通知（如 sampling/roots），当前不支持，忽略。
        if (obj.containsKey("method")) {
            if (logThrottle.tryAcquire() >= 0) {
                FileLogger.d(TAG, "忽略 server 主动消息: ${obj["method"]}")
            }
            return
        }
        val response = runCatching {
            json.decodeFromJsonElement(JsonRpcResponse.serializer(), obj)
        }.getOrNull()
        val id = response?.id ?: return
        val entry = pending.remove(id)
        if (entry == null) {
            if (logThrottle.tryAcquire() >= 0) {
                FileLogger.w(TAG, "收到无匹配请求的响应 id=$id")
            }
        } else if (entry.generation != gen) {
            // 旧代次事件流的迟到响应不能完成新代次请求（id 虽唯一，
            // 跨代次完成会把旧会话结果当新会话结果）。
            entry.deferred.completeExceptionally(McpException(message = "SSE 连接已失效"))
        } else {
            entry.deferred.complete(response)
        }
    }

    private suspend fun post(bodyJson: String, url: String, method: String) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .headers(buildHeaders("application/json, text/event-stream"))
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .build()
        val call = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(POST_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build().newCall(request)
        activePostCalls += call
        if (closed) call.cancel()
        val handle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
        call.execute().use { resp ->
            if (resp.code == 401) {
                throw McpAuthRequiredException(WwwAuthenticateParser.parse(resp.header("WWW-Authenticate")))
            }
            if (!resp.isSuccessful) {
                throw McpException(message = "HTTP ${resp.code} 发送 $method 失败: ${resp.message}")
            }
        }
        } catch (e: java.io.IOException) {
            // 协程取消触发 call.cancel() 后 execute 抛 IOException：
            // 还原成 CancellationException，别让上层把取消当连接失效去 invalidate。
            kotlinx.coroutines.currentCoroutineContext()
                .let { it[kotlinx.coroutines.Job] }
                ?.takeIf { !it.isActive }
                ?.let { throw kotlinx.coroutines.CancellationException("已取消").apply { initCause(e) } }
            throw e
        } finally {
            handle?.dispose()
            activePostCalls -= call
        }
    }

    private fun buildHeaders(accept: String): Headers = Headers.Builder().apply {
        add("Accept", accept)
        // 用户显式配了 Authorization 时优先，不覆盖。
        if (!hasExplicitAuth()) {
            // 凭据回调隔离：抛错只记录并按无令牌发请求（401 后走刷新/需授权），不打断传输。
            runCatching { authorizationProvider?.invoke() }
                .onFailure { FileLogger.w(TAG, "读取 MCP 授权令牌失败", it) }
                .getOrNull()?.takeIf { it.isNotBlank() }
                ?.let { add("Authorization", "Bearer $it") }
        }
        extraHeaders.forEach { (k, v) -> add(k, v) }
    }.build()

    /**
     * 让在途请求以异常收尾（事件流断开 / 关闭时调用），避免调用方永久挂起。
     * [gen] 非 null 时只失败该代次的请求。
     */
    private fun failAllPending(reason: String, gen: Long? = null) {
        pending.entries.toList().forEach { (id, entry) ->
            if (gen != null && entry.generation != gen) return@forEach
            if (pending.remove(id, entry)) {
                entry.deferred.completeExceptionally(McpException(message = reason))
            }
        }
    }
}
