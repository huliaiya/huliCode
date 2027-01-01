package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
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
import okio.ByteString
import org.json.JSONObject

/**
 * 飞书长连接通道：端点发现 → wss 连接 → pbbp2 二进制帧（protobuf 手工编解码）→ 事件 JSON。
 *
 * 无需公网回调。收 im.message.receive_v1 后交桥接层；回复走 tenant_access_token REST。
 *
 * 连接生命周期（与企业微信通道同口径，勿回退）：
 * 此前 connect() 建完 WebSocket 就立即返回，start() 的 while 循环在成功路径上
 * 没有任何挂起，于是每一次端点发现 HTTP 往返就新建一条 socket、旧的被 ws 字段
 * 覆盖永不关闭：连接互踢、线程/socket 泄漏、全应用卡顿，stop() 只能关最后一条。
 * 另外端点发现与 tenant token 都写成 `.use { it }` 先关 Response 再读 body，
 * 读已关闭的 body 会抛异常，通道实际连不上、回复也发不出。
 * 现在每条连接都挂起等待到真正断开（[Connection.closed]）才按指数退避重连，
 * 同一时刻至多一条连接；旧 generation 的回调一律过滤。
 */
class FeishuChannel(
    private val appId: String,
    private val appSecret: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    /** 一次连接尝试的句柄：closed 在断开/失败/心跳超时时完成一次。 */
    private class Connection {
        val closed = CompletableDeferred<String>()

        /** onOpen 时刻；0 表示尚未连上。稳定存活满 60 秒才重置退避。 */
        @Volatile var openedAtMs: Long = 0L
        @Volatile var lastFrameAtMs: Long = System.currentTimeMillis()
        @Volatile var serviceId: Long = 0L
        @Volatile var pingIntervalMs: Long = 120_000L

        fun finish(detail: String) {
            if (!closed.isCompleted) closed.complete(detail)
        }
    }

    /** 分片重组缓冲：有界，见 [handleDataFrame]。 */
    private class FragmentBuffer(val sum: Int) {
        val parts = mutableMapOf<Int, ByteArray>()
        val seenSeqs = mutableSetOf<Int>()
        var totalBytes: Long = 0L
        val createdAtMs: Long = System.currentTimeMillis()
    }

    private val lock = Any()
    private val statusLock = Any()
    private val fragmentsLock = Any()

    @Volatile private var running = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var opened = false
    @Volatile private var current: Connection? = null

    // 以下字段只在 lock 内读写。
    private var generation = 0
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    private var lastStatus: Pair<String, String?>? = null

    private val fragments = LinkedHashMap<String, FragmentBuffer>()

    /** message_id 排重，有界 FIFO：满额淘汰最旧，不整表清空（防刷屏后重复处理）。 */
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
        synchronized(fragmentsLock) { fragments.clear() }
        synchronized(seen) { seen.clear() }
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
                imBoundaryLog("FeishuChannel", "飞书连接失败，退避重连", e)
                (e.message ?: "连接失败").take(200)
            }
            if (!running || !isCurrent(gen)) break
            // 连接稳定存活足够久才重置退避：连上立刻被踢/断开的抖动连接
            // 不能把退避打回 1 秒形成高频端点发现与互踢。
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
     * 端点发现 + 建立一条连接并挂起到它结束。返回前保证 socket 已关闭、
     * 心跳已取消，调用方随后才可按退避新建下一条——同一时刻至多一条连接。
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
            val url = discoverEndpoint(connection)
            // 端点发现 HTTP 期间可能已被 stop/新一代取代，不能再建 socket。
            synchronized(lock) {
                if (!running || generation != gen || current !== connection) {
                    throw CancellationException("通道已停止")
                }
            }
            connection.lastFrameAtMs = System.currentTimeMillis()
            val socket = client.newWebSocket(
                Request.Builder().url(url).build(),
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
            val heartbeat = loopScope.launch { heartbeatLoop(gen, connection, socket) }
            try {
                return connection.closed.await()
            } finally {
                heartbeat.cancel()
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
            synchronized(fragmentsLock) { fragments.clear() }
        }
    }

    /** 端点发现：响应体必须在 use 块内读完（此前先关 Response 再读，必抛异常）。 */
    private suspend fun discoverEndpoint(connection: Connection): String {
        val request = Request.Builder()
            .url("https://open.feishu.cn/callback/ws/endpoint")
            .post(JSONObject().put("AppID", appId).put("AppSecret", appSecret).toString().toRequestBody(JSON))
            .build()
        return client.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) throw IOException("飞书端点发现失败 HTTP ${response.code}")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("飞书端点响应不是合法 JSON")
            if (json.optInt("code", 0) != 0) throw IOException("飞书端点发现失败：${json.optString("msg")}")
            val data = json.optJSONObject("data") ?: throw IOException("飞书端点响应缺少 data")
            val url = data.optString("URL").takeIf { it.isNotBlank() }
                ?: throw IOException("飞书端点响应缺少 URL")
            if (!url.startsWith("wss://")) throw IOException("飞书端点 URL 不是 wss")
            connection.serviceId =
                url.substringAfter("service_id=", "").substringBefore('&').toLongOrNull() ?: 0L
            data.optJSONObject("ClientConfig")?.optLong("PingInterval", 0L)
                ?.takeIf { it > 0L }
                ?.let { connection.pingIntervalMs = clampPingIntervalMs(it) }
            url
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
            if (isLive(gen, connection)) emitStatus("connected", null)
            // 连接后立即发一帧协议 ping（此前在 onOpen 前发、且从不报 connected，
            // 状态永远停在「连接中」）。
            val pingSent = runCatching {
                webSocket.send(ByteString.of(*controlFrame("ping", connection.serviceId)))
            }.onFailure { imBoundaryLog("FeishuChannel", "飞书 ping 发送抛错", it) }
                .getOrDefault(false)
            if (!pingSent) {
                connection.finish("飞书 ping 发送失败")
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!isLive(gen, connection)) return
            connection.lastFrameAtMs = System.currentTimeMillis()
            if (bytes.size > IM_BRIDGE_MAX_RESPONSE_BYTES) return
            // 入站处理异常不能打死 OkHttp 读线程，也不能刷状态/日志。
            runCatching { handleFrame(connection, webSocket, bytes.toByteArray()) }
                .onFailure { imBoundaryLog("FeishuChannel", "飞书帧处理失败", it) }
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

    private fun handleFrame(connection: Connection, socket: WebSocket, bytes: ByteArray) {
        val frame = runCatching { decodeFrame(bytes) }.getOrNull() ?: return
        if (frame.method == 0) {
            // CONTROL 帧：pong 里带服务端要求的 ping 间隔（秒），钳制后采用，
            // 防服务端异常值（0/极小）把 ping 打成忙等刷屏。
            val type = frame.headers.firstOrNull { it.key == "type" }?.value.orEmpty()
            if (type == "pong") {
                runCatching {
                    JSONObject(String(frame.payload, Charsets.UTF_8))
                        .optJSONObject("ping_interval")?.optLong("interval", 0L)
                        ?.takeIf { it > 0L }
                        ?.let { connection.pingIntervalMs = clampPingIntervalMs(it) }
                }
            }
            return
        }
        // DATA 帧：event
        val type = frame.headers.firstOrNull { it.key == "type" }?.value.orEmpty()
        if (type != "event") return
        handleDataFrame(socket, frame)
    }

    /**
     * 事件帧处理 + ACK。分片重组有界：sum/分片数/总字节/待重组条目数/存活时长
     * 全部封顶，异常分片直接丢弃并 ACK，避免服务端无限重试与内存被撑爆
     * （此前 fragments 无界且不清理，恶意/异常分片可一直堆积）。
     * ACK 用帧头 message_id、发回同一条 socket；重复/非文本/空内容也 ACK，
     * 否则服务端会反复重投（此前这些路径不 ACK）。
     */
    private fun handleDataFrame(socket: WebSocket, frame: Frame) {
        val messageId = frame.headers.firstOrNull { it.key == "message_id" }?.value.orEmpty()
        val sum = frame.headers.firstOrNull { it.key == "sum" }?.value?.toIntOrNull() ?: 1
        val seq = frame.headers.firstOrNull { it.key == "seq" }?.value?.toIntOrNull() ?: 0
        if (sum <= 1) {
            try {
                handleEvent(String(frame.payload, Charsets.UTF_8))
            } finally {
                ack(socket, messageId)
            }
            return
        }
        if (messageId.isBlank() || sum > MAX_FRAGMENTS || seq < 0 || seq > sum) {
            ack(socket, messageId)
            return
        }
        var merged: ByteArray? = null
        var drop = false
        synchronized(fragmentsLock) {
            val now = System.currentTimeMillis()
            val iterator = fragments.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value.createdAtMs > FRAGMENT_TTL_MS) iterator.remove()
            }
            val existing = fragments[messageId]
            if (existing == null && fragments.size >= MAX_PENDING_FRAGMENT_MESSAGES) {
                // 待重组已满：丢弃新分片不 ACK，服务端稍后重投仍有机会。
                return
            }
            val buffer = existing ?: FragmentBuffer(sum).also { fragments[messageId] = it }
            if (buffer.sum != sum) {
                fragments.remove(messageId)
                drop = true
            } else if (seq in buffer.seenSeqs) {
                // 同一分片重投（含 seq=0）：忽略，不重复计数。
            } else {
                buffer.seenSeqs.add(seq)
                buffer.parts[seq] = frame.payload
                buffer.totalBytes += frame.payload.size
                if (buffer.totalBytes > IM_BRIDGE_MAX_RESPONSE_BYTES) {
                    fragments.remove(messageId)
                    drop = true
                } else if (buffer.parts.size >= sum) {
                    fragments.remove(messageId)
                    val out = java.io.ByteArrayOutputStream(buffer.totalBytes.toInt())
                    for (part in buffer.parts.entries.sortedBy { it.key }) out.write(part.value)
                    merged = out.toByteArray()
                }
            }
        }
        if (drop) {
            ack(socket, messageId)
            return
        }
        val payload = merged ?: return
        try {
            handleEvent(String(payload, Charsets.UTF_8))
        } finally {
            ack(socket, messageId)
        }
    }

    /** 3 秒内 ACK：同帧结构 + {"code":200}，发回收到事件的那条 socket。 */
    private fun ack(socket: WebSocket, messageId: String) {
        if (messageId.isBlank()) return
        runCatching {
            socket.send(
                ByteString.of(
                    *dataFrame(
                        messageId, "event", 1, 1,
                        JSONObject().put("code", 200).toString().toByteArray(Charsets.UTF_8)
                    )
                )
            )
        }
    }

    private fun handleEvent(payload: String) {
        val event = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val header = event.optJSONObject("header") ?: return
        if (header.optString("event_type") != "im.message.receive_v1") return
        val message = event.optJSONObject("event")?.optJSONObject("message") ?: return
        val chatId = message.optString("chat_id")
        val senderObj = event.optJSONObject("event")?.optJSONObject("sender")
        val sender = senderObj?.optJSONObject("sender_id") ?: return
        val openId = sender.optString("open_id").ifBlank { sender.optString("user_id") }
        val content = if (message.optString("message_type") == "text") {
            runCatching { JSONObject(message.optString("content")).optString("text") }.getOrNull().orEmpty()
        } else ""
        val messageId = message.optString("message_id")
        if (messageId.isNotBlank() && !markSeen("feishu:$messageId")) return
        if (content.isBlank()) return
        runCatching {
            onMessage(
                IncomingMessage(
                    kind = ChannelKind.FEISHU,
                    userId = "feishu:$chatId:$openId",
                    text = content,
                    messageId = messageId,
                    isBot = senderObj.optString("sender_type") == "app"
                )
            )
        }.onFailure { imBoundaryLog("FeishuChannel", "飞书消息回调失败", it) }
    }

    /**
     * 飞书协议心跳：按服务端 ClientConfig/pong 给的间隔发 CONTROL ping 帧。
     * 长时间无任何帧（含 pong）判定半开连接，cancel 后走退避重连，
     * 不再靠一条假死的 socket 占着「已连接」。
     */
    private suspend fun heartbeatLoop(gen: Int, connection: Connection, socket: WebSocket) {
        while (running && isLive(gen, connection)) {
            delay(connection.pingIntervalMs)
            if (!running || !isLive(gen, connection)) return
            val timeoutMs = connection.pingIntervalMs * 2 + HEARTBEAT_GRACE_MS
            if (System.currentTimeMillis() - connection.lastFrameAtMs > timeoutMs) {
                connection.finish("飞书心跳超时，正在重连")
                runCatching { socket.cancel() }
                return
            }
            if (!socket.send(ByteString.of(*controlFrame("ping", connection.serviceId)))) {
                connection.finish("飞书 ping 发送失败")
                return
            }
        }
    }

    private fun clampPingIntervalMs(seconds: Long): Long =
        (seconds * 1000L).coerceIn(MIN_PING_INTERVAL_MS, MAX_PING_INTERVAL_MS)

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
            imIsolateCallback("FeishuChannel", "飞书状态回调失败") { onStatus(state, detail) }
        }
    }

    private fun isCurrent(gen: Int): Boolean = synchronized(lock) { generation == gen }

    private fun isLive(gen: Int, connection: Connection): Boolean =
        running && current === connection && isCurrent(gen)

    suspend fun sendText(target: String, text: String) {
        val chatId = target.removePrefix("feishu:").substringBefore(':').ifBlank { target }
        val token = tenantToken()
        val body = JSONObject()
            .put("receive_id", chatId)
            .put("msg_type", "text")
            .put("content", JSONObject().put("text", text).toString())
        val request = Request.Builder()
            .url("https://open.feishu.cn/open-apis/im/v1/messages?receive_id_type=chat_id")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) {
                throw IOException("飞书发送失败 HTTP ${response.code}: ${text.take(160)}")
            }
            val code = runCatching { JSONObject(text).optInt("code", 0) }.getOrDefault(0)
            if (code != 0) throw IOException("飞书发送失败 code=$code: ${text.take(160)}")
        }
    }

    @Volatile private var tenantTokenCache: String? = null
    @Volatile private var tenantTokenAt = 0L
    @Volatile private var tenantTokenTtlMs = 7_000_000L

    private suspend fun tenantToken(): String {
        val cached = tenantTokenCache
        if (cached != null && System.currentTimeMillis() - tenantTokenAt < tenantTokenTtlMs) return cached
        val body = JSONObject().put("app_id", appId).put("app_secret", appSecret)
        val request = Request.Builder()
            .url("https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal")
            .post(body.toString().toRequestBody(JSON))
            .build()
        // 响应体在 use 块内读完（此前先关 Response 再读，必抛异常，回复发不出）。
        val json = client.newCall(request).await().use { response ->
            val parsed = runCatching { JSONObject(response.readBoundedText()) }.getOrNull()
                ?: throw IOException("飞书 token 响应不是合法 JSON")
            if (!response.isSuccessful) throw IOException("飞书 token 失败 HTTP ${response.code}")
            parsed
        }
        if (json.optInt("code", 0) != 0) throw IOException("飞书 token 失败：${json.optString("msg")}")
        val token = json.optString("tenant_access_token").takeIf { it.isNotBlank() }
            ?: throw IOException("飞书 token 响应缺少 tenant_access_token")
        val expireSeconds = json.optLong("expire", 0L)
        tenantTokenTtlMs = if (expireSeconds > 60L) {
            ((expireSeconds - 30L) * 1000L).coerceIn(30_000L, 7_000_000L)
        } else {
            60_000L
        }
        tenantTokenCache = token
        tenantTokenAt = System.currentTimeMillis()
        return token
    }

    // ── pbbp2 protobuf 手工编解码（仅 Frame/Header 两个 message） ────────────

    private fun controlFrame(type: String, service: Long): ByteArray {
        val frame = Frame(seq = 0, logId = 0, service = service.toInt(), method = 0,
            headers = listOf(Header("type", type)), payload = ByteArray(0))
        return encodeFrame(frame)
    }

    private fun dataFrame(messageId: String, type: String, seq: Int, sum: Int, payload: ByteArray): ByteArray {
        val frame = Frame(seq = 0, logId = 0, service = 0, method = 1,
            headers = listOf(Header("type", type), Header("message_id", messageId), Header("seq", seq.toString()), Header("sum", sum.toString())),
            payload = payload)
        return encodeFrame(frame)
    }

    private fun encodeFrame(frame: Frame): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        writeVarint(out, frame.seq); writeVarint(out, frame.logId)
        writeVarint(out, frame.service.toLong()); writeVarint(out, frame.method.toLong())
        // headers (field 5, repeated message)
        for (header in frame.headers) {
            out.write(0x2A)  // field 5, wire type 2
            val headerBytes = encodeHeader(header)
            writeVarint(out, headerBytes.size.toLong())
            out.write(headerBytes)
        }
        // payload (field 8)
        if (frame.payload.isNotEmpty()) {
            out.write(0x42)  // field 8, wire type 2
            writeVarint(out, frame.payload.size.toLong())
            out.write(frame.payload)
        }
        return out.toByteArray()
    }

    private fun encodeHeader(header: Header): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        // key (field 1)
        out.write(0x0A)
        val keyBytes = header.key.toByteArray(Charsets.UTF_8)
        writeVarint(out, keyBytes.size.toLong()); out.write(keyBytes)
        // value (field 2)
        out.write(0x12)
        val valueBytes = header.value.toByteArray(Charsets.UTF_8)
        writeVarint(out, valueBytes.size.toLong()); out.write(valueBytes)
        return out.toByteArray()
    }

    private data class Frame(val seq: Long, val logId: Long, val service: Int, val method: Int,
                            val headers: List<Header>, val payload: ByteArray)
    private data class Header(val key: String, val value: String)

    private fun decodeFrame(bytes: ByteArray): Frame {
        var pos = 0
        var seq = 0L; var logId = 0L; var service = 0; var method = 0
        val headers = mutableListOf<Header>()
        var payload = ByteArray(0)
        while (pos < bytes.size) {
            val tag = readVarint(bytes, pos)
            pos = tag.second
            val field = tag.first shr 3
            val wire = tag.first and 0x7
            when (field) {
                1 -> { val v = readVarint(bytes, pos); seq = v.first.toLong(); pos = v.second }
                2 -> { val v = readVarint(bytes, pos); logId = v.first.toLong(); pos = v.second }
                3 -> { val v = readVarint(bytes, pos); service = v.first.toInt(); pos = v.second }
                4 -> { val v = readVarint(bytes, pos); method = v.first.toInt(); pos = v.second }
                5 -> {
                    val len = readVarint(bytes, pos); pos = len.second
                    require(len.first >= 0 && pos + len.first <= bytes.size) { "飞书帧 header 越界" }
                    val headerBytes = bytes.copyOfRange(pos, pos + len.first)
                    pos += len.first
                    headers += decodeHeader(headerBytes)
                }
                8 -> {
                    val len = readVarint(bytes, pos); pos = len.second
                    require(len.first >= 0 && pos + len.first <= bytes.size) { "飞书帧 payload 越界" }
                    payload = bytes.copyOfRange(pos, pos + len.first)
                    pos += len.first
                }
                else -> { pos = skip(bytes, pos, wire) }
            }
        }
        return Frame(seq, logId, service, method, headers, payload)
    }

    private fun decodeHeader(bytes: ByteArray): Header {
        var pos = 0
        var key = ""; var value = ""
        while (pos < bytes.size) {
            val tag = readVarint(bytes, pos); pos = tag.second
            val field = tag.first shr 3; val wire = tag.first and 0x7
            when (field) {
                1 -> { val len = readVarint(bytes, pos); pos = len.second; key = String(bytes, pos, len.first, Charsets.UTF_8); pos += len.first }
                2 -> { val len = readVarint(bytes, pos); pos = len.second; value = String(bytes, pos, len.first, Charsets.UTF_8); pos += len.first }
                else -> { pos = skip(bytes, pos, wire) }
            }
        }
        return Header(key, value)
    }

    private fun readVarint(bytes: ByteArray, pos: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var p = pos
        while (p < bytes.size) {
            val b = bytes[p].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            p++
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 28) break
        }
        return result to p
    }

    private fun writeVarint(out: java.io.ByteArrayOutputStream, value: Long) {
        var v = value
        while (v > 0x7F) { out.write(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
        out.write(v.toInt())
    }

    private fun skip(bytes: ByteArray, pos: Int, wire: Int): Int {
        if (wire == 0) {
            val v = readVarint(bytes, pos)
            return v.second
        }
        val len = readVarint(bytes, pos)
        return len.second + len.first
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L

        /** 连接稳定存活达到此时长后断开，重连退避才重置。 */
        const val STABLE_CONNECTION_MS = 60_000L
        const val DEFAULT_PING_INTERVAL_MS = 120_000L
        const val MIN_PING_INTERVAL_MS = 10_000L
        const val MAX_PING_INTERVAL_MS = 300_000L
        const val HEARTBEAT_GRACE_MS = 30_000L
        const val MAX_SEEN_IDS = 2_000
        const val MAX_FRAGMENTS = 64
        const val MAX_PENDING_FRAGMENT_MESSAGES = 64
        const val FRAGMENT_TTL_MS = 60_000L
    }
}
