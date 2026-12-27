package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.domain.provider.model.DEFAULT_KEY_SWITCH_STATUS_CODES
import retrofit2.HttpException

/**
 * 判断一次 LLM 调用失败是否可归因于当前使用的 API Key——即是否应触发多 Key 自动切换。
 *
 * 只认鉴权/权限、计费/额度与限流类失败：HTTP 状态码默认 401/402/403/429（可按提供商覆盖，
 * 见 [AIProviderConfig.keySwitchStatusCodes]），以及流内的额度/鉴权错误码（含 Anthropic 的
 * `authentication_error`/`permission_error`/`billing_error`、Gemini 的 `PERMISSION_DENIED`/
 * `RESOURCE_EXHAUSTED` 等别名，流内数字码如 `"429"` 按状态码同等对待）。5xx、408、超时、
 * DNS/连接故障与 `overloaded_error`/`api_error`/`UNAVAILABLE`/`DEADLINE_EXCEEDED`/
 * `not_found_error` 等服务端或模型错误属于服务端或链路问题，换 Key 无益，不应触发切换。
 *
 * [enrichWithHttpErrorBody] 会把 [HttpException] 包成 IllegalStateException 并把原异常挂在
 * cause 上，所以这里要沿 cause 链找状态码，找不到才退回消息文本匹配。
 */
fun Throwable.isKeySwitchFailure(statusCodes: Set<Int> = DEFAULT_KEY_SWITCH_STATUS_CODES): Boolean {
    if (isConversationBlocked(this)) return false
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        when (current) {
            is HttpException -> if (current.code() in statusCodes) return true
            is StreamApiException -> {
                if (current.code.normalizedStreamCode() in KEY_FAILURE_STREAM_CODES) return true
                // Gemini 等上游流内 error.code 是数字状态码（429 优先于 status 的 RESOURCE_EXHAUSTED
                // 被取到）：与 HTTP 状态码同等对待，同样受自定义码表约束，可真正收窄触发范围。
                if (current.code.streamStatusCode()?.let { it in statusCodes } == true) return true
            }
        }
        current = current.cause
        depth++
    }
    // 文案兜底沿 cause 链找：enrich 包装后顶层 message 可能只有状态码描述。
    val texts = mutableListOf<String>()
    var cursor: Throwable? = this
    var hops = 0
    while (cursor != null && hops < MAX_CAUSE_DEPTH) {
        cursor.message?.lowercase()?.let { texts.add(it) }
        cursor = cursor.cause
        hops++
    }
    if (texts.isEmpty()) return false
    // HTTP 状态码的文本兜底同样受 [statusCodes] 约束，否则自定义码表无法真正收窄触发范围
    if (statusCodes.any { code -> texts.any { it.contains("http $code") } }) return true
    return KEY_FAILURE_MESSAGES.any { needle -> texts.any { it.contains(needle) } }
}

private const val MAX_CAUSE_DEPTH = 5

/**
 * 判断失败是否为余额/额度类错误：如 HTTP 403 且响应体为
 * `Insufficient account balance`（code 为 `INSUFFICIENT_BALANCE`）、流内
 * `insufficient_balance` / `insufficient_quota` / `billing_error` 等。
 *
 * 这类错误与普通 403 权限拒绝不同：多 Key 时先切 Key，全部 Key 都余额不足或
 * 单 Key 时也不快速失败——余额可能恢复、公益站额度可能刷新，应按用户配置的
 * 重试次数退避重试（见 RetryPolicy 的余额退避与 ProviderInstanceFactory 的
 * 耗尽重开轮换）。故判定必须看错误码与文案，不能只看状态码：裸 403/402
 * 无余额证据时返回 false，仍按权限/计费确定性错误处理。
 *
 * 原始 [HttpException] 的 message 只有状态码描述，余额证据在响应体里，
 * 须读错误体（[extractRawErrorBody] 有缓存，之后 enrich 仍能复用原文）；
 * 已 enrich 的异常则看 message 与保留的响应体原文。沿 cause 链查找，
 * 兼容上层包装。
 */
