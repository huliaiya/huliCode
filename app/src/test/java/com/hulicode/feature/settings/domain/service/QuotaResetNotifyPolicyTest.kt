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
        // 关机错过午夜，上午 8 点（北京时间）打开：8 小时内补发一次。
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
    fun missedResetAtAtWindowEdgeStillCatchesUp() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs + QuotaResetNotifyPolicy.CATCH_UP_WINDOW_MS,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.NOTIFY_NOW, plan.action)
    }

    @Test
    fun missedResetAtSameDayAfternoonStillCatchesUp() {
        val plan = QuotaResetNotifyPolicy.plan(
            enabled = true,
            nowMs = resetAtMs + QuotaResetNotifyPolicy.CATCH_UP_WINDOW_MS + 1,
            resetAtMs = resetAtMs,
            lastNotifiedResetAtMs = 0L
        )
        assertEquals(Action.NOTIFY_NOW, plan.action)
        assertEquals(resetAtMs, plan.notifyResetAtMs)
        assertEquals(resetAtMs + dayMs, plan.scheduleAtMs)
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
