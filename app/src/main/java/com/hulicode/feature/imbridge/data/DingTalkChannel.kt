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
 */
class DingTalkChannel(
    private val clientId: String,
    private val clientSecret: String,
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
        // 注册获取 ticket（90 秒有效，重连需重新注册）
        val ticket = register()
        val socket = client.newWebSocket(
            Request.Builder()
                .url("${WSS_HOST}/connect?ticket=$ticket")
                .build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
                    handleFrame(webSocket, text)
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

    private suspend fun register(): String {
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
            json.optString("ticket").takeIf { it.isNotBlank() }
                ?: throw IOException("钉钉注册响应缺少 ticket")
        }
    }

    private fun handleFrame(webSocket: WebSocket, text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = frame.optString("type")
        val topic = frame.optJSONObject("headers")?.optString("topic").orEmpty()
        when (type) {
            "SYSTEM" -> {
                if (topic == "ping") {
                    val data = frame.optString("data")
                    val messageId = frame.optJSONObject("headers")?.optString("messageId").orEmpty()
                    webSocket.send(JSONObject()
                        .put("code", 200)
                        .put("headers", JSONObject().put("contentType", "application/json").put("messageId", messageId))
                        .put("message", "OK")
                        .put("data", data).toString())
                }
                // disconnect：服务端 10 秒后断开，onClosed 触发重连
            }
            "CALLBACK" -> {
                if (topic == "/v1.0/im/bot/messages/get") {
                    parseMessage(frame.optJSONObject("data")?.toString().orEmpty())?.let { onMessage(it) }
                    webSocket.send(JSONObject().put("code", 200).put("data", "{\"status\":\"SUCCESS\"}").toString())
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
        if (msgId.isNotBlank() && text.isBlank()) return null
        if (msgId.isNotBlank() && !seen.add("dingtalk:$msgId")) return null
        if (seen.size > 2_000) seen.clear()
        val conversationId = data.optString("conversationId")
        val sender = data.optString("senderStaffId")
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
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.DINGTALK,
            userId = userId,
            text = text,
            messageId = msgId,
            isBot = sender.isNotBlank() && sender == data.optString("chatbotUserId")
        )
    }

    suspend fun sendText(target: String, text: String) {
        val webhook = webhooksByTarget[target] ?: return
        if (text.isBlank() || !isValidSessionWebhook(webhook)) return
        val body = JSONObject().put("msgtype", "text").put("text", JSONObject().put("content", text))
        val request = Request.Builder()
            .url(webhook)
            .post(body.toString().toRequestBody(JSON))
            .build()
        // 不跟随重定向：钉钉域名 302 到内网同样是 SSRF。
        val noRedirect = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        noRedirect.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("钉钉回复失败 HTTP ${response.code}: ${response.readBoundedText().take(160)}")
            }
        }
    }

    /** sessionWebhook 只接受钉钉自有域名 https（oapi.dingtalk.com 等）。 */
    private fun isValidSessionWebhook(url: String): Boolean = Companion.isValidSessionWebhook(url)

    fun stop() {
        running = false
        ws?.close(1000, "bye")
        ws = null
        scope?.cancel()
        scope = null
        onStatus("stopped", null)
    }

    companion object {
        private const val API_HOST = "https://api.dingtalk.com"
        private const val WSS_HOST = "wss://ws.dingtalk.com"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        internal fun isValidSessionWebhook(url: String): Boolean {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            if (uri.scheme != "https") return false
            if (uri.userInfo != null) return false
            val host = uri.host?.lowercase().orEmpty()
            return host == "dingtalk.com" || host.endsWith(".dingtalk.com")
        }
    }
}
