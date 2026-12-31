package com.hulicode.feature.agent.domain.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedRetryBudgetTest {

    @Test
    fun zeroUserRetries_neverResends() {
        assertFalse(sharedRetryBudgetAllows(consumed = 0, userMaxRetries = 0))
        assertNull(consumeSharedRetryBudget(consumed = 0, userMaxRetries = 0))
        assertFalse(sharedRetryBudgetAllows(consumed = 0, userMaxRetries = -1))
    }

    @Test
    fun innerAndOuterShareOneBudget_noStacking() {
        // 用户设 2 次：内层超窗瘦身重发 2 次后，外层压缩重发无预算，
        // 不能再叠加一份（此前外层只查 >0 且重入清零）。
        var consumed = 0
        consumed = consumeSharedRetryBudget(consumed, userMaxRetries = 2)!!
        consumed = consumeSharedRetryBudget(consumed, userMaxRetries = 2)!!
        assertEquals(2, consumed)
        assertFalse(sharedRetryBudgetAllows(consumed, userMaxRetries = 2))
        assertNull(consumeSharedRetryBudget(consumed, userMaxRetries = 2))
    }

    @Test
    fun carriedOverConsumption_survivesReentry() {
        // InitRequest 重入带入已消耗次数：内层用掉 1 次、外层消费
        // 第 2 次后，下一轮重入仍是吃光状态，不重置。
        var consumed = consumeSharedRetryBudget(0, userMaxRetries = 2)!!
        assertTrue(sharedRetryBudgetAllows(consumed, userMaxRetries = 2))
        consumed = consumeSharedRetryBudget(consumed, userMaxRetries = 2)!!
        assertFalse(sharedRetryBudgetAllows(consumed, userMaxRetries = 2))
    }

    @Test
    fun userCustomLargeBudget_isRespectedAsIs() {
        assertTrue(sharedRetryBudgetAllows(consumed = 999, userMaxRetries = 1000))
        assertEquals(1000, consumeSharedRetryBudget(consumed = 999, userMaxRetries = 1000))
        assertFalse(sharedRetryBudgetAllows(consumed = 1000, userMaxRetries = 1000))
    }
}
