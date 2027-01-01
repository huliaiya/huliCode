package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * 钉钉 Stream 长连接通道（注册 ticket → wss 连接，纯文本 JSON 帧）。
 *
 * 收 CALLBACK 事件（topic=/v1.0/im/bot/messages/get）后交桥接层；回复直接 POST 事件里的 sessionWebhook（无需 token）。
 *
 * 连接生命周期（与企业微信通道同口径，勿回退）：
 * 此前 connect() 注册完 ticket、建完 WebSocket 就立即返回，start() 的 while
 * 循环在成功路径上没有任何挂起，于是每一次注册 HTTP 往返就新建一条 socket、
 * 旧的被 ws 字段覆盖永不关闭：ticket 高频注册、连接互踢、线程/socket 泄漏、
 * 全应用卡顿，stop() 只能关最后一条，删除机器人后也要重启才恢复。
 * 现在每条连接都挂起等待到真正断开（[Connection.closed]）才按指数退避重连
 * （重连重新注册 ticket），同一时刻至多一条连接；旧 generation 的回调一律过滤。
 */
class DingTalkChannel(
    private val clientId: String,
    private val clientSecret: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    /** 一次连接尝试的句柄：closed 在断开/失败/服务端 disconnect/心跳超时时完成一次。 */
    private class Connection {
        val closed = CompletableDeferred<String>()

        /** onOpen 时刻；0 表示尚未连上。稳定存活满 60 秒才重置退避。 */
        @Volatile var openedAtMs: Long = 0L
        @Volatile var lastFrameAtMs: Long = System.currentTimeMillis()

        fun finish(detail: String) {
            if (!closed.isCompleted) closed.complete(detail)
        }
    }

    private val lock = Any()
    private val statusLock = Any()

    @Volatile private var running = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var opened = false
    @Volatile private var current: Connection? = null

    // 以下字段只在 lock 内读写。
    private var generation = 0
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    private var lastStatus: Pair<String, String?>? = null

    /** msgId 排重，有界 FIFO：满额淘汰最旧，不整表清空（防刷屏后重复处理）。 */
    private val seen = LinkedHashSet<String>()

    fun isConnected(): Boolean = running && opened && ws != null

    fun start() {
        val gen: Int
        val newScope: CoroutineScope
        synchronized(lock) {
            if (running) return
            running = true
            generation += 1
            gen = generation
            newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
            scope = newScope
        }
        val job = newScope.launch { connectLoop(gen, newScope) }
        synchronized(lock) {
            if (running && generation == gen) {
                loopJob = job
            } else {
                // start 后立刻 stop：新循环还没登记就已被叫停，直接取消。
                job.cancel()
            }
        }
    }

    fun stop() {
        val socket: WebSocket?
        val oldScope: CoroutineScope?
        synchronized(lock) {
            running = false
            generation += 1
            socket = ws
            ws = null
            opened = false
            current = null
            oldScope = scope
            scope = null
            loopJob = null
        }
        // cancel 立即释放 socket 与读写线程，不等关闭握手：
        // 删除/禁用机器人后必须马上停干净，不依赖重启回收。
        runCatching { socket?.cancel() }
        oldScope?.cancel()
        synchronized(seen) { seen.clear() }
        webhooksByTarget.clear()
        emitStatus("stopped", null)
    }

    private suspend fun connectLoop(gen: Int, loopScope: CoroutineScope) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (running && isCurrent(gen)) {
            emitStatus("connecting", null)
            val connection = Connection()
            val detail = try {
                connectOnce(gen, loopScope, connection)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                imBoundaryLog("DingTalkChannel", "钉钉连接失败，退避重连", e)
                (e.message ?: "连接失败").take(200)
            }
            if (!running || !isCurrent(gen)) break
            // 连接稳定存活足够久才重置退避：连上立刻被踢/断开的抖动连接
            // 不能把退避打回 1 秒形成高频注册 ticket 与互踢。
            val openedAt = connection.openedAtMs
            if (openedAt > 0L && System.currentTimeMillis() - openedAt >= STABLE_CONNECTION_MS) {
                backoffMs = INITIAL_BACKOFF_MS
            }
            emitStatus("error", detail.take(200))
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /**
     * 注册 ticket + 建立一条连接并挂起到它结束。返回前保证 socket 已关闭、
     * 看门狗已取消，调用方随后才可按退避新建下一条——同一时刻至多一条连接。
     */
    private suspend fun connectOnce(
        gen: Int,
        loopScope: CoroutineScope,
        connection: Connection
    ): String {
        synchronized(lock) {
            if (!running || generation != gen) throw CancellationException("通道已停止")
            current = connection
            opened = false
        }
        try {
            val (endpoint, ticket) = register()
            // 注册 HTTP 期间可能已被 stop/新一代取代，不能再建 socket。
            synchronized(lock) {
                if (!running || generation != gen || current !== connection) {
                    throw CancellationException("通道已停止")
                }
            }
            connection.lastFrameAtMs = System.currentTimeMillis()
            val socket = client.newWebSocket(
                Request.Builder()
                    .url("$endpoint/connect?ticket=${URLEncoder.encode(ticket, "UTF-8")}")
                    .build(),
                listener(gen, connection)
            )
            synchronized(lock) {
                if (running && generation == gen && current === connection) {
                    ws = socket
                } else {
                    runCatching { socket.cancel() }
                    throw CancellationException("通道已停止")
                }
            }
            val watchdog = loopScope.launch { watchdogLoop(gen, connection, socket) }
            try {
                return connection.closed.await()
            } finally {
                watchdog.cancel()
                synchronized(lock) {
                    if (ws === socket) ws = null
                    if (current === connection) opened = false
                }
                runCatching { socket.close(1000, "bye") }
            }
        } finally {
            synchronized(lock) {
                if (current === connection) {
                    current = null
                    opened = false
                }
            }
        }
    }

    private fun listener(gen: Int, connection: Connection) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isLive(gen, connection)) {
                runCatching { webSocket.cancel() }
                return
            }
            connection.openedAtMs = System.currentTimeMillis()
            connection.lastFrameAtMs = connection.openedAtMs
            synchronized(lock) {
                if (current === connection) opened = true
            }
            // 此前从不报 connected，状态永远停在「连接中」。
            if (isLive(gen, connection)) emitStatus("connected", null)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isLive(gen, connection)) return
            connection.lastFrameAtMs = System.currentTimeMillis()
            if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
            // 入站处理异常不能打死 OkHttp 读线程，也不能刷状态/日志。
            runCatching { handleFrame(connection, webSocket, text) }
                .onFailure { imBoundaryLog("DingTalkChannel", "钉钉帧处理失败", it) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
            connection.finish(
                if (reason.isNotBlank()) "连接已关闭：${reason.take(120)}"
                else "连接已关闭（$code）"
            )
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            runCatching { response?.close() }
            connection.finish((t.message ?: "连接断开").take(200))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connection.finish(
                if (reason.isNotBlank()) "连接已关闭：${reason.take(120)}"
                else "连接已关闭（$code）"
            )
        }
    }

    /**
     * 钉钉心跳是服务端主动发 SYSTEM ping、客户端回 pong（见 [handleFrame]），
     * 客户端不另发 ping。看门狗只兜半开连接：长时间无任何帧（含服务端 ping）
     * 判定假死，cancel 后走退避重连。阈值取宽松的 3 分钟，避免服务端 ping
     * 间隔较长时误杀正常连接。
     */
    private suspend fun watchdogLoop(gen: Int, connection: Connection, socket: WebSocket) {
        while (running && isLive(gen, connection)) {
            delay(WATCHDOG_CHECK_MS)
            if (!running || !isLive(gen, connection)) return
            if (System.currentTimeMillis() - connection.lastFrameAtMs > HEARTBEAT_TIMEOUT_MS) {
                connection.finish("钉钉心跳超时，正在重连")
                runCatching { socket.cancel() }
                return
            }
        }
    }

    /** 排重登记：返回 false 表示重复。有界 FIFO 淘汰最旧，不整表清空。 */
    private fun markSeen(id: String): Boolean = synchronized(seen) {
        if (!seen.add(id)) {
            false
        } else {
            while (seen.size > MAX_SEEN_IDS) {
                val eldest = seen.iterator().next()
                seen.remove(eldest)
            }
            true
        }
    }

    /** 状态去重：相同状态不重复上报，避免 StateFlow 高频更新拖卡全 UI。 */
    private fun emitStatus(state: String, detail: String?) {
        synchronized(statusLock) {
            val next = state to detail
            if (lastStatus == next) return
            lastStatus = next
            imIsolateCallback("DingTalkChannel", "钉钉状态回调失败") { onStatus(state, detail) }
        }
    }

    private fun isCurrent(gen: Int): Boolean = synchronized(lock) { generation == gen }

    private fun isLive(gen: Int, connection: Connection): Boolean =
        running && current === connection && isCurrent(gen)

    /**
     * 注册获取 ticket（90 秒有效，重连需重新注册）与服务端下发的 endpoint。
     * endpoint 只接受钉钉自有域名 wss 地址，异常时回退默认 host，
     * 不让注册响应把连接引到任意地址。
     */
    private suspend fun register(): Pair<String, String> {
        val body = JSONObject()
            .put("clientId", clientId)
            .put("clientSecret", clientSecret)
            .put("ua", "hulicode-android/1.0")
            .put("subscriptions", org.json.JSONArray().put(JSONObject()
                .put("type", "CALLBACK").put("topic", "/v1.0/im/bot/messages/get")))
        val request = Request.Builder()
            .url("$API_HOST/v1.0/gateway/connections/open")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return client.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) throw IOException("钉钉注册失败 HTTP ${response.code}: ${text.take(160)}")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("钉钉注册响应不是合法 JSON")
            val ticket = json.optString("ticket").takeIf { it.isNotBlank() }
                ?: throw IOException("钉钉注册响应缺少 ticket")
            val endpoint = json.optString("endpoint").trimEnd('/')
                .takeIf { isValidStreamEndpoint(it) } ?: WSS_HOST
            endpoint to ticket
        }
    }

    private fun handleFrame(connection: Connection, webSocket: WebSocket, text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = frame.optString("type")
        val topic = frame.optJSONObject("headers")?.optString("topic").orEmpty()
        val messageId = frame.optJSONObject("headers")?.optString("messageId").orEmpty()
        when (type) {
            "SYSTEM" -> {
                when (topic) {
                    "ping" -> {
                        // 服务端心跳：原样回 data 的 pong 应答。
                        val data = frame.optString("data")
                        webSocket.send(JSONObject()
                            .put("code", 200)
                            .put("headers", JSONObject().put("contentType", "application/json").put("messageId", messageId))
                            .put("message", "OK")
                            .put("data", data).toString())
                    }
                    "disconnect" -> {
                        // 服务端通知将断开（维护/新连接接管等）：主动结束本条连接，
                        // 由 connectLoop 按退避重新注册重连。此前只等 onClosed，
                        // 而循环根本没挂起、一直在新建 socket 互踢。
                        connection.finish("钉钉服务端通知断开，正在重连")
                        runCatching { webSocket.close(1000, "disconnect") }
                    }
                    else -> Unit
                }
            }
            "CALLBACK" -> {
                if (topic == "/v1.0/im/bot/messages/get") {
                    // data 是 JSON 字符串（也兼容对象形态）：此前只按对象取，
                    // 字符串形态下 optJSONObject 返回 null，消息会被整条丢弃。
                    val rawData = frame.opt("data")
                    val raw = when (rawData) {
                        is JSONObject -> rawData.toString()
                        is String -> rawData
                        else -> ""
                    }
                    parseMessage(raw)?.let { message ->
                        runCatching { onMessage(message) }
                            .onFailure { imBoundaryLog("DingTalkChannel", "钉钉消息回调失败", it) }
                    }
                    webSocket.send(JSONObject()
                        .put("code", 200)
                        .put("headers", JSONObject().put("contentType", "application/json").put("messageId", messageId))
                        .put("message", "OK")
                        .put("data", "{\"status\":\"SUCCESS\"}").toString())
                }
            }
            else -> Unit
        }
    }

    /**
     * sessionWebhook 按对端（conversationId:sender）绑定存储：此前是单个全局
     * lastWebhook，任何发送者（未授权亦可）发一条消息即可劫持后续全部回复的
     * 去向，且 webhook URL 未校验可指向内网（SSRF）。现在只接受钉钉自有域名
     * https 地址，且 sendText 只用目标对端自己的 webhook。
     */
    private val webhooksByTarget = ConcurrentHashMap<String, String>()

    private fun parseMessage(raw: String): IncomingMessage? {
        if (raw.isBlank()) return null
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val msgtype = data.optString("msgtype")
        val text = data.optJSONObject("text")?.optString("content").orEmpty()
        val msgId = data.optString("msgId")
        if (text.isBlank()) return null
        if (msgId.isNotBlank() && !markSeen("dingtalk:$msgId")) return null
        val conversationId = data.optString("conversationId")
        val sender = data.optString("senderStaffId")
        if (conversationId.isBlank() || sender.isBlank()) return null
        val userId = "dingtalk:$conversationId:$sender"
        val webhook = data.optString("sessionWebhook").orEmpty()
        // 未授权发送者也能触发映射写入：满额时只拒绝新增、绝不整表 clear，
        // 否则陌生人刷 257 条即可清掉所有者映射使回复通道 DoS。
        // 已有对端刷新自己的 webhook 不受满额影响。
        if (webhook.length <= 2048 && conversationId.length <= 256 && sender.length <= 256 &&
            isValidSessionWebhook(webhook) &&
            (webhooksByTarget.containsKey(userId) || webhooksByTarget.size < 256)
        ) {
            webhooksByTarget[userId] = webhook
        }
        return IncomingMessage(
            kind = ChannelKind.DINGTALK,
            userId = userId,
            text = text,
            messageId = msgId,
            isBot = sender.isNotBlank() && sender == data.optString("chatbotUserId")
        )
    }

    suspend fun sendText(target: String, text: String) {
        val webhook = webhooksByTarget[target]
            ?: throw IOException("钉钉回复失败：无可用 sessionWebhook")
        if (text.isBlank()) return
        if (!isValidSessionWebhook(webhook)) throw IOException("钉钉回复失败：webhook 不合法")
        val body = JSONObject().put("msgtype", "text").put("text", JSONObject().put("content", text))
        val request = Request.Builder()
            .url(webhook)
            .post(body.toString().toRequestBody(JSON))
            .build()
        // 不跟随重定向：钉钉域名 302 到内网同样是 SSRF。
        val noRedirect = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        noRedirect.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) {
                throw IOException("钉钉回复失败 HTTP ${response.code}: ${text.take(160)}")
            }
            val errcode = runCatching { JSONObject(text).optInt("errcode", 0) }.getOrDefault(0)
            if (errcode != 0) throw IOException("钉钉回复失败 errcode=$errcode: ${text.take(160)}")
        }
    }

    /** sessionWebhook 只接受钉钉自有域名 https（oapi.dingtalk.com 等）。 */
    private fun isValidSessionWebhook(url: String): Boolean = Companion.isValidSessionWebhook(url)

    companion object {
        private const val API_HOST = "https://api.dingtalk.com"
        private const val WSS_HOST = "wss://ws.dingtalk.com"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L

        /** 连接稳定存活达到此时长后断开，重连退避才重置。 */
        private const val STABLE_CONNECTION_MS = 60_000L
        private const val WATCHDOG_CHECK_MS = 30_000L
        private const val HEARTBEAT_TIMEOUT_MS = 180_000L
        private const val MAX_SEEN_IDS = 2_000

        /** 注册响应下发的 endpoint 只接受钉钉自有域名 wss。 */
        internal fun isValidStreamEndpoint(url: String): Boolean {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            if (uri.scheme != "wss") return false
            if (uri.userInfo != null) return false
            val host = uri.host?.lowercase().orEmpty()
            return host == "dingtalk.com" || host.endsWith(".dingtalk.com")
        }

        internal fun isValidSessionWebhook(url: String): Boolean {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            if (uri.scheme != "https") return false
            if (uri.userInfo != null) return false
            val host = uri.host?.lowercase().orEmpty()
            return host == "dingtalk.com" || host.endsWith(".dingtalk.com")
        }
    }
}
