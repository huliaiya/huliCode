package com.hulicode.feature.workspace.domain.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files

class SyncLimitsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun budget_depthEntriesAndBytesCapped() {
        val budget = SyncBudget(maxEntries = 2, maxFileBytes = 10, maxTotalBytes = 15)
        budget.chargeEntry(1, "a")
        budget.chargeEntry(SyncLimits.MAX_DEPTH, "b")
        assertThrows(IOException::class.java) { budget.chargeEntry(1, "c") }
        assertThrows(IOException::class.java) {
            SyncBudget().chargeEntry(SyncLimits.MAX_DEPTH + 1, "deep")
        }
        assertThrows(IOException::class.java) { budget.chargeFile(11, "big") }
        budget.chargeFile(10, "ok")
        assertThrows(IOException::class.java) { budget.chargeFile(6, "overflow") }
    }

    @Test
    fun boundedUpload_readsOnlySnapshotSize() {
        val stream = BoundedUploadInputStream(
            ByteArrayInputStream("abcdef".toByteArray()), size = 3, name = "f"
        )
        assertEquals("abc", String(stream.readBytes()))
    }

    @Test
    fun boundedUpload_truncatedSourceThrows() {
        val stream = BoundedUploadInputStream(
            ByteArrayInputStream("ab".toByteArray()), size = 5, name = "f"
        )
        assertThrows(IOException::class.java) { stream.readBytes() }
    }

    @Test
    fun openLocalUpload_rejectsSymlinkAndReadsRegularFile() {
        val target = tmp.newFile("real.txt").apply { writeText("hello") }
        openLocalUpload(target).use { snapshot ->
            assertEquals(5L, snapshot.size)
            assertEquals("hello", String(snapshot.stream.readBytes()))
        }
        val link = File(tmp.root, "link.txt")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertThrows(FileNotFoundException::class.java) { openLocalUpload(link) }
        assertThrows(FileNotFoundException::class.java) {
            openLocalUpload(File(tmp.root, "missing.txt"))
        }
    }
}
