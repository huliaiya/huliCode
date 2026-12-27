package com.hulicode.feature.settings.data.remote

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** 模型列表/测试响应有界读取：异常上游超大响应不能整包读入撑爆堆。 */
class ModelApiServiceBoundedTest {

    private fun body(text: String) = text.toResponseBody("application/json".toMediaType())

    @Test
    fun `正常响应完整读回`() {
        assertEquals("{\"data\":[]}", readBodyBounded(body("{\"data\":[]}"), 1024, true))
        assertEquals("", readBodyBounded(null, 1024, true))
    }

    @Test
    fun `超限且要求完整时抛错`() {
        try {
            readBodyBounded(body("x".repeat(4096)), 1024, failOnOverflow = true)
            fail("超限应抛错")
        } catch (e: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun `超限且只作展示时保留前缀`() {
        val result = readBodyBounded(body("x".repeat(4096)), 1024, failOnOverflow = false)
        assertEquals(1024, result.length)
    }
}
