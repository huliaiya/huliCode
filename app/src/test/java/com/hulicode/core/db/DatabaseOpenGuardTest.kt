package com.hulicode.core.db

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
}
