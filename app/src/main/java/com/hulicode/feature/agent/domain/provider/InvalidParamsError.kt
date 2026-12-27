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
 * 后再发。故识别必须同时命中 invalid params 证据与服务端/请重试证据，
 * 普通 invalid_request_error 不在此列，仍快速失败不烧额度。
 */
fun Throwable.isRecoverableInvalidParamsError(): Boolean {
    if (isConversationBlocked(this)) return false
    if (isContextOverflowError(this)) return false
    val text = buildString {
        var current: Throwable? = this@isRecoverableInvalidParamsError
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
