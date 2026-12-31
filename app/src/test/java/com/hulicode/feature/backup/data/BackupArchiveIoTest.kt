package com.hulicode.feature.backup.data

import com.hulicode.feature.backup.domain.BackupCorruptedException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * 重复 tar 条目与 metadata 顺序：重复普通文件（含等价路径写法）
 * 必须在扫描遍拒绝，metadata 不在首位时扫描仍能完整解析清单。
 */
class BackupArchiveIoTest {

    private fun tarOf(vararg entries: Pair<String, String>): TarArchiveInputStream {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use { tar ->
            entries.forEach { (name, content) ->
                val data = content.toByteArray(Charsets.UTF_8)
                val entry = TarArchiveEntry(name).apply { size = data.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return TarArchiveInputStream(ByteArrayInputStream(bytes.toByteArray()))
    }

    private fun assertScanRejected(tar: TarArchiveInputStream) {
        try {
            scanTarEntries(tar)
            fail("重复条目应被拒绝")
        } catch (expected: BackupCorruptedException) {
            // expected
        }
    }

    @Test
    fun normalizeTarEntryName_collapsesEquivalentPaths() {
        assertEquals("a/b.txt", normalizeTarEntryName("a/b.txt"))
        assertEquals("a/b.txt", normalizeTarEntryName("./a//b.txt"))
        assertEquals("a/b.txt", normalizeTarEntryName("a/x/../b.txt"))
        assertEquals("../b.txt", normalizeTarEntryName("../b.txt"))
        assertEquals("metadata.json", normalizeTarEntryName("./metadata.json"))
    }

    @Test
    fun scan_duplicateFileEntry_rejected() {
        assertScanRejected(
            tarOf(
                "metadata.json" to "{}",
                "workspaces/ws/a.txt" to "first",
                "workspaces/ws/a.txt" to "second-overwrites"
            )
        )
    }

    @Test
    fun scan_duplicateEquivalentPath_rejected() {
        // 等价路径写法不得绕过重复检测后在还原时互相覆盖。
        assertScanRejected(
            tarOf(
                "metadata.json" to "{}",
                "sshkeys/id_rsa" to "first",
                "./sshkeys//id_rsa" to "second"
            )
        )
        assertScanRejected(
            tarOf(
                "metadata.json" to "{}",
                "chatSessions.jsonl" to "{}\n",
                "x/../chatSessions.jsonl" to "{}\n"
            )
        )
    }

    @Test
    fun scan_duplicateMetadataVariant_rejected() {
        assertScanRejected(
            tarOf(
                "metadata.json" to "{}",
                "./metadata.json" to "{}"
            )
        )
    }

    @Test
    fun scan_fileAndDirectorySamePath_rejected() {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use { tar ->
            val dir = TarArchiveEntry("workspaces/ws/sub/").apply { size = 0 }
            tar.putArchiveEntry(dir)
            tar.closeArchiveEntry()
            val data = "x".toByteArray()
            val file = TarArchiveEntry("workspaces/ws/sub").apply {
                size = data.size.toLong()
            }
            tar.putArchiveEntry(file)
            tar.write(data)
            tar.closeArchiveEntry()
        }
        assertScanRejected(
            TarArchiveInputStream(ByteArrayInputStream(bytes.toByteArray()))
        )
    }

    @Test
    fun scan_duplicateDirectoryEntries_allowed() {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use { tar ->
            repeat(2) {
                val dir = TarArchiveEntry("workspaces/ws/sub/").apply { size = 0 }
                tar.putArchiveEntry(dir)
                tar.closeArchiveEntry()
            }
            val data = "{}".toByteArray()
            val meta = TarArchiveEntry("metadata.json").apply {
                size = data.size.toLong()
            }
            tar.putArchiveEntry(meta)
            tar.write(data)
            tar.closeArchiveEntry()
        }
        val (scan, _) = scanTarEntries(
            TarArchiveInputStream(ByteArrayInputStream(bytes.toByteArray()))
        )
        assertEquals(3, scan.entryCount)
    }

    @Test
    fun scan_metadataNotFirst_stillCollected() {
        var metadataBytes: ByteArray? = null
        val (scan, _) = scanTarEntries(
            tarOf(
                "chatSessions.jsonl" to "{}\n",
                "workspaces/ws/a.txt" to "hello",
                "metadata.json" to "{\"schemaVersion\":1}"
            )
        ) { _, bytes -> metadataBytes = bytes }
        assertTrue(scan.hasSessions)
        assertEquals(mapOf("ws" to 1), scan.workspaceFiles)
        assertEquals(
            "{\"schemaVersion\":1}",
            String(metadataBytes!!, Charsets.UTF_8)
        )
    }
}
