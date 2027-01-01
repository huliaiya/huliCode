package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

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
import org.json.JSONObject

/**
 * Matrix Client-Server API 长轮询通道（GET /sync，无需公网回调）。
 *
 * 登录（PUT /login，user+password 或直接填 access_token）→ 长轮询 sync 收 m.room.message 事件；
 * 回复 PUT /rooms/{roomId}/send/m.room.message/{txnId}。
 */
class MatrixChannel(
    private val homeserver: String,
    private val user: String,
    private val password: String,
    private val accessToken: String?,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private var scope: CoroutineScope? = null
    private var pollJob: Job? = null
    @Volatile private var running = false
    @Volatile private var token: String = accessToken.orEmpty()
    @Volatile private var userId = ""
    private var since = ""
    private val seen = ConcurrentHashMap.newKeySet<String>()

    fun isConnected(): Boolean = running && token.isNotBlank()

    fun start() {
        if (running) return
        running = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
        pollJob = scope?.launch {
            if (token.isBlank() && user.isNotBlank() && password.isNotBlank()) {
                try {
                    login()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    imBoundaryLog("MatrixChannel", "Matrix 登录失败", e)
                    imIsolateCallback("MatrixChannel", "Matrix 状态回调失败") {
                        onStatus("error", (e.message ?: "Matrix 登录失败").take(200))
                    }
                    running = false
                    return@launch
                }
            }
            if (token.isBlank()) {
                onStatus("error", "Matrix 登录失败，请检查账号或 homeserver")
                running = false
                return@launch
            }
            if (userId.isBlank()) {
                // 直接填 access_token 时没有登录响应，用 whoami 补齐自身 MXID（回声判定依赖它）。
                runCatching {
                    val req = Request.Builder()
                        .url("$homeserver/_matrix/client/v3/account/whoami")
                        .header("Authorization", "Bearer $token").get().build()
                    client.newCall(req).await().use { resp ->
                        if (resp.isSuccessful) {
                            userId = JSONObject(resp.readBoundedText()).optString("user_id")
                        }
                    }
                }.imRethrowCancellation("MatrixChannel", "Matrix whoami 失败")
            }
            onStatus("connected", null)
            pollLoop()
        }
    }

    private suspend fun login() {
        val body = JSONObject()
            .put("type", "m.login.password")
            .put("identifier", JSONObject().put("type", "m.id.user").put("user", user))
            .put("password", password)
            .put("initial_device_display_name", "HuliCode")
        val request = Request.Builder()
            .url("$homeserver/_matrix/client/v3/login")
            .put(body.toString().toRequestBody(JSON))
            .build()
        val response = client.newCall(request).await().use { it }
        val json = runCatching { JSONObject(response.readBoundedText()) }.getOrNull()
            ?: throw IOException("Matrix 登录响应不是合法 JSON")
        if (!response.isSuccessful || json.optInt("errcode", 0) != 0) {
            throw IOException("Matrix 登录失败：${json.optString("message")}")
        }
        token = json.optString("access_token")
        userId = json.optString("user_id")
    }

    private suspend fun pollLoop() {
        // 失败指数退避 5s 起翻倍、60s 封顶，成功重置；此前固定 5s，断网时整夜高频重试。
        var backoffMs = 5_000L
        while (running && scope?.isActive == true) {
            val roundStartedAtNs = System.nanoTime()
            try {
                val url = buildString {
                    append("$homeserver/_matrix/client/v3/sync?timeout=30000")
                    if (since.isNotBlank()) append("&since=$since")
                }
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
                val response = client.newCall(request).await().use { it }
                val body = response.readBoundedText()
                if (!response.isSuccessful) throw IOException("Matrix sync 失败 HTTP ${response.code}")
                val json = runCatching { JSONObject(body) }.getOrNull()
                    ?: throw IOException("Matrix sync 响应不是合法 JSON")
                since = json.optString("next_batch")
                val rooms = json.optJSONObject("rooms")
                val join = rooms?.optJSONObject("join") ?: JSONObject()
                val roomNames = runCatching { (0 until join.length()).map { join.names().get(it) as String } }.getOrDefault(emptyList())
                for (roomName in roomNames) {
                    val room = join.optJSONObject(roomName) ?: continue
                    val timeline = room.optJSONArray("timeline") ?: continue
                    for (i in 0 until timeline.length()) {
                        // 逐事件隔离：一条坏事件只记录，不拖掉同批其余房间/消息。
                        runCatching {
                            val event = timeline.optJSONObject(i) ?: return@runCatching
                            if (event.optString("type") != "m.room.message") return@runCatching
                            parseMessage(event, roomName)?.let { onMessage(it) }
                        }.onFailure { imBoundaryLog("MatrixChannel", "Matrix 单条事件处理失败", it) }
                    }
                }
                onStatus("connected", null)
                backoffMs = 5_000L
                // 成功轮次最小间隔 1s：服务端若立即返回空结果（不 honor 长轮询 timeout），防忙等打满网络。
                val elapsedMs = (System.nanoTime() - roundStartedAtNs) / 1_000_000L
                if (elapsedMs < 1_000L) delay(1_000L - elapsedMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                imBoundaryLog("MatrixChannel", "Matrix 轮询失败，退避重试", e)
                imIsolateCallback("MatrixChannel", "Matrix 状态回调失败") {
                    onStatus("error", (e.message ?: "轮询失败").take(200))
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun parseMessage(event: JSONObject, roomId: String): IncomingMessage? {
        val sender = event.optString("sender")
        val content = event.optJSONObject("content") ?: return null
        val msgtype = content.optString("msgtype")
        if (msgtype != "m.text") return null
        val body = content.optString("body")
        val eventId = event.optString("event_id")
        if (eventId.isNotBlank() && !seen.add("matrix:$eventId")) return null
        if (seen.size > 2_000) seen.clear()
        return IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.MATRIX,
            userId = "matrix:$roomId:$sender",
            text = body,
            messageId = eventId,
            // sender 是完整 MXID（@user:server）；登录填的 user 可能只是 localpart，
            // 必须与登录返回的 userId 比对，否则自己的回声会被当新消息循环处理。
            isBot = sender.isNotBlank() && (sender == userId || sender == user)
        )
    }

    suspend fun sendText(target: String, text: String) {
        // target 形如 matrix:!room:server:@user:server：房间 ID 本身含冒号，
        // 不能按末段截取（会截成服务器名）；以 ":@" 为界切出房间段并做 URL 编码。
        val roomId = target.removePrefix("matrix:")
            .substringBefore(":@")
            .ifBlank { target }
        val encodedRoom = java.net.URLEncoder.encode(roomId, "UTF-8").replace("+", "%20")
        val txnId = UUID.nameUUIDFromBytes("$text:${System.currentTimeMillis()}".toByteArray()).toString()
        val body = JSONObject().put("msgtype", "m.text").put("body", text)
        val request = Request.Builder()
            .url("$homeserver/_matrix/client/v3/rooms/$encodedRoom/send/m.room.message/$txnId")
            .header("Authorization", "Bearer $token")
            .put(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Matrix 发送失败 HTTP ${response.code}: ${response.readBoundedText().take(160)}")
            }
        }
    }

    fun stop() {
        running = false
        pollJob?.cancel()
        pollJob = null
        scope?.cancel()
        scope = null
        onStatus("stopped", null)
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
