package com.hulicode.feature.imbridge.data

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.InboundAttachment
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * Slack Socket Mode 长连接通道（主动外连 wss，无需公网回调）。
 *
 * 鉴权：Sec-WebSocket-Protocol 头携带 app-level token，连接后发送 authed 帧；
 * 事件在 payload.type == "events" 的数组里（type "message" 的 channel/user/text）。
 * 发送走 chat.postMessage（xoxb- token）。
 */
class SlackChannel(
    private val appToken: String,
    private val botToken: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private var scope: CoroutineScope? = null
    private var ws: WebSocket? = null
    @Volatile private var running = false
    private val seen = ConcurrentHashMap.newKeySet<String>()

    fun isConnected(): Boolean = running && ws != null

    fun start() {
        if (running) return
        running = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope?.launch {
            var backoff = 1_000L
            while (running && scope?.isActive == true) {
                try {
                    connect()
                    backoff = 1_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onStatus("error", (e.message ?: "连接失败").take(200))
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    private suspend fun connect() {
        onStatus("connecting", null)
        val url = "https://slack.com/api/apps.connections.open".let { "" }
        // Socket Mode 的 wss URL 需先经 apps.connections.open 换取；无 URL 时用默认网关。
        var socketUrl = "wss://slack.com/socket"
        runCatching {
            val resp = client.newCall(Request.Builder()
                .url("https://slack.com/api/apps.connections.open")
                .post(JSONObject().put("app_token", appToken).toString().toRequestBody(JSON))
                .build()).await()
            resp.use { r ->
                if (r.isSuccessful) {
                    val text = r.body?.string().orEmpty()
                    runCatching { JSONObject(text).optString("url") }.getOrNull()?.let { socketUrl = it }
                }
            }
        }
        val socket = client.newWebSocket(
            Request.Builder()
                .url(socketUrl)
                .header("Sec-WebSocket-Protocol", "bytenetsocket.x $appToken")
                .build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(JSONObject().put("type", "authed").put("payload", JSONObject()
                        .put("type", "socket_client_auth_payload")
                        .put("app_token", appToken)).toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleEvent(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (running) onStatus("error", (t.message ?: "连接断开").take(200))
                    ws = null
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    ws = null
                }
            }
        )
        ws = socket
    }

    private fun handleEvent(text: String) {
        val payload = runCatching { JSONObject(text) }.getOrNull() ?: return
        // 事件数组：payload.type == "events" 或直接在 payload.type == "message"
        val events = payload.optJSONArray("payload")?.optJSONArray("messages")
            ?: payload.optJSONArray("events")
            ?: runCatching { payload.optJSONArray("payload") }.getOrNull()
        if (events == null && payload.optString("type") == "message") {
            parseMessage(payload)?.let { onMessage(it) }
            return
        }
        if (events == null) return
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: continue
            if (event.optString("type") == "message") parseMessage(event)?.let { onMessage(it) }
        }
    }

    private fun parseMessage(message: JSONObject): IncomingMessage? {
        val channel = message.optString("channel")
        val user = message.optString("user")
        if (channel.isBlank() || user.isBlank()) return null
        val text = message.optString("text").ifBlank { message.optString("text_plain") }
        val ts = message.optString("ts")
        if (ts.isNotBlank() && !seen.add("slack:$ts")) return null
        if (seen.size > 2_000) seen.clear()
        val attachments = parseAttachments(message)
        if (text.isBlank() && attachments.isEmpty()) return null
        return IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.SLACK,
            userId = "slack:$channel:$user",
            text = text,
            attachments = attachments,
            messageId = ts
        )
    }

    private fun parseAttachments(message: JSONObject): List<InboundAttachment> {
        val out = mutableListOf<InboundAttachment>()
        val files = message.optJSONArray("files") ?: return out
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val id = file.optString("id")
            val name = file.optString("name").ifBlank { "file" }
            out += InboundAttachment(
                kind = attachmentKindFor(name, file.optString("mimetype")),
                name = name,
                url = "slackfile:$id",
                size = file.optLong("size", 0L)
            )
        }
        return out
    }

    suspend fun sendText(target: String, text: String) {
        val channelId = target.substringBefore(':').substringAfter("slack:").ifBlank { target }
        for (chunk in splitForIm(text, 40_000)) {
            postMessage(channelId, chunk)
        }
    }

    private suspend fun postMessage(channelId: String, text: String) {
        val body = JSONObject().put("channel", channelId).put("text", text)
        val request = Request.Builder()
            .url("https://slack.com/api/chat.postMessage")
            .post(body.toString().toRequestBody(JSON))
            .header("Authorization", "Bearer $botToken")
            .build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                val txt = response.body?.string().orEmpty()
                throw IOException("Slack 发送失败 HTTP ${response.code}: ${txt.take(160)}")
            }
        }
    }

    fun stop() {
        running = false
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
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
