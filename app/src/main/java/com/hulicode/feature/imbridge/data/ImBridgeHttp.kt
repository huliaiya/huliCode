package com.hulicode.feature.imbridge.data

import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.addSensitiveRedirectProtection
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

internal fun buildImBridgeClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .proxyAuthenticator(AppProxy.okHttpAuthenticator)
        .addSensitiveRedirectProtection()
        .build()

internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

/** 机器人通道 JSON 响应上限：平台接口响应不应超过此大小，超限按异常处理防 OOM。 */
internal const val IM_BRIDGE_MAX_RESPONSE_BYTES = 4 * 1024 * 1024

/**
 * 有界读取响应体文本：先看 Content-Length，再流式计数实际字节，
 * 超过 [maxBytes] 立即抛 IOException，不把无上限响应整包读入内存。
 * 替代各通道的 `body?.string()`（无上限，恶意/异常上游可打爆内存）。
 */
internal fun Response.readBoundedText(maxBytes: Int = IM_BRIDGE_MAX_RESPONSE_BYTES): String {
    val body = body ?: return ""
    val declared = body.contentLength()
    if (declared > maxBytes) {
        throw IOException("响应体超过上限 $maxBytes 字节")
    }
    val source = body.source()
    val buffer = okio.Buffer()
    var total = 0L
    while (true) {
        val read = source.read(buffer, 8192L)
        if (read == -1L) break
        total += read
        if (total > maxBytes) {
            throw IOException("响应体超过上限 $maxBytes 字节")
        }
    }
    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    return buffer.readString(charset)
}
