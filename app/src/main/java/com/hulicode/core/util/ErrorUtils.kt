package com.hulicode.core.util

import android.content.Context
import com.hulicode.R
import java.io.IOException

/**
 * 把异常转换成对用户有意义的提示文本。
 *
 * 已知网络异常先给出归类文案，原始 message 随后保留：只透出系统原文（如
 * "Unable to resolve host ...: No address associated with hostname"）会让用户误判成域名不存在，
 * 而丢掉原文又不利于排查。空 message 的异常回退到异常类名（直接使用会显示成 "null"）。
 */
fun Throwable.toUserMessage(context: Context): String {
    val parts = mutableListOf<String>()
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 4) {
        val t = current
        val msg = t.message?.trim().orEmpty()
        val label = t.networkLabel(context)
        if (label != null) {
            parts.addIfAbsent(label)
            if (msg.isNotEmpty()) parts.addIfAbsent(msg)
        } else {
            parts.addIfAbsent(msg.ifEmpty { t.javaClass.simpleName })
        }
        current = t.cause
        depth++
    }
    return parts.joinToString(" · ").ifBlank { context.getString(R.string.common_error_unknown) }
}

private fun MutableList<String>.addIfAbsent(value: String) {
    if (none { it == value }) add(value)
}

/** 针对常见网络异常给出中文归类；非网络类异常返回 null，由原始 message 兜底。 */
private fun Throwable.networkLabel(context: Context): String? = when {
    // 502/504 多为上游网关掐断（测试的极短请求能过、真实长上下文调用超时），给出可操作说明。
    // 只认带 HTTP 语境的错误码，不做裸子串匹配，免得正文数字（如 token 数 1504）误判。
    message?.let { GATEWAY_CODE_REGEX.containsMatchIn(it) } == true ->
        context.getString(R.string.retry_error_gateway_timeout)
    this is java.net.UnknownHostException -> context.getString(R.string.network_error_dns)
    this is java.net.SocketTimeoutException -> context.getString(R.string.network_error_timeout)
    this is java.net.ConnectException -> context.getString(R.string.network_error_connect)
    // 服务器不认 SNI 域名（TLSV1_ALERT_UNRECOGNIZED_NAME）：多为代理节点解析到
    // 错误出口、或域名:端口上没有对应站点证书，给可操作指引而不是笼统的证书文案。
    this is javax.net.ssl.SSLException && message?.contains("UNRECOGNIZED_NAME", ignoreCase = true) == true ->
        context.getString(R.string.network_error_ssl_unrecognized_name)
    // SSLException / ConnectException / UnknownHostException 都是 IOException 子类，必须先于兜底匹配
    this is javax.net.ssl.SSLException -> context.getString(R.string.network_error_ssl)
    // HTTP/2 流重置（stream was reset: INTERNAL_ERROR 等）：原文对用户无意义，
    // 先给可操作说明（断流自动重发次数用完后才走到这里，用户可手动重试整轮），原文随后保留排查。
    this is IOException && message?.let { msg ->
        STREAM_RESET_MESSAGES.any { msg.contains(it, ignoreCase = true) }
    } == true -> context.getString(R.string.network_error_stream_reset)
    this is IOException -> null
    else -> null
}

private val STREAM_RESET_MESSAGES = listOf(
    "stream was reset", "stream reset", "refused_stream", "goaway",
    "connection reset", "reset by peer", "unexpected end of stream"
)

// 带 HTTP 语境的网关错误码：HTTP 504 / status 502 / code: 504 / (504) 等。
private val GATEWAY_CODE_REGEX = Regex(
    """(?i)(?:http|status|code|error)[^0-9]{0,12}(?:502|504)\b|\((?:502|504)\)"""
)
