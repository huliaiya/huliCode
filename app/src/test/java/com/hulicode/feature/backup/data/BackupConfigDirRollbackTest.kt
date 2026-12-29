package com.hulicode.feature.backup.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.hulicode.feature.backup.domain.RollbackReport
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 配置目录回滚快照回归：回滚只删除还原新增的条目，
 * 未捕获内容的既有配置与符号链接一律保留（P1-5）。
 */
class BackupConfigDirRollbackTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun rollback_restoresCapturedAndDeletesOnlyAddedFiles() {
        val dir = temp.newFolder("skills")
        val nested = File(dir, "nested").apply { mkdirs() }
        File(dir, "keep.md").writeText("original")
        File(nested, "deep.md").writeText("deep-original")
        // 超导入单文件上限（2MB）的既有文件：旧实现不捕获且回滚时会被删掉。
        val big = File(dir, "big.bin")
        big.writeBytes(ByteArray(3 * 1024 * 1024) { 7 })
        val linkTarget = File(temp.root, "outside.txt").apply { writeText("outside") }
        val link = File(dir, "link.md")
        val linkCreated = runCatching {
            Files.createSymbolicLink(link.toPath(), linkTarget.toPath())
        }.isSuccess

        val snapshot = captureConfigDir(dir, temp.newFolder("journal"))
        assertTrue("big.bin" in snapshot.existingPaths)
        assertTrue("big.bin" in snapshot.copies)
        if (linkCreated) assertTrue("link.md" in snapshot.existingPaths)

        // 模拟还原：覆盖既有文件、新增文件、删除既有文件。
        File(dir, "keep.md").writeText("overwritten")
        File(dir, "added.md").writeText("added-by-restore")
        File(nested, "deep.md").delete()
        big.writeBytes(byteArrayOf(1))

        val failures = restoreConfigDir(dir, snapshot)

        assertEquals(0, failures)
        assertEquals("original", File(dir, "keep.md").readText())
        assertEquals("deep-original", File(nested, "deep.md").readText())
        assertEquals(3 * 1024 * 1024, big.length())
        assertFalse("restore-added file must be removed", File(dir, "added.md").exists())
        if (linkCreated) {
            assertTrue("existing symlink must survive rollback", Files.isSymbolicLink(link.toPath()))
            assertEquals("outside", linkTarget.readText())
        }
    }

    @Test
    fun rollback_uncapturedExistingPathIsNeverDeleted() {
        val dir = temp.newFolder("prompts")
        File(dir, "captured.md").writeText("captured")
        // 手工构造「只记路径、未捕获内容」的快照（超回滚副本上限时的形态）。
        val snapshot = ConfigDirSnapshot(
            copies = emptyMap(),
            existingPaths = setOf("captured.md", "uncaptured.md")
        )
        File(dir, "uncaptured.md").writeText("pre-existing")
        File(dir, "added.md").writeText("added-by-restore")

        val failures = restoreConfigDir(dir, snapshot)

        assertEquals(0, failures)
        assertEquals("pre-existing", File(dir, "uncaptured.md").readText())
        assertFalse(File(dir, "added.md").exists())
    }

    @Test
    fun capture_overByteCap_recordsUncapturedForExplicitPartialRollback() {
        val dir = temp.newFolder("skills-cap")
        File(dir, "small.md").writeText("small")
        File(dir, "big.bin").writeBytes(ByteArray(4096) { 7 })
        // 用小上限模拟 256MB 副本上限：超限文件只记路径、内容未捕获，
        // 必须进 uncapturedPaths 供回滚报告明示部分回滚，不静默报成功。
        val snapshot = captureConfigDir(
            dir, temp.newFolder("journal-cap"), maxBytes = 1024
        )
        assertTrue("big.bin" in snapshot.existingPaths)
        assertTrue("big.bin" in snapshot.uncapturedPaths)
        assertFalse("big.bin" in snapshot.copies)
        assertTrue("small.md" in snapshot.copies)
        assertFalse("small.md" in snapshot.uncapturedPaths)

        val report = RollbackReport()
        report.record("技能/提示词/子代理文件", true)
        report.recordPartial("技能 目录 1 个既有文件还原前未捕获（超回滚副本上限 256MB）")
        assertTrue(report.hasFailures)
        assertTrue(report.summary().contains("部分回滚"))
        assertTrue(report.summary().contains("256MB"))
    }

    @Test
    fun capture_overFileCountCap_recordsUncaptured() {
        val dir = temp.newFolder("skills-count")
        repeat(5) { File(dir, "f$it.md").writeText("x") }
        val snapshot = captureConfigDir(
            dir, temp.newFolder("journal-count"), maxFiles = 2
        )
        assertEquals(2, snapshot.copies.size)
        assertEquals(3, snapshot.uncapturedPaths.size)
        assertEquals(5, snapshot.existingPaths.size)
    }
}
