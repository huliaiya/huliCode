package com.hulicode.feature.settings.domain.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class StorageUsageScannerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun write(dir: File, name: String, bytes: Int): File =
        File(dir, name).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(bytes))
        }

    @Test
    fun sumsFilesRecursively() {
        val root = temp.newFolder("root")
        write(root, "a.txt", 100)
        write(File(root, "sub/deeper"), "b.bin", 400)

        assertEquals(500L, StorageUsageScanner.dirSize(root))
    }

    /** rootfs 与 node_modules 里到处是符号链接，跟随会重复计数甚至陷入环。 */
    @Test
    fun doesNotFollowSymlinks() {
        val root = temp.newFolder("root")
        val real = File(root, "real").apply { mkdirs() }
        write(real, "payload.bin", 1000)
        Files.createSymbolicLink(File(root, "link").toPath(), real.toPath())

        assertEquals(1000L, StorageUsageScanner.dirSize(root))
    }

    @Test
    fun symlinkTargetItselfIsNotCounted() {
        val root = temp.newFolder("root")
        val real = temp.newFolder("outside")
        write(real, "payload.bin", 700)
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), real.toPath())

        assertEquals(0L, StorageUsageScanner.dirSize(link))
    }

    @Test
    fun missingPathIsZero() {
        assertEquals(0L, StorageUsageScanner.dirSize(File(temp.root, "nope")))
    }

    @Test
    fun singleFileReturnsItsLength() {
        val file = write(temp.root, "single.bin", 321)
        assertEquals(321L, StorageUsageScanner.dirSize(file))
    }

    @Test
    fun updatePackagesListedAndDeletedSafely() {
        val dir = temp.newFolder("update")
        write(dir, "hulicode-v1.22.2-rc.103.apk", 100)
        write(dir, "hulicode-v1.22.2-rc.102-arm64.apk", 200)
        write(dir, "notes.txt", 50)
        val outside = write(temp.root, "outside.apk", 999)

        assertEquals(2, StorageUsageScanner.listUpdatePackages(dir).size)
        assertEquals("v1.22.2-rc.103", StorageUsageScanner.parseUpdatePackageVersion("hulicode-v1.22.2-rc.103.apk"))
        assertEquals("v1.22.2-rc.102", StorageUsageScanner.parseUpdatePackageVersion("hulicode-v1.22.2-rc.102-arm64.apk"))
        assertEquals("v1.22.2", StorageUsageScanner.parseUpdatePackageVersion("hulicode-v1.22.2-x86_64.apk"))
        assertEquals("v1.22.2-rc.102", StorageUsageScanner.parseUpdatePackageVersion("hulicode-v1.22.2-rc.102-x86_64.apk"))
        // 路径穿越与非 APK 不删
        assertEquals(0L, StorageUsageScanner.deleteUpdatePackageIn(dir, "../outside.apk"))
        assertEquals(0L, StorageUsageScanner.deleteUpdatePackageIn(dir, "notes.txt"))
        assertTrue(outside.exists())
        assertEquals(100L, StorageUsageScanner.deleteUpdatePackageIn(dir, "hulicode-v1.22.2-rc.103.apk"))
        assertEquals(200L, StorageUsageScanner.deleteUpdatePackages(dir))
        assertTrue(File(dir, "notes.txt").exists())
    }

    @Test
    fun cleanInstalledOnlyRemovesNotNewer() {
        val dir = temp.newFolder("update2")
        write(dir, "hulicode-v1.22.2-rc.99.apk", 100)
        write(dir, "hulicode-v1.22.2-rc.103.apk", 100)
        write(dir, "hulicode-v1.22.3.apk", 100)
        assertTrue(StorageUsageScanner.compareVersions("v1.22.2-rc.99", "1.22.2-rc.103") < 0)
        assertEquals(200L, StorageUsageScanner.cleanInstalledUpdatePackagesIn(dir, "1.22.2-rc.103"))
        assertEquals(listOf("hulicode-v1.22.3.apk"), StorageUsageScanner.listUpdatePackages(dir).map { it.name })
    }

    @Test
    fun reusableCandidatesKeepSameOrHigherSortedByVersionDesc() {
        val dir = temp.newFolder("reuse")
        val rc99 = write(dir, "hulicode-v1.22.2-rc.99.apk", 100)
        val rc103 = write(dir, "hulicode-v1.22.2-rc.103.apk", 100)
        val rc110 = write(dir, "hulicode-v1.22.2-rc.110-arm64.apk", 100)
        val release = write(dir, "hulicode-v1.22.3.apk", 100)
        val unknown = write(dir, "hulicode-nightly.apk", 100)
        val files = listOf(rc99, unknown, rc103, release, rc110)

        // 同 tag 算可复用、更高版本优先（rc.110 高于 rc.99，按版本比不按字符串），
        // 低于目标与解析不出版本的都不给
        assertEquals(
            listOf(release, rc110, rc103),
            StorageUsageScanner.reusableUpdateCandidates(files, "v1.22.2-rc.103").map { it.first }
        )
        assertEquals(
            listOf("v1.22.3", "v1.22.2-rc.110", "v1.22.2-rc.103"),
            StorageUsageScanner.reusableUpdateCandidates(files, "v1.22.2-rc.103").map { it.second }
        )
        // 目标版本本身解析不出时不猜，宁可重新下载
        assertTrue(StorageUsageScanner.reusableUpdateCandidates(files, "unknown").isEmpty())
        // 正式版高于同号 rc：目标是正式版时 rc 包不算同版或更高
        assertEquals(
            listOf(release),
            StorageUsageScanner.reusableUpdateCandidates(files, "v1.22.2").map { it.first }
        )
    }

    @Test
    fun cancellationStopsTraversalEarly() {
        val root = temp.newFolder("root")
        repeat(5) { write(root, "f$it.bin", 1000) }

        val total = StorageUsageScanner.dirSize(root, cancelled = { true })

        // 取消在访问首个文件之后生效，因此最多只累加一个文件。
        assertTrue("提前取消却统计了 $total 字节", total <= 1000L)
    }
}
