package com.hulicode.core.workspace

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * P1-1 回归：媒体临时副本删除必须按缓存根归属判定，用户同名目录、
 * 符号链接、缓存根外文件一律不删。
 */
class TempCopyGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun cacheRoot(): File = tmp.newFolder("cache")

    @Test
    fun remoteCopyInsideCacheRoot_isOwnedAndDeleted() {
        val cache = cacheRoot()
        val dir = File(cache, "hulicode_remote_123456.dir").apply { mkdirs() }
        val file = File(dir, "photo.jpg").apply { writeText("x") }
        assertNotNull(TempCopyGuard.ownedTempCopyFile(file.absolutePath, listOf(cache)))
        assertTrue(TempCopyGuard.deleteOwnedTempCopy(file.absolutePath, listOf(cache)))
        assertFalse(file.exists())
        assertFalse(dir.exists())
    }

    @Test
    fun userDirWithSameNameOutsideCache_isNeverDeleted() {
        val cache = cacheRoot()
        val userDir = File(tmp.root, "hulicode_remote_123456.dir").apply { mkdirs() }
        val file = File(userDir, "photo.jpg").apply { writeText("x") }
        val sibling = File(userDir, "keep.txt").apply { writeText("y") }
        assertNull(TempCopyGuard.ownedTempCopyFile(file.absolutePath, listOf(cache)))
        assertFalse(TempCopyGuard.deleteOwnedTempCopy(file.absolutePath, listOf(cache)))
        assertTrue(file.exists())
        assertTrue(sibling.exists())
    }

    @Test
    fun nestedSameNameDirInsideCache_isNotDirectChild_notDeleted() {
        val cache = cacheRoot()
        val nested = File(File(cache, "sub"), "hulicode_remote_123456.dir").apply { mkdirs() }
        val file = File(nested, "photo.jpg").apply { writeText("x") }
        assertNull(TempCopyGuard.ownedTempCopyFile(file.absolutePath, listOf(cache)))
        assertFalse(TempCopyGuard.deleteOwnedTempCopy(file.absolutePath, listOf(cache)))
        assertTrue(file.exists())
    }

    @Test
    fun extraFilesInOwnedDir_areKept() {
        val cache = cacheRoot()
        val dir = File(cache, "hulicode_remote_999.dir").apply { mkdirs() }
        val file = File(dir, "photo.jpg").apply { writeText("x") }
        val extra = File(dir, "other.txt").apply { writeText("y") }
        assertTrue(TempCopyGuard.deleteOwnedTempCopy(file.absolutePath, listOf(cache)))
        assertFalse(file.exists())
        assertTrue(extra.exists())
        assertTrue(dir.exists())
    }

    @Test
    fun pluginCopyInsideCacheRoot_isOwned_outsideIsNot() {
        val cache = cacheRoot()
        val inside = File(cache, "hulicode_plugin_123456.copy").apply { writeText("x") }
        val outside = File(tmp.root, "hulicode_plugin_123456.copy").apply { writeText("x") }
        assertNotNull(TempCopyGuard.ownedTempCopyFile(inside.absolutePath, listOf(cache)))
        assertNull(TempCopyGuard.ownedTempCopyFile(outside.absolutePath, listOf(cache)))
        assertTrue(TempCopyGuard.deleteOwnedTempCopy(inside.absolutePath, listOf(cache)))
        assertFalse(TempCopyGuard.deleteOwnedTempCopy(outside.absolutePath, listOf(cache)))
        assertTrue(outside.exists())
    }

    @Test
    fun plainLocalFile_isNotOwned() {
        val cache = cacheRoot()
        val file = File(cache, "photo.jpg").apply { writeText("x") }
        assertNull(TempCopyGuard.ownedTempCopyFile(file.absolutePath, listOf(cache)))
        assertNull(TempCopyGuard.ownedTempCopyFile(null, listOf(cache)))
        assertNull(TempCopyGuard.ownedTempCopyFile("", listOf(cache)))
        assertNull(TempCopyGuard.ownedTempCopyFile(file.absolutePath, emptyList()))
    }

    @Test
    fun symlinkedParentDir_isNotDeleted() {
        val cache = cacheRoot()
        val realUserDir = File(tmp.root, "user-media").apply { mkdirs() }
        val realFile = File(realUserDir, "photo.jpg").apply { writeText("x") }
        val link = File(cache, "hulicode_remote_123456.dir")
        val created = runCatching {
            Files.createSymbolicLink(link.toPath(), realUserDir.toPath())
        }.isSuccess
        if (!created) return
        val viaLink = File(link, "photo.jpg")
        assertNull(TempCopyGuard.ownedTempCopyFile(viaLink.absolutePath, listOf(cache)))
        assertFalse(TempCopyGuard.deleteOwnedTempCopy(viaLink.absolutePath, listOf(cache)))
        assertTrue(realFile.exists())
    }

    @Test
    fun inUseRegistry_refcountsAndMatchesDir() {
        TempCopyInUseRegistry.clearForTest()
        val dir = tmp.newFolder("hulicode_remote_1.dir")
        val file = File(dir, "a.gif").apply { writeText("x") }
        assertFalse(TempCopyInUseRegistry.isInUse(dir))
        TempCopyInUseRegistry.register(file.absolutePath)
        TempCopyInUseRegistry.register(file.absolutePath)
        assertTrue(TempCopyInUseRegistry.isInUse(dir))
        TempCopyInUseRegistry.unregister(file.absolutePath)
        assertTrue(TempCopyInUseRegistry.isInUse(dir))
        TempCopyInUseRegistry.unregister(file.absolutePath)
        assertFalse(TempCopyInUseRegistry.isInUse(dir))
        assertEquals(false, TempCopyInUseRegistry.isInUse(File(tmp.root, "other")))
    }
}
