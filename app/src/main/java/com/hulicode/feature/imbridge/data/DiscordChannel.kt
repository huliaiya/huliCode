package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.InboundAttachment
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import org.json.JSONObject

/**
 * Discord Gateway v10 长连接通道（主动外连 WebSocket，无需公网回调）。
 *
 * 连接 wss://gateway.discord.gg/?v=10&encoding=json，发送 IDENTIFY（intents 含私信与群聊消息内容），
 * 收 MESSAGE_CREATE 事件后交给桥接层；文本经 REST POST /channels/{id}/messages 发送。
 */
class DiscordChannel(
    private val botToken: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private var scope: CoroutineScope? = null
    private var ws: WebSocket? = null
    private var heartbeatJob: Job? = null
    @Volatile private var running = false
    @Volatile private var sessionId: String? = null
    @Volatile private var helloReceived = false
    @Volatile private var lastSeq = 0
    private val seen = ConcurrentHashMap.newKeySet<Long>()

    fun isConnected(): Boolean = running && ws != null

    fun start() {
        if (running) return
        running = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
        scope?.launch {
            var backoff = 1_000L
            while (running && scope?.isActive == true) {
                try {
                    connect()
                    backoff = 1_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    imBoundaryLog("DiscordChannel", "Discord 连接失败，退避重连", e)
                    imIsolateCallback("DiscordChannel", "Discord 状态回调失败") {
                        onStatus("error", (e.message ?: "连接失败").take(200))
                    }
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    private suspend fun connect() {
        helloReceived = false
        onStatus("connecting", null)
        // 先经 REST 发现 gateway URL（官方推荐；失败回退默认地址）。
        var wsUrl = DEFAULT_GATEWAY_URL
        runCatching {
            val request = Request.Builder()
                .url("$DISCORD_API/gateway/bot")
                .header("Authorization", "Bot $botToken")
                .build()
            client.newCall(request).await().use { response ->
                val text = response.readBoundedText()
                if (response.isSuccessful) {
                    runCatching { JSONObject(text).optString("url") }.getOrNull()?.let { discovered -> wsUrl = discovered }
                }
            }
        }.imRethrowCancellation("DiscordChannel", "Discord gateway 发现失败，回退默认地址")
        val wsRequest = Request.Builder().url(wsUrl).build()
        val closed = CompletableDeferred<Unit>()
        runCatching { ws?.close(1000, null) }
        val socket = client.newWebSocket(wsRequest, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                runCatching {
                    webSocket.send(JSONObject().put("op", 1).put("d", JSONObject()
                        .put("token", botToken)
                        .put("intents", INTENTS)
                        .put("properties", JSONObject()
                            .put("os", "android").put("browser", "hulicode").put("device", "hulicode"))).toString())
                }.onFailure { imBoundaryLog("DiscordChannel", "Discord IDENTIFY 发送失败", it) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
                runCatching { handleEvent(webSocket, text) }
                    .onFailure { imBoundaryLog("DiscordChannel", "Discord 事件处理失败", it) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                imBoundaryLog("DiscordChannel", "Discord WebSocket 失败", t)
                runCatching { if (running) onStatus("error", (t.message ?: "连接断开").take(200)) }
                    .onFailure { imBoundaryLog("DiscordChannel", "Discord 状态回调失败", it) }
                if (ws === webSocket) ws = null
                closed.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (ws === webSocket) ws = null
                closed.complete(Unit)
            }
        })
        ws = socket
        // 心跳协程：等 HELLO(op 10) 的 heartbeat_interval 再开始；期间不发送。
        heartbeatJob?.cancel()
        heartbeatJob = scope?.launch {
            while (running && scope?.isActive == true) {
                val socket = ws ?: break
                if (interval == 41_000L && !helloReceived) {
                    delay(1_000L)
                    continue
                }
                delay(interval)
                runCatching { socket.send(JSONObject().put("op", HEARTBEAT_OP).put("d", lastSeq).toString()) }
            }
        }
        try { closed.await() } finally { heartbeatJob?.cancel() }
    }

    @Volatile private var interval = 41_000L

    private fun handleEvent(webSocket: WebSocket, text: String) {
        val payload = runCatching { JSONObject(text) }.getOrNull() ?: return
        val op = payload.optInt("op", -1)
        val seq = payload.optInt("s", 0)
        if (seq > 0) lastSeq = seq
        when (op) {
            OP_DISPATCH -> {
                val t = payload.optString("t")
                if (op == OP_HELLO) {
                    helloReceived = true
                    interval = runCatching {
                        payload.optJSONObject("d")?.optLong("heartbeat_interval", 45_000L) ?: 45_000L
                    }.getOrDefault(45_000L)
                } else if (t == "READY") {
                    sessionId = payload.optJSONObject("d")?.optString("session_id")
                    onStatus("connected", null)
                } else if (t == "MESSAGE_CREATE") {
                    val message = payload.optJSONObject("d")?.optJSONObject("message") ?: return
                    parseMessage(message)?.let { onMessage(it) }
                }
            }
            OP_HEARTBEAT_ACK -> Unit
            else -> Unit
        }
    }

    private fun parseMessage(message: JSONObject): IncomingMessage? {
        val channelId = message.optString("channel_id")
        if (channelId.isBlank()) return null
        val author = message.optJSONObject("author") ?: return null
        val userId = "discord:${channelId}:${author.optString("id")}"
        val content = message.optString("content")
        val attachments = parseAttachments(message)
        if (content.isBlank() && attachments.isEmpty()) return null
        val messageId = message.optString("id")
        if (messageId.isNotBlank() && !seen.add(messageId.hashCode().toLong())) return null
        if (seen.size > 2_000) seen.clear()
        return IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.DISCORD,
            userId = userId,
            text = content,
            attachments = attachments,
            messageId = messageId,
            isBot = author.optBoolean("bot") || message.optString("webhook_id").isNotBlank()
        )
    }

    private fun parseAttachments(message: JSONObject): List<InboundAttachment> {
        val out = mutableListOf<InboundAttachment>()
        val attachments = message.optJSONArray("attachments") ?: return out
        for (i in 0 until attachments.length()) {
            val file = attachments.optJSONObject(i) ?: continue
            val filename = file.optString("filename").ifBlank { "file" }
            val url = file.optString("url")
            out += InboundAttachment(
                kind = attachmentKindFor(filename, file.optString("content_type")),
                name = filename,
                url = url,
                size = file.optLong("size", 0L)
            )
        }
        return out
    }

    suspend fun sendText(target: String, text: String) {
        val channelId = target.substringAfterLast(':').ifBlank { target }
        for (chunk in splitForIm(text, 2000)) {
            postMessage(channelId, JSONObject().put("content", chunk))
        }
    }

    suspend fun sendMedia(target: String, name: String, bytes: ByteArray, kind: AttachmentKind) {
        val channelId = target.substringAfterLast(':').ifBlank { target }
        // Discord 附件走 multipart attachments 字段
        val payloadJson = JSONObject()
            .put("content", "")
            .put("attachments", JSONObject()
                .put("id", 0)
                .put("filename", name)
                .put("file_data", java.util.Base64.getEncoder().encodeToString(bytes)))
            .toString()
        val body = okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("payload_json", "", payloadJson.toRequestBody(JSON))
            .build()
        val request = Request.Builder()
            .url("$DISCORD_API/channels/$channelId/messages")
            .header("Authorization", "Bot $botToken")
            .post(body)
            .build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                val body = response.readBoundedText()
                throw IOException("Discord 发送附件失败 HTTP ${response.code}: ${body.take(160)}")
            }
        }
    }

    private suspend fun postMessage(channelId: String, body: JSONObject) {
        val request = Request.Builder()
            .url("$DISCORD_API/channels/$channelId/messages")
            .header("Authorization", "Bot $botToken")
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                val text = response.readBoundedText()
                throw IOException("Discord 发送失败 HTTP ${response.code}: ${text.take(160)}")
            }
        }
    }

    fun stop() {
        running = false
        heartbeatJob?.cancel()
        ws?.close(1000, "bye")
        ws = null
        scope?.cancel()
        scope = null
        onStatus("stopped", null)
    }

    private fun splitForIm(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > maxChars) {
            var cut = rest.lastIndexOf('\n', maxChars)
            if (cut < maxChars / 2) cut = maxChars
            out += rest.substring(0, cut)
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotEmpty()) out += rest
        return out
    }

    private companion object {
        const val DISCORD_API = "https://discord.com/api/v10"
        const val INTENTS = 168_448
        const val DEFAULT_GATEWAY_URL = "wss://gateway.discord.gg/?v=10&encoding=json"
        const val OP_DISPATCH = 0
        const val OP_HELLO = 10
        const val OP_HEARTBEAT_ACK = 11
        const val HEARTBEAT_OP = 1
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
