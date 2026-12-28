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
 * 网关只透传状态码并给出该 code，message 甚至只是 `openai_error`，不指出任何
 * 具体参数。这与「参数真的写错」的确定性 400 不同——多为上游渠道瞬时故障/
 * 线路拒绝，原样退避重发常能恢复；此前按普通 400 快速失败，整轮直接中断、
 * 一次都不重试。按网关类瞬时错误处理：退避至少 5 秒起、按用户配置次数重试，
 * 大上下文时先原样试阶段预算、仍失败再逐级瘦身（见 RetryPolicy 的网关口径）。
 *
 * 识别必须同时满足：命中 `bad_response_status_code`（或其文案形态
 * `bad response status code`）、状态确为 400（或流内同名错误码、无其它 4xx）、
 * param 为空/缺失/纯数字（new-api 用 param 透传上游状态码）；param 指出具体
 * 参数、或状态是 401/403/404/429 等另有专属处理（切 Key/限流）的，一律不算，
 * 不被这条口径带偏。已吐字后仍不重发（结构化错误口径不变）。
 */
fun Throwable.isBadResponseStatusCodeError(): Boolean {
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
        Regex("""bad response status code\s*400\b""").containsMatchIn(text)
    if (!has400 && !streamCodeHit) return false
    // param 指出具体参数即确定性参数错；纯数字是网关透传的上游状态码，放行。
    val paramValues = PARAM_VALUE_REGEX.findAll(text).map { match ->
        match.groupValues[1].trim().trim('"', '\'', ',', ')', ']', '}')
    }
    return paramValues.none {
        it.isNotEmpty() && it != "null" && it != "none" && it.toIntOrNull() == null
    }
}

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
