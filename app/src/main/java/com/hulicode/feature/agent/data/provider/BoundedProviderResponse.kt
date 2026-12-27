package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.domain.provider.StreamApiException
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

/**
 * Provider 响应体总量上限（字节）。
 *
 * 非流式请求 Retrofit 会先把整包缓冲进内存再交给 Gson，事后预算根本来不及拦截：
 * 异常/被劫持的上游（baseUrl 用户可自定义）可以下发数百 MB 把堆撑爆。
 * 在 OkHttp 拦截器层给响应体套计数 Source，超限在读入过程中即中断，
 * 成功与错误响应都受此约束。96MiB 容纳流式预算的极端组合
 * （正文 4M + 签名 4M + 图片 48M 字符及 JSON 转义/SSE 开销），正常响应远小于此。
 */
internal const val MAX_PROVIDER_RESPONSE_BYTES = 96L * 1024 * 1024

/** 给 [body] 套上总量上限；超限读时抛 [StreamApiException]（response_too_large，不重试）。 */
internal fun boundedResponseBody(
    body: ResponseBody,
    maxBytes: Long = MAX_PROVIDER_RESPONSE_BYTES
): ResponseBody {
    val counting = object : ForwardingSource(body.source()) {
        private var total = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read > 0) {
                total += read
                if (total > maxBytes) {
                    throw StreamApiException(
                        code = "response_too_large",
                        message = "上游返回内容异常（单次响应超过 ${maxBytes / 1024 / 1024}MB），已中断"
                    )
                }
            }
            return read
        }
    }
    val buffered = counting.buffer()
    return object : ResponseBody() {
        override fun contentType(): MediaType? = body.contentType()
        override fun contentLength(): Long = body.contentLength()
        override fun source(): BufferedSource = buffered
    }
}

/** 三家 provider 的 Retrofit 客户端共用：所有响应体（流式/非流式/错误）总量有界。 */
internal class BoundedProviderResponseInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body ?: return response
        return response.newBuilder().body(boundedResponseBody(body)).build()
    }
}
