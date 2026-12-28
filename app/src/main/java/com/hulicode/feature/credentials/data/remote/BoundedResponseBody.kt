package com.hulicode.feature.credentials.data.remote

import okhttp3.Response
import java.io.IOException

/** OAuth/验证类接口的响应体上限：令牌与用户信息远小于此，超限按异常响应处理。 */
internal const val MAX_CREDENTIAL_RESPONSE_BYTES = 256 * 1024

/**
 * 有界读取响应体文本：服务端/中间人返回超大正文时不无限缓冲进内存。
 * 超限抛 [IOException]（调用方按网络异常处理，不误报成功）。
 */
internal fun Response.readBoundedString(limitBytes: Int = MAX_CREDENTIAL_RESPONSE_BYTES): String {
    val body = body ?: return ""
    val source = body.source()
    val buffer = okio.Buffer()
    var total = 0L
    while (true) {
        val read = source.read(buffer, 8192L)
        if (read == -1L) break
        total += read
        if (total > limitBytes) throw IOException("response_too_large")
    }
    return buffer.readUtf8()
}
