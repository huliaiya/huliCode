package com.hulicode.feature.agent.domain.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class DeletedSessionRegistryTest {

    @Test
    fun markAndClear() = runTest {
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
    fun freshTombstones_notEvictedWhenOverCap() = runTest {
        val registry = DeletedSessionRegistry()
        val now = 1_000_000L
        registry.markDeleted((1..DeletedSessionRegistry.MAX_ENTRIES + 10).map { "s$it" }, nowMs = now)
        // 全是新鲜墓碑时宁可超限保留，也不清掉仍可能有迟到落盘的墓碑。
        assertTrue(registry.isDeleted("s1", nowMs = now))
    }

    @Test
    fun staleTombstones_evictedWhenOverCap() = runTest {
        val registry = DeletedSessionRegistry()
        registry.markDeleted(listOf("old"), nowMs = 0L)
        val later = DeletedSessionRegistry.TTL_MS + 1_000L
        registry.markDeleted((1..DeletedSessionRegistry.MAX_ENTRIES).map { "s$it" }, nowMs = later)
        assertFalse(registry.isDeleted("old", nowMs = later))
        assertTrue(registry.isDeleted("s1", nowMs = later))
    }

    @Test
    fun tombstoneExpiresAfterTtl_evenWithoutEvictionPressure() = runTest {
        val registry = DeletedSessionRegistry()
        registry.markDeleted(listOf("a"), nowMs = 1_000L)
        assertTrue(registry.isDeleted("a", nowMs = 1_000L + DeletedSessionRegistry.TTL_MS - 1))
        // TTL 到期即失效（不依赖超限清理），还原同 id 会话可重新写入。
        assertFalse(registry.isDeleted("a", nowMs = 1_000L + DeletedSessionRegistry.TTL_MS))
    }

    /** 写入持门期间落墓碑必须等待：检查与落库相对落墓碑原子，不再 check-then-write 复活。 */
    @Test
    fun writeIfAlive_blocksMarkDeletedUntilWriteFinishes() = runTest {
        val registry = DeletedSessionRegistry()
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val writing = async {
            registry.writeIfAlive(listOf("a")) {
                order += "write-start"
                writeStarted.complete(Unit)
                releaseWrite.await()
                order += "write-end"
            }
        }
        writeStarted.await()
        val marking = async {
            registry.markDeleted(listOf("a"))
            order += "marked"
        }
        // 落墓碑被门挡住，写入未收尾前不能完成。
        assertFalse(marking.isCompleted)
        releaseWrite.complete(Unit)
        assertTrue(writing.await())
        marking.await()
        assertEquals(listOf("write-start", "write-end", "marked"), order)
        // 落墓碑之后写入被拒绝且不执行。
        var executed = false
        assertFalse(registry.writeIfAlive(listOf("a")) { executed = true })
        assertFalse(executed)
    }
}
