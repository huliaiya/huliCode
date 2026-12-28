package com.hulicode.feature.agent.domain.provider

import retrofit2.HttpException

/**
 * 上游网关把服务端故障包装成 400 invalid params 的可恢复形态，如：
 * `HTTP 400: upstream 400: {"code":11133,"msg":"Invalid request parameters",...,
 * "extError":{"code":"400102","type":"invalid_request_error",...},
 * "displayMsg":{"en":"The model cannot handle this request. Please retry",...}}
 * (type=server_error)`。
 *
 * 这类错误 param 为空、不指出具体参数，且明确带 server_error / 请重试语义，
 * 与「参数真的写错」的确定性 400 不同：原样重发大概率仍撞同一上游状态，
 * 应由工作流逐级降参（裁工具输出、关惩罚参数、降思考档、剥快照、临时压缩）
 * 后再发。故识别必须同时满足：状态码确为 400、param 为空或缺失、命中
 * invalid params 证据与服务端/请重试证据；任一 param 指出具体参数、或
 * cause 链里有其它确定性状态/错误码，都按确定性错误快速失败不烧额度。
 */
fun Throwable.isRecoverableInvalidParamsError(): Boolean {
    if (isConversationBlocked(this)) return false
    if (isContextOverflowError(this)) return false
    val statuses = mutableSetOf<Int>()
    val text = buildString {
        var current: Throwable? = this@isRecoverableInvalidParamsError
        var depth = 0
        while (current != null && depth < 6) {
            val node = current
            node.message?.let { append(it).append('\n') }
            when (node) {
                is EnrichedHttpException -> {
                    statuses += node.statusCode
                    node.upstreamErrorBody?.let { append(it).append('\n') }
                }
                is StreamApiException -> {
                    node.code.streamStatusCode()?.let { statuses += it }
                    node.code?.let { append(it).append('\n') }
                    val code = node.code.normalizedStreamCode()
                    if (code in AUTH_PERMISSION_STREAM_CODES ||
                        (code in NON_KEY_DETERMINISTIC_STREAM_CODES &&
                            code != "invalid_request_error" && code != "invalid_request")
                    ) {
                        statuses += -1
                    }
                }
                is HttpException -> {
                    statuses += node.code()
                    runCatching { node.extractRawErrorBody() }
                        .getOrNull()?.let { append(it).append('\n') }
                }
                else -> {}
            }
            current = node.cause
            depth++
        }
    }.lowercase()

    // 状态码必须确为 400：结构化状态、流内数字码，或文案里明写的 HTTP 400 /
    // StatusCode 400。链里出现其它 4xx（或确定性流内码标记 -1）优先否决。
    if (statuses.any { it == -1 || (it in 400..499 && it != 400) }) return false
    val has400 = 400 in statuses ||
        Regex("""\bhttp\s*400\b""").containsMatchIn(text) ||
        Regex("""["']?statuscode["']?\s*[:=]\s*400\b""").containsMatchIn(text)
    if (!has400) return false

    // param 必须为空或缺失：任一处指出具体参数（如 param=temperature）即
    // 确定性参数错，哪怕同时带 server_error/请重试文案也不降参重发。
    val paramValues = PARAM_VALUE_REGEX.findAll(text).map { match ->
        match.groupValues[1].trim().trim('"', '\'', ',', ')', ']', '}')
    }
    if (paramValues.any { it.isNotEmpty() && it != "null" && it != "none" }) return false

    val invalidParams = "invalid request parameters" in text ||
        "invalid request parameter" in text ||
        "request parameters were rejected" in text
    if (!invalidParams) return false
    // 已知上游包装码：11133 / 400102 单独出现不算，必须与 invalid params 同现。
    val knownWrapperCode = Regex("""\b11133\b""").containsMatchIn(text) ||
        Regex("""\b400102\b""").containsMatchIn(text)
    val serverSideHint = "server_error" in text ||
        "cannot handle this request" in text ||
        "please retry" in text ||
        "模型无法处理此请求" in text ||
        "请重试" in text
    return knownWrapperCode || serverSideHint
}

