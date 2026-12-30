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

/** QQ 官方机器人通道：AppID + AppSecret 换 token，WebSocket 网关收发私聊消息。 */
class QqBotChannel(
    private val appId: String,
    private val appSecret: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private data class AccessToken(val value: String, val expiresAt: Long)

    @Volatile private var token: AccessToken? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var seq: Long? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var backoffMs = 2_000L
    private var heartbeatJob: Job? = null
    private var scope: CoroutineScope? = null
    private val seqByMsgId = ConcurrentHashMap<String, Int>()
    private val seenMessageIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val tokenMutex = Mutex()
    @Volatile var selfId: String = ""
        private set
    @Volatile var botName: String = ""
        private set

    fun isConnected(): Boolean = running && socket != null && sessionId != null

    fun start() {
        if (running) return
        running = true
        backoffMs = 2_000L
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
        scope?.launch { connectLoop() }
    }

    fun stop() {
        running = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        runCatching { socket?.close(1000, "bye") }
        socket = null
        sessionId = null
        scope?.cancel()
        scope = null
        onStatus("stopped", null)
    }

    private suspend fun connectLoop() {
        while (running) {
            onStatus("connecting", null)
            try {
                val currentToken = ensureToken()
                val gateway = fetchGateway(currentToken)
                val closed = CompletableDeferred<Unit>()
                val ws = client.newWebSocket(
                    Request.Builder().url(gateway).build(),
                    listenerFor(currentToken, closed)
                )
                socket = ws
                closed.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (running) onStatus("error", (e.message ?: "连接失败").take(200))
            }
            if (!running) break
            val wait = backoffMs
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            delay(wait)
        }
    }

    private fun listenerFor(currentToken: String, closed: CompletableDeferred<Unit>): WebSocketListener =
        object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
                handlePayload(text, currentToken, webSocket)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) {
                    socket = null
                    sessionId = null
                }
                heartbeatJob?.cancel()
                if (!closed.isCompleted) closed.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) {
                    socket = null
                    sessionId = null
                }
                heartbeatJob?.cancel()
                if (running) onStatus("disconnected", (t.message ?: "连接断开").take(200))
                if (!closed.isCompleted) closed.complete(Unit)
            }
        }

    private fun handlePayload(raw: String, currentToken: String, ws: WebSocket) {
        val payload = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (payload.has("s")) seq = payload.optLong("s")
        when (payload.optInt("op", -1)) {
            10 -> {
                val interval = payload.optJSONObject("d")?.optLong("heartbeat_interval", 30_000L) ?: 30_000L
                startHeartbeat(ws, interval.coerceAtLeast(5_000L))
                val identify = JSONObject()
                    .put("op", 2)
                    .put(
                        "d",
                        JSONObject()
                            .put("token", "QQBot $currentToken")
                            .put("intents", 1 shl 25)
                            .put("shard", JSONArray().put(0).put(1))
                            .put(
                                "properties",
                                JSONObject().put("\$os", "android").put("\$browser", "hulicode").put("\$device", "hulicode")
                            )
                    )
                ws.send(identify.toString())
            }
            11 -> Unit
            7, 9 -> {
                sessionId = null
                seq = null
                // 网关拒绝鉴权：缓存的 token 已在服务端失效，丢弃缓存让重连循环重新换取，
                // 否则会拿着同一个失效 token 无限重试（AppSecret 修正后也无法自愈）。
                if (payload.optInt("op") == 9) {
                    token = null
                    onStatus("disconnected", "鉴权失败，已重新获取 token")
                } else {
                    onStatus("disconnected", "服务端要求重连")
                }
                runCatching { ws.close(1000, "reconnect") }
            }
            0 -> {
                val type = payload.optString("t")
                val data = payload.optJSONObject("d") ?: return
                when (type) {
                    "READY" -> {
                        sessionId = data.optString("session_id").ifBlank { "ready" }
                        val user = data.optJSONObject("user")
                        selfId = user?.optString("id").orEmpty()
                        botName = user?.optString("username").orEmpty()
                        backoffMs = 2_000L
                        onStatus("connected", null)
                    }
                    "RESUMED" -> {
                        if (sessionId == null) sessionId = "resumed"
                        backoffMs = 2_000L
                        onStatus("connected", null)
                    }
                    "C2C_MESSAGE_CREATE" -> handleC2CMessage(data)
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

    private fun startHeartbeat(ws: WebSocket, intervalMs: Long) {
        heartbeatJob?.cancel()
        heartbeatJob = scope?.launch {
            while (isActive && running) {
                delay(intervalMs)
                val payload = JSONObject().put("op", 1).put("d", seq ?: JSONObject.NULL)
                ws.send(payload.toString())
            }
        }
    }

    private suspend fun ensureToken(force: Boolean = false): String = tokenMutex.withLock {
        ensureTokenLocked(force)
    }

    private suspend fun ensureTokenLocked(force: Boolean = false): String {
        val cached = token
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
            token = AccessToken(value, System.currentTimeMillis() + ttl)
            return value
        }
    }

    /** 丢弃缓存的 access token；鉴权拒绝与 401 都调它，保证失效后能自愈换新。 */
    private fun invalidateToken() {
        token = null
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
                invalidateToken()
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
                invalidateToken()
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
            invalidateToken()
            attempt(ensureToken())
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val API_BASE = "https://api.bot.qq.com"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