fun Throwable.isBalanceOrQuotaError(): Boolean {
    if (isConversationBlocked(this)) return false
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val texts = mutableListOf<String>()
        when (current) {
            is StreamApiException -> {
                if (current.code.normalizedStreamCode() in BALANCE_STREAM_CODES) return true
                current.code?.let { texts.add(it) }
            }
            is EnrichedHttpException -> current.upstreamErrorBody?.let { texts.add(it) }
            is HttpException -> current.extractRawErrorBody()?.let { texts.add(it) }
        }
        current.message?.let { texts.add(it) }
        if (texts.any { text ->
                val lower = text.lowercase()
                BALANCE_MESSAGES.any { lower.contains(it) }
            }
        ) return true
        current = current.cause
        depth++
    }
    return false
}

/** 流内余额/额度错误码（均已小写，匹配前先经 normalizedStreamCode 归一）。 */
private val BALANCE_STREAM_CODES = setOf(
    "insufficient_balance",
    "insufficient_quota",
    "quota_exceeded",
    "usage_limit_reached",
    "usage_not_included",
    // Anthropic billing_error：credit balance too low，同属余额不足
    "billing_error"
)

/** 余额/额度文案（小写子串）：覆盖 HTTP 响应体、enrich 后 message 与流内文案。 */
private val BALANCE_MESSAGES = listOf(
    "insufficient account balance",
    "insufficient balance",
    "insufficient_balance",
    "insufficient quota",
    "insufficient_quota",
    "insufficient funds",
    "insufficient credit",
    "credit balance",
    "quota exceeded",
    "quota_exceeded",
    "billing_error",
    "余额不足",
    "余额不够",
    "额度不足",
    "额度已用完",
    "欠费"
)

/**
 * 流内可归因于当前 Key 的错误码（均已小写，匹配前先经 [normalizedStreamCode] 归一）。
 *
 * RetryPolicy 的不可重试集合直接引用本集合：两处若各维护一份，鉴权/权限码只进这里、没进
 * 不可重试集合时，流内错误会被判为可重试而绕过切 Key 回调、同 Key 反复重试。
 * 服务端瞬时错误别名（`overloaded_error`/`api_error`/`unavailable`/`deadline_exceeded`）
 * 与 `not_found_error` 不在此列：换 Key 无益，应同 Key 退避重试或直接报错。
 */
internal val KEY_FAILURE_STREAM_CODES = setOf(
    "insufficient_balance",
    "insufficient_quota",
    "quota_exceeded",
    "usage_limit_reached",
    "usage_not_included",
    "rate_limit_exceeded",
    "rate_limit_error",
    "too_many_requests",
    // Gemini RESOURCE_EXHAUSTED（429）/ Anthropic rate_limit_error 的限流别名
    "resource_exhausted",
    "invalid_api_key",
    "authentication_error",
    "permission_error",
    // Gemini PERMISSION_DENIED（403）/ UNAUTHENTICATED（401）
    "permission_denied",
    "unauthenticated",
    "unauthorized",
    "forbidden",
    // Anthropic billing_error（402）
    "billing_error"
)

private val KEY_FAILURE_MESSAGES = listOf(
    "invalid api key",
    "invalid_api_key",
    "incorrect api key",
    "insufficient_quota",
    "insufficient_balance",
    "insufficient account balance",
    "insufficient balance",
    "quota exceeded",
    "authentication_error",
    "permission_error",
    "permission_denied",
    "resource_exhausted",
    "billing_error",
    "rate limit",
    "rate_limit",
    "too many requests",
    "api key not valid",
    "api_key_invalid",
    "invalid x-api-key",
    "credit balance",
    "insufficient funds",
    "quota"
)
