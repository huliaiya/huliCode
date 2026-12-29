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
 * （或文案形态 `bad response status code`）、外层状态确为 400 包装或
 * 5xx 网关码（如线上 `HTTP 504: openai_error (code=bad_response_status_code)`，
 * 外层 504 本身就是上游码，此前只认 400 包装会漏判成不重试；或流内同名
 * 错误码、无其它 4xx）、param 为空/缺失/纯数字；param 指出具体参数、
 * 或外层状态本身是 401/403/404/429 等另有专属处理的，一律不算。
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
    paramCodes.firstOrNull()?.let { return it }
    textualCodes.firstOrNull()?.let { return it }
    // param/文案都没透传上游码时，外层 5xx 本身就是上游网关码
    // （HTTP 504 + code=bad_response_status_code）：按该码分流，
    // 否则上游码未知会被当普通错误、瘦身与网关退避都触发不了。
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 6) {
        val status = when (current) {
            is EnrichedHttpException -> current.statusCode
            is HttpException -> current.code()
            is StreamApiException -> current.code.streamStatusCode()
            else -> null
        }
        if (status != null && status >= 500) return status
        current = current.cause
        depth++
    }
    // 无结构化状态时认文案里明写的 HTTP 5xx（纯文本包装形态）。
    return Regex("""\bhttp\s*(5\d\d)\b""").find(text)
        ?.groupValues?.get(1)?.toIntOrNull()
}

/** 是否确为 bad_response_status_code 包装形态（400 包装或 5xx 外层，不看上游码分流）。 */
private fun Throwable.hasBadResponseWrapper(): Boolean {
    if (isConversationBlocked(this)) return false
    if (isContextOverflowError(this)) return false
    if (isMultimodalNotEnabledError() || maxOutputTokensLimitFromError() != null) return false
    if (isUnsupportedPenaltyError() || isUnsupportedMaxTokensFieldError()) return false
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
    // 外层 400 包装与外层 5xx 网关码同等成立：部分网关直接以
    // HTTP 504 返回该 code，不再包一层 400。
    val hasWrapperStatus = 400 in statuses || statuses.any { it >= 500 } ||
        Regex("""\bhttp\s*(?:400|5\d\d)\b""").containsMatchIn(text) ||
        Regex("""bad response status code\s*\d{3}\b""").containsMatchIn(text)
    if (!hasWrapperStatus && !streamCodeHit) return false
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
    // 输入 + max_tokens 超上下文窗口是上下文超限（走压缩），不是输出上限本身：
    // 文案里的数字是窗口大小，拿它压输出上限只会把请求压错方向。
    if (isContextOverflowError(this)) return null
    val text = providerErrorText()
    for ((regex, strictLess) in MAX_OUTPUT_LIMIT_PATTERNS) {
        val raw = regex.find(text)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: continue
        val value = raw.replace(",", "").toIntOrNull() ?: continue
        val limit = if (strictLess) value - 1 else value
        if (limit > 0) return limit
    }
    return null
}

/**
 * Chat Completions 输出上限字段名被端点拒绝，如 OpenAI 新模型的
 * `Unsupported parameter: 'max_tokens' is not supported with this model.
 * Use 'max_completion_tokens' instead.`，或反过来第三方端点只认 max_tokens、
 * 拒 max_completion_tokens。字段按主机猜测（见 usesMaxCompletionTokens）
 * 猜错时原样重试必然同样 400；应换另一个字段名重发并跨轮记住。
 * 只认「不支持/未知 + 字段名」邻近形态，且被拒字段取最先出现的那个——
 * 提示里建议改用的字段名不能误判成被拒字段。
 */
fun Throwable.isUnsupportedMaxTokensFieldError(): Boolean =
    unsupportedMaxTokensField() != null

/** 被拒的输出上限字段名（max_tokens / max_completion_tokens），无此形态返回 null。 */
fun Throwable.unsupportedMaxTokensField(): String? {
    val text = providerErrorText()
    val match = UNSUPPORTED_MAX_TOKENS_FIELD_REGEX.find(text) ?: return null
    // 两种 alternation 分别捕获字段名，取命中的那组。
    return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
}

