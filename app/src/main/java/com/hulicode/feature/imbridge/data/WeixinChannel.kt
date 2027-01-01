package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.InboundAttachment
import com.hulicode.feature.imbridge.domain.IncomingMessage
import com.hulicode.feature.imbridge.domain.WeixinCredential
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** 微信 iLink 机器人扫码登录；成功返回长期凭证。 */
private const val WEIXIN_DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com"
private const val WEIXIN_APP_CLIENT_VERSION = (2 shl 16) or (4 shl 8) or 10
private val WEIXIN_JSON = "application/json; charset=utf-8".toMediaType()

private suspend fun fetchWeixinQrcode(client: OkHttpClient): JSONObject {
    val body = JSONObject().put("local_token_list", JSONArray())
    val req = Request.Builder()
        .url("$WEIXIN_DEFAULT_BASE_URL/ilink/bot/get_bot_qrcode?bot_type=3")
        .headers(okhttp3.Headers.Builder().apply {
            add("iLink-App-Id", "bot")
            add("iLink-App-ClientVersion", WEIXIN_APP_CLIENT_VERSION.toString())
            add("Content-Type", "application/json")
        }.build())
        .post(body.toString().toRequestBody(WEIXIN_JSON))
        .build()
    client.newCall(req).await().use { response ->
        val text = response.readBoundedText()
        if (!response.isSuccessful) throw IOException("获取二维码失败 HTTP ${response.code}: ${text.take(200)}")
        return runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("二维码响应不是合法 JSON")
    }
}

