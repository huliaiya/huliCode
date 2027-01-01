package com.hulicode.feature.imbridge.data

import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

/**
 * IM 边界降级：通道/回调抛 Exception 或 Error 只记录并降级该通道/该条消息，
 * 不冒泡成整进程崩溃。取消不属于降级范围，[imRethrowCancellation] 负责重抛。
 */
internal fun imBoundaryLog(tag: String, message: String, error: Throwable) {
    FileLogger.w(tag, message, error)
}

/** runCatching 包住挂起调用时先把取消重抛，其余失败记录后保留 Result 供调用方降级。 */
internal fun <T> Result<T>.imRethrowCancellation(tag: String, message: String): Result<T> =
    onFailure {
        if (it is CancellationException) throw it
        imBoundaryLog(tag, message, it)
    }

/** 同步回调（状态/消息）隔离：回调抛任何 Throwable 只记录，不打断通道循环。 */
internal fun imIsolateCallback(tag: String, message: String, block: () -> Unit) {
    runCatching(block).onFailure { imBoundaryLog(tag, message, it) }
}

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
            // OkHttp 回调线程上抛 Error 会打死进程：隔离并尽量以异常恢复协程。
            try {
                if (cont.isActive) cont.resumeWithException(e)
            } catch (t: Throwable) {
                imBoundaryLog("ImBridgeHttp", "HTTP 失败回调恢复协程失败", t)
            }
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                if (cont.isActive) cont.resume(response) else response.close()
            } catch (t: Throwable) {
                imBoundaryLog("ImBridgeHttp", "HTTP 响应回调恢复协程失败", t)
                runCatching { response.close() }
                if (cont.isActive) {
                    runCatching { cont.resumeWithException(IOException("HTTP 回调处理失败", t)) }
                }
            }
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