/**
 * new-api 类网关把上游非 2xx 响应包装成的 opaque 错误，如
 * `HTTP 400: openai_error (code=bad_response_status_code)`：上游错误体不可读、
 * 网关只透传状态码（放在 param 里）并给出该 code，message 甚至只是
 * `openai_error`，不指出任何具体参数。
 *
 * 透传的上游状态码决定分流，不能一律当网关瞬时错误原样重发（坏 Key 会被
 * 反复重发、永不切 Key）：
 * - param 为 401/403/402 → 鉴权/权限/计费类，走多 Key 切换（见
 *   [Throwable.isKeySwitchFailure] 对 [badResponseUpstreamStatusCode] 的识别），
 *   无 Key 可切时 403 按普通 403 退避、401/402 确定性快速失败；
 * - param 为 429 → 限流，走切 Key / 限流退避；
 * - param 为其它 4xx（404/422 等）→ 确定性客户端错误，快速失败；
 * - param 缺失/为空、为 400、408 或 5xx → 上游渠道瞬时故障/线路拒绝，
 *   按网关类瞬时错误退避重发（至少 5 秒起、按用户配置次数，大上下文时
 *   先原样试阶段预算、仍失败再逐级瘦身，见 RetryPolicy 的网关口径）。
 *
 * 本函数只判最后一类。识别必须同时满足：命中 `bad_response_status_code`
 * （或文案形态 `bad response status code`）、外层状态确为 400（或流内同名
 * 错误码、无其它 4xx）、param 为空/缺失/纯数字；param 指出具体参数、
 * 或外层状态本身是 401/403/404/429 等另有专属处理的，一律不算。
 * 已吐字后仍不重发（结构化错误口径不变）。
 */
fun Throwable.isBadResponseStatusCodeError(): Boolean {
    val upstream = badResponseUpstreamStatusCode()
    if (upstream != null) {
        return upstream == 400 || upstream == 408 || upstream >= 500
    }
    return hasBadResponseWrapper()
}

/**
 * 解析 bad_response_status_code 包装里透传的上游状态码：new-api 把上游
 * 状态码放在 param（纯数字）里，部分形态写在文案 `bad response status
 * code 401` 里。不是该包装、param 指出具体参数、或 param 缺失/为空时
 * 返回 null（上游码未知，按网关瞬时错误口径处理，见上）。
 */
fun Throwable.badResponseUpstreamStatusCode(): Int? {
    if (!hasBadResponseWrapper()) return null
    val text = providerErrorText()
    val paramCodes = PARAM_VALUE_REGEX.findAll(text).mapNotNull { match ->
        match.groupValues[1].trim().trim('"', '\'', ',', ')', ']', '}')
            .toIntOrNull()?.takeIf { it in 400..599 }
    }.toList()
    // 400 可能只是外层包装码回显，不参与上游码判定；其余数字 param 必须
    // 一致才分流。多个不同上游码（如回显的 param=401 与真正的 param=503
    // 同现）属歧义：此前取第一个非 400 会误分流（误切 Key/误快速失败），
    // 现在按上游码未知处理，走网关瞬时退避且仍受用户次数封顶。
    val textualCodes = Regex("""bad response status code\s*(\d{3})\b""")
        .findAll(text).mapNotNull {
            it.groupValues[1].toIntOrNull()?.takeIf { code -> code in 400..599 }
        }.toList()
    val upstreamCodes = (paramCodes + textualCodes).filter { it != 400 }.distinct()
    if (upstreamCodes.size > 1) return null
    upstreamCodes.firstOrNull()?.let { return it }
    return paramCodes.firstOrNull() ?: textualCodes.firstOrNull()
}

/** 是否确为 bad_response_status_code 的 400 包装形态（不看上游码分流）。 */
private fun Throwable.hasBadResponseWrapper(): Boolean {
    if (isConversationBlocked(this)) return false
    if (isContextOverflowError(this)) return false
    if (isMultimodalNotEnabledError() || maxOutputTokensLimitFromError() != null) return false
    if (isUnsupportedPenaltyError()) return false
    val statuses = mutableSetOf<Int>()
    var streamCodeHit = false
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 6) {
        when (current) {
            is EnrichedHttpException -> statuses += current.statusCode
            is HttpException -> statuses += current.code()
            is StreamApiException -> {
                current.code.streamStatusCode()?.let { statuses += it }
                if (current.code.normalizedStreamCode() == "bad_response_status_code") {
                    streamCodeHit = true
                }
                val code = current.code.normalizedStreamCode()
                if (code in AUTH_PERMISSION_STREAM_CODES ||
                    code in NON_KEY_DETERMINISTIC_STREAM_CODES
                ) {
                    statuses += -1
                }
            }
            else -> {}
        }
        current = current.cause
        depth++
    }
    if (statuses.any { it == -1 || (it in 400..499 && it != 400) }) return false
    val text = providerErrorText()
    val codeHit = streamCodeHit ||
        "bad_response_status_code" in text ||
        "bad response status code" in text
    if (!codeHit) return false
    val has400 = 400 in statuses ||
        Regex("""\bhttp\s*400\b""").containsMatchIn(text) ||
        Regex("""bad response status code\s*\d{3}\b""").containsMatchIn(text)
    if (!has400 && !streamCodeHit) return false
    // param 指出具体参数即确定性参数错；纯数字是网关透传的上游状态码，放行。
    val paramValues = PARAM_VALUE_REGEX.findAll(text).map { match ->
        match.groupValues[1].trim().trim('"', '\'', ',', ')', ']', '}')
    }
    return paramValues.none {
        it.isNotEmpty() && it != "null" && it != "none" && it.toIntOrNull() == null
    }
}

