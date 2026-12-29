package com.hulicode.feature.agent.domain.provider

import com.hulicode.core.net.LocalPolicyException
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
    // 终局错误（如免费次数超限）换 Key 无益，不轮换。
    if (hasTerminalProviderError()) return false
    // bad_response_status_code 包装透传的上游码与真实状态码同等对待：
    // param=401/403/402/429 是坏 Key/限流，必须切 Key，不能当网关瞬时
    // 错误同 Key 反复重发。同样受自定义码表约束。
    badResponseUpstreamStatusCode()?.let { upstream ->
        if (upstream in statusCodes) return true
    }
    // cause 链里有确定性非 Key 错误（参数错、模型不存在等）时优先否决：
    // 换 Key 也修不好，不能被外层余额/鉴权文案带偏去轮换。
    if (hasNonKeyDeterministicVeto(statusCodes)) return false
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
 * 这类错误与普通 403 的退避口径不同：多 Key 时先切 Key，全部 Key 都余额不足或
 * 单 Key 时也不快速失败——余额可能恢复、公益站额度可能刷新，应按用户配置的
 * 重试次数按余额退避（至少 5 秒起）重试（见 RetryPolicy 的余额退避与
 * ProviderInstanceFactory 的耗尽重开轮换）；普通 403 则按 [isForbidden403Error]
 * 走与 429 相同的指数退避。
 *
 * 判定必须有结构化锚点，不能只看文案：要么是明确的流内余额码，要么是
 * 402/403/429 状态码（结构化状态或 message 里的 `HTTP <code>`）加余额证据；
 * 400 只认明确余额码 token（如 Anthropic credit balance 的 `billing_error`），
 * 裸余额文案、500/401 上的余额文案都不算。cause 链里有确定性错误
 * （参数错、鉴权/权限码、模型不存在等）时优先否决，不被外层余额文案带偏。
 *
 * 原始 [HttpException] 的 message 只有状态码描述，余额证据在响应体里，
 * 须读错误体（[extractRawErrorBody] 有缓存，之后 enrich 仍能复用原文）；
 * 已 enrich 的异常则看 message 与保留的响应体原文。沿 cause 链查找，
 * 兼容上层包装。
 */
fun Throwable.isBalanceOrQuotaError(): Boolean {
    if (isConversationBlocked(this)) return false
    // 终局错误不是余额类：不走余额退避重试（次日前结果不变）。
    if (hasTerminalProviderError()) return false
    var candidate = false
    val candidateStatuses = mutableSetOf<Int>()
    var hardVeto = false
    // 400 平文节点先记下：若候选本身就是 400 明确余额码，它多半是同一错误的
    // 原始节点，不否决；候选来自别处时 400 参数错优先否决。
    var plain400Veto = false

    fun noteStatusCandidate(status: Int, texts: List<String>) {
        val lowerTexts = texts.map { it.lowercase() }
        val hasEvidence = lowerTexts.any { text -> BALANCE_MESSAGES.any { text.contains(it) } }
        val hasExplicitCode = lowerTexts.any { text ->
            BALANCE_STREAM_CODES.any { text.contains(it) }
        }
        when {
            status in BALANCE_HTTP_STATUS_CODES && hasEvidence -> {
                candidate = true
                candidateStatuses += status
            }
            status == 400 && hasExplicitCode -> {
                candidate = true
                candidateStatuses += status
            }
            status == 400 -> plain400Veto = true
            // 402/403 无余额证据是普通计费/权限拒绝：不单独否决同链的余额候选
            // （可能是同一错误被剥掉响应体的原始节点），但也没有候选时自然为 false。
            status in 400..499 && status != 408 && status != 429 &&
                status !in BALANCE_HTTP_STATUS_CODES -> hardVeto = true
        }
    }

    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        when (current) {
            is StreamApiException -> {
                val code = current.code.normalizedStreamCode()
                val numericStatus = current.code.streamStatusCode()
                when {
                    code in BALANCE_STREAM_CODES -> candidate = true
                    numericStatus != null -> noteStatusCandidate(
                        numericStatus,
                        listOfNotNull(current.code, current.message)
                    )
                    code in AUTH_PERMISSION_STREAM_CODES ||
                        code in NON_KEY_DETERMINISTIC_STREAM_CODES -> hardVeto = true
                    // 未知流内码只有余额文案不算：必须有明确流内码或状态码锚点。
                    else -> Unit
                }
            }
            is EnrichedHttpException -> noteStatusCandidate(
                current.statusCode,
                listOfNotNull(current.upstreamErrorBody, current.message)
            )
            is HttpException -> noteStatusCandidate(
                current.code(),
                listOfNotNull(current.extractRawErrorBody(), current.message)
            )
            else -> {
                val message = current.message?.lowercase().orEmpty()
                if (message.isNotEmpty()) {
                    // 类型已被上层剥掉时，只认 message 里明写的 HTTP 状态码加余额证据；
                    // 文案里的 type token（如 billing 的 invalid_request_error）不作否决。
                    HTTP_STATUS_IN_MESSAGE.findAll(message).forEach { match ->
                        match.groupValues[1].toIntOrNull()?.let { status ->
                            noteStatusCandidate(status, listOf(message))
                        }
                    }
                }
            }
        }
        current = current.cause
        depth++
    }
    if (hardVeto) return false
    if (plain400Veto && 400 !in candidateStatuses) return false
    return candidate
}

