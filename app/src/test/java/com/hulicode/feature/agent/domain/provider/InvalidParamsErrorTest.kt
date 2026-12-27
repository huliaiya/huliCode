package com.hulicode.feature.agent.domain.provider

import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class InvalidParamsErrorTest {

    private fun httpErrorWithBody(code: Int, body: String): HttpException =
        HttpException(Response.error<Any>(code, body.toResponseBody(null)))

    @Test
    fun upstream_11133_server_error_wrapper_is_recoverable() {
        val body = """{"code":11133,"msg":"Invalid request parameters","requestId":"x",""" +
            """"retry_policy":{"retry":false},"extError":{"code":"400102",""" +
            """"message":"the request parameters were rejected by the model provider","param":"",""" +
            """"type":"invalid_request_error","StatusCode":400},"displayMsg":{"en":""" +
            """"The model cannot handle this request. Please retry"}}"""
        val enriched = httpErrorWithBody(400, body).enrichWithHttpErrorBody()
        assertTrue(enriched.isRecoverableInvalidParamsError())
        assertTrue(httpErrorWithBody(400, body).isRecoverableInvalidParamsError())
    }

    @Test
    fun plain_invalid_request_is_not_recoverable() {
        val body = """{"error":{"message":"Invalid value for 'temperature'",""" +
            """"type":"invalid_request_error","param":"temperature"}}"""
        assertFalse(httpErrorWithBody(400, body).isRecoverableInvalidParamsError())
        assertFalse(
            IllegalStateException("HTTP 400: Invalid request parameters")
                .isRecoverableInvalidParamsError()
        )
    }

    @Test
    fun wrapper_code_alone_is_not_recoverable() {
        assertFalse(
            IllegalStateException("HTTP 400 code=11133 model not found")
                .isRecoverableInvalidParamsError()
        )
    }

    @Test
    fun requires400AndEmptyOrMissingParam() {
        val wrapperBody = { paramField: String ->
            """{"code":11133,"msg":"Invalid request parameters",""" +
                """"extError":{"code":"400102","type":"invalid_request_error"$paramField},""" +
                """"displayMsg":{"en":"The model cannot handle this request. Please retry"}}"""
        }
        // param 缺失同样可恢复
        assertTrue(httpErrorWithBody(400, wrapperBody("")).isRecoverableInvalidParamsError())
        assertTrue(
            httpErrorWithBody(400, wrapperBody(""","param":null"""))
                .isRecoverableInvalidParamsError()
        )
        // param 指出具体参数：确定性参数错，哪怕带包装码/请重试也不降参
        assertFalse(
            httpErrorWithBody(400, wrapperBody(""","param":"temperature"""))
                .isRecoverableInvalidParamsError()
        )
        // 状态码不是 400：同样的包装文案也不算
        assertFalse(
            httpErrorWithBody(500, wrapperBody(",\"param\":\"\""))
                .isRecoverableInvalidParamsError()
        )
        assertFalse(httpErrorWithBody(401, wrapperBody("")).isRecoverableInvalidParamsError())
        // 无状态码锚点的裸文案不算
        assertFalse(
            IllegalStateException(
                "Invalid request parameters, server_error, please retry"
            ).isRecoverableInvalidParamsError()
        )
    }
}
