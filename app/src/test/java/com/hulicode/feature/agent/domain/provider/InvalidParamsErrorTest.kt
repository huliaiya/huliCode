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
        // OpenAI 形态：第一个数字是请求值，上限在 supports at most 之后。
        assertEquals(
            65536,
            IllegalStateException(
                "max_tokens is too large: 128000. This model supports at most 65536 completion tokens"
            ).maxOutputTokensLimitFromError()
        )
        // Anthropic 形态：请求值 > 上限。
        assertEquals(
            64000,
            IllegalStateException(
                "max_tokens: 128000 > 64000, which is the maximum allowed number of output tokens"
            ).maxOutputTokensLimitFromError()
        )
        assertEquals(
            65536,
            IllegalStateException("max_tokens exceeds model's maximum output token limit of 65536")
                .maxOutputTokensLimitFromError()
        )
        assertEquals(
            65536,
            IllegalStateException("max_tokens must be between 1 and 65536")
                .maxOutputTokensLimitFromError()
        )
        assertEquals(
            8191,
            IllegalStateException("max_output_tokens must be less than 8192")
                .maxOutputTokensLimitFromError()
        )
        // Gemini 驼峰名与中文形态。
        assertEquals(
            65536,
            IllegalStateException("maxOutputTokens exceeds the maximum value of 65536")
                .maxOutputTokensLimitFromError()
        )
        assertEquals(
            65536,
            IllegalStateException("max_tokens 超过最大限制 65536").maxOutputTokensLimitFromError()
        )
        // 输入 + max_tokens 超上下文是上下文超限，不误判成输出上限。
        assertNull(
            IllegalStateException(
                "input tokens and max_tokens exceed the context limit of 131072"
            ).maxOutputTokensLimitFromError()
        )
    }

    @Test
    fun unsupported_max_tokens_field_is_deterministic() {
        // OpenAI 新模型拒 max_tokens、建议改 max_completion_tokens：
        // 被拒字段取 max_tokens，建议字段不能误判。
        val e = IllegalStateException(
            "Unsupported parameter: 'max_tokens' is not supported with this model. " +
                "Use 'max_completion_tokens' instead."
        )
        assertEquals("max_tokens", e.unsupportedMaxTokensField())
        assertTrue(e.isUnsupportedMaxTokensFieldError())
        assertFalse(isRetriableConversationError(e))
        assertTrue(isDeterministicClientError(e))
        // 反向：第三方端点只认 max_tokens。
        assertEquals(
            "max_completion_tokens",
            IllegalStateException("Unknown parameter: max_completion_tokens")
                .unsupportedMaxTokensField()
        )
        assertEquals(
            "max_completion_tokens",
            IllegalStateException("'max_completion_tokens' is not supported by this endpoint")
                .unsupportedMaxTokensField()
        )
        // 取值非法不是字段不支持，不换字段名。
        assertNull(
            IllegalStateException("Invalid parameter: max_tokens must be a positive integer")
                .unsupportedMaxTokensField()
        )
    }

    @Test
    fun max_tokens_learning_is_scoped_by_provider_and_model() {
        MaxTokensLearning.clear()
        try {
            val limitError = IllegalStateException(
                "max_tokens is too large: 128000. This model supports at most 65536 completion tokens"
            )
            assertNull(MaxTokensLearning.learnedLimit("p1", "https://a.example", "m1"))
            assertTrue(MaxTokensLearning.observe("p1", "https://a.example", "m1", limitError))
            assertEquals(65536, MaxTokensLearning.learnedLimit("p1", "https://A.example/", "m1"))
            assertEquals(65536, MaxTokensLearning.cap("p1", "https://a.example", "m1", 128000))
            assertEquals(4096, MaxTokensLearning.cap("p1", "https://a.example", "m1", 4096))
            // 换模型/换渠道不误压。
            assertNull(MaxTokensLearning.learnedLimit("p1", "https://a.example", "m2"))
            assertNull(MaxTokensLearning.learnedLimit("p2", "https://b.example", "m1"))
            // 更低上限覆盖、更高不回升。
            assertTrue(
                MaxTokensLearning.observe(
                    "p1", "https://a.example", "m1",
                    IllegalStateException("max_tokens exceeds the limit of 32768")
                )
            )
            assertEquals(32768, MaxTokensLearning.learnedLimit("p1", "https://a.example", "m1"))
            // 字段偏好学习。
            assertNull(MaxTokensLearning.learnedUseCompletionTokens("p1", "https://a.example", "m1"))
            assertTrue(
                MaxTokensLearning.observe(
                    "p1", "https://a.example", "m1",
                    IllegalStateException("Unsupported parameter: 'max_tokens'")
                )
            )
            assertEquals(
                true,
                MaxTokensLearning.learnedUseCompletionTokens("p1", "https://a.example", "m1")
            )
            // 无关错误不学习。
            assertFalse(
                MaxTokensLearning.observe(
                    "p1", "https://a.example", "m3",
                    IllegalStateException("HTTP 500: boom")
                )
            )
        } finally {
            MaxTokensLearning.clear()
        }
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

    @Test
    fun bad_response_upstream_status_code_drives_key_and_rate_limit_paths() {
        fun wrapped(param: String) = httpErrorWithBody(
            400,
            """{"error":{"message":"openai_error","type":"upstream_error",""" +
                """"code":"bad_response_status_code","param":"$param"}}"""
        )
        // param=401/403：坏 Key 切 Key，不当网关瞬时错误同 Key 重发。
        val unauthorized = wrapped("401")
        assertEquals(401, unauthorized.badResponseUpstreamStatusCode())
        assertFalse(unauthorized.isBadResponseStatusCodeError())
        assertTrue(unauthorized.isKeySwitchFailure())
        assertFalse(isRetriableNetworkError(unauthorized))
        assertTrue(isDeterministicClientError(unauthorized))
        assertEquals(401, unauthorized.toRetryErrorInfo().statusCode)

        val forbidden = wrapped("403")
        assertEquals(403, forbidden.badResponseUpstreamStatusCode())
        assertFalse(forbidden.isBadResponseStatusCodeError())
        assertTrue(forbidden.isKeySwitchFailure())
        // 上游 403 错误体不可读、无明确证据：按普通 403 退避，不快速失败。
        assertTrue(forbidden.isForbidden403Error())
        assertFalse(isDeterministicClientError(forbidden))
        assertEquals(RetryErrorKind.FORBIDDEN, forbidden.toRetryErrorInfo().kind)

        // param=429：限流分流，切 Key / 限流退避，不走网关退避。
        val limited = wrapped("429")
        assertEquals(429, limited.badResponseUpstreamStatusCode())
        assertFalse(limited.isBadResponseStatusCodeError())
        assertTrue(limited.isKeySwitchFailure())
        assertTrue(isRateLimitError(limited))
        assertFalse(isGatewayTimeoutError(limited))
        assertEquals(RetryErrorKind.RATE_LIMIT, limited.toRetryErrorInfo().kind)
        assertEquals(1_000L, retryDelayMillis(0, limited) { 0.0 })

        // param=404/422：确定性客户端错误，快速失败不切 Key 不重试。
        val notFound = wrapped("404")
        assertFalse(notFound.isBadResponseStatusCodeError())
        assertFalse(notFound.isKeySwitchFailure())
        assertTrue(isDeterministicClientError(notFound))

        // param=502/400/缺失：网关瞬时错误，退避重发。
        assertTrue(wrapped("502").isBadResponseStatusCodeError())
        assertTrue(wrapped("400").isBadResponseStatusCodeError())
        assertEquals(502, wrapped("502").badResponseUpstreamStatusCode())
        // 文案形态 bad response status code 401 同样解析。
        val textual = IllegalStateException(
            "HTTP 400: bad response status code 401 (code=bad_response_status_code)"
        )
        assertEquals(401, textual.badResponseUpstreamStatusCode())
        assertTrue(textual.isKeySwitchFailure())
    }

    @Test
    fun bad_response_multipleConflictingParams_doNotMisroute() {
        // 回显 param=401 与真正 param=503 同现：歧义不分流，按上游码未知
        // 走网关瞬时退避，不误切 Key 也不误快速失败。
        val body = """{"error":{"message":"openai_error","code":"bad_response_status_code","param":"401","upstream":{"param":"503"}}}"""
        val error = httpErrorWithBody(400, body)
        assertNull(error.badResponseUpstreamStatusCode())
        assertTrue(error.isBadResponseStatusCodeError())
        assertFalse(error.isKeySwitchFailure())
        assertFalse(isDeterministicClientError(error))
        // 一致的重复 param 仍正常分流。
        val consistent = httpErrorWithBody(
            400,
            """{"error":{"message":"openai_error","code":"bad_response_status_code","param":"401","upstream":{"param":"401"}}}"""
        )
        assertEquals(401, consistent.badResponseUpstreamStatusCode())
    }

    @Test
    fun explicit_403_evidence_requiresWordBoundary() {
        // 更长标识符里嵌着证据词不算明确鉴权/参数错，普通 403 退避口径保留。
        val error = httpErrorWithBody(
            403,
            """{"error":{"message":"Forbidden","code":"invalid_request_error_count_exceeded"}}"""
        )
        assertFalse(error.isExplicitNonRetryable403Error())
        assertTrue(error.isForbidden403Error())
    }

    @Test
    fun explicit_403_auth_or_param_error_is_not_retried_but_plain_403_is() {
        // 响应体明确鉴权错：切完 Key 快速失败，不按普通 403 退避重试。
        val invalidKey = httpErrorWithBody(
            403,
            """{"error":{"message":"Invalid API key","code":"invalid_api_key"}}"""
        )
        assertTrue(invalidKey.isExplicitNonRetryable403Error())
        assertTrue(invalidKey.isKeySwitchFailure())
        assertFalse(invalidKey.isForbidden403Error())
        assertTrue(isDeterministicClientError(invalidKey))

        val paramError = httpErrorWithBody(
            403,
            """{"error":{"message":"bad param","type":"invalid_request_error","param":"temperature"}}"""
        )
        assertTrue(paramError.isExplicitNonRetryable403Error())
        assertTrue(isDeterministicClientError(paramError))

        // 普通 403（WAF/风控、无明确证据）保留退避重试。
        val plain = httpErrorWithBody(403, """{"error":{"message":"Forbidden"}}""")
        assertFalse(plain.isExplicitNonRetryable403Error())
        assertTrue(plain.isForbidden403Error())
        assertFalse(isDeterministicClientError(plain))

        // 余额类 403 可能恢复，仍退避重试。
        val balance = httpErrorWithBody(
            403,
            """{"error":{"message":"Insufficient account balance","code":"insufficient_balance"}}"""
        )
        assertFalse(balance.isExplicitNonRetryable403Error())
        assertFalse(isDeterministicClientError(balance))
    }

    @Test
    fun penalty_learning_is_scoped_by_provider_and_model() {
        PenaltyLearning.clear()
        try {
            val error = IllegalStateException(
                "HTTP 400: invalid presence_penalty: only 0 is allowed for this model"
            )
            assertFalse(PenaltyLearning.shouldDisable("p1", "https://a.example", "m1"))
            assertTrue(PenaltyLearning.observe("p1", "https://a.example", "m1", error))
            // 跨轮/跨会话同渠道同模型直接关；换模型或换渠道不误关。
            assertTrue(PenaltyLearning.shouldDisable("p1", "https://a.example", "m1"))
            assertFalse(PenaltyLearning.shouldDisable("p1", "https://a.example", "m2"))
            assertFalse(PenaltyLearning.shouldDisable("p2", "https://b.example", "m1"))
            // 同一供应商换 baseUrl（改地址/换中转）不继承旧端点学习；
            // 同一端点等价写法（尾斜杠/host 大小写）仍命中。
            assertFalse(PenaltyLearning.shouldDisable("p1", "https://other.example", "m1"))
            assertTrue(PenaltyLearning.shouldDisable("p1", "https://A.example/", "m1"))
            // 无关错误不学习。
            assertFalse(
                PenaltyLearning.observe(
                    "p1", "https://a.example", "m3",
                    IllegalStateException("HTTP 500: boom")
                )
            )
            assertFalse(PenaltyLearning.shouldDisable("p1", "https://a.example", "m3"))
        } finally {
            PenaltyLearning.clear()
        }
    }
}