/**
 * HTTP 403 且响应体明确给出鉴权/参数类确定性错误，如
 * `HTTP 403: {"error":{"code":"invalid_api_key",...}}`、
 * `invalid_request_error` 且 param 指出具体参数、模型不存在等。
 *
 * 普通 403（WAF/风控/线路拒绝、无明确证据）保留切 Key + 退避重试口径；
 * 但响应体已经明说 Key 无效/参数错时，同 Key 原样重发必然同样失败，
 * 切完 Key 仍失败就应快速失败，不再按用户次数反复烧额度。
 * 余额/额度类 403（可能恢复）与限流类 403 不在此列，仍退避重试；
 * bad_response_status_code 透传的上游 403 错误体不可读、无明确证据，
 * 同样按普通 403 处理。
 */
fun Throwable.isExplicitNonRetryable403Error(): Boolean {
    if (isConversationBlocked(this)) return false
    if (isBalanceOrQuotaError()) return false
    if (isRateLimitError(this)) return false
    var has403 = badResponseUpstreamStatusCode() == 403
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_EXPLICIT_403_DEPTH) {
        when (current) {
            is EnrichedHttpException -> if (current.statusCode == 403) has403 = true
            is HttpException -> if (current.code() == 403) has403 = true
            is StreamApiException -> if (current.code.streamStatusCode() == 403) has403 = true
            else -> {}
        }
        current = current.cause
        depth++
    }
    if (!has403) {
        // 类型已被剥掉时只认文案里明写的 HTTP 403。
        has403 = Regex("""\bhttp\s*403\b""").containsMatchIn(providerErrorText())
    }
    if (!has403) return false
    val text = providerErrorText()
    // 证据按词边界命中，不做裸子串：invalid_request_error_count 之类更长
    // 标识符、或文案中嵌着证据词的复合词不能把普通 403 误杀成快速失败。
    if (EXPLICIT_403_EVIDENCE_REGEX.containsMatchIn(text)) return true
    // param 指出具体参数（非纯数字上游码）即参数错。
    return PARAM_VALUE_REGEX.findAll(text).any { match ->
        val value = match.groupValues[1].trim().trim('"', '\'', ',', ')', ']', '}')
        value.isNotEmpty() && value != "null" && value != "none" &&
            value.toIntOrNull() == null
    }
}

private const val MAX_EXPLICIT_403_DEPTH = 6

/** 403 响应体里的确定性鉴权/参数证据（小写，文案已小写化；按词边界匹配）。 */
private val EXPLICIT_403_EVIDENCE = listOf(
    "invalid_api_key",
    "invalid api key",
    "incorrect api key",
    "api key not valid",
    "api_key_invalid",
    "invalid x-api-key",
    "authentication_error",
    "invalid_request_error",
    "invalid_parameter",
    "invalidparameter",
    "invalid_argument",
    "model_not_found",
    "not_found_error",
    "cyber_policy",
    "context_window_exceeded",
    "context_length_exceeded"
)

private val EXPLICIT_403_EVIDENCE_REGEX = Regex(
    EXPLICIT_403_EVIDENCE.joinToString("|") { Regex.escape(it) }
        .let { "(?<![a-z0-9_])(?:$it)(?![a-z0-9_])" }
)

