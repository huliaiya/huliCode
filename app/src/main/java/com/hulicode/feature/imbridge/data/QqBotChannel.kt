package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.InboundAttachment
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject


/**
 * 连接代次注册表：同一时刻只有最新一代的当前连接是「活」的。
 * 旧 socket 的迟到回调（onMessage/onClosed/onFailure）凭代次+实例
 * 双重校验被识别为过期，绝不能改新连接的 session/心跳/状态。
 * stop/start 快速重启、服务端踢线后重连都走这里隔离。
 */
internal class ConnectionGeneration<T> {
    private val lock = Any()
    private var generation = 0L
    private var current: T? = null

    /** 开启新一代并清掉当前连接，返回新代次号。 */
    fun nextGeneration(): Long = synchronized(lock) {
        generation += 1
        current = null
        generation
    }

    fun generation(): Long = synchronized(lock) { generation }

    /** 仅当 [gen] 仍是当前代次时登记为当前连接（同代重连替换上一条）。 */
    fun register(gen: Long, value: T): Boolean = synchronized(lock) {
        if (gen != generation) false else {
            current = value
            true
        }
    }

    fun isLive(gen: Long, value: T): Boolean = synchronized(lock) {
        gen == generation && current === value
    }

    fun currentValue(): T? = synchronized(lock) { current }

    /** 只清自己：旧连接收尾不能把新连接的登记清掉。 */
    fun clearIfCurrent(value: T): Boolean = synchronized(lock) {
        if (current === value) {
            current = null
            true
        } else {
            false
        }
    }
}

/** 单飞闸门：心跳超时/服务端要求重连/断开回调竞速时只有第一个能触发重连收尾。 */
internal class SingleFlightGate {
    private val entered = AtomicBoolean(false)
    fun tryEnter(): Boolean = entered.compareAndSet(false, true)
}

/** QQ 网关心跳看守判定：超过两个心跳周期加宽限仍无 op=11 ACK 即判定半开连接。 */
internal object QqHeartbeatPolicy {
    fun timeoutMs(intervalMs: Long): Long = intervalMs.coerceAtLeast(1_000L) * 2 + 5_000L

    fun isTimedOut(nowMs: Long, lastAckAtMs: Long, intervalMs: Long): Boolean =
        lastAckAtMs > 0L && nowMs - lastAckAtMs > timeoutMs(intervalMs)
}

