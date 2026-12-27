package com.hulicode.feature.agent.domain.provider

import com.hulicode.core.util.UpstreamErrorBodyCarrier
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import retrofit2.HttpException

/**
 * [enrichWithHttpErrorBody] 产出的异常：`message` 为「HTTP <code>: <detail>」可读文案，
 * [upstreamErrorBody] 保留上游错误响应体原文全文，供 [com.hulicode.core.util.AILogger] 完整落盘。
 */
class EnrichedHttpException(
    message: String,
    val statusCode: Int,
    override val upstreamErrorBody: String?,
    cause: Throwable
) : IllegalStateException(message, cause), UpstreamErrorBodyCarrier

/**
 * 把上游返回的 HTTP 错误转换成带**响应体**的异常，便于用户定位 4xx/5xx 的真实原因。
 *
 * Retrofit 的 [HttpException] 默认 message 只有 `"HTTP 400 Bad Request"` 这类状态码描述，
 * 服务端写在响应体里的具体原因（如 `model not found`、`invalid api key`、`Invalid value for tools`）
 * 不会被读出，用户只看到一句没用的状态码。这里把 errorBody 读出来拼到 message 里，
 * 原异常作为 cause 保留，并让产出异常携带原始响应体原文供日志完整记录。
 *
 * 注意：errorBody 只能读一次，调用后即被消费。
 */
fun Throwable.enrichWithHttpErrorBody(): Throwable {
    // 明确拒绝继续会话时，不能让下游通过 message、cause 或错误体回显上游原文。
    if (isConversationBlocked(this)) return ConversationBlockedException()
    if (this !is HttpException) return this
    val raw = extractRawErrorBody()
    val detail = extractHttpErrorDetail(raw)
    val composed = if (detail.isBlank()) {
        val base = message() ?: "HTTP ${code()}"
        if (isNonStandardHttpStatus(code())) {
            "$base (non-standard status; check proxy/gateway)"
        } else {
            base
        }
    } else {
        "HTTP ${code()}: $detail"
    }
    return EnrichedHttpException(composed, code(), raw, this)
}

/**
 * 读取并返回 [HttpException] 的 errorBody 原文（trim 后），非 [HttpException] 或为空返回 null。
 *
 * **注意：errorBody 只能读一次**——调用后该响应体即被消费，后续再读只会得到空串。
 * 因此仅在「即将丢弃该异常」的场景（如重试日志）使用，不要用在异常仍需向上抛出的路径上。
 */
/**
 * 已被提前读取的错误体：errorBody 只能读一次，提前读过的调用方把原文存这里，
 * 后续 [extractRawErrorBody] 直接复用。弱键，异常被回收后条目自动消失。
 */
private val consumedErrorBodies = java.util.WeakHashMap<Throwable, String>()

/** 错误响应体读取上限（字节）：超出部分截断，detail 提取不受影响。 */
private const val MAX_ERROR_BODY_BYTES = 256L * 1024

internal fun Throwable.extractRawErrorBody(): String? {
    if (this !is HttpException) return null
    synchronized(consumedErrorBodies) { consumedErrorBodies[this] }?.let { return it }
    // 错误体限量读：异常上游可用超大错误体撑爆内存，detail 只需前段即可定位。
    val raw = runCatching {
        val body = response()?.errorBody() ?: return@runCatching null
        val source = body.source()
        val buffer = okio.Buffer()
        while (buffer.size <= MAX_ERROR_BODY_BYTES) {
            val read = source.read(buffer, 8192)
            if (read == -1L) break
        }
        buffer.readUtf8(minOf(buffer.size, MAX_ERROR_BODY_BYTES)).trim()
    }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: return null
    synchronized(consumedErrorBodies) { consumedErrorBodies[this] = raw }
    return raw
}

/**
 * 从错误响应体原文抽出可读 detail：优先 `error.message` / 顶层 `message`，否则回退原文。
 * 解析失败（非 JSON 等）时回退原文前 500 字符，避免整段 HTML 撑爆日志与提示。
 */
internal fun extractHttpErrorDetail(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull()
    if (parsed != null && parsed.isJsonObject) {
        val obj = parsed.asJsonObject
        val error = obj.get("error")
        val errorObj = error?.takeIf { it.isJsonObject }?.asJsonObject
        val message = errorObj?.errorMessageText() ?: obj.errorMessageText() ?: firstText(
            error?.takeIf { it.isJsonPrimitive }
        )
        val code = errorObj?.errorCodeText() ?: obj.errorCodeText()
        val detail = when {
            !message.isNullOrBlank() && !code.isNullOrBlank() && !message.contains(code) ->
                "$message (code=$code)"
            !message.isNullOrBlank() -> message
            !code.isNullOrBlank() -> "code=$code"
            else -> null
        }
        if (!detail.isNullOrBlank()) return detail
    }
    return raw.trim().take(500)
}

internal fun JsonObject.errorMessageText(): String? = firstText(
    get("message"),
    get("msg"),
    get("error_msg"),
    get("errorMsg"),
    get("detail")
)

internal fun JsonObject.errorCodeText(): String? = firstText(
    get("code"),
    get("status"),
    get("error_code"),
    get("errcode"),
    get("ret")
)

internal fun JsonObject.errorTypeText(): String? = firstText(get("type"))

private fun firstText(vararg values: JsonElement?): String? =
    values.firstNotNullOfOrNull { element ->
        element
            ?.takeIf { it.isJsonPrimitive }
            ?.asJsonPrimitive
            ?.asString
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

private fun isNonStandardHttpStatus(code: Int): Boolean =
    code in 100..199 || code !in 200..599
