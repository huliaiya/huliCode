package com.hulicode.feature.imbridge.data

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.WecomCredential
import com.hulicode.core.util.AppCoroutineExceptionHandler
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject


/**
 * 企业微信回执 errcode 严格解析：字段缺失或非数字返回 null。
 * 此前各处 optInt("errcode", 0) 把缺字段/字符串/非 JSON 响应
 * 一律默认成 0=成功，平台拒绝或网关异常页都被误报发送成功。
 */
internal fun JSONObject.wecomErrcodeOrNull(): Int? =
    (opt("errcode") as? Number)?.toInt()

/**
 * 校验企业微信 HTTP 回执：响应为空、非 JSON、缺 errcode、
 * errcode 非 0 一律抛错，绝不静默当成功。返回解析出的 JSON。
 */
internal fun requireWecomSuccess(raw: String, action: String): JSONObject {
    if (raw.isBlank()) throw IOException("企业微信${action}响应为空，无法确认结果")
    val json = runCatching { JSONObject(raw) }.getOrNull()
        ?: throw IOException("企业微信${action}响应不是合法 JSON：${raw.take(160)}")
    val errcode = json.wecomErrcodeOrNull()
        ?: throw IOException("企业微信${action}回执缺少 errcode：${raw.take(160)}")
    if (errcode != 0) {
        throw IOException(
            "企业微信${action}失败（$errcode）：" +
                json.optString("errmsg").ifBlank { raw.take(160) }
        )
    }
    return json
}

/**
 * 企业微信「出站」通道：自建应用或群机器人 Webhook，均不需要公网回调。
 *
 * 自建应用：GET /cgi-bin/gettoken 换 access_token（缓存 2h，失效自动重取）→ POST /cgi-bin/message/send，
 * 可发文本/图片/文件到 [WecomCredential.target]（成员 userid、部门、@all 或群聊 chatid）。
 * Webhook：POST 群机器人地址，发送 text 或 file 消息。
 *
 * 入站消息需要企业微信服务器回调公网 HTTPS 地址，Android 端无法提供，故本通道只支持出站：
 * /help、/allow 等指令与从企业微信驱动会话不可用；但会话绑定、进度/结果/审批推送与 sendToPeer 均可用。
 */