private val UNSUPPORTED_MAX_TOKENS_FIELD_REGEX = Regex(
    """(?:unsupported|unrecognized|unknown|not\s+supported|not\s+allowed)\s+(?:parameter|field|argument)?\s*[:=]?\s*['"']?(max_tokens|max_completion_tokens)\b""" +
        """|['"']?(max_tokens|max_completion_tokens)['"']?\s+(?:is\s+)?(?:not\s+supported|unsupported|not\s+allowed|unrecognized|unknown)\b"""
)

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

/**
 * 输出上限解析的文案形态（按特异性排序，第二项为「严格小于」需减一）。
 * 数字必须锚在上限措辞之后：`max_tokens is too large: 128000. This model
 * supports at most 65536` 里第一个数字是请求值，取它等于没压。
 */
private val MAX_OUTPUT_LIMIT_PATTERNS: List<Pair<Regex, Boolean>> = listOf(
    // Anthropic: max_tokens: 128000 > 64000, which is the maximum allowed...
    Regex("""\b(?:max_tokens|max_output_tokens|max_completion_tokens|maxoutputtokens)\b\s*[:=]?\s*[0-9][0-9,]*\s*>\s*([0-9][0-9,]*)""") to false,
    // max_tokens must be between 1 and 65536 / in range [1, 65536]
    Regex("""\b(?:max_tokens|max_output_tokens|max_completion_tokens|maxoutputtokens)\b[^0-9]{0,40}?(?:between|range)\s*\[?\s*[0-9][0-9,]*\s*(?:and|,|-|to)\s*([0-9][0-9,]*)""") to false,
    // 严格小于：must be less than 65536 / < 65536（不含等号时上限减一）
    Regex("""\b(?:max_tokens|max_output_tokens|max_completion_tokens|maxoutputtokens)\b[^0-9]{0,60}?(?:must\s+be\s*(?:less\s+than|<)|<)\s*([0-9][0-9,]*)""") to true,
    // 请求值在前：max_tokens value 128000 exceeds the limit of 65536
    Regex("""\b(?:max_tokens|max_output_tokens|max_completion_tokens|maxoutputtokens)\b[^0-9]{0,40}?[0-9][0-9,]*[^0-9]{0,60}?(?:exceeds?|greater\s+than|too\s+large)[^0-9]{0,60}?(?:limit\s*(?:is|of|:)?|maximum(?:\s+allowed)?(?:\s+value)?\s*(?:is|of|:)?|at\s+most)\s*([0-9][0-9,]*)""") to false,
    // 通用：字段名邻近窗口内出现上限措辞 + 数字（含中文超过/上限）
    Regex(
        """\b(?:max_tokens|max_output_tokens|max_completion_tokens|maxoutputtokens)\b[^0-9]{0,160}?(?:exceeds?(?:\s+the)?(?:\s+model'?s)?(?:\s+maximum)?(?:\s+output)?(?:\s+token)?\s+limit\s+of|exceeds?(?:\s+the)?\s+maximum(?:\s+allowed)?(?:\s+value)?(?:\s+of|\s+is|:)?|must\s+be\s*(?:<=|less\s+than\s+or\s+equal\s+to|at\s+most|no\s+more\s+than)|maximum(?:\s+allowed)?(?:\s+value)?\s*(?:is|of|:)?|limit\s*(?:is|of|:)?|supports?\s+at\s+most|at\s+most|no\s+more\s+than|greater\s+than\s+the\s+maximum(?:\s+of)?|too\s+large[^0-9]{0,20}?[0-9][0-9,]*[^0-9]{0,80}?(?:at\s+most|maximum(?:\s+allowed)?(?:\s+value)?\s*(?:is|of|:)?|limit\s*(?:is|of|:)?)|超过[^0-9]{0,30}?(?:最大|上限)|超出[^0-9]{0,30}?(?:最大|上限)|最大(?:输出)?(?:限制|上限)?\s*(?:为|是|:)?|上限\s*(?:为|是|:)?)\s*([0-9][0-9,]*)"""
    ) to false,
    // 无字段名但明说输出上限：maximum output tokens is 65536 / output token limit of 65536
    Regex("""(?:maximum|max)\s+output\s+tokens?\s*(?:is|of|:)?\s*([0-9][0-9,]*)|output\s+token\s+limit\s*(?:is|of|:)?\s*([0-9][0-9,]*)""") to false,
    // 中文无字段名：最大输出 token 数为 65536
    Regex("""最大输出\s*(?:token\s*)?(?:数|量)?\s*(?:为|是|:)\s*([0-9][0-9,]*)""") to false
)
