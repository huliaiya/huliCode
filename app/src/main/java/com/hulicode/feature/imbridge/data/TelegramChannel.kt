package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.InboundAttachment
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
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
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Telegram Bot API 长轮询通道（getUpdates 主动外连，无需公网回调）。
 *
 * 支持私聊与群聊文本消息；附件下载到内存后经 [IncomingMessage.attachments] 交给桥接层统一落盘；
 * 文本按 4096 字符切分，图片/视频/文件分类型发送。
 */
class TelegramChannel(
    private val botToken: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    private var scope: CoroutineScope? = null
    private var pollJob: Job? = null
    @Volatile private var running = false
    @Volatile private var offset: Long = 0
    private val seen = ConcurrentHashMap.newKeySet<String>()

    fun isConnected(): Boolean = running && pollJob?.isActive == true

    fun start() {
        if (running) return
        running = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
        pollJob = scope?.launch { pollLoop() }
    }

    fun stop() {
        running = false
        pollJob?.cancel()
        pollJob = null
        scope?.cancel()
        scope = null
        imIsolateCallback("TelegramChannel", "Telegram 状态回调失败") { onStatus("stopped", null) }
    }

    private suspend fun pollLoop() {
        onStatus("connecting", null)
        var backoff = 1_000L
        while (running && scope?.isActive == true) {
            val roundStartedAtNs = System.nanoTime()
            try {
                val body = post("getUpdates", JSONObject().put("offset", offset).put("timeout", 25).put("allowed_updates", JSONArray().put("message")))
                val result = runCatching { body?.optJSONArray("result") }.getOrNull()
                if (result != null && body != null) {
                    backoff = 1_000L
                    onStatus("connected", null)
                    for (i in 0 until result.length()) {
                        val update = result.optJSONObject(i) ?: continue
                        val updateId = update.optLong("update_id", -1L)
                        if (updateId < 0) continue
                        offset = maxOf(offset, updateId + 1)
                        // 逐条隔离：offset 已推进，一条坏消息只记录不拖掉同批其余消息。
                        runCatching {
                            val message = update.optJSONObject("message") ?: return@runCatching
                            parseMessage(message)?.let { onMessage(it) }
                        }.onFailure { imBoundaryLog("TelegramChannel", "Telegram 单条消息处理失败", it) }
                    }
                    // 成功轮次最小间隔 1s：服务端若立即返回空结果（不 honor 长轮询 timeout），防忙等打满网络。
                    val elapsedMs = (System.nanoTime() - roundStartedAtNs) / 1_000_000L
                    if (elapsedMs < 1_000L) delay(1_000L - elapsedMs)
                } else {
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000L)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                imBoundaryLog("TelegramChannel", "Telegram 轮询失败，退避重试", e)
                imIsolateCallback("TelegramChannel", "Telegram 状态回调失败") {
                    onStatus("error", (e.message ?: "轮询失败").take(200))
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun parseMessage(message: JSONObject): IncomingMessage? {
        val chat = message.optJSONObject("chat") ?: return null
        val chatId = chat.optLong("id")
        val from = message.optJSONObject("from")
        val userId = "tg:${chatId}:${from?.optLong("id") ?: chatId}"
        val text = message.optString("text").ifBlank { message.optString("caption") }
        val attachments = parseAttachments(message)
        if (text.isBlank() && attachments.isEmpty()) return null
        val msgId = message.optLong("message_id", -1L)
        // message_id 只在单个 chat 内唯一：跨 chat 同号是不同消息，去重键必须带 chatId，
        // 否则第二个群的同号消息（尤其附件）会被误杀。
        if (msgId > 0 && !seen.add("$chatId:$msgId")) return null
        if (seen.size > 2_000) seen.clear()
        return IncomingMessage(
            kind = com.hulicode.feature.imbridge.domain.ChannelKind.TELEGRAM,
            userId = userId,
            text = text,
            attachments = attachments,
            messageId = msgId.toString().takeIf { it != "-1" },
            isBot = from?.optBoolean("is_bot") == true
        )
    }

    private fun parseAttachments(message: JSONObject): List<InboundAttachment> {
        val out = mutableListOf<InboundAttachment>()
        // Telegram 文件须经 getFile 获取 file_path 后再下载，先记录 file_id 到 url 字段由发送方解析。
        // photo 是 PhotoSize 数组（不是对象）：此前 optJSONObject 恒为 null，图片附件全被误杀。
        message.optJSONArray("photo")?.let { photo ->
            val best = (0 until photo.length()).mapNotNull { idx -> photo.optJSONObject(idx) }
                .maxByOrNull { it.optInt("width", 0) * it.optInt("height", 0) }
            best?.optString("file_id")?.takeIf { it.isNotBlank() }?.let {
                out += InboundAttachment(
                    AttachmentKind.IMAGE, "photo.jpg", url = "tgfile:$it",
                    size = best.optLong("file_size", 0L)
                )
            }
        }
        message.optJSONObject("document")?.let { doc ->
            val id = doc.optString("file_id")
            if (id.isNotBlank()) {
                out += InboundAttachment(
                    AttachmentKind.FILE,
                    safeAttachmentName(doc.optString("file_name").ifBlank { "document" }),
                    url = "tgfile:$id",
                    size = doc.optLong("file_size", 0L)
                )
            }
        }
        message.optJSONObject("video")?.let { video ->
            val id = video.optString("file_id")
            if (id.isNotBlank()) {
                out += InboundAttachment(AttachmentKind.VIDEO, "video.mp4", url = "tgfile:$id", size = video.optLong("file_size", 0L))
            }
        }
        for ((field, kind, fallback) in listOf(
            Triple("animation", AttachmentKind.VIDEO, "animation.mp4"),
            Triple("video_note", AttachmentKind.VIDEO, "video_note.mp4"),
            Triple("audio", AttachmentKind.FILE, "audio.mp3"),
            Triple("voice", AttachmentKind.FILE, "voice.ogg")
        )) {
            message.optJSONObject(field)?.let { media ->
                val id = media.optString("file_id")
                if (id.isNotBlank()) {
                    out += InboundAttachment(
                        kind,
                        safeAttachmentName(media.optString("file_name").ifBlank { fallback }),
                        url = "tgfile:$id",
                        size = media.optLong("file_size", 0L)
                    )
                }
            }
        }
        return out
    }

    suspend fun sendText(target: String, text: String) {
        val chatId = chatId(target)
        for (chunk in splitForIm(text, 4096)) {
            post("sendMessage", JSONObject().put("chat_id", chatId).put("text", chunk))
        }
    }

    suspend fun sendMedia(target: String, name: String, bytes: ByteArray, kind: AttachmentKind) {
        val chatId = chatId(target)
        val method = when (kind) {
            AttachmentKind.IMAGE -> "sendPhoto"
            AttachmentKind.VIDEO -> "sendVideo"
            AttachmentKind.FILE -> "sendDocument"
        }
        val field = when (kind) {
            AttachmentKind.IMAGE -> "photo"
            AttachmentKind.VIDEO -> "video"
            AttachmentKind.FILE -> "document"
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .addFormDataPart(
                field, name,
                bytes.toRequestBody("application/octet-stream".toMediaType())
            )
            .build()
        execute("https://api.telegram.org/bot$botToken/$method", Request.Builder().url("https://api.telegram.org/bot$botToken/$method").post(body).build())
    }

    /** 解析 tgfile:<file_id> 附件为真实字节；供 ImBridgeManager 落盘前调用。 */
    suspend fun downloadAttachment(fileId: String): ByteArray? {
        val info = post("getFile", JSONObject().put("file_id", fileId)) ?: return null
        // Bot API 的 result 在顶层（getFile 返回 {"ok":true,"result":{...}}），不是 file 字段。
        val path = (info.optJSONObject("result") ?: info.optJSONObject("file"))
            ?.optString("file_path").orEmpty()
        if (path.isBlank() || path.contains("..") || path.startsWith("/")) return null
        val url = "https://api.telegram.org/file/bot$botToken/$path"
        val response = client.newCall(Request.Builder().url(url).get().build()).await()
        return response.use {
            if (!it.isSuccessful) return@use null
            val body = it.body ?: return@use null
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

    private suspend fun post(method: String, json: JSONObject): JSONObject? =
        execute(
            "https://api.telegram.org/bot$botToken/$method",
            Request.Builder()
                .url("https://api.telegram.org/bot$botToken/$method")
                .post(json.toString().toRequestBody(JSON))
                .build()
        )

    private suspend fun execute(url: String, request: Request): JSONObject? {
        val response = client.newCall(request).await()
        return response.use {
            val text = it.readBoundedText()
            if (!it.isSuccessful) throw IOException("Telegram HTTP ${it.code}: ${text.take(160)}")
            val root = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("Telegram 响应不是合法 JSON")
            if (!root.optBoolean("ok", false)) {
                throw IOException("Telegram 返回错误：${root.optString("description").ifBlank { text.take(160) }}")
            }
            root
        }
    }

    private fun chatId(target: String): String = target.substringBefore(':').substringAfter("tg:").ifBlank { target }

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

    private fun safeAttachmentName(raw: String): String =
        raw.replace(Regex("[^\\w.\\-()\\u4e00-\\u9fa5]"), "_").take(80).ifBlank { "file" }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val MAX_ATTACHMENT_BYTES = 50L * 1024 * 1024
    }
}
