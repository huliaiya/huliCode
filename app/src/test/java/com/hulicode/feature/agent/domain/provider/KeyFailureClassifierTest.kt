package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.domain.provider.model.DEFAULT_KEY_SWITCH_STATUS_CODES
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * 多 Key 切换的失败判定（[Throwable.isKeySwitchFailure]）：默认码表、可配置覆盖与 cause 链追溯。
 */
class KeyFailureClassifierTest {

    private fun httpError(code: Int): HttpException =
        HttpException(Response.error<Any>(code, "{}".toResponseBody(null)))

    private fun httpErrorWithBody(code: Int, body: String): HttpException =
        HttpException(Response.error<Any>(code, body.toResponseBody(null)))

    @Test
    fun default_codes_trigger_switch() {
        DEFAULT_KEY_SWITCH_STATUS_CODES.forEach { code ->
            assertTrue("HTTP $code 应触发切换", httpError(code).isKeySwitchFailure())
        }
    }

    @Test
    fun transient_codes_do_not_trigger_switch() {
        listOf(408, 500, 502, 503, 504).forEach { code ->
            assertFalse("HTTP $code 不应触发切换", httpError(code).isKeySwitchFailure())
        }
    }

    @Test
    fun custom_codes_override_default() {
        val custom = setOf(400, 418)
        assertTrue(httpError(400).isKeySwitchFailure(custom))
        assertFalse("自定义码表未含 401 时不应切换", httpError(401).isKeySwitchFailure(custom))
    }

    @Test
    fun stream_codes_and_message_fallback() {
        assertTrue(StreamApiException("insufficient_quota", "m").isKeySwitchFailure())
        assertTrue(StreamApiException("rate_limit_exceeded", "m").isKeySwitchFailure())
        assertTrue(IllegalStateException("HTTP 401 from upstream").isKeySwitchFailure())
        assertFalse(IllegalStateException("HTTP 500 Internal Server Error").isKeySwitchFailure())
    }

    @Test
    fun cause_chain_is_followed() {
        val wrapped = IllegalStateException("wrapped", httpError(403))
        assertTrue(wrapped.isKeySwitchFailure())
    }

    /** Anthropic type / Gemini status 的鉴权、权限、计费、限流别名都应触发切 Key。 */
    @Test
    fun anthropic_gemini_key_aliases_trigger_switch() {
        listOf(
            "authentication_error", "invalid_api_key", "permission_error",
            "PERMISSION_DENIED", "UNAUTHENTICATED", "billing_error",
            "RESOURCE_EXHAUSTED", "rate_limit_error", "too_many_requests"
        ).forEach { code ->
            assertTrue("流内码 $code 应触发切换", StreamApiException(code, "m").isKeySwitchFailure())
        }
        // 消息文本兜底同样认别名 token
        assertTrue(IllegalStateException("upstream RESOURCE_EXHAUSTED").isKeySwitchFailure())
        assertTrue(IllegalStateException("billing_error: payment required").isKeySwitchFailure())
    }

    /** 服务端瞬时别名与模型不存在不归因于 Key，不触发切换。 */
    @Test
    fun server_and_not_found_aliases_do_not_trigger_switch() {
        listOf(
            "overloaded_error", "api_error", "UNAVAILABLE", "DEADLINE_EXCEEDED",
            "not_found_error", "model_not_found", "invalid_request_error"
        ).forEach { code ->
            assertFalse("流内码 $code 不应触发切换", StreamApiException(code, "m").isKeySwitchFailure())
        }
    }

    /** 流内数字码按 HTTP 状态码判定，且受自定义码表约束（可真正收窄）。 */
    @Test
    fun numeric_stream_codes_follow_status_code_table() {
        listOf("401", "402", "403", "429").forEach { code ->
            assertTrue("流内数字码 $code 应触发切换", StreamApiException(code, "m").isKeySwitchFailure())
        }
        listOf("404", "408", "500", "503", "504", "529").forEach { code ->
            assertFalse("流内数字码 $code 不应触发切换", StreamApiException(code, "m").isKeySwitchFailure())
        }
        val onlyRateLimit = setOf(429)
        assertTrue(StreamApiException("429", "m").isKeySwitchFailure(onlyRateLimit))
        assertFalse(
            "自定义码表未含 401 时流内数字码 401 不应切换",
            StreamApiException("401", "m").isKeySwitchFailure(onlyRateLimit)
        )
    }

    /**
     * HTTP 403 余额不足：证据在响应体里（原始 HttpException 的 message 只有
     * 状态码描述），须读错误体识别；同时仍触发多 Key 切换（先切 Key）。
     */
    @Test
    fun http403_insufficient_balance_body_is_balance_error_and_switches_key() {
        val body = """{"error":{"message":"Insufficient account balance","code":"INSUFFICIENT_BALANCE"}}"""
        val error = httpErrorWithBody(403, body)
        assertTrue(error.isBalanceOrQuotaError())
        assertFalse(error.isForbidden403Error())
        assertTrue(error.isKeySwitchFailure())
        // 读过错误体后 enrich 仍能复用原文拼出可读文案（缓存不丢）
        val enriched = error.enrichWithHttpErrorBody()
        assertTrue(enriched.message.orEmpty().contains("Insufficient account balance"))
        assertTrue(enriched.isBalanceOrQuotaError())
    }

    /** 普通 403 无余额证据：不是余额错误，仍先切 Key，耗尽后按普通 403 退避重试。 */
    @Test
    fun plain_http403_permission_is_not_balance_error() {
        val error = httpErrorWithBody(403, """{"error":{"message":"permission denied","code":"forbidden"}}""")
        assertFalse(error.isBalanceOrQuotaError())
        assertTrue(error.isKeySwitchFailure())
        assertTrue(error.isForbidden403Error())
        assertTrue(error.enrichWithHttpErrorBody().isForbidden403Error())
        assertFalse(httpError(403).isBalanceOrQuotaError())
        assertFalse(httpError(402).isBalanceOrQuotaError())
    }

