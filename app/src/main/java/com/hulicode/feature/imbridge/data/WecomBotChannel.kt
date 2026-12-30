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
 * 企业微信智能机器人 WebSocket 长连接通道（wss://openws.work.weixin.qq.com，订阅帧鉴权，纯 JSON 文本帧）。
 *
 * 协议完全公开（官方文档），无需公网回调。收 aibot_msg_callback 后交桥接层；
 * 回复走 aibot_respond_msg（透传回调 req_id）；主动推送走 aibot_send_msg。
 */
class WecomBotChannel(
    private val botId: String,
    private val secret: String,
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
        val socket = client.newWebSocket(
            Request.Builder().url(WSS_URL).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(JSONObject()
                        .put("cmd", "aibot_subscribe")
                        .put("headers", JSONObject().put("req_id", UUID.randomUUID().toString()))
                        .put("body", JSONObject().put("bot_id", botId).put("secret", secret)).toString())
                }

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

    @Volatile private var lastReqId: String? = null

    private fun handleFrame(webSocket: WebSocket, text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (frame.has("errcode") && frame.optInt("errcode", 0) != 0) {
            onStatus("error", "订阅失败：${frame.optString("errmsg")}")
            return
        }
        val cmd = frame.optString("cmd")
        when (cmd) {
            "aibot_msg_callback" -> {
                val body = frame.optJSONObject("body") ?: return
                parseMessage(body)?.let { onMessage(it) }
            }
            "aibot_event_callback" -> {
                // enter_chat / disconnected_event 等；忽略即可
            }
            else -> Unit
        }
    }

    private fun parseMessage(body: JSONObject): IncomingMessage? {
        val msgtype = body.optString("msgtype")
        val text = body.optJSONObject("text")?.optString("content").orEmpty()
        val msgid = body.optString("msgid")
        if (msgid.isNotBlank() && text.isBlank()) return null
        if (msgid.isNotBlank() && !seen.add("wecombot:$msgid")) return null
        if (seen.size > 2_000) seen.clear()
        val from = body.optJSONObject("from")?.optString("userid").orEmpty()
        val chatid = body.optString("chatid")
        val chattype = body.optString("chattype")
        return IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.WECOMBOT,
            userId = "wecombot:${if (chattype == "group") chatid else from}:$from",
            text = text,
            messageId = msgid,
            contextToken = body.optString("aibotid"),
            isBot = from.isNotBlank() && (from == botId || from == body.optString("aibotid"))
        )
    }

    suspend fun sendText(target: String, text: String) {
        val ws = ws ?: return
        val reqId = lastReqId ?: UUID.randomUUID().toString()
        val chatid = if (target.startsWith("wecombot:group:")) target.substringAfter("wecombot:group:")
            else if (target.startsWith("wecombot:user:")) target.substringAfter("wecombot:user:")
            else botId
        val payload = JSONObject()
            .put("cmd", "aibot_respond_msg")
            .put("headers", JSONObject().put("req_id", UUID.randomUUID().toString()))
            .put("body", JSONObject()
                .put("chatid", chatid)
                .put("chat_type", if (target.startsWith("wecombot:group:")) 2 else 1)
                .put("msgtype", "text")
                .put("text", JSONObject().put("content", text)))
        ws.send(payload.toString())
    }

    fun stop() {
        running = false
        ws?.close(1000, "bye")
        ws = null
        scope?.cancel()
        scope = null
        onStatus("stopped", null)
    }

    private companion object {
        const val WSS_URL = "wss://openws.work.weixin.qq.com"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
