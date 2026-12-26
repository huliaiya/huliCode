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
}
