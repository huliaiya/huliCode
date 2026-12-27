package com.hulicode.feature.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalKeepaliveServiceTest {

    @Test
    fun staleGenerationStartStop_doNotReviveOrRemoveNewerOwner() {
        val registry = KeepaliveOwnerRegistry()

        assertTrue(registry.start("agent-run", 1L))
        assertTrue(registry.stop("agent-run", 2L))
        assertTrue(registry.isEmpty)

        // 旧一轮 start 的 intent 迟到：不能把已停的登记复活。
        assertFalse(registry.start("agent-run", 1L))
        assertTrue(registry.isEmpty)

        // 新一轮登记后，旧一轮 stop 迟到：不能摘掉新登记。
        assertTrue(registry.start("agent-run", 3L))
        assertFalse(registry.stop("agent-run", 2L))
        assertEquals(setOf("agent-run"), registry.snapshot())

        // 看门狗同 generation 重启幂等，新一轮 stop 正常摘除。
        assertTrue(registry.start("agent-run", 3L))
        assertEquals(1, registry.count)
        assertTrue(registry.stop("agent-run", 4L))
        assertTrue(registry.isEmpty)
    }

    @Test
    fun unversionedOwners_keepIdempotentSemantics() {
        val registry = KeepaliveOwnerRegistry()
        assertTrue(registry.start("terminal-background", null))
        assertTrue(registry.start("terminal-background", null))
        assertTrue(registry.start("ssh", null))
        assertEquals(2, registry.count)
        assertTrue(registry.stop("terminal-background", null))
        assertEquals(setOf("ssh"), registry.snapshot())
        assertTrue(registry.stop("ssh", null))
        assertTrue(registry.isEmpty)
    }
}