    /**
     * 普通 403 分类：结构化 403 与文案 HTTP 403（WS 握手形态）都算；
     * 流内明确权限码、401/402/400 与确定性 cause 不算，仍快速失败。
     */
    @Test
    fun forbidden403_classification() {
        assertTrue(httpError(403).isForbidden403Error())
        assertTrue(StreamApiException("403", "m").isForbidden403Error())
        assertTrue(
            IllegalStateException("Responses WebSocket handshake failed with HTTP 403: Forbidden")
                .isForbidden403Error()
        )
        assertTrue(IllegalStateException("wrapped", httpError(403)).isForbidden403Error())
        // 流内明确权限码不是普通 403
        listOf("permission_error", "PERMISSION_DENIED", "forbidden", "unauthorized")
            .forEach { code ->
                assertFalse("流内码 $code 不应算普通 403", StreamApiException(code, "m").isForbidden403Error())
            }
        assertFalse(httpError(401).isForbidden403Error())
        assertFalse(httpError(402).isForbidden403Error())
        assertFalse(httpError(429).isForbidden403Error())
        // 确定性 cause 否决外层 403 文案
        assertFalse(IllegalStateException("HTTP 403 forbidden", httpError(401)).isForbidden403Error())
        assertFalse(
            IllegalStateException(
                "HTTP 403 forbidden",
                StreamApiException("invalid_request_error", "bad param")
            ).isForbidden403Error()
        )
    }

    /** 流内余额/额度码与文案、包装异常都应识别为余额错误并触发切 Key。 */
    @Test
    fun stream_and_wrapped_balance_errors_are_recognized() {
        listOf(
            "insufficient_balance", "INSUFFICIENT_BALANCE", "insufficient_quota",
            "quota_exceeded", "billing_error"
        ).forEach { code ->
            val e = StreamApiException(code, "m")
            assertTrue("流内码 $code 应为余额/额度错误", e.isBalanceOrQuotaError())
            assertTrue("流内码 $code 应触发切换", e.isKeySwitchFailure())
        }
        assertTrue(IllegalStateException("HTTP 403: Insufficient account balance").isBalanceOrQuotaError())
        assertTrue(
            IllegalStateException(
                "wrapped",
                httpErrorWithBody(403, """{"code":"insufficient_balance"}""")
            ).isBalanceOrQuotaError()
        )
        assertFalse(StreamApiException("permission_error", "m").isBalanceOrQuotaError())
        assertFalse(IllegalStateException("HTTP 403 forbidden").isBalanceOrQuotaError())
    }

    /** 余额分类必须有状态码/明确流内码锚点，裸文案与错状态码不算。 */
    @Test
    fun balance_requiresStatusCodeOrExplicitStreamCode() {
        // 裸余额文案、无明确流内码的流内文案都不算
        assertFalse(IllegalStateException("Insufficient account balance").isBalanceOrQuotaError())
        assertFalse(IllegalStateException("insufficient_balance").isBalanceOrQuotaError())
        assertFalse(
            StreamApiException("server_error", "Insufficient account balance")
                .isBalanceOrQuotaError()
        )
        assertFalse(StreamApiException(null, "余额不足").isBalanceOrQuotaError())
        // 错状态码上的余额文案不算（401 鉴权、500 服务端、400 普通文案）
        assertFalse(
            httpErrorWithBody(401, """{"error":{"message":"Insufficient balance"}}""")
                .isBalanceOrQuotaError()
        )
        assertFalse(
            httpErrorWithBody(500, """{"error":{"message":"Insufficient balance"}}""")
                .isBalanceOrQuotaError()
        )
        assertFalse(
            httpErrorWithBody(400, """{"error":{"message":"Insufficient balance"}}""")
                .isBalanceOrQuotaError()
        )
        // 402/429 加余额证据、400 加明确余额码、流内数字码加余额文案都算
        assertTrue(
            httpErrorWithBody(402, """{"error":{"message":"Insufficient balance"}}""")
                .isBalanceOrQuotaError()
        )
        assertTrue(
            httpErrorWithBody(429, """{"error":{"code":"insufficient_quota"}}""")
                .isBalanceOrQuotaError()
        )
        assertTrue(
            httpErrorWithBody(400, """{"error":{"type":"billing_error","message":"credit balance too low"}}""")
                .isBalanceOrQuotaError()
        )
        assertTrue(
            StreamApiException("403", "Insufficient account balance").isBalanceOrQuotaError()
        )
        assertTrue(
            IllegalStateException("HTTP 403: Insufficient account balance")
                .isBalanceOrQuotaError()
        )
    }

    /** cause 链里有确定性错误时优先否决余额与切 Key 软分类。 */
    @Test
    fun deterministicCause_vetoesBalanceAndKeySwitch() {
        val balanceWrapper = StreamApiException("insufficient_balance", "m").apply {
            initCause(httpErrorWithBody(400, """{"error":{"message":"invalid parameter"}}"""))
        }
        assertFalse(balanceWrapper.isBalanceOrQuotaError())
        assertFalse(balanceWrapper.isKeySwitchFailure())

        val authWithInvalidCause = IllegalStateException(
            "HTTP 401 invalid api key",
            StreamApiException("invalid_request_error", "bad param")
        )
        assertFalse(authWithInvalidCause.isKeySwitchFailure())

        // 同状态原始节点（响应体被剥）不否决外层余额候选
        assertTrue(
            IllegalStateException("HTTP 403: Insufficient account balance", httpError(403))
                .isBalanceOrQuotaError()
        )
    }
}
