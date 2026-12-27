package com.hulicode.feature.agent.domain.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeletedSessionRegistryTest {

    @Test
    fun markAndClear() {
        val registry = DeletedSessionRegistry()
        registry.markDeleted(listOf("a", "b"))
        assertTrue(registry.isDeleted("a"))
        assertFalse(registry.isDeleted("c"))
        assertFalse(registry.isDeleted(null))
        registry.clear(listOf("a"))
        assertFalse(registry.isDeleted("a"))
        assertTrue(registry.isDeleted("b"))
    }

    @Test
    fun freshTombstones_notEvictedWhenOverCap() {
        val registry = DeletedSessionRegistry()
        val now = 1_000_000L
        registry.markDeleted((1..DeletedSessionRegistry.MAX_ENTRIES + 10).map { "s$it" }, nowMs = now)
        // 全是新鲜墓碑时宁可超限保留，也不清掉仍可能有迟到落盘的墓碑。
        assertTrue(registry.isDeleted("s1"))
    }

    @Test
    fun staleTombstones_evictedWhenOverCap() {
        val registry = DeletedSessionRegistry()
        registry.markDeleted(listOf("old"), nowMs = 0L)
        val later = DeletedSessionRegistry.TTL_MS + 1_000L
        registry.markDeleted((1..DeletedSessionRegistry.MAX_ENTRIES).map { "s$it" }, nowMs = later)
        assertFalse(registry.isDeleted("old"))
        assertTrue(registry.isDeleted("s1"))
    }
}