class WecomChannel(
    private val credential: WecomCredential,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit
) {
    private data class Token(val value: String, val expiresAt: Long)

    @Volatile private var token: Token? = null
    private val tokenMutex = Mutex()
    private val lock = Any()

    @Volatile private var running = false

    /** 已被平台回执验证过（自建应用 token 换取成功或一次发送 errcode=0）。 */
    @Volatile private var verified = false
    private var generation = 0
    private var scope: CoroutineScope? = null

    /**
     * 是否可发送：出站通道无长连接，凭据齐全且已启动即可尝试发送，
     * 首次发送的回执负责验证。状态上报的「已连接」另见 [verified]，
     * 未经回执验证不报已连接。
     */
    fun isConnected(): Boolean = running && (credential.isApp || credential.isWebhook)

    /** 是否已被平台回执验证（状态汇报的「已连接」口径）。 */
    fun isVerified(): Boolean = running && verified

    fun start() {
        val gen: Int
        val newScope: CoroutineScope
        synchronized(lock) {
            if (running) return
            running = true
            verified = false
            generation += 1
            gen = generation
            newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
            scope = newScope
        }
        onStatus("connecting", null)
        if (credential.isApp) {
            // 自建应用先换 token 验证凭据：errcode=0 才报已连接，
            // 凭据错误立即报 error，不再无条件报已连接。
            newScope.launch {
                try {
                    ensureToken()
                    markVerified(gen)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    imBoundaryLog("WecomChannel", "企业微信凭据验证失败", e)
                    emitIfCurrent(gen, "error", (e.message ?: "企业微信凭据验证失败").take(200))
                }
            }
        }
        // Webhook 无不发送消息就能验证的接口：保持 connecting，
        // 首次发送收到 errcode=0 回执后才报已连接（见 sendText/sendMedia）。
    }

    fun stop() {
        val oldScope: CoroutineScope?
        synchronized(lock) {
            running = false
            verified = false
            generation += 1
            oldScope = scope
            scope = null
        }
        token = null
        oldScope?.cancel()
        onStatus("stopped", null)
    }

    fun isActive(): Boolean = running

    private fun currentGeneration(): Int = synchronized(lock) { generation }

    private fun emitIfCurrent(gen: Int, state: String, detail: String?) {
        synchronized(lock) {
            if (!running || generation != gen) return
        }
        imIsolateCallback("WecomChannel", "企业微信状态回调失败") { onStatus(state, detail) }
    }

    private fun markVerified(gen: Int) {
        synchronized(lock) {
            if (!running || generation != gen || verified) return
            verified = true
        }
        imIsolateCallback("WecomChannel", "企业微信状态回调失败") { onStatus("connected", null) }
    }

    /** 发送成功回执后验证通过；发送失败把错误刷到状态，不静默。 */
    private suspend fun <T> withSendStatus(block: suspend () -> T): T {
        val gen = currentGeneration()
        return try {
            val result = block()
            markVerified(gen)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            imBoundaryLog("WecomChannel", "企业微信发送失败", e)
            // 发送失败后验证状态失效：下次成功回执重新报已连接。
            synchronized(lock) { if (generation == gen) verified = false }
            emitIfCurrent(gen, "error", (e.message ?: "企业微信发送失败").take(200))
            throw e
        }
    }

    suspend fun sendText(target: String, text: String) {
        if (text.isBlank()) return
        withSendStatus { sendTextChecked(target, text) }
    }

    private suspend fun sendTextChecked(target: String, text: String) {
        if (credential.isWebhook) {
            val payload = JSONObject()
                .put("msgtype", "text")
                .put("text", JSONObject().put("content", text))
            postJson(credential.webhookUrl, payload)
            return
        }
        require(credential.isApp) { "企业微信凭据未配置完整" }
        val payload = JSONObject()
            .put("touser", target.ifBlank { credential.target })
            .put("msgtype", "text")
            .put("agentid", credential.agentId.trim().toIntOrNull() ?: 0)
            .put("text", JSONObject().put("content", text))
            .put("safe", 0)
        postJson("$API_BASE/cgi-bin/message/send?access_token=${ensureToken()}", payload)
    }

    suspend fun sendMedia(target: String, name: String, bytes: ByteArray, kind: AttachmentKind) {
        if (bytes.isEmpty()) return
        withSendStatus { sendMediaChecked(target, name, bytes, kind) }
    }

    private suspend fun sendMediaChecked(target: String, name: String, bytes: ByteArray, kind: AttachmentKind) {
        // 企业微信图片/文件消息都走 upload_media 换 media_id；群机器人仅支持 file 类型。
        val type = if (kind == AttachmentKind.IMAGE && !credential.isWebhook) "image" else "file"
        val mediaId = uploadMedia(type, name, bytes)
        val payload = if (credential.isWebhook) {
            JSONObject().put("msgtype", "file").put("file", JSONObject().put("media_id", mediaId))
        } else {
            JSONObject()
                .put("touser", target.ifBlank { credential.target })
                .put("msgtype", type)
                .put("agentid", credential.agentId.trim().toIntOrNull() ?: 0)
                .put(type, JSONObject().put("media_id", mediaId))
                .put("safe", 0)
        }
        val url = if (credential.isWebhook) credential.webhookUrl
        else "$API_BASE/cgi-bin/message/send?access_token=${ensureToken()}"
        postJson(url, payload)
    }

    private suspend fun uploadMedia(type: String, name: String, bytes: ByteArray): String {
        val boundary = "hulicode-${System.currentTimeMillis()}"
        val body = java.io.ByteArrayOutputStream().use { out ->
            out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
            out.write("Content-Disposition: form-data; name=\"media\"; filename=\"$name\"\r\n".toByteArray(Charsets.UTF_8))
            out.write("Content-Type: application/octet-stream\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            out.toByteArray()
        }
        val url = if (credential.isWebhook) {
            "https://qyapi.weixin.qq.com/cgi-bin/webhook/upload_media?key=${webhookKey(credential.webhookUrl)}&type=file"
        } else {
            "$API_BASE/cgi-bin/media/upload?access_token=${ensureToken()}&type=$type"
        }
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody("multipart/form-data; boundary=$boundary".toMediaType()))
            .build()
        return client.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) throw IOException("企业微信上传素材失败 HTTP ${response.code}: ${text.take(160)}")
            val json = requireWecomSuccess(text, "上传素材")
            json.optString("media_id").takeIf { it.isNotBlank() }
                ?: throw IOException("企业微信上传素材响应缺少 media_id")
        }
    }

    private suspend fun ensureToken(): String = tokenMutex.withLock {
        val cached = token
        if (cached != null && System.currentTimeMillis() < cached.expiresAt - 60_000L) return@withLock cached.value
        val url = "$API_BASE/cgi-bin/gettoken?corpid=${encode(credential.corpId)}&corpsecret=${encode(credential.corpSecret)}"
        val request = Request.Builder().url(url).get().build()
        val json = client.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) throw IOException("获取企业微信 token 失败 HTTP ${response.code}: ${text.take(160)}")
            requireWecomSuccess(text, "获取 token")
        }
        val value = json.optString("access_token")
        if (value.isBlank()) throw IOException("企业微信 token 响应缺少 access_token")
        val ttl = json.optLong("expires_in", 7200L).coerceAtLeast(60L) * 1000L
        token = Token(value, System.currentTimeMillis() + ttl)
        value
    }

    private suspend fun postJson(url: String, payload: JSONObject) {
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).await().use { response ->
            val text = response.readBoundedText()
            if (!response.isSuccessful) throw IOException("企业微信发送失败 HTTP ${response.code}: ${text.take(160)}")
            // 回执必须带 errcode 且为 0 才算发送成功：空响应/非 JSON/
            // 缺 errcode 都抛错，不再默认成功。
            try {
                requireWecomSuccess(text, "发送")
            } catch (e: IOException) {
                // 40014/42001：token 失效，清缓存让下次重取。
                val errcode = runCatching { JSONObject(text).wecomErrcodeOrNull() }.getOrNull()
                if (errcode == 40014 || errcode == 42001) token = null
                throw e
            }
        }
    }

    private fun webhookKey(url: String): String {
        val raw = url.substringAfter("key=", "").substringBefore('&')
        if (raw.isBlank()) throw IOException("企业微信 Webhook 地址缺少 key 参数")
        return raw
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val API_BASE = "https://qyapi.weixin.qq.com"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
