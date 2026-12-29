package com.hulicode.feature.agent.presentation.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalProPolicyTest {

    @Test
    fun backoffEscalatesAndCapsAtSixtySeconds() {
        assertEquals(5_000L, GoalProPolicy.backoffMs(1))
        assertEquals(15_000L, GoalProPolicy.backoffMs(2))
        assertEquals(30_000L, GoalProPolicy.backoffMs(3))
        assertEquals(60_000L, GoalProPolicy.backoffMs(4))
        assertEquals(60_000L, GoalProPolicy.backoffMs(99))
    }

    @Test
    fun retryAfterHeaderWinsOverBackoff() {
        assertEquals(42_000L, GoalProPolicy.delayMs(1, "429 too many requests, Retry-After: 42"))
        assertEquals(5_000L, GoalProPolicy.delayMs(1, "network timeout"))
    }

    @Test
    fun transientErrorsAreRetryable() {
        assertFalse(GoalProPolicy.isNonRetryable("network timeout", null))
        assertFalse(GoalProPolicy.isNonRetryable("HTTP 500 internal error", null))
        assertFalse(GoalProPolicy.isNonRetryable("429 rate limited", null))
        assertFalse(GoalProPolicy.isNonRetryable("检测到循环思考，已自动停止", "REASONING_LOOP"))
        assertFalse(GoalProPolicy.isNonRetryable("上下文压缩失败", null))
        assertFalse(GoalProPolicy.isNonRetryable(null, null))
    }

    @Test
    fun userInterventionErrorsStop() {
        assertTrue(GoalProPolicy.isNonRetryable("Invalid API key provided", null))
        assertTrue(GoalProPolicy.isNonRetryable("permission denied", null))
        assertTrue(GoalProPolicy.isNonRetryable("HTTP 403 forbidden", null))
        assertTrue(GoalProPolicy.isNonRetryable("需要登录后继续", null))
        // 免费模型服务端限流（HTTP 429）不是终局错误：Pro 应退避重试，
        // 不能因文案含「限流/次数」被误判不可重试（本机软计数不拦截发送）。
        assertFalse(
            GoalProPolicy.isNonRetryable(
                "免费模型当前请求较多，已被服务端限流（HTTP 429）。" +
                    "本机每天约 1000 次只是参考计数、不是硬上限。",
                null
            )
        )
    }

    /** 余额/额度不足不再停：403 余额优先于普通 403 不可重试，退避后继续。 */
    @Test
    fun balanceErrorsAreRetryable_evenWith403() {
        assertFalse(
            GoalProPolicy.isNonRetryable(
                "HTTP 403: Insufficient account balance (code=INSUFFICIENT_BALANCE)",
                null
            )
        )
        assertFalse(GoalProPolicy.isNonRetryable("insufficient_balance", null))
        assertFalse(GoalProPolicy.isNonRetryable("insufficient_quota", null))
        assertFalse(GoalProPolicy.isNonRetryable("余额不足，请充值", null))
        assertFalse(GoalProPolicy.isNonRetryable("额度不足", null))
        // 余额文案不掩盖 Key 失效硬错误
        assertTrue(
            GoalProPolicy.isNonRetryable("invalid api key; insufficient balance", null)
        )
    }

    @Test
    fun budgetWarningAtNinetyPercent() {
        assertTrue(GoalProPolicy.budgetNearlyExhausted(45, 50, 0, 500_000))
        assertTrue(GoalProPolicy.budgetNearlyExhausted(0, 50, 450_000, 500_000))
        assertFalse(GoalProPolicy.budgetNearlyExhausted(10, 50, 100_000, 500_000))
        assertFalse(GoalProPolicy.budgetNearlyExhausted(50, 50, 500_000, 500_000))
    }
}
