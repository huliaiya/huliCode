package com.hulicode.feature.agent.domain.provider

import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun multimodal_not_enabled_is_deterministic() {
        val e = IllegalStateException(
            "LLM 调用失败: Received multimodal data but multimodal processing is not enabled. " +
                "Use --enable-multimodal flag to enable multimodal processing."
        )
        assertTrue(e.isMultimodalNotEnabledError())
        assertFalse(isRetriableConversationError(e))
        assertTrue(isDeterministicClientError(e))
        assertFalse(IllegalStateException("multimodal model ready").isMultimodalNotEnabledError())
    }

    @Test
    fun max_tokens_limit_is_parsed_and_deterministic() {
        val e = IllegalStateException(
            "LLM 调用失败: HTTP 400: max_tokens exceeds the limit of 65536 " +
                "(request id: 202612280714205004592tE5nEJY5) (code=upstream_rejected, type=upstream_error)"
        )
        assertEquals(65536, e.maxOutputTokensLimitFromError())
        assertFalse(isRetriableConversationError(e))
        assertTrue(isDeterministicClientError(e))
        assertEquals(
            8192,
            IllegalStateException("max_output_tokens must be <= 8,192").maxOutputTokensLimitFromError()
        )
        assertNull(IllegalStateException("context limit of 65536 exceeded").maxOutputTokensLimitFromError())
    }

    @Test
    fun penalty_only_zero_allowed_is_deterministic() {
        // 线上形态：推理模型只许 presence_penalty=0，默认 0.2 每次都撞 400。
        val e = IllegalStateException(
            "LLM 调用失败: HTTP 400: invalid presence_penalty: only 0 is allowed " +
                "for this model (type=invalid_request_error)"
        )
        assertTrue(e.isUnsupportedPenaltyError())
        assertFalse(isRetriableConversationError(e))
        assertTrue(isDeterministicClientError(e))
        assertFalse(e.isBadResponseStatusCodeError())
        // frequency / Gemini 驼峰名 / unsupported 形态同样认。
        assertTrue(
            IllegalStateException("invalid frequency_penalty: only 0.0 is allowed")
                .isUnsupportedPenaltyError()
        )
        assertTrue(
            IllegalStateException("presencePenalty is not supported for this model")
                .isUnsupportedPenaltyError()
        )
        assertTrue(
            IllegalStateException("Unsupported parameter: 'presence_penalty'")
                .isUnsupportedPenaltyError()
        )
        val body = """{"error":{"message":"invalid presence_penalty: only 0 is allowed",""" +
            """"type":"invalid_request_error","param":"presence_penalty"}}"""
        assertTrue(httpErrorWithBody(400, body).isUnsupportedPenaltyError())
        // 取值越界是设置值问题，不静默吞掉；无关文案不算。
        assertFalse(
            IllegalStateException("presence_penalty must be between -2 and 2")
                .isUnsupportedPenaltyError()
        )
        assertFalse(
            IllegalStateException("temperature is not supported for this model")
                .isUnsupportedPenaltyError()
        )
    }

    @Test
    fun bad_response_status_code_400_is_gateway_transient_not_deterministic() {
        // 线上形态：LLM 调用失败: HTTP 400: openai_error (code=bad_response_status_code)
        val body = """{"error":{"message":"openai_error","type":"openai_error",""" +
            """"code":"bad_response_status_code"}}"""
        val enriched = httpErrorWithBody(400, body).enrichWithHttpErrorBody()
        assertTrue(enriched.isBadResponseStatusCodeError())
        assertTrue(httpErrorWithBody(400, body).isBadResponseStatusCodeError())
        assertTrue(
            IllegalStateException(
                "LLM 调用失败: HTTP 400: openai_error (code=bad_response_status_code)"
            ).isBadResponseStatusCodeError()
        )
        // 按网关类瞬时错误退避重试，不再按普通 400 快速失败一次都不重试。
        assertTrue(isRetriableNetworkError(enriched))
        assertFalse(isDeterministicClientError(enriched))
        assertTrue(isGatewayTimeoutError(enriched))
        assertEquals(RetryErrorKind.SERVER_ERROR, enriched.toRetryErrorInfo().kind)
        assertEquals(400, enriched.toRetryErrorInfo().statusCode)
        // 网关退避下限 5 秒起（无 jitter 时精确值）。
        assertEquals(5_000L, retryDelayMillis(0, enriched) { 0.0 })
        // 流内同名错误码同样算；param 纯数字是网关透传的上游状态码，放行。
        assertTrue(
            StreamApiException("bad_response_status_code", "openai_error")
                .isBadResponseStatusCodeError()
        )
        val paramStatusBody = """{"error":{"message":"bad response status code 400",""" +
            """"type":"upstream_error","code":"bad_response_status_code","param":"400"}}"""
        assertTrue(httpErrorWithBody(400, paramStatusBody).isBadResponseStatusCodeError())
    }

    @Test
    fun bad_response_status_code_vetoes_keep_deterministic_and_key_paths() {
        // param 指出具体参数：确定性参数错，不被 opaque 包装口径带偏。
        val paramBody = """{"error":{"message":"openai_error",""" +
            """"code":"bad_response_status_code","param":"temperature"}}"""
        assertFalse(httpErrorWithBody(400, paramBody).isBadResponseStatusCodeError())
        assertTrue(isDeterministicClientError(httpErrorWithBody(400, paramBody)))
        // 401/429 另有切 Key/限流专属处理，不走这条原样重试口径。
        val body = """{"error":{"message":"openai_error","code":"bad_response_status_code"}}"""
        assertFalse(httpErrorWithBody(401, body).isBadResponseStatusCodeError())
        assertFalse(httpErrorWithBody(429, body).isBadResponseStatusCodeError())
        // 普通参数错 400 与无状态锚点的裸文案不算。
        val plainBody = """{"error":{"message":"Invalid value for 'temperature'",""" +
            """"type":"invalid_request_error","param":"temperature"}}"""
        assertFalse(httpErrorWithBody(400, plainBody).isBadResponseStatusCodeError())
        assertTrue(isDeterministicClientError(httpErrorWithBody(400, plainBody)))
        assertFalse(
            IllegalStateException("openai_error (code=bad_response_status_code)")
                .isBadResponseStatusCodeError()
        )
    }
}
