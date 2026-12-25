package com.hulicode.feature.execution.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class InstaBoxMachineStateTest {

    @Test
    fun `闲置暂停由 autoSuspendedAt 区分`() {
        val state = InstaBoxMachineState(
            id = "m_abcdefghijklmnopqrstuvwxyz",
            name = "dev",
            state = "suspended",
            autoSuspendedAt = "2026-12-25T10:00:00Z"
        )
        assertEquals("idle_auto_suspended", state.pauseReason)
    }

    @Test
    fun `跑满时长冷却由 cooldownUntil 优先区分`() {
        val state = InstaBoxMachineState(
            id = "m_abcdefghijklmnopqrstuvwxyz",
            name = "dev",
            state = "suspended",
            autoSuspendedAt = "2026-12-25T10:00:00Z",
            cooldownUntil = "2026-12-25T10:30:00Z",
            maxRunMinutes = 60,
            runStartedAt = "2026-12-25T09:00:00Z"
        )
        assertEquals("max_runtime_cooldown", state.pauseReason)
    }

    @Test
    fun `运行中状态不误报暂停`() {
        val state = InstaBoxMachineState(
            id = "m_abcdefghijklmnopqrstuvwxyz",
            name = "dev",
            state = "running",
            maxRunMinutes = 60,
            runStartedAt = "2026-12-25T09:00:00Z"
        )
        assertEquals("running", state.pauseReason)
    }
}
