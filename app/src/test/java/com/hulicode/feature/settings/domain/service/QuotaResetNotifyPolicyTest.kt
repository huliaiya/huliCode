package com.hulicode.feature.settings.domain.service

import com.hulicode.feature.settings.domain.service.QuotaResetNotifyPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuotaResetNotifyPolicyTest {

    // 北京时间 2026-12-28 00:00 = UTC 2026-12-27T16:00:00Z。
    private val resetAtMs = 1_798_387_200_000L
    private val hourMs = 60L * 60 * 1000
    private val dayMs = QuotaResetNotifyPolicy.DAY_MS

    @Test
    fun parseResetAtAcceptsGatewayIsoForms() {
        assertEquals(
            resetAtMs,
            QuotaResetNotifyPolicy.parseResetAtMs("2026-12-27T16:00:00.000Z")
        )
        assertEquals(
            resetAtMs,
            QuotaResetNotifyPolicy.parseResetAtMs("2026-12-28T00:00:00+08:00")
        )
        assertEquals(resetAtMs, QuotaResetNotifyPolicy.parseResetAtMs(" 1798387200 "))
        assertEquals(resetAtMs, QuotaResetNotifyPolicy.parseResetAtMs("1798387200000"))
    }

    @Test
    fun parseResetAtRejectsBlankAndGarbage() {
        assertNull(QuotaResetNotifyPolicy.parseResetAtMs(null))
        assertNull(QuotaResetNotifyPolicy.parseResetAtMs(""))
        assertNull(QuotaResetNotifyPolicy.parseResetAtMs("tomorrow"))
        assertNull(QuotaResetNotifyPolicy.parseResetAtMs("0"))
        assertNull(QuotaResetNotifyPolicy.parseResetAtMs("-5"))
    }

    @Test
    fun disabledNeverSchedulesOrNotifies() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = false,
            nowMs = resetAtMs - hourMs,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.DISABLED, plan.action)
        assertNull(plan.scheduleAtMs)
        assertNull(plan.notifyResetAtMs)
    }

    @Test
    fun missingResetAtKeepsExistingSchedule() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs,
            resetAtMs = null,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.INVALID, plan.action)
        assertNull(plan.scheduleAtMs)
    }

    @Test
    fun futureResetAtSchedules() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs - 3 * hourMs,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.SCHEDULE, plan.action)
        assertEquals(resetAtMs, plan.scheduleAtMs)
    }

    @Test
    fun dueResetAtNotifiesOnceAndSchedulesNextDay() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = resetAtMs - dayMs
        )
        assertEquals(Action.NOTIFY_NOW, plan.action)
        assertEquals(resetAtMs, plan.notifyResetAtMs)
        assertEquals(resetAtMs + dayMs, plan.scheduleAtMs)
    }

    @Test
    fun sameResetAtNeverNotifiesTwice() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs + hourMs,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = resetAtMs
        )
        assertEquals(Action.SKIP_TO_NEXT, plan.action)
        assertNull(plan.notifyResetAtMs)
        assertEquals(resetAtMs + dayMs, plan.scheduleAtMs)
    }

    @Test
    fun missedResetAtWithinWindowCatchesUp() {
        // 关机错过午夜，上午 8 点（北京时间）打开：补发今晨那次。
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs + 8 * hourMs,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.NOTIFY_NOW, plan.action)
        assertEquals(resetAtMs, plan.notifyResetAtMs)
        assertEquals(resetAtMs + dayMs, plan.scheduleAtMs)
    }

    @Test
    fun missedResetAtSameDayEveningStillCatchesUp() {
        // 无 12 小时窗口：同日晚上 23 点打开仍补发今晨那次。
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs + 23 * hourMs,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.NOTIFY_NOW, plan.action)
        assertEquals(resetAtMs, plan.notifyResetAtMs)
        assertEquals(resetAtMs + dayMs, plan.scheduleAtMs)
    }

    @Test
    fun bodyKindHidesZeroTokenLimit() {
        assertEquals(
            QuotaResetNotifyPolicy.BodyKind.BOTH,
            QuotaResetNotifyPolicy.bodyKind(500, 5_000_000L)
        )
        assertEquals(
            QuotaResetNotifyPolicy.BodyKind.REQUESTS_ONLY,
            QuotaResetNotifyPolicy.bodyKind(500, 0L)
        )
        assertEquals(
            QuotaResetNotifyPolicy.BodyKind.TOKENS_ONLY,
            QuotaResetNotifyPolicy.bodyKind(0, 5_000_000L)
        )
        assertEquals(
            QuotaResetNotifyPolicy.BodyKind.GENERIC,
            QuotaResetNotifyPolicy.bodyKind(0, 0L)
        )
    }

    @Test
    fun formatCountUsesThousandsSeparator() {
        assertEquals(
            "5,000,000",
            QuotaResetNotifyPolicy.formatCount(5_000_000L, java.util.Locale.US)
        )
        assertEquals("500", QuotaResetNotifyPolicy.formatCount(500L, java.util.Locale.US))
    }

    @Test
    fun staleResetAtAdvancesByWholeDaysToFuture() {
        // 缓存的 reset_at 已是 3 天前：只补最近一次（今晨午夜），排到下一个未来午夜。
        val now = resetAtMs + 3 * dayMs + 5 * hourMs
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = now,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.NOTIFY_NOW, plan.action)
        assertEquals(resetAtMs + 3 * dayMs, plan.notifyResetAtMs)
        assertEquals(resetAtMs + 4 * dayMs, plan.scheduleAtMs)
    }

    @Test
    fun nextAfterIsStrictlyInFuture() {
        assertEquals(resetAtMs, QuotaResetNotifyPolicy.nextAfter(resetAtMs, resetAtMs - 1))
        assertEquals(
            resetAtMs + dayMs,
            QuotaResetNotifyPolicy.nextAfter(resetAtMs, resetAtMs)
        )
    }
}
