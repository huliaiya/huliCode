package com.hulicode.core.db

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class DatabaseOpenGuardTest {

    @Test
    fun quarantine_movesDbAndSidecars_preservingContent() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("main") }
            File(dir, "app.db-wal").writeText("wal")
            val quarantined = DatabaseOpenGuard.quarantine(db, timestampMs = 123L)
            assertEquals("app.db.corrupt-123", quarantined?.name)
            assertFalse(db.exists())
            assertEquals("main", quarantined?.readText())
            assertEquals("wal", File(dir, "app.db.corrupt-123-wal").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backupBeforeVersionChange_copiesAndRedoesWhenSourceChanged() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("v1") }
            DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72)
            val backup = File(dir, "app.db.bak-v70-to-v72")
            assertTrue(backup.exists())
            db.writeText("changed")
            // 源库已变化（上次迁移失败回退旧版继续写入）：旧备份陈旧，必须重备。
            DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72)
            assertEquals("changed", backup.readText())
            // 同版本不备份
            DatabaseOpenGuard.backupBeforeVersionChange(db, 72, 72)
            assertFalse(File(dir, "app.db.bak-v72-to-v72").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun classify_transientVsDeterministic() {
        assertEquals(
            DatabaseOpenGuard.OpenFailure.TRANSIENT,
            DatabaseOpenGuard.classify(java.io.IOException("disk I/O error"))
        )
        assertEquals(
            DatabaseOpenGuard.OpenFailure.TRANSIENT,
            DatabaseOpenGuard.classify(RuntimeException("database is locked"))
        )
        assertEquals(
            DatabaseOpenGuard.OpenFailure.DETERMINISTIC,
            DatabaseOpenGuard.classify(IllegalStateException("A migration from 60 to 63 was required but not found"))
        )
        // 降级缺迁移（from > to）：原库完好只是本版太旧，绝不隔离重建
        // 把会话变空库；按瞬时上抛保留原库，装回新版自愈。
        assertEquals(
            DatabaseOpenGuard.OpenFailure.TRANSIENT,
            DatabaseOpenGuard.classify(IllegalStateException("A migration from 76 to 72 was required but not found"))
        )
    }

    @Test
    fun backup_partialWithoutMarker_isRedone_andShmNotCopied() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("main-v2") }
            File(dir, "app.db-wal").writeText("wal")
            File(dir, "app.db-shm").writeText("shm")
            // 模拟上次备份中途崩溃留下的半成品（无完成标记）。
            File(dir, "app.db.bak-v70-to-v72").writeText("partial")
            DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72)
            val backup = File(dir, "app.db.bak-v70-to-v72")
            assertEquals("main-v2", backup.readText())
            assertEquals("wal", File(dir, "app.db.bak-v70-to-v72-wal").readText())
            assertFalse(File(dir, "app.db.bak-v70-to-v72-shm").exists())
            assertTrue(DatabaseOpenGuard.isBackupComplete(backup))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun quarantine_walOnly_movesWalSoRebuildDoesNotPairOldWal() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db")
            File(dir, "app.db-wal").writeText("old-wal")
            File(dir, "app.db-shm").writeText("shm")
            val quarantined = DatabaseOpenGuard.quarantine(db, timestampMs = 456L)
            assertTrue(quarantined != null)
            assertFalse(File(dir, "app.db-wal").exists())
            assertFalse(File(dir, "app.db-shm").exists())
            assertEquals("old-wal", File(dir, "app.db.corrupt-456-wal").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun quarantine_sameTimestamp_doesNotOverwritePrevious() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("first") }
            DatabaseOpenGuard.quarantine(db, timestampMs = 789L)
            db.writeText("second")
            val second = DatabaseOpenGuard.quarantine(db, timestampMs = 789L)
            assertEquals("first", File(dir, "app.db.corrupt-789").readText())
            assertEquals("second", second?.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backup_staleWalFromPartialBackup_removedWhenCurrentHasNoWal() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("main") }
            // 上次半成品备份遗留的旧 -wal，本次源库已 checkpoint 无 -wal。
            File(dir, "app.db.bak-v70-to-v72-wal").writeText("stale-wal")
            DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72)
            assertFalse(File(dir, "app.db.bak-v70-to-v72-wal").exists())
            assertTrue(DatabaseOpenGuard.isBackupComplete(File(dir, "app.db.bak-v70-to-v72")))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun classify_deterministicWrappingIo_staysDeterministic_andCancellationTransient() {
        assertEquals(
            DatabaseOpenGuard.OpenFailure.DETERMINISTIC,
            DatabaseOpenGuard.classify(
                IllegalStateException(
                    "A migration from 60 to 63 was required but not found",
                    java.io.IOException("disk I/O error")
                )
            )
        )
        assertEquals(
            DatabaseOpenGuard.OpenFailure.TRANSIENT,
            DatabaseOpenGuard.classify(kotlinx.coroutines.CancellationException("cancelled"))
        )
        // 裸 "interrupted" 文案不再误判为瞬时。
        assertEquals(
            DatabaseOpenGuard.OpenFailure.DETERMINISTIC,
            DatabaseOpenGuard.classify(IllegalStateException("migration interrupted by schema change"))
        )
    }

    @Test
    fun classify_unknownException_isTransientNotQuarantined() {
        // 未知异常没有确定性损坏信号：绝不能误判隔离把好数据变空库。
        assertEquals(
            DatabaseOpenGuard.OpenFailure.TRANSIENT,
            DatabaseOpenGuard.classify(NullPointerException("boom"))
        )
        assertEquals(
            DatabaseOpenGuard.OpenFailure.TRANSIENT,
            DatabaseOpenGuard.classify(RuntimeException("something unexpected"))
        )
    }

    @Test
    fun backup_unknownVersion_stillBacksUp_andFailureReturnsFalse() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("main") }
            // 旧版本读不出来（0）也不能跳过备份。
            assertTrue(DatabaseOpenGuard.backupBeforeVersionChange(db, 0, 72))
            assertTrue(
                DatabaseOpenGuard.isBackupComplete(File(dir, "app.db.bak-unknown-to-v72"))
            )
            // 备份目标被占成非空目录时备不成：返回 false 供调用方阻断迁移。
            val blocked = File(dir, "app.db.bak-v70-to-v72").apply { mkdirs() }
            File(blocked, "occupant").writeText("x")
            assertFalse(DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun quarantine_prunesToThreeByNameTimestamp_notMtime() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            // 4 份旧隔离，mtime 与时间戳新旧故意反着：按 mtime 排序会删错。
            listOf(100L, 200L, 300L, 400L).forEach { ts ->
                File(dir, "app.db.corrupt-$ts").apply {
                    writeText("old-$ts")
                    setLastModified(10_000L - ts)
                }
                File(dir, "app.db.corrupt-$ts-wal").writeText("wal-$ts")
            }
            val db = File(dir, "app.db").apply { writeText("current") }
            File(dir, "app.db-wal").writeText("wal")
            val quarantined = DatabaseOpenGuard.quarantine(db, timestampMs = 500L)
            assertEquals("current", quarantined?.readText())
            // 只留最近 3 份（含刚隔离的），最旧两份连 wal 一起删。
            assertFalse(File(dir, "app.db.corrupt-100").exists())
            assertFalse(File(dir, "app.db.corrupt-100-wal").exists())
            assertFalse(File(dir, "app.db.corrupt-200").exists())
            assertTrue(File(dir, "app.db.corrupt-300").exists())
            assertTrue(File(dir, "app.db.corrupt-400").exists())
            assertTrue(File(dir, "app.db.corrupt-500").exists())
            assertEquals("wal", File(dir, "app.db.corrupt-500-wal").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun checkpointComplete_busyOrPartial_isIncomplete() {
        assertTrue(DatabaseOpenGuard.isCheckpointComplete(busy = 0, logPages = 10, checkpointedPages = 10))
        assertTrue(DatabaseOpenGuard.isCheckpointComplete(busy = 0, logPages = -1, checkpointedPages = -1))
        // busy：还有读者占 WAL，未并入事务只在 -wal 里，不能分开拷贝备份。
        assertFalse(DatabaseOpenGuard.isCheckpointComplete(busy = 1, logPages = 10, checkpointedPages = 3))
        assertFalse(DatabaseOpenGuard.isCheckpointComplete(busy = 0, logPages = 10, checkpointedPages = 3))
    }

    @Test
    fun quarantine_missingFile_returnsNull() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            assertNull(DatabaseOpenGuard.quarantine(File(dir, "nope.db"), timestampMs = 1L))
        } finally {
            dir.deleteRecursively()
        }
    }
}
