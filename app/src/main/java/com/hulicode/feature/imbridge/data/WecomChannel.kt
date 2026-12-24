package com.hulicode.feature.imbridge.data

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.WecomCredential
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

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
    private val active = ConcurrentHashMap.newKeySet<String>()

    fun isConnected(): Boolean = credential.isApp || credential.isWebhook

    fun start() {
        active.add(KEY)
        onStatus("connected", null)
    }

    fun stop() {
        active.remove(KEY)
        token = null
        onStatus("stopped", null)
    }

    fun isActive(): Boolean = active.contains(KEY)

    suspend fun sendText(target: String, text: String) {
        if (text.isBlank()) return
        if (credential.isWebhook) {
            val payload = JSONObject()
                .put("msgtype", "text")
                .put("text", JSONObject().put("content", text))
            postJson(credential.webhookUrl, payload, checkWecomErrcode = true)
            return
        }
        require(credential.isApp) { "企业微信凭据未配置完整" }
        val payload = JSONObject()
            .put("touser", target.ifBlank { credential.target })
            .put("msgtype", "text")
            .put("agentid", credential.agentId.trim().toIntOrNull() ?: 0)
            .put("text", JSONObject().put("content", text))
            .put("safe", 0)
        postJson("$API_BASE/cgi-bin/message/send?access_token=${ensureToken()}", payload, checkWecomErrcode = true)
    }

    suspend fun sendMedia(target: String, name: String, bytes: ByteArray, kind: AttachmentKind) {
        if (bytes.isEmpty()) return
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
        postJson(url, payload, checkWecomErrcode = true)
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
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("企业微信上传素材失败 HTTP ${response.code}: ${text.take(160)}")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("企业微信上传素材响应不是合法 JSON")
            val errCode = json.optInt("errcode", 0)
            if (errCode != 0) throw IOException("企业微信上传素材失败（$errCode）：${json.optString("errmsg")}")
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
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("获取企业微信 token 失败 HTTP ${response.code}: ${text.take(160)}")
            runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("企业微信 token 响应不是合法 JSON")
        }
        val errCode = json.optInt("errcode", 0)
        if (errCode != 0) throw IOException("获取企业微信 token 失败（$errCode）：${json.optString("errmsg")}")
        val value = json.optString("access_token")
        if (value.isBlank()) throw IOException("企业微信 token 响应缺少 access_token")
        val ttl = json.optLong("expires_in", 7200L).coerceAtLeast(60L) * 1000L
        token = Token(value, System.currentTimeMillis() + ttl)
        value
    }

    private suspend fun postJson(url: String, payload: JSONObject, checkWecomErrcode: Boolean) {
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).await().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("企业微信发送失败 HTTP ${response.code}: ${text.take(160)}")
            if (checkWecomErrcode && text.isNotBlank()) {
                val json = runCatching { JSONObject(text) }.getOrNull()
                val errCode = json?.optInt("errcode", 0) ?: 0
                if (errCode != 0) {
                    // 40014/42001：token 失效，清缓存让下次重取。
                    if (errCode == 40014 || errCode == 42001) token = null
                    throw IOException("企业微信返回错误（$errCode）：${json?.optString("errmsg").orEmpty().ifBlank { text.take(160) }}")
                }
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
        const val KEY = "wecom"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
