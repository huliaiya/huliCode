package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.domain.provider.StreamApiException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** 非流式响应体总量上限：超限在读入过程中中断，不整包进内存。 */
class BoundedProviderResponseTest {

    @Test
    fun underLimit_readsFully() {
        val body = boundedResponseBody(
            "hello".toResponseBody("application/json".toMediaType()),
            maxBytes = 16
        )
        assertEquals("hello", body.string())
    }

    @Test
    fun overLimit_throwsResponseTooLarge() {
        val body = boundedResponseBody(
            "x".repeat(1024).toResponseBody("application/json".toMediaType()),
            maxBytes = 16
        )
        val e = assertThrows(StreamApiException::class.java) { body.string() }
        assertEquals("response_too_large", e.code)
    }
}
