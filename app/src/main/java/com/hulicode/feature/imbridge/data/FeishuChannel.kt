package com.hulicode.feature.imbridge.data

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
import okio.ByteString
import org.json.JSONObject

/**
 * 飞书长连接通道：端点发现 → wss 连接 → pbbp2 二进制帧（protobuf 手工编解码）→ 事件 JSON。
 *
 * 无需公网回调。收 im.message.receive_v1 后交桥接层；回复走 tenant_access_token REST。
 */
class FeishuChannel(
    private val appId: String,
    private val appSecret: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private var scope: CoroutineScope? = null
    private var ws: WebSocket? = null
    private var pingJob: Job? = null
    @Volatile private var running = false
    @Volatile private var serviceId = 0L
    @Volatile private var pingIntervalMs = 120_000L
    private val fragments = ConcurrentHashMap<String, MutableList<ByteArray>>()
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
        // 端点发现
        val request = Request.Builder()
            .url("https://open.feishu.cn/callback/ws/endpoint")
            .post(JSONObject().put("AppID", appId).put("AppSecret", appSecret).toString().toRequestBody(JSON))
            .build()
        val response = client.newCall(request).await().use { it }
        val text = response.readBoundedText()
        if (!response.isSuccessful) throw IOException("飞书端点发现失败 HTTP ${response.code}")
        val json = runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("飞书端点响应不是合法 JSON")
        if (json.optInt("code", 0) != 0) throw IOException("飞书端点发现失败：${json.optString("msg")}")
        val data = json.optJSONObject("data") ?: throw IOException("飞书端点响应缺少 data")
        val url = data.optString("URL").takeIf { it.isNotBlank() }
            ?: throw IOException("飞书端点响应缺少 URL")
        serviceId = data.optString("URL").substringAfter("service_id=", "").substringBefore('&').toLongOrNull() ?: 0L
        runCatching {
            data.optJSONObject("ClientConfig")?.optLong("PingInterval", 120L)?.let { pingIntervalMs = it * 1000L }
        }
        val socket = client.newWebSocket(Request.Builder().url(url).build(), listener())
        ws = socket
        // 连接后立即发 ping
        socket.send(ByteString.of(*controlFrame("ping", serviceId)))
        startPing(socket)
    }

    private fun listener() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = Unit

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size > IM_BRIDGE_MAX_RESPONSE_BYTES) return
            val frame = runCatching { decodeFrame(bytes.toByteArray()) }.getOrNull() ?: return
            if (frame.method == 0) {
                // CONTROL 帧
                val type = frame.headers.firstOrNull { it.key == "type" }?.value.orEmpty()
                if (type == "pong") {
                    runCatching {
                        JSONObject(String(frame.payload)).optJSONObject("ping_interval")?.optLong("interval", 0L)?.let {
                            pingIntervalMs = it * 1000L
                        }
                    }
                }
                return
            }
            // DATA 帧：event
            val type = frame.headers.firstOrNull { it.key == "type" }?.value.orEmpty()
            if (type != "event") return
            val messageId = frame.headers.firstOrNull { it.key == "message_id" }?.value.orEmpty()
            val sum = frame.headers.firstOrNull { it.key == "sum" }?.value?.toIntOrNull() ?: 1
            val seq = frame.headers.firstOrNull { it.key == "seq" }?.value?.toIntOrNull() ?: 0
            val payload = String(frame.payload, Charsets.UTF_8)
            if (sum <= 1) {
                handleEvent(payload)
            } else {
                fragments.getOrPut(messageId) { mutableListOf() }.add(frame.payload)
                if (fragments[messageId]?.size == sum) {
                    val parts = fragments.remove(messageId) ?: return
                    val total = parts.sumOf { it.size }
                    val merged = ByteArray(total)
                    var pos = 0
                    for (part in parts) {
                        System.arraycopy(part, 0, merged, pos, part.size)
                        pos += part.size
                    }
                    handleEvent(String(merged, Charsets.UTF_8))
                }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (running) onStatus("error", (t.message ?: "连接断开").take(200))
            ws = null
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            ws = null
        }
    }

    private fun handleEvent(payload: String) {
        val event = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val header = event.optJSONObject("header") ?: return
        if (header.optString("event_type") != "im.message.receive_v1") return
        val message = event.optJSONObject("event")?.optJSONObject("message") ?: return
        val chatType = message.optString("chat_type")
        val chatId = message.optString("chat_id")
        val senderObj = event.optJSONObject("event")?.optJSONObject("sender")
        val sender = senderObj?.optJSONObject("sender_id") ?: return
        val openId = sender.optString("open_id").ifBlank { sender.optString("user_id") }
        val content = if (message.optString("message_type") == "text") {
            runCatching { JSONObject(message.optString("content")).optString("text") }.getOrNull().orEmpty()
        } else ""
        val messageId = message.optString("message_id")
        if (messageId.isNotBlank() && !seen.add("feishu:$messageId")) return
        if (seen.size > 2_000) seen.clear()
        if (content.isBlank()) return
        onMessage(IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.FEISHU,
            userId = "feishu:$chatId:$openId",
            text = content,
            messageId = messageId,
            isBot = senderObj.optString("sender_type") == "app"
        ))
        // 3 秒内 ACK：同帧结构 + biz_rt + {"code":200}
        ws?.send(ByteString.of(*dataFrame(messageId, "event", 1, 1, JSONObject().put("code", 200).toString().toByteArray(Charsets.UTF_8))))
    }

    private fun startPing(socket: WebSocket) {
        pingJob?.cancel()
        pingJob = scope?.launch {
            while (running && scope?.isActive == true) {
                delay(pingIntervalMs)
                socket.send(ByteString.of(*controlFrame("ping", serviceId)))
            }
        }
    }

    suspend fun sendText(target: String, text: String) {
        val chatId = target.substringAfter(':').substringAfter("feishu:").ifBlank { target }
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
            if (!response.isSuccessful) {
                throw IOException("飞书发送失败 HTTP ${response.code}: ${response.readBoundedText().take(160)}")
            }
        }
    }

    @Volatile private var tenantTokenCache: String? = null
    @Volatile private var tenantTokenAt = 0L

    private suspend fun tenantToken(): String {
        val cached = tenantTokenCache
        if (cached != null && System.currentTimeMillis() - tenantTokenAt < 7_000_000L) return cached
        val body = JSONObject().put("app_id", appId).put("app_secret", appSecret)
        val request = Request.Builder()
            .url("https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal")
            .post(body.toString().toRequestBody(JSON))
            .build()
        val response = client.newCall(request).await().use { it }
        val json = runCatching { JSONObject(response.readBoundedText()) }.getOrNull()
            ?: throw IOException("飞书 token 响应不是合法 JSON")
        if (json.optInt("code", 0) != 0) throw IOException("飞书 token 失败：${json.optString("msg")}")
        tenantTokenCache = json.optString("tenant_access_token")
        tenantTokenAt = System.currentTimeMillis()
        return tenantTokenCache!!
    }

    fun stop() {
        running = false
        pingJob?.cancel()
        ws?.close(1000, "bye")
        ws = null
        scope?.cancel()
        scope = null
        onStatus("stopped", null)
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
                    val headerBytes = bytes.copyOfRange(pos, pos + len.first)
                    pos += len.first
                    headers += decodeHeader(headerBytes)
                }
                8 -> {
                    val len = readVarint(bytes, pos); pos = len.second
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
    }
}