/** 微信 iLink 机器人扫码登录；成功返回长期凭证。 */
suspend fun loginWeixinWithQrcode(
    client: OkHttpClient,
    isActive: () -> Boolean,
    onQrcode: (String) -> Unit,
    onStatus: (String, String) -> Unit
): WeixinCredential? {
    val commonHeaders = mapOf(
        "iLink-App-Id" to "bot",
        "iLink-App-ClientVersion" to WEIXIN_APP_CLIENT_VERSION.toString()
    )
    var current = fetchWeixinQrcode(client)
    var qrcode = current.optString("qrcode")
    var qrContent = current.optString("qrcode_img_content")
    if (qrcode.isBlank() || qrContent.isBlank()) throw IOException("二维码响应缺少 qrcode 字段")
    onQrcode(qrContent)
    onStatus("waiting", "用手机微信扫描二维码")

    val deadline = System.currentTimeMillis() + 5 * 60_000L
    var baseUrl = WEIXIN_DEFAULT_BASE_URL
    var scanned = false
    var refreshed = 0
    while (isActive() && System.currentTimeMillis() < deadline) {
        val resp: JSONObject? = try {
            val req = Request.Builder()
                .url("$baseUrl/ilink/bot/get_qrcode_status?qrcode=${URLEncoder.encode(qrcode, "UTF-8")}")
                .headers(okhttp3.Headers.Builder().apply { commonHeaders.forEach { (k, v) -> add(k, v) } }.build())
                .get()
                .build()
            client.newCall(req).await().use {
                if (!it.isSuccessful) return@use null
                runCatching { JSONObject(it.readBoundedText()) }.getOrNull()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            imBoundaryLog("WeixinChannel", "微信扫码状态轮询失败，继续等待", e)
            null
        }
        if (resp == null) {
            delay(1_000)
            continue
        }
        when (resp.optString("status")) {
            "wait" -> Unit
            "scaned" -> if (!scanned) {
                onStatus("scanned", "已扫码，正在确认授权")
                scanned = true
            }
            "scaned_but_redirect" -> {
                val host = resp.optString("redirect_host")
                // redirect_host 来自服务端响应：只接受微信自有域名，防止被改道到内网/第三方
                // 后把后续带 bot_token 的请求发过去。
                if (isWeixinHost(host)) baseUrl = "https://$host"
            }
            "binded_redirect" -> {
                onStatus("error", "这个微信号已经绑定过别的通道，请先在手机上解绑")
                return null
            }
            "confirmed" -> {
                val botToken = resp.optString("bot_token")
                val botId = resp.optString("ilink_bot_id")
                if (botToken.isBlank() || botId.isBlank()) {
                    onStatus("error", "服务端确认了登录但没有下发凭证")
                    return null
                }
                onStatus("confirmed", "登录成功")
                return WeixinCredential(
                    botToken = botToken,
                    botId = botId,
                    userId = resp.optString("ilink_user_id"),
                    baseUrl = resp.optString("baseurl").takeIf { it.isNotBlank() }
                )
            }
            "expired" -> {
                refreshed += 1
                if (refreshed > 3) {
                    onStatus("expired", "二维码多次过期，请重新发起登录")
                    return null
                }
                current = fetchWeixinQrcode(client)
                qrcode = current.optString("qrcode")
                qrContent = current.optString("qrcode_img_content")
                if (qrContent.isNotBlank()) {
                    onQrcode(qrContent)
                    onStatus("waiting", "二维码已刷新，请重新扫描")
                }
                scanned = false
            }
        }
        delay(1_000)
    }
    if (isActive()) onStatus("expired", "二维码已过期，请重新发起登录")
    return null
}

/** 微信 iLink 通道：长轮询收消息、HTTP 发消息、CDN 媒体 AES-128-ECB 加解密。 */
class WeixinChannel(
    private val credential: WeixinCredential,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit,
    private val onCredentialExpired: () -> Unit,
    /**
     * 发送者授权判定（桥接层注入）：附件在通道层下载，未授权发送者的附件
     * 绝不下载——此前任何人发大文件即可在授权校验前触发下载与内存占用。
     */
    private val isSenderAllowed: (String) -> Boolean = { true }
) {
    private val random = SecureRandom()
    @Volatile private var running = false
    private var scope: CoroutineScope? = null
    @Volatile private var syncBuf = ""
    @Volatile private var nextPollTimeoutMs = 35_000L
    @Volatile private var tokenStale = false
    private val seen = LinkedHashSet<String>()
    private val contextTokens = ConcurrentHashMap<String, String>()

    val botId: String get() = credential.botId

    fun isConnected(): Boolean = running

    fun start() {
        if (running) return
        running = true
        onStatus("connecting", null)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
        scope?.launch { runLoop() }
    }

    fun stop() {
        val wasRunning = running
        running = false
        scope?.cancel()
        scope = null
        if (wasRunning && !tokenStale) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler()).launch {
                runCatching {
                    postJson("ilink/bot/msg/notifystop", JSONObject().put("base_info", baseInfo()))
                }.imRethrowCancellation("WeixinChannel", "微信停止通知发送失败")
            }
        }
        imIsolateCallback("WeixinChannel", "微信状态回调失败") { onStatus("stopped", null) }
    }

    private suspend fun runLoop() {
        // 失败指数退避 2s 起翻倍、60s 封顶，成功重置；此前 2s,2s,30s 后清零循环，断网时仍高频重试。
        var backoffMs = 2_000L
        while (running) {
            val roundStartedAtNs = System.nanoTime()
            val resp = try {
                getUpdates()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!running) break
                imBoundaryLog("WeixinChannel", "微信长轮询失败，退避重试", e)
                imIsolateCallback("WeixinChannel", "微信状态回调失败") {
                    onStatus("error", (e.message ?: "连接失败").take(200))
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                continue
            }
            if (!running) break
            val timeout = resp.optLong("longpolling_timeout_ms", 0L)
            if (timeout > 0) nextPollTimeoutMs = timeout
            val code = errorCode(resp)
            if (code == STALE_TOKEN_ERRCODE) {
                tokenStale = true
                onStatus("idle", "登录凭证已失效，请重新扫码")
                running = false
                runCatching { onCredentialExpired() }
                    .onFailure { imBoundaryLog("WeixinChannel", "微信凭证失效回调失败", it) }
                break
            }
            if (code != 0) {
                onStatus("error", resp.optString("errmsg").ifBlank { "接口返回 $code" }.take(200))
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                continue
            }
            backoffMs = 2_000L
            onStatus("connected", null)
            val nextBuf = resp.optString("get_updates_buf")
            if (nextBuf.isNotBlank()) syncBuf = nextBuf
            val msgs = resp.optJSONArray("msgs") ?: JSONArray()
            for (i in 0 until msgs.length()) {
                val raw = msgs.optJSONObject(i) ?: continue
                val key = raw.optString("message_id").ifBlank { raw.opt("seq")?.toString().orEmpty() }
                if (!firstTime(key)) continue
                val inbound = runCatching { toInbound(raw) }
                    .imRethrowCancellation("WeixinChannel", "微信入站消息转换失败")
                    .getOrNull() ?: continue
                runCatching { onMessage(inbound) }
                    .onFailure { imBoundaryLog("WeixinChannel", "微信消息回调失败", it) }
            }
            // 成功轮次最小间隔 1s：服务端若立即返回空结果，防忙等打满网络。
            val elapsedMs = (System.nanoTime() - roundStartedAtNs) / 1_000_000L
            if (elapsedMs < 1_000L) delay(1_000L - elapsedMs)
        }
    }

    private suspend fun getUpdates(): JSONObject {
        val body = JSONObject()
            .put("get_updates_buf", syncBuf)
            .put("base_info", baseInfo())
        return try {
            postJson("ilink/bot/getupdates", body)
        } catch (e: SocketTimeoutException) {
            JSONObject().put("ret", 0).put("msgs", JSONArray())
        }
    }

    private suspend fun toInbound(raw: JSONObject): IncomingMessage? {
        val userId = raw.optString("from_user_id")
        if (userId.isBlank()) return null
        val senderAllowed = isSenderAllowed(userId)
        val texts = mutableListOf<String>()
        val attachments = mutableListOf<InboundAttachment>()
        var attachmentBytesTotal = 0L
        val items = raw.optJSONArray("item_list") ?: JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            // 未授权发送者：只保留文本交桥接层拒绝，附件不下载、context_token 不登记。
            if (!senderAllowed && item.optInt("type", 0) in setOf(2, 4, 5)) continue
            if (attachments.size >= MAX_INBOUND_ATTACHMENTS) continue
            if (attachmentBytesTotal >= MAX_INBOUND_TOTAL_BYTES) continue
            when (item.optInt("type", 0)) {
                1 -> item.optJSONObject("text_item")?.optString("text")?.let { texts += it }
                2 -> {
                    val image = item.optJSONObject("image_item") ?: continue
                    val media = image.optJSONObject("media") ?: continue
                    val mediaCopy = JSONObject(media.toString())
                    if (!mediaCopy.has("aes_key") || mediaCopy.optString("aes_key").isBlank()) {
                        val hex = image.optString("aeskey")
                        if (hex.isNotBlank()) {
                            mediaCopy.put(
                                "aes_key",
                                Base64.getEncoder().encodeToString(hexToBytes(hex))
                            )
                        }
                    }
                    val bytes = runCatching { downloadMedia(mediaCopy, MAX_INBOUND_TOTAL_BYTES - attachmentBytesTotal) }
                        .imRethrowCancellation("WeixinChannel", "微信图片下载失败")
                        .getOrNull() ?: continue
                    attachmentBytesTotal += bytes.size
                    attachments += InboundAttachment(
                        kind = AttachmentKind.IMAGE,
                        name = "weixin-${System.currentTimeMillis()}.png",
                        bytes = bytes,
                        size = bytes.size.toLong()
                    )
                }
                4 -> {
                    val file = item.optJSONObject("file_item") ?: continue
                    val media = file.optJSONObject("media") ?: continue
                    val bytes = runCatching { downloadMedia(media, MAX_INBOUND_TOTAL_BYTES - attachmentBytesTotal) }
                        .imRethrowCancellation("WeixinChannel", "微信文件下载失败")
                        .getOrNull() ?: continue
                    attachmentBytesTotal += bytes.size
                    attachments += InboundAttachment(
                        kind = AttachmentKind.FILE,
                        name = file.optString("file_name").ifBlank { "weixin-${System.currentTimeMillis()}.bin" },
                        bytes = bytes,
                        size = bytes.size.toLong()
                    )
                }
                5 -> {
                    val media = item.optJSONObject("video_item")?.optJSONObject("media") ?: continue
                    val bytes = runCatching { downloadMedia(media, MAX_INBOUND_TOTAL_BYTES - attachmentBytesTotal) }
                        .imRethrowCancellation("WeixinChannel", "微信视频下载失败")
                        .getOrNull() ?: continue
                    attachmentBytesTotal += bytes.size
                    attachments += InboundAttachment(
                        kind = AttachmentKind.VIDEO,
                        name = "weixin-${System.currentTimeMillis()}.mp4",
                        bytes = bytes,
                        size = bytes.size.toLong()
                    )
                }
                3 -> texts += "（发来一条语音，暂时还听不了，麻烦转成文字）"
            }
        }
        val text = texts.joinToString("\n").trim()
        if (text.isBlank() && attachments.isEmpty()) return null
        val contextToken = if (senderAllowed) raw.optString("context_token").takeIf { it.isNotBlank() } else null
        if (contextToken != null) {
            contextTokens[userId] = contextToken
            if (contextTokens.size > 256) {
                // 长期运行防无界增长：淘汰最早插入的键（LinkedHashMap 语义由 ConcurrentHashMap 无序，退化为随机淘汰即可）。
                val eldest = contextTokens.keys.iterator().next()
                if (eldest != userId) contextTokens.remove(eldest)
            }
        }
        return IncomingMessage(
            kind = ChannelKind.WEIXIN,
            userId = userId,
            text = text,
            attachments = attachments,
            messageId = raw.optString("message_id").ifBlank { raw.opt("seq")?.toString() },
            contextToken = contextToken,
            isBot = userId.isNotBlank() && userId == credential.botId
        )
    }

    private suspend fun downloadMedia(media: JSONObject, remainingQuota: Long = MEDIA_MAX_BYTES.toLong()): ByteArray {
        val limit = minOf(MEDIA_MAX_BYTES.toLong(), remainingQuota)
        val url = media.optString("full_url").takeIf { it.isNotBlank() }
            ?: media.optString("encrypt_query_param").takeIf { it.isNotBlank() }?.let {
                "$CDN_BASE_URL/download?encrypted_query_param=${URLEncoder.encode(it, "UTF-8")}"
            }
            ?: throw IOException("消息里没有可下载的地址")
        // full_url 由消息内容携带（攻击者可构造）：必须 https + 微信自有域名 + SSRF 校验，
        // 且不跟随重定向，否则可借下载打内网服务。
        requireWeixinCdnUrl(url)
        val pinned = com.hulicode.core.util.UrlSafety.pinnedClient(client, url)
        val response = pinned.newCall(Request.Builder().url(url).get().build()).await()
        val raw = response.use {
            if (!it.isSuccessful) throw IOException("CDN 下载失败 HTTP ${it.code}")
            val body = it.body ?: throw IOException("CDN 返回空内容")
            if (body.contentLength() > limit) throw IOException("媒体文件超过配额")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > limit) throw IOException("媒体文件超过配额")
                    out.write(buffer, 0, read)
                }
            }
            out.toByteArray()
        }
        if (raw.isEmpty() || raw.size > limit) throw IOException("媒体文件为空或超过配额")
        val aesKey = media.optString("aes_key")
        if (aesKey.isBlank()) return raw
        return decryptAesEcb(raw, parseAesKey(aesKey))
    }

    private fun firstTime(key: String): Boolean {
        if (key.isBlank()) return true
        if (!seen.add(key)) return false
        if (seen.size > 500) {
            val oldest = seen.firstOrNull()
            if (oldest != null) seen.remove(oldest)
        }
        return true
    }

    suspend fun sendText(userId: String, text: String) {
        if (text.isBlank()) return
        val items = JSONArray().put(
            JSONObject().put("type", 1).put("text_item", JSONObject().put("text", text))
        )
        sendMessage(userId, items)
    }

    suspend fun sendMedia(userId: String, name: String, bytes: ByteArray, kind: AttachmentKind) {
        if (bytes.size > MEDIA_MAX_BYTES) throw IOException("文件超过 100 MB，微信侧收不下")
        val uploaded = uploadMedia(userId, kind, bytes)
        val media = JSONObject()
            .put("encrypt_query_param", uploaded.downloadParam)
            .put("aes_key", Base64.getEncoder().encodeToString(uploaded.aesKeyHex.toByteArray(Charsets.UTF_8)))
            .put("encrypt_type", 1)
        val item = when (kind) {
            AttachmentKind.IMAGE -> JSONObject().put("type", 2).put(
                "image_item",
                JSONObject().put("media", media).put("mid_size", uploaded.cipherSize)
            )
            AttachmentKind.VIDEO -> JSONObject().put("type", 5).put(
                "video_item",
                JSONObject().put("media", media).put("video_size", uploaded.plainSize.toString())
            )
            AttachmentKind.FILE -> JSONObject().put("type", 4).put(
                "file_item",
                JSONObject().put("media", media).put("file_name", name).put("len", uploaded.plainSize.toString())
            )
        }
        sendMessage(userId, JSONArray().put(item))
    }

    private suspend fun sendMessage(userId: String, items: JSONArray) {
        val msg = JSONObject()
            .put("from_user_id", "")
            .put("to_user_id", userId)
            .put("client_id", generateClientId())
            .put("message_type", 2)
            .put("message_state", 2)
            .put("item_list", items)
        contextTokens[userId]?.let { msg.put("context_token", it) }
        val resp = postJson(
            "ilink/bot/sendmessage",
            JSONObject().put("msg", msg).put("base_info", baseInfo())
        )
        val code = errorCode(resp)
        if (code != 0) throw IOException(resp.optString("errmsg").ifBlank { "发送失败（$code）" })
    }

    private suspend fun uploadMedia(userId: String, kind: AttachmentKind, bytes: ByteArray): UploadedMedia {
        val plainSize = bytes.size.toLong()
        val cipherSize = aesEcbPaddedSize(plainSize)
        val rawMd5 = md5Hex(bytes)
        val filekey = randomHex(16)
        val aesKey = ByteArray(16).also(random::nextBytes)
        val resp = postJson(
            "ilink/bot/getuploadurl",
            JSONObject()
                .put("filekey", filekey)
                .put("media_type", when (kind) {
                    AttachmentKind.IMAGE -> 1
                    AttachmentKind.VIDEO -> 2
                    AttachmentKind.FILE -> 3
                })
                .put("to_user_id", userId)
                .put("rawsize", plainSize)
                .put("rawfilemd5", rawMd5)
                .put("filesize", cipherSize)
                .put("no_need_thumb", true)
                .put("aeskey", bytesToHex(aesKey))
                .put("base_info", baseInfo())
        )
        val code = errorCode(resp)
        if (code != 0) throw IOException(resp.optString("errmsg").ifBlank { "获取上传地址失败（$code）" })
        val uploadFullUrl = resp.optString("upload_full_url").trim()
        val uploadParam = resp.optString("upload_param")
        if (uploadFullUrl.isBlank() && uploadParam.isBlank()) throw IOException("getUploadUrl 没有返回上传地址")
        val cdnUrl = uploadFullUrl.ifBlank {
            "$CDN_BASE_URL/upload?encrypted_query_param=${URLEncoder.encode(uploadParam, "UTF-8")}&filekey=${URLEncoder.encode(filekey, "UTF-8")}"
        }
        // upload_full_url 同样来自服务端响应：校验后才把加密媒体 POST 过去，防 SSRF/外发。
        requireWeixinCdnUrl(cdnUrl)
        val ciphertext = encryptAesEcb(bytes, aesKey)
        var lastError: Exception? = null
        for (attempt in 1..3) {
            try {
                val req = Request.Builder()
                    .url(cdnUrl)
                    .post(ciphertext.toRequestBody(OCTET))
                    .build()
                val response = com.hulicode.core.util.UrlSafety.pinnedClient(client, cdnUrl)
                    .newCall(req).await()
                response.use {
                    val status = it.code
                    if (status in 400..499) {
                        val detail = it.header("x-error-message") ?: it.readBoundedText()
                        throw IOException("CDN 拒绝上传: ${detail.take(200)}")
                    }
                    if (status != 200) {
                        val detail = it.header("x-error-message") ?: "status $status"
                        throw IOException("CDN 上传失败: $detail")
                    }
                    val downloadParam = it.header("x-encrypted-param")
                        ?: throw IOException("CDN 响应缺少 x-encrypted-param")
                    return UploadedMedia(downloadParam, bytesToHex(aesKey), plainSize, cipherSize)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (e.message?.contains("CDN 拒绝上传") == true) throw e
                if (attempt < 3) delay(1_000L * attempt)
            } catch (e: Throwable) {
                // Error 不重试，记录后交发送边界降级。
                imBoundaryLog("WeixinChannel", "微信 CDN 上传失败", e)
                throw e
            }
        }
        throw lastError ?: IOException("CDN 上传失败")
    }

    private suspend fun postJson(endpoint: String, body: JSONObject): JSONObject {
        // 持久化的 baseUrl 若被篡改指向内网/第三方，bot_token 会随请求外发：非微信域名回退默认。
        val storedBase = credential.baseUrl?.trim()?.takeIf { it.isNotBlank() }
        val base = storedBase?.takeIf {
            runCatching { isWeixinHost(java.net.URI(it).host.orEmpty()) && it.startsWith("https://") }
                .getOrDefault(false)
        } ?: DEFAULT_BASE_URL
        val url = "${base.trimEnd('/')}/${endpoint.trimStart('/')}"
        val headers = okhttp3.Headers.Builder()
            .add("iLink-App-Id", "bot")
            .add("iLink-App-ClientVersion", ILINK_APP_CLIENT_VERSION.toString())
            .add("Content-Type", "application/json")
            .add("AuthorizationType", "ilink_bot_token")
            .add("X-WECHAT-UIN", randomWechatUin())
            .add("Authorization", "Bearer ${credential.botToken}")
            .build()
        val response = client.newCall(
            Request.Builder().url(url).headers(headers).post(body.toString().toRequestBody(JSON)).build()
        ).await()
        response.use {
            val text = it.readBoundedText()
            if (!it.isSuccessful) throw IOException("$endpoint HTTP ${it.code}: ${text.take(200)}")
            return runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("$endpoint: 响应不是合法 JSON: ${text.take(200)}")
        }
    }

    private fun baseInfo(): JSONObject =
        JSONObject().put("channel_version", ILINK_CHANNEL_VERSION).put("bot_agent", BOT_AGENT)

    private fun errorCode(resp: JSONObject): Int {
        val errcode = resp.optInt("errcode", 0)
        if (resp.has("errcode") && errcode != 0) return errcode
        val ret = resp.optInt("ret", 0)
        return if (ret != 0) ret else 0
    }

    private fun randomWechatUin(): String {
        val value = Integer.toUnsignedString(random.nextInt())
        return Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    }

    private fun generateClientId(): String =
        "hulicode-${System.currentTimeMillis().toString(36)}-${randomHex(4)}"

    private fun randomHex(bytes: Int): String =
        bytesToHex(ByteArray(bytes).also(random::nextBytes))

    private data class UploadedMedia(
        val downloadParam: String,
        val aesKeyHex: String,
        val plainSize: Long,
        val cipherSize: Long
    )

    private companion object {
        const val DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com"
        const val CDN_BASE_URL = "https://novac2c.cdn.weixin.qq.com/c2c"
        const val ILINK_APP_CLIENT_VERSION = (2 shl 16) or (4 shl 8) or 10
        const val ILINK_CHANNEL_VERSION = "2.4.10"
        const val BOT_AGENT = "HuliCode/1.0"
        const val STALE_TOKEN_ERRCODE = -14
        const val MEDIA_MAX_BYTES = 100 * 1024 * 1024
        const val MAX_INBOUND_ATTACHMENTS = 10
        const val MAX_INBOUND_TOTAL_BYTES = 100L * 1024 * 1024
        val JSON = "application/json; charset=utf-8".toMediaType()
        val OCTET = "application/octet-stream".toMediaType()
    }
}

