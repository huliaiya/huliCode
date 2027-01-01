package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.BoundedLineReader
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.mcp.auth.WwwAuthenticateParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP「Streamable HTTP」传输实现。
 *
 * 单一端点 POST JSON-RPC；server 可回 `application/json`（单条响应）或
 * `text/event-stream`（SSE）。SSE 逐个事件读取，跳过 `data` 为空的保活事件与 server 主动通知，
 * 取第一条 JSON-RPC 响应（部分 server 会先发一条空 data 事件，直接取首条会拿到空串）。
 * `initialize` 响应里的 `Mcp-Session-Id` 头会被记下，之后每条请求都带上（spec 要求）。
 *
 * SSE 的解析方式与 AnthropicAdapter 一致——手动读 `data:` 行，避免引入 okhttp-sse。
 */
class StreamableHttpTransport(
    private val endpoint: String,
    private val client: OkHttpClient,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val authorizationProvider: (() -> String?)? = null,
    /** 401 时强制刷新令牌；返回 true 表示已换新令牌，可重试原请求一次。 */
    private val onUnauthorized: (suspend () -> Boolean)? = null,
    private val json: Json = DEFAULT_JSON
) : McpTransport {

    private companion object {
        const val TAG = "McpHttpTransport"
        /** 握手/列工具总上限，与 stdio/SSE 一致；全局 client readTimeout=0 不兜底。 */
        const val REQUEST_TIMEOUT_MS = 120_000L
        /** tools/call 总上限：长工具合法地跑数分钟，120 秒 callTimeout 会误杀。 */
        const val TOOL_CALL_TIMEOUT_MS = 30L * 60_000L
        const val NOTIFY_TIMEOUT_MS = 15_000L
        const val MAX_BODY_BYTES = 16L * 1024 * 1024
        val JSON_MEDIA = "application/json".toMediaType()
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    private val idCounter = AtomicLong(0)

    /**
     * 会话状态快照（代次 + session id + 协议版本 + 失效标记）整体原子替换：
     * 并发请求各自钉住发起时的代次，旧代次的响应/错误不能覆盖或失效
     * 已重连的新会话（此前三个 @Volatile 字段分开读写会拼出混合代次）。
     */
    private data class SessionState(
        val generation: Long = 0,
        val sessionId: String? = null,
        val protocolVersion: String? = null,
        val expired: Boolean = false
    )

    private val session = java.util.concurrent.atomic.AtomicReference(SessionState())

    @Volatile
    private var closed = false

    /**
     * 在途 HTTP call 集合：close() 必须取消它们。此前 close 只置标记，
     * 已发出的 tools/call（上限 30 分钟）继续跑完、服务端继续执行，
     * 停用/删除 server 后工具仍在后台执行且结果无人接收。
     */
    private val activeCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()

    override fun needsReconnect(): Boolean = !closed && session.get().expired

    /** 会话失效标记：下一次调用前由 McpClient 重新 initialize。 */
    override fun invalidate() = invalidate(session.get().generation)

    /** 只失效 [gen] 代次；已重连到新代次时旧请求的错误不能误杀新会话。 */
    private fun invalidate(gen: Long) {
        if (closed) return
        session.updateAndGet { current ->
            if (current.generation != gen) current
            else SessionState(generation = gen + 1, expired = true)
        }
    }

    /** 仅当仍是 [gen] 代次时更新会话字段；代次已变则丢弃旧响应带来的状态。 */
    private fun updateSession(gen: Long, transform: (SessionState) -> SessionState) {
        session.updateAndGet { current ->
            if (current.generation != gen) current else transform(current)
        }
    }

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
        return try {
            requestOnce(method, params)
        } catch (e: McpAuthRequiredException) {
            // 401 = 服务端在处理前拒绝鉴权，原请求未执行，重试安全。
            // 强制刷新一次（令牌撤销/时钟偏差时到期刷新不会触发）；
            // 用户显式配的 Authorization 不归 OAuth 管，不刷新不重试。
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

    private suspend fun requestOnce(method: String, params: JsonObject?): JsonRpcResponse =
        withContext(Dispatchers.IO) {
            if (closed) throw McpException(message = "HTTP 传输已关闭")
            val id = idCounter.incrementAndGet()
            val payload = JsonRpcRequest(id = id, method = method, params = params)
            val bodyJson = json.encodeToString(JsonRpcRequest.serializer(), payload)
            FileLogger.d(TAG, "→ [$method] id=$id")

            val snapshot = session.get()
            val gen = snapshot.generation
            val httpReq = buildRequest(bodyJson, snapshot)
            val call = timedClient(if (method == "tools/call") TOOL_CALL_TIMEOUT_MS else REQUEST_TIMEOUT_MS).newCall(httpReq)
            activeCalls += call
            if (closed) call.cancel()
            val handle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
            try {
            call.execute().use { resp ->
                // 会话 id 在首个响应（initialize）里下发，记下供后续请求复用；
                // 只写回本请求所属代次，旧响应不能覆盖新会话的 id。
                resp.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { newId ->
                    updateSession(gen) { it.copy(sessionId = newId) }
                }

                if (resp.code == 401) {
                    throw McpAuthRequiredException(WwwAuthenticateParser.parse(resp.header("WWW-Authenticate")))
                }
                if (!resp.isSuccessful) {
                    // 会话过期：404/410 是规范信号，400 也是不少 server 对失效
                    // session id 的回法。带过 session id 且非 initialize 时清会话，
                    // 下次调用重新握手，不再对着死会话反复报错。
                    if ((resp.code == 404 || resp.code == 410 || resp.code == 400) &&
                        snapshot.sessionId != null && method != "initialize"
                    ) {
                        invalidate(gen)
                    }
                    val detail = runCatching { readBodyLimited(resp.body, method, 64 * 1024).trim().take(300) }.getOrNull().orEmpty()
                    val suffix = if (detail.isNotEmpty()) " - $detail" else ""
                    throw McpException(message = "HTTP ${resp.code} 调用 $method 失败: ${resp.message}$suffix")
                }

                val contentType = resp.header("Content-Type").orEmpty()
                val streaming = contentType.contains("text/event-stream", ignoreCase = true) ||
                    contentType.contains("ndjson", ignoreCase = true) ||
                    contentType.contains("json-seq", ignoreCase = true)
                val rawJson = if (streaming) {
                    val reader = resp.body?.charStream()?.let { BoundedLineReader(it, MAX_MCP_LINE_CHARS) }
                        ?: throw McpException(message = "$method 响应体为空")
                    readJsonRpcSseResponse(reader, json)
                        ?: throw McpException(message = "$method 流式响应中未找到 JSON-RPC 结果")
                } else {
                    val raw = readBodyLimited(resp.body, method)
                    extractJsonRpcResponse(raw, json)
                        ?: throw McpException(message = "$method 响应中未找到 JSON-RPC 结果")
                }

                val response = parseAndValidate(rawJson, id, method)
                if (method == "initialize") {
                    val negotiated = response.result?.get("protocolVersion")
                        ?.let { (it as? JsonPrimitive)?.contentOrNull }
                        ?.takeIf { it.isNotBlank() }
                        ?: resp.header("MCP-Protocol-Version")?.takeIf { it.isNotBlank() }
                    // initialize 期间若已被失效（代次变化），不能把旧握手结果复活成当前会话。
                    updateSession(gen) {
                        it.copy(
                            expired = false,
                            protocolVersion = negotiated ?: it.protocolVersion
                        )
                    }
                }
                response
            }
            } catch (e: java.io.IOException) {
                // 协程取消触发 call.cancel() 后 execute/读体抛 IOException：
                // 还原成 CancellationException，且不把取消误判为会话失效。
                val job = coroutineContext[kotlinx.coroutines.Job]
                if (job != null && !job.isActive) {
                    throw kotlinx.coroutines.CancellationException("已取消").apply { initCause(e) }
                }
                if (closed) throw McpException(message = "HTTP 传输已关闭", cause = e)
                // 连接层失败后服务端会话多半已失效：标记重连，下次先 initialize。
                if (method != "initialize") invalidate(gen)
                throw e
            } finally {
                handle?.dispose()
                activeCalls -= call
            }
        }

    override suspend fun notify(method: String, params: JsonObject?) {
        // 通知失败不阻断握手/调用流程：Exception/Error 都只记录降级，取消重抛。
        try {
            val first = notifyOnce(method, params)
            if (first == 401 && !closed && !hasExplicitAuth() && refreshAfter401()) {
                notifyOnce(method, params)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "发送通知 $method 失败", e)
        }
    }

    /** 返回 HTTP 状态码（-1 表示 IO 失败已记录）；通知失败不阻断流程。 */
    private suspend fun notifyOnce(method: String, params: JsonObject?): Int = withContext(Dispatchers.IO) {
        if (closed) return@withContext -1
        val payload = JsonRpcNotification(method = method, params = params)
        val bodyJson = json.encodeToString(JsonRpcNotification.serializer(), payload)
        FileLogger.d(TAG, "→ notify [$method]")
        val call = timedClient(NOTIFY_TIMEOUT_MS).newCall(buildRequest(bodyJson, session.get()))
        activeCalls += call
        if (closed) call.cancel()
        val handle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                // 通知按 spec 服务端通常返回 202 且无 body；非 2xx 仅记日志，不阻断流程。
                if (!resp.isSuccessful) {
                    val detail = runCatching { readBodyLimited(resp.body, method, 64 * 1024).trim().take(200) }.getOrNull().orEmpty()
                    val suffix = if (detail.isNotEmpty()) " - $detail" else ""
                    FileLogger.w(TAG, "通知 $method 返回 HTTP ${resp.code}$suffix")
                }
                resp.code
            }
        } catch (e: java.io.IOException) {
            val job = coroutineContext[kotlinx.coroutines.Job]
            if (job != null && !job.isActive) {
                throw kotlinx.coroutines.CancellationException("已取消").apply { initCause(e) }
            }
            if (closed) return@withContext -1
            throw e
        } finally {
            handle?.dispose()
            activeCalls -= call
        }
    }

    override fun close() {
        closed = true
        session.updateAndGet { SessionState(generation = it.generation + 1) }
        // 取消全部在途请求：停用/删除/重连后旧 tools/call 不能继续在服务端执行。
        activeCalls.forEach { runCatching { it.cancel() } }
    }

    private fun timedClient(timeoutMs: Long): OkHttpClient = client.newBuilder()
        // 不跟随重定向：OkHttp 跨主机重定向只剥 Authorization，自定义
        // headers（如 X-Api-Key）与请求体会原样带到新主机，等于凭据外泄；
        // https 降级 http 同理。端点迁移请用户改配置 URL 后重新审阅。
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    /** 有界读响应体：超限直接报错，不把整包读进内存。 */
    private fun readBodyLimited(body: okhttp3.ResponseBody?, method: String, maxBytes: Long = MAX_BODY_BYTES): String {
        val source = body?.source() ?: throw McpException(message = "$method 响应体为空")
        val buffer = okio.Buffer()
        while (true) {
            val read = source.read(buffer, 8192)
            if (read == -1L) break
            if (buffer.size > maxBytes) {
                throw McpException(message = "$method 响应体超过 ${maxBytes / 1024}KB 上限")
            }
        }
        return buffer.readUtf8()
    }

    private fun buildRequest(bodyJson: String, snapshot: SessionState): Request {
        val headers = Headers.Builder().apply {
            add("Content-Type", "application/json")
            // 同时接受两种响应，让 server 自行决定单条 JSON 还是 SSE。
            add("Accept", "application/json, text/event-stream")
            snapshot.sessionId?.let { add("Mcp-Session-Id", it) }
            snapshot.protocolVersion?.takeIf { it.isNotBlank() }
                ?.let { add("MCP-Protocol-Version", it) }
            // 用户显式配了 Authorization 时优先，不覆盖。
            if (!hasExplicitAuth()) {
                runCatching { authorizationProvider?.invoke() }
                    .onFailure { FileLogger.w(TAG, "读取 MCP 授权令牌失败", it) }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                    ?.let { add("Authorization", "Bearer $it") }
            }
            extraHeaders.forEach { (k, v) -> add(k, v) }
        }.build()

        return Request.Builder()
            .url(endpoint)
            .headers(headers)
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .build()
    }

    private fun parseAndValidate(rawJson: String, expectedId: Long, method: String): JsonRpcResponse {
        val response = runCatching {
            json.decodeFromString(JsonRpcResponse.serializer(), rawJson)
        }.getOrElse {
            throw McpException(message = "$method 响应 JSON 解析失败: ${it.message}", cause = it)
        }

        response.error?.let {
            throw McpException(rpcCode = it.code, message = "$method 返回错误 [${it.code}] ${it.message}")
        }
        if (response.id != null && response.id != expectedId) {
            FileLogger.w(TAG, "响应 id 不匹配: 期望 $expectedId, 实际 ${response.id}")
        }
        return response
    }
}