/** QQ 官方机器人通道：AppID + AppSecret 换 token，WebSocket 网关收发私聊消息。 */
class QqBotChannel(
    private val appId: String,
    private val appSecret: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private data class AccessToken(val value: String, val expiresAt: Long)

    /**
     * 一条连接的全部状态都挂在自己身上（session/seq/心跳/ACK 时刻），
     * 不再用通道级共享字段：旧连接迟到事件即使漏过代次校验，
     * 也只能改自己这份状态，污染不到新连接。
     */
    private class Connection(val generation: Long, val token: String, val scope: CoroutineScope) {
        val closed = CompletableDeferred<Unit>()
        /** 终局收尾单飞：心跳超时、op=7/9、onClosed/onFailure 只有第一个生效。 */
        val terminalGate = SingleFlightGate()
        val identifyGate = SingleFlightGate()
        @Volatile var socket: WebSocket? = null
        @Volatile var sessionId: String? = null
        @Volatile var seq: Long? = null
        @Volatile var everReady: Boolean = false
        @Volatile var lastAckAtMs: Long = 0L
        @Volatile var heartbeatJob: Job? = null

        fun finish() {
            if (!closed.isCompleted) closed.complete(Unit)
        }
    }

    @Volatile private var token: AccessToken? = null
    private val tokenStateLock = Any()
    @Volatile private var running = false
    private val generations = ConnectionGeneration<Connection>()
    private val statusLock = Any()
    private val lock = Any()
    @Volatile private var scope: CoroutineScope? = null
    private val seqByMsgId = ConcurrentHashMap<String, Int>()
    private val seenMessageIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val tokenMutex = Mutex()
    @Volatile var selfId: String = ""
        private set
    @Volatile var botName: String = ""
        private set

    fun isConnected(): Boolean {
        val connection = generations.currentValue() ?: return false
        return running && connection.socket != null && connection.sessionId != null
    }

    private fun isLive(connection: Connection): Boolean =
        running && generations.isLive(connection.generation, connection)

    /** 状态上报带代次校验并与 stop 串行：旧代次状态不能覆盖 stopped/新连接状态。 */
    private fun emitStatus(generation: Long, state: String, detail: String?) {
        synchronized(statusLock) {
            if (generations.generation() != generation) return
            imIsolateCallback("QqBotChannel", "QQ 状态回调失败") { onStatus(state, detail) }
        }
    }

    fun start() {
        val gen: Long
        val newScope: CoroutineScope
        synchronized(lock) {
            if (running) return
            running = true
            gen = generations.nextGeneration()
            selfId = ""
            botName = ""
            newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
            scope = newScope
        }
        newScope.launch { connectLoop(gen, newScope) }
    }

    fun stop() {
        val connection: Connection?
        val oldScope: CoroutineScope?
        synchronized(lock) {
            running = false
            connection = generations.currentValue()
            generations.nextGeneration()
            selfId = ""
            botName = ""
            oldScope = scope
            scope = null
        }
        connection?.heartbeatJob?.cancel()
        // cancel 立即释放旧 socket，不等关闭握手；其迟到回调已被代次隔离。
        runCatching { connection?.socket?.cancel() }
        connection?.finish()
        oldScope?.cancel()
        synchronized(statusLock) {
            imIsolateCallback("QqBotChannel", "QQ 状态回调失败") { onStatus("stopped", null) }
        }
    }

    private suspend fun connectLoop(gen: Long, loopScope: CoroutineScope) {
        // 退避是本代循环的局部状态：旧代 READY/断开不能重置新代退避。
        var backoffMs = 2_000L
        while (running && generations.generation() == gen) {
            emitStatus(gen, "connecting", null)
            var connection: Connection? = null
            try {
                val currentToken = ensureToken()
                if (!running || generations.generation() != gen) break
                val gateway = fetchGateway(currentToken)
                if (!running || generations.generation() != gen) break
                val conn = Connection(gen, currentToken, loopScope)
                connection = conn
                if (!generations.register(gen, conn)) break
                val ws = client.newWebSocket(
                    Request.Builder().url(gateway).build(),
                    listenerFor(conn)
                )
                conn.socket = ws
                if (!isLive(conn)) {
                    // 建连期间已被 stop/新一代取代：这条 socket 不能留。
                    runCatching { ws.cancel() }
                    break
                }
                conn.closed.await()
                if (conn.everReady) backoffMs = 2_000L
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                imBoundaryLog("QqBotChannel", "QQ 连接失败，退避重连", e)
                if (running && generations.generation() == gen) {
                    emitStatus(gen, "error", (e.message ?: "连接失败").take(200))
                }
            } finally {
                // 本条连接收尾后才进入退避新建下一条（重连单飞）：
                // 先停心跳、关旧 socket、只清自己的登记，旧 socket
                // 未关干净前绝不新建，避免同账号双连接互踢。
                connection?.let { conn ->
                    conn.heartbeatJob?.cancel()
                    conn.heartbeatJob = null
                    conn.sessionId = null
                    generations.clearIfCurrent(conn)
                    runCatching { conn.socket?.cancel() }
                }
            }
            if (!running || generations.generation() != gen) break
            val wait = backoffMs
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            delay(wait)
        }
    }

    private fun listenerFor(connection: Connection): WebSocketListener =
        object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isLive(connection)) return
                if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
                runCatching { handlePayload(connection, webSocket, text) }
                    .onFailure { imBoundaryLog("QqBotChannel", "QQ 载荷处理失败", it) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { onTerminal(connection, null) }
                    .onFailure { imBoundaryLog("QqBotChannel", "QQ 连接终局处理失败", it) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                imBoundaryLog("QqBotChannel", "QQ WebSocket 失败", t)
                runCatching { response?.close() }
                runCatching { onTerminal(connection, (t.message ?: "连接断开").take(200)) }
                    .onFailure { imBoundaryLog("QqBotChannel", "QQ 连接终局处理失败", it) }
            }
        }

    /**
     * 连接终局（断开/失败/心跳超时/服务端要求重连）统一入口：
     * 单飞闸门保证只有第一个终局事件改状态、关 socket；
     * 过期代次的终局只关自己的 socket、完成自己的等待，
     * 不碰新连接的 session/心跳/状态。
     */
    private fun onTerminal(connection: Connection, detail: String?, graceful: Boolean = false) {
        if (connection.terminalGate.tryEnter()) {
            connection.heartbeatJob?.cancel()
            connection.sessionId = null
            if (detail != null && isLive(connection)) {
                emitStatus(connection.generation, "disconnected", detail)
            }
            runCatching {
                if (graceful) connection.socket?.close(1000, "reconnect")
                else connection.socket?.cancel()
            }
        }
        connection.finish()
    }

    private fun handlePayload(connection: Connection, ws: WebSocket, raw: String) {
        if (!isLive(connection)) return
        val payload = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (payload.has("s")) connection.seq = payload.optLong("s")
        when (payload.optInt("op", -1)) {
            10 -> {
                // 同一条连接重复 Hello 不重复鉴权/不叠心跳。
                if (!connection.identifyGate.tryEnter()) return
                val interval = payload.optJSONObject("d")?.optLong("heartbeat_interval", 30_000L) ?: 30_000L
                startHeartbeat(connection, ws, interval.coerceAtLeast(5_000L))
                val identify = JSONObject()
                    .put("op", 2)
                    .put(
                        "d",
                        JSONObject()
                            .put("token", "QQBot ${connection.token}")
                            .put("intents", 1 shl 25)
                            .put("shard", JSONArray().put(0).put(1))
                            .put(
                                "properties",
                                JSONObject().put("\$os", "android").put("\$browser", "hulicode").put("\$device", "hulicode")
                            )
                    )
                if (!ws.send(identify.toString())) {
                    onTerminal(connection, "鉴权帧发送失败，正在重连")
                }
            }
            11 -> connection.lastAckAtMs = System.currentTimeMillis()
            7, 9 -> {
                val op = payload.optInt("op")
                // 网关拒绝鉴权：缓存的 token 已在服务端失效，丢弃缓存让重连循环重新换取，
                // 否则会拿着同一个失效 token 无限重试（AppSecret 修正后也无法自愈）。
                // 只丢弃本条连接用的那个 token，旧连接不能清掉新连接刚换的新 token。
                if (op == 9) invalidateToken(connection.token)
                onTerminal(
                    connection,
                    if (op == 9) "鉴权失败，已重新获取 token" else "服务端要求重连",
                    graceful = true
                )
            }
            0 -> {
                val type = payload.optString("t")
                val data = payload.optJSONObject("d") ?: return
                when (type) {
                    "READY" -> {
                        if (!isLive(connection)) return
                        connection.sessionId = data.optString("session_id").ifBlank { "ready" }
                        connection.everReady = true
                        val user = data.optJSONObject("user")
                        selfId = user?.optString("id").orEmpty()
                        botName = user?.optString("username").orEmpty()
                        emitStatus(connection.generation, "connected", null)
                    }
                    "RESUMED" -> {
                        if (!isLive(connection)) return
                        if (connection.sessionId == null) connection.sessionId = "resumed"
                        connection.everReady = true
                        emitStatus(connection.generation, "connected", null)
                    }
                    "C2C_MESSAGE_CREATE" -> {
                        if (isLive(connection)) handleC2CMessage(data)
                    }
                }
            }
        }
    }

    private fun handleC2CMessage(data: JSONObject) {
        val author = data.optJSONObject("author")
        val userId = author?.optString("user_openid").orEmpty().ifBlank { author?.optString("id").orEmpty() }
        val text = data.optString("content").trim()
        val attachments = parseAttachments(data.optJSONArray("attachments"))
        if (userId.isBlank() || (text.isBlank() && attachments.isEmpty())) return
        val msgId = data.optString("id").takeIf { it.isNotBlank() }
        if (msgId != null) {
            if (seenMessageIds.size > 2000) seenMessageIds.clear()
            if (!seenMessageIds.add(msgId)) return
        }
        onMessage(
            IncomingMessage(
                kind = ChannelKind.QQ,
                userId = userId,
                text = text,
                attachments = attachments,
                messageId = data.optString("id").takeIf { it.isNotBlank() },
                isBot = author?.optBoolean("bot") == true ||
                    (selfId.isNotBlank() && userId == selfId)
            )
        )
    }

    private fun parseAttachments(raw: JSONArray?): List<InboundAttachment> {
        if (raw == null) return emptyList()
        val list = mutableListOf<InboundAttachment>()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
            val contentType = item.optString("content_type").ifBlank { item.optString("contentType") }.lowercase()
            val name = item.optString("filename").takeIf { it.isNotBlank() } ?: run {
                val guessed = attachmentKindFor("", contentType)
                when (guessed) {
                    AttachmentKind.IMAGE -> "image-${System.currentTimeMillis()}.png"
                    AttachmentKind.VIDEO -> "video-${System.currentTimeMillis()}.mp4"
                    AttachmentKind.FILE -> "file-${System.currentTimeMillis()}"
                }
            }
            val kind = attachmentKindFor(name, contentType)
            list += InboundAttachment(
                kind = kind,
                name = name,
                url = url,
                size = item.optLong("size", 0L)
            )
        }
        return list
    }

    /**
     * 心跳+看守合一（每条连接至多一个）：按 interval 发 op=1，
     * op=11 回 ACK 刷新 lastAckAtMs；超过两个周期加宽限无 ACK
     * 判定半开连接，经 [onTerminal] 单飞触发重连并关旧 socket。
     * 此前只发心跳不看 ACK、send 返回值也忽略，半开连接永远
     * 显示已连接、消息石沉大海。
     */
    private fun startHeartbeat(connection: Connection, ws: WebSocket, intervalMs: Long) {
        synchronized(connection) {
            if (connection.heartbeatJob?.isActive == true) return
            connection.lastAckAtMs = System.currentTimeMillis()
            connection.heartbeatJob = connection.scope.launch {
                var nextSendAtMs = System.currentTimeMillis() + intervalMs
                while (isActive && isLive(connection)) {
                    val now = System.currentTimeMillis()
                    if (QqHeartbeatPolicy.isTimedOut(now, connection.lastAckAtMs, intervalMs)) {
                        onTerminal(connection, "心跳超时，正在重连")
                        return@launch
                    }
                    if (now >= nextSendAtMs) {
                        val payload = JSONObject().put("op", 1)
                            .put("d", connection.seq ?: JSONObject.NULL)
                        if (!ws.send(payload.toString())) {
                            onTerminal(connection, "心跳发送失败，正在重连")
                            return@launch
                        }
                        nextSendAtMs = now + intervalMs
                    }
                    // 看守粒度细于心跳周期，超时能及时发现；上限 5 秒防忙等。
                    val tickMs = (intervalMs / 4).coerceIn(250L, 5_000L)
                    delay(minOf(tickMs, (nextSendAtMs - System.currentTimeMillis()).coerceAtLeast(50L)))
                }
            }
        }
    }

    private suspend fun ensureToken(force: Boolean = false): String = tokenMutex.withLock {
        ensureTokenLocked(force)
    }

    private suspend fun ensureTokenLocked(force: Boolean = false): String {
        val cached = synchronized(tokenStateLock) { token }
        if (!force && cached != null && System.currentTimeMillis() < cached.expiresAt - 60_000L) {
            return cached.value
        }
        if (appId.isBlank() || appSecret.isBlank()) throw IOException("请先填写 AppID 与 AppSecret")
        val body = JSONObject().put("appId", appId.trim()).put("clientSecret", appSecret.trim())
        val response = client.newCall(
            Request.Builder()
                .url("$API_BASE/app/getAppAccessToken")
                .post(body.toString().toRequestBody(JSON))
                .build()
        ).await()
        response.use {
            val text = it.readBoundedText()
            if (!it.isSuccessful) throw IOException("获取 token 失败 HTTP ${it.code}: ${text.take(200)}")
            val data = runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("token 响应不是合法 JSON")
            val value = data.optString("access_token")
            if (value.isBlank()) throw IOException(data.optString("message").ifBlank { "响应中没有 access_token" })
            val ttl = data.optLong("expires_in", 7200L).coerceAtLeast(60L) * 1000L
            synchronized(tokenStateLock) {
                token = AccessToken(value, System.currentTimeMillis() + ttl)
            }
            return value
        }
    }

    /**
     * 丢弃缓存的 access token；鉴权拒绝与 401 都调它，保证失效后能自愈换新。
     * 传 [expected] 时只丢弃那一个值：旧连接/旧请求的 401 不能把
     * 新连接刚换好的新 token 一并清掉。
     */
    private fun invalidateToken(expected: String? = null) {
        synchronized(tokenStateLock) {
            if (expected == null || token?.value == expected) token = null
        }
    }

    private suspend fun fetchGateway(tokenValue: String): String {
        val response = client.newCall(
            Request.Builder()
                .url("$API_BASE/gateway")
                .header("Authorization", "QQBot $tokenValue")
                .get()
                .build()
        ).await()
        response.use {
            val text = it.readBoundedText()
            if (it.code == 401) {
                // token 已在服务端失效（过期/被吊销/密钥轮换）：丢弃缓存让 connectLoop 重新换取，
                // 否则重连循环会拿着同一个失效 token 无限失败。
                invalidateToken(tokenValue)
                throw IOException("token 已失效，正在重新获取")
            }
            if (!it.isSuccessful) throw IOException("获取网关失败 HTTP ${it.code}: ${text.take(200)}")
            val url = runCatching { JSONObject(text).optString("url") }.getOrNull()
            if (url.isNullOrBlank()) throw IOException("网关响应缺少 url")
            return url
        }
    }

    private fun nextSeq(msgId: String): Int {
        if (seqByMsgId.size > 200) seqByMsgId.clear()
        val next = (seqByMsgId[msgId] ?: 0) + 1
        seqByMsgId[msgId] = next
        return next
    }

    suspend fun sendText(openid: String, text: String, msgId: String? = null) {
        var tokenValue = ensureToken()
        val body = JSONObject().put("content", text).put("msg_type", 0)
        if (!msgId.isNullOrBlank()) {
            body.put("msg_id", msgId)
            body.put("msg_seq", nextSeq(msgId))
        }
        val response = client.newCall(
            Request.Builder()
                .url("$API_BASE/v2/users/${encode(openid)}/messages")
                .header("Authorization", "QQBot $tokenValue")
                .post(body.toString().toRequestBody(JSON))
                .build()
        ).await()
        response.use {
            val raw = it.readBoundedText()
            if (it.code == 401) {
                // 缓存的 token 在服务端已失效：丢弃后换新 token 重发一次，用户无感自愈；
                // 重发仍失败才把错误抛给调用方。
                invalidateToken(tokenValue)
                tokenValue = ensureToken()
                sendRaw(openid, body, tokenValue)
                return
            }
            if (!it.isSuccessful) throw IOException("发送失败 HTTP ${it.code}: ${raw.take(200)}")
            checkSendOk(raw)
        }
    }

    private suspend fun sendRaw(openid: String, body: JSONObject, tokenValue: String) {
        val response = client.newCall(
            Request.Builder()
                .url("$API_BASE/v2/users/${encode(openid)}/messages")
                .header("Authorization", "QQBot $tokenValue")
                .post(body.toString().toRequestBody(JSON))
                .build()
        ).await()
        response.use {
            val raw = it.readBoundedText()
            if (!it.isSuccessful) throw IOException("发送失败 HTTP ${it.code}: ${raw.take(200)}")
            checkSendOk(raw)
        }
    }

    private fun checkSendOk(raw: String) {
        if (raw.isEmpty()) return
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (data.has("code") && data.optInt("code") != 0) {
            throw IOException(data.optString("message").ifBlank { "发送失败（${data.optInt("code")}）" })
        }
    }

    suspend fun sendMedia(
        openid: String,
        name: String,
        bytes: ByteArray,
        kind: AttachmentKind,
        msgId: String? = null
    ) {
        val tokenValue = ensureToken()
        val fileType = when (kind) {
            AttachmentKind.IMAGE -> 1
            AttachmentKind.VIDEO -> 2
            AttachmentKind.FILE -> 4
        }
        val uploadBody = JSONObject()
            .put("file_type", fileType)
            .put("file_name", name)
            .put("file_data", Base64.getEncoder().encodeToString(bytes))
            .put("srv_send_msg", false)
        val fileInfo = uploadFile(openid, name, uploadBody, tokenValue)
        val body = JSONObject()
            .put("msg_type", 7)
            .put("media", JSONObject().put("file_info", fileInfo))
        if (!msgId.isNullOrBlank()) {
            body.put("msg_id", msgId)
            body.put("msg_seq", nextSeq(msgId))
        }
        // 上传过程可能因 401 换过 token，发消息一律取当前缓存值，避免再用失效 token。
        sendRaw(openid, body, ensureToken())
    }

    /** 上传素材；401 时换新 token 重试一次（自愈缓存的失效 token）。 */
    private suspend fun uploadFile(
        openid: String,
        name: String,
        uploadBody: JSONObject,
        tokenValue: String
    ): String {
        suspend fun attempt(token: String): String {
            val response = client.newCall(
                Request.Builder()
                    .url("$API_BASE/v2/users/${encode(openid)}/files")
                    .header("Authorization", "QQBot $token")
                    .post(uploadBody.toString().toRequestBody(JSON))
                    .build()
            ).await()
            return response.use {
                val text = it.readBoundedText()
                if (it.code == 401) throw IOException("UNAUTHORIZED")
                if (!it.isSuccessful) throw IOException("上传失败 HTTP ${it.code}: ${text.take(200)}")
                val uploaded = runCatching { JSONObject(text) }.getOrNull()
                    ?: throw IOException("上传响应不是合法 JSON")
                uploaded.optString("file_info").takeIf { value -> value.isNotBlank() }
                    ?: throw IOException(uploaded.optString("message").ifBlank { "上传响应缺少 file_info" })
            }
        }
        return try {
            attempt(tokenValue)
        } catch (e: IOException) {
            if (e.message != "UNAUTHORIZED") throw e
            invalidateToken(tokenValue)
            attempt(ensureToken())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            imBoundaryLog("QqBotChannel", "QQ 媒体上传失败", e)
            throw e
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val API_BASE = "https://api.bot.qq.com"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