/**
 * 判断失败是否为普通 HTTP 403（无余额证据的拒绝）：结构化 403（[HttpException] /
 * [EnrichedHttpException] / 流内数字码 `"403"`），或类型已被剥掉时 message 里明写的
 * `HTTP 403`（如 Responses WebSocket 握手失败的 IOException 文案）。
 *
 * 公益站 / 上游 WAF / 网关的 403 常是瞬时限流、风控或线路拒绝，而非真权限问题，
 * 故与 429 同口径：多 Key 先切 Key，无 Key 可切或全部 Key 都 403 时按用户配置的
 * 重试次数退避重试（Retry-After 优先），不再确定性快速失败；真权限拒绝也只会
 * 重试到用户次数用完为止，不无限烧。余额类 403 不归这里：由
 * [isBalanceOrQuotaError] 分类、走余额退避。
 *
 * 流内明确权限码（`permission_error` / `PERMISSION_DENIED` / `forbidden` 等）是
 * 上游在流内给出的语义拒绝，不在此列，仍快速失败；cause 链里有鉴权/参数/不存在
 * 等确定性错误或 403 以外的 4xx（408/429 除外）时优先否决，不被外层 403 文案带偏。
 */
fun Throwable.isForbidden403Error(): Boolean {
    if (isConversationBlocked(this)) return false
    if (hasTerminalProviderError()) return false
    if (isBalanceOrQuotaError()) return false
    // 响应体明确鉴权/参数错的 403 不是普通 403：切完 Key 快速失败，不退避重试。
    if (isExplicitNonRetryable403Error()) return false
    // bad_response_status_code 透传的上游 403 错误体不可读，按普通 403 处理；
    // 外层包装 400 不能否决它。
    val badResponseUpstream = badResponseUpstreamStatusCode()
    var candidate = badResponseUpstream == 403
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val veto = when (current) {
            is LocalPolicyException -> true
            is java.security.cert.CertificateException -> true
            is StreamApiException -> {
                val code = current.code.normalizedStreamCode()
                val status = current.code.streamStatusCode()
                if (status == 403) candidate = true
                code in AUTH_PERMISSION_STREAM_CODES ||
                    code in NON_KEY_DETERMINISTIC_STREAM_CODES ||
                    (status != null && status in 400..499 &&
                        status != 403 && status != 408 && status != 429)
            }
            is EnrichedHttpException -> {
                if (current.statusCode == 403) candidate = true
                current.statusCode in 400..499 &&
                    current.statusCode != 403 && current.statusCode != 408 &&
                    current.statusCode != 429 &&
                    !(badResponseUpstream != null && current.statusCode == 400)
            }
            is HttpException -> {
                if (current.code() == 403) candidate = true
                current.code() in 400..499 &&
                    current.code() != 403 && current.code() != 408 &&
                    current.code() != 429 &&
                    !(badResponseUpstream != null && current.code() == 400)
            }
            else -> false
        }
        if (veto) return false
        if (!candidate) {
            val message = current.message?.lowercase().orEmpty()
            if (HTTP_STATUS_IN_MESSAGE.findAll(message)
                    .any { it.groupValues[1].toIntOrNull() == 403 }
            ) candidate = true
        }
        current = current.cause
        depth++
    }
    return candidate
}

