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

/** param 字段取值：JSON `"param":"x"` / `"param":""`、enrich 文案 `param=x` 都认。 */
private val PARAM_VALUE_REGEX =
    Regex("""["']?\bparam\b["']?\s*[:=]\s*("[^"]*"|'[^']*'|[^,\s}\]\)]*)""")
