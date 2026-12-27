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
    fun backupBeforeVersionChange_copiesOnce() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            val db = File(dir, "app.db").apply { writeText("v1") }
            DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72)
            val backup = File(dir, "app.db.bak-v70-to-v72")
            assertTrue(backup.exists())
            db.writeText("changed")
            DatabaseOpenGuard.backupBeforeVersionChange(db, 70, 72)
            assertEquals("v1", backup.readText())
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
    fun quarantine_missingFile_returnsNull() {
        val dir = Files.createTempDirectory("db-guard").toFile()
        try {
            assertNull(DatabaseOpenGuard.quarantine(File(dir, "nope.db"), timestampMs = 1L))
        } finally {
            dir.deleteRecursively()
        }
    }
}