/** 余额/额度可出现的 HTTP 状态码：402 计费、403 余额不足、429 额度耗尽。 */
private val BALANCE_HTTP_STATUS_CODES = setOf(402, 403, 429)

private val HTTP_STATUS_IN_MESSAGE = Regex("""\bhttp\s*(\d{3})\b""")

/** 鉴权/权限流内码：确定性错误，换 Key 前先否决余额/限流等软分类。 */
internal val AUTH_PERMISSION_STREAM_CODES = setOf(
    "invalid_api_key",
    "authentication_error",
    "permission_error",
    "permission_denied",
    "unauthenticated",
    "unauthorized",
    "forbidden"
)

/**
 * 确定性非 Key 流内码：参数错、上下文超限、模型不存在、体积超限。
 * 这类错误换 Key、退避重发都修不好，在 cause 链里出现即优先否决软分类。
 */
internal val NON_KEY_DETERMINISTIC_STREAM_CODES = setOf(
    "cyber_policy",
    "invalid_request_error",
    "invalid_request",
    "invalidparameter",
    "invalid_parameter",
    "invalid_argument",
    "bad_request",
    "badrequest",
    "context_window_exceeded",
    "context_length_exceeded",
    "input_length_error",
    "invalid_image_request",
    "not_found_error",
    "not_found",
    "model_not_found",
    "request_too_large",
    "response_too_large"
)

/**
 * cause 链里是否有确定性非 Key 错误：流内参数/不存在等码，或不在
 * [statusCodes] 切换码表内的 4xx 状态（408/429 除外）。有则换 Key 无益。
 */
internal fun Throwable.hasNonKeyDeterministicVeto(
    statusCodes: Set<Int> = DEFAULT_KEY_SWITCH_STATUS_CODES
): Boolean {
    // bad_response_status_code 的外层 400 只是包装码、不是参数错：
    // 上游码已单独分流（见 isKeySwitchFailure），不能让外层 400 把
    // param=401/403/429 的切 Key 判定否决掉。
    val badResponseWrapper = badResponseUpstreamStatusCode() != null
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val veto = when (current) {
            is StreamApiException -> {
                val numericStatus = current.code.streamStatusCode()
                current.code.normalizedStreamCode() in NON_KEY_DETERMINISTIC_STREAM_CODES ||
                    (numericStatus != null && numericStatus in 400..499 &&
                        numericStatus != 408 && numericStatus != 429 &&
                        numericStatus !in statusCodes)
            }
            is EnrichedHttpException -> current.statusCode in 400..499 &&
                current.statusCode != 408 && current.statusCode != 429 &&
                current.statusCode !in statusCodes &&
                !(badResponseWrapper && current.statusCode == 400)
            is HttpException -> current.code() in 400..499 &&
                current.code() != 408 && current.code() != 429 &&
                current.code() !in statusCodes &&
                !(badResponseWrapper && current.code() == 400)
            else -> false
        }
        if (veto) return true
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
