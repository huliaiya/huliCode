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
                    imBoundaryLog("SlackChannel", "Slack 连接失败，退避重连", e)
                    imIsolateCallback("SlackChannel", "Slack 状态回调失败") {
                        onStatus("error", (e.message ?: "连接失败").take(200))
                    }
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
                    val text = r.readBoundedText()
                    runCatching { JSONObject(text).optString("url") }.getOrNull()?.let { socketUrl = it }
                }
            }
        }.imRethrowCancellation("SlackChannel", "Slack Socket Mode 地址发现失败，回退默认网关")
        val closed = CompletableDeferred<Unit>()
        runCatching { ws?.close(1000, null) }
        val socket = client.newWebSocket(
            Request.Builder()
                .url(socketUrl)
                .header("Sec-WebSocket-Protocol", "bytenetsocket.x $appToken")
                .build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    runCatching {
                        webSocket.send(JSONObject().put("type", "authed").put("payload", JSONObject()
                            .put("type", "socket_client_auth_payload")
                            .put("app_token", appToken)).toString())
                    }.onFailure { imBoundaryLog("SlackChannel", "Slack 鉴权帧发送失败", it) }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
                    runCatching { handleEvent(text) }
                        .onFailure { imBoundaryLog("SlackChannel", "Slack 事件处理失败", it) }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    imBoundaryLog("SlackChannel", "Slack WebSocket 失败", t)
                    runCatching { if (running) onStatus("error", (t.message ?: "连接断开").take(200)) }
                        .onFailure { imBoundaryLog("SlackChannel", "Slack 状态回调失败", it) }
                    if (ws === webSocket) ws = null
                    closed.complete(Unit)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (ws === webSocket) ws = null
                    closed.complete(Unit)
                }
            }
        )
        ws = socket
        closed.await()
    }

    private fun handleEvent(text: String) {
        val payload = runCatching { JSONObject(text) }.getOrNull() ?: return
        // 事件数组：payload.type == "events" 或直接在 payload.type == "message"
        if (payload.optString("type") == "message") {
            parseMessage(payload)?.let { onMessage(it) }
            return
        }
        val events = payload.optJSONArray("events") ?: return
        for (i in 0 until events.length()) {
            // 逐事件隔离：一条坏事件/回调失败不拖掉同批其余事件。
            runCatching {
                val event = events.optJSONObject(i) ?: return@runCatching
                if (event.optString("type") == "message") parseMessage(event)?.let { onMessage(it) }
            }.onFailure { imBoundaryLog("SlackChannel", "Slack 单条事件处理失败", it) }
        }
    }

    private fun parseMessage(message: JSONObject): IncomingMessage? {
        val channel = message.optString("channel")
        val user = message.optString("user")
        if (channel.isBlank() || user.isBlank()) return null
        // 只处理真人发言类子类型：channel_join/topic 等系统事件带 text+user，
        // 不过滤会被当成用户指令驱动 Agent；message_changed/deleted 亦非新指令。
        val subtype = message.optString("subtype")
        if (subtype.isNotEmpty() && subtype !in setOf("file_share", "thread_broadcast", "bot_message")) {
            return null
        }
        val text = message.optString("text").ifBlank { message.optString("text_plain") }
        val ts = message.optString("ts")
        // ts 只在单个 channel 内唯一，去重键带 channel 防跨频道同 ts 误杀。
        if (ts.isNotBlank() && !seen.add("slack:$channel:$ts")) return null
        if (seen.size > 2_000) seen.clear()
        val attachments = parseAttachments(message)
        if (text.isBlank() && attachments.isEmpty()) return null
        return IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.SLACK,
            userId = "slack:$channel:$user",
            text = text,
            attachments = attachments,
            messageId = ts,
            isBot = message.optString("bot_id").isNotBlank() ||
                message.optString("subtype") == "bot_message"
        )
    }

    private fun parseAttachments(message: JSONObject): List<InboundAttachment> {
        val out = mutableListOf<InboundAttachment>()
        val files = message.optJSONArray("files") ?: return out
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val name = file.optString("name").ifBlank { "file" }
            // 私有文件只能经 url_private_download + Bot Token 拉取；此前只存 file id，
            // 桥接层无从下载，Slack 附件恒失败。此处把下载地址编码进 slackfile: 前缀，
            // 由 downloadAttachment 带鉴权头拉取（不走通用 SSRF 下载路径）。
            val downloadUrl = file.optString("url_private_download")
                .ifBlank { file.optString("url_private") }
            if (downloadUrl.isBlank()) continue
            out += InboundAttachment(
                kind = attachmentKindFor(name, file.optString("mimetype")),
                name = name,
                url = "slackfile:$downloadUrl",
                size = file.optLong("size", 0L)
            )
        }
        return out
    }

    /** 带 Bot Token 下载 Slack 私有附件；只允许 Slack 自有域名，流式限长。 */
    suspend fun downloadAttachment(downloadUrl: String): ByteArray? {
        val uri = runCatching { java.net.URI(downloadUrl) }.getOrNull() ?: return null
        val host = uri.host?.lowercase().orEmpty()
        if (uri.scheme != "https" ||
            host != "files.slack.com"
        ) {
            return null
        }
        val request = Request.Builder().url(downloadUrl).get()
            .header("Authorization", "Bearer $botToken").build()
        val pinned = runCatching {
            com.hulicode.core.util.UrlSafety.pinnedClient(client, downloadUrl)
        }.getOrNull() ?: return null
        return pinned.newCall(request).await().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body ?: return@use null
            if (body.contentLength() > MAX_ATTACHMENT_BYTES) return@use null
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > MAX_ATTACHMENT_BYTES) return@use null
                    out.write(buffer, 0, read)
                }
            }
            out.toByteArray()
        }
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
                val txt = response.readBoundedText()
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
        const val MAX_ATTACHMENT_BYTES = 50L * 1024 * 1024
    }
}