/**
 * 微信 iLink API 域名：只认 ilinkai（可带数字后缀）子域，登录响应/存量凭据里的
 * baseUrl 命中才用——任意 *.weixin.qq.com 子域都收 bot token 的口子太宽。
 */
private fun isWeixinHost(host: String): Boolean {
    val h = host.trim().lowercase().trimEnd('.')
    return Regex("^ilinkai\\d*\\.weixin\\.qq\\.com$").matches(h)
}

/** 微信媒体 CDN 域名：只认 *.cdn.weixin.qq.com（如 novac2c.cdn.weixin.qq.com）。 */
private fun isWeixinCdnHost(host: String): Boolean {
    val h = host.trim().lowercase().trimEnd('.')
    return h == "cdn.weixin.qq.com" || h.endsWith(".cdn.weixin.qq.com")
}

private fun requireWeixinCdnUrl(url: String) {
    val uri = runCatching { java.net.URI(url) }.getOrNull()
        ?: throw IOException("媒体地址非法")
    if (uri.scheme != "https" || !isWeixinCdnHost(uri.host.orEmpty()) || uri.userInfo != null) {
        throw IOException("媒体地址不是微信 CDN，已拒绝下载")
    }
    com.hulicode.core.util.UrlSafety.rejectReason(url)?.let { throw IOException(it) }
}

private fun aesEcbPaddedSize(plainSize: Long): Long = ((plainSize + 1 + 15) / 16) * 16

private fun parseAesKey(base64Key: String): ByteArray {
    val decoded = Base64.getDecoder().decode(base64Key)
    if (decoded.size == 16) return decoded
    val ascii = String(decoded, Charsets.US_ASCII)
    if (decoded.size == 32 && ascii.matches(Regex("^[0-9a-fA-F]{32}$"))) return hexToBytes(ascii)
    throw IOException("无法解析 aes_key（解出 ${decoded.size} 字节）")
}

private fun encryptAesEcb(plain: ByteArray, key: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    return cipher.doFinal(plain)
}

private fun decryptAesEcb(ciphertext: ByteArray, key: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
    return cipher.doFinal(ciphertext)
}

private fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim()
    require(clean.length % 2 == 0) { "非法 hex 长度" }
    return ByteArray(clean.length / 2) { i ->
        clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}

private fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

private fun md5Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