/** param 字段取值：JSON `"param":"x"` / `"param":""`、enrich 文案 `param=x` 都认。 */
private val PARAM_VALUE_REGEX =
    Regex("""["']?\bparam\b["']?\s*[:=]\s*("[^"]*"|'[^']*'|[^,\s}\]\)]*)""")

/** 沿 cause 链拼错误文案（含上游原始 body），供确定性参数错误识别共用。 */
internal fun Throwable.providerErrorText(): String = buildString {
    var current: Throwable? = this@providerErrorText
    var depth = 0
    while (current != null && depth < 6) {
        val node = current
        node.message?.let { append(it).append('\n') }
        when (node) {
            is EnrichedHttpException -> node.upstreamErrorBody?.let { append(it).append('\n') }
            is StreamApiException -> node.code?.let { append(it).append('\n') }
            is HttpException -> runCatching { node.extractRawErrorBody() }
                .getOrNull()?.let { append(it).append('\n') }
            else -> {}
        }
        current = node.cause
        depth++
    }
}.lowercase()

/**
 * 上游端点未启用多模态却收到图片，如 vLLM 的
 * `Received multimodal data but multimodal processing is not enabled.
 * Use --enable-multimodal flag to enable multimodal processing.`
 * 模型元数据标了 vision、上游部署没开时会出现；原样重试必然同样失败，
 * 应剥掉本次发送的图片再发，而不是按瞬时错误反复重试后中断。
 */
fun Throwable.isMultimodalNotEnabledError(): Boolean {
    val text = providerErrorText()
    return ("multimodal" in text && ("not enabled" in text || "enable-multimodal" in text ||
        "multimodal processing is disabled" in text)) ||
        "does not support image" in text || "image input is not supported" in text ||
        "vision is not enabled" in text
}

/**
 * 输出上限超上游上限时解析其明示上限，如
 * `HTTP 400: max_tokens exceeds the limit of 65536 (code=upstream_rejected)`。
 * 模型元数据的 outputTokens 可能大于该部署的实际上限（如标 128k、端点只收 65536），
 * 解析到后把本次输出上限压到该值再发；手动原样重试只会重复撞同一上限。
 */
fun Throwable.maxOutputTokensLimitFromError(): Int? {
    val text = providerErrorText()
    val match = MAX_OUTPUT_LIMIT_REGEX.find(text) ?: return null
    return match.groupValues[1].replace(",", "").toIntOrNull()?.takeIf { it > 0 }
}

/**
 * 模型不接受非零重复惩罚参数，如推理模型的
 * `HTTP 400: invalid presence_penalty: only 0 is allowed for this model
 * (type=invalid_request_error)`。默认惩罚值（frequency 0.3 / presence 0.2）
 * 对这类模型每次请求都会撞同一 400，原样重试必然同样失败；应整组不下发
 * 惩罚参数再发（frequency_penalty 多半同样只许 0，一并去掉省一次往返）。
 *
 * 只认「参数名 + 不支持/只许 0」形态：presence_penalty / frequency_penalty
 * （含 Gemini 的 presencePenalty，文案已小写化）与 only 0 allowed /
 * not supported / unsupported / not allowed / unrecognized / unknown 在
 * 邻近窗口内同现。取值越界（如 must be between -2 and 2）不在此列，
 * 那是用户设置值本身的问题，不静默吞掉。
 */
fun Throwable.isUnsupportedPenaltyError(): Boolean {
    val text = providerErrorText()
    return UNSUPPORTED_PENALTY_REGEX.containsMatchIn(text)
}

private val UNSUPPORTED_PENALTY_REGEX = Regex(
    """(?:presence_?penalty|frequency_?penalty)[^.\n]{0,80}?(?:only\s+0(?:\.0+)?\s+(?:is\s+)?allowed|not\s+supported|unsupported|not\s+allowed|unrecognized|unknown)""" +
        """|(?:unsupported|unrecognized|unknown)[^.\n]{0,80}?(?:presence_?penalty|frequency_?penalty)"""
)

private val MAX_OUTPUT_LIMIT_REGEX = Regex(
    """\b(?:max_tokens|max_output_tokens|max_completion_tokens)\b[^0-9]{0,60}?(?:exceeds?(?:\s+the)?\s+limit\s+of|must\s+be\s*(?:<=|less\s+than\s+or\s+equal\s+to|at\s+most)|maximum(?:\s+value)?\s*(?:is|of|:)?|limit\s*(?:is|of|:)?)\s*([0-9][0-9,]*)"""
)
