package com.hulicode.feature.agent.domain.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MemoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun store(): MemoryStore {
        val base = tempFolder.newFolder("base-${System.nanoTime()}")
        return MemoryStore(
            root = File(base, ".hulicode/memory"),
            trustedBase = base,
            scope = MemoryScope.PROJECT
        )
    }

    private fun errorCode(result: MemoryWriteResult): String =
        (result as MemoryWriteResult.Error).code

    @Test
    fun createOnly_rejectsDuplicateAtWriteTime() {
        val store = store()
        assertTrue(store.save("a", "d", "body").isSuccess)
        val second = store.save(
            "a", "d2", "other", MemorySaveOptions(createOnly = true)
        )
        assertEquals("DUPLICATE_NAME", errorCode(second))
        assertEquals("body", store.load("a")?.content)
    }

    @Test
    fun expectedRevisionMismatch_isConflictAndKeepsFile() {
        val store = store()
        assertTrue(store.save("a", "d", "v1").isSuccess)
        val loaded = store.load("a")!!
        // 外部进程改了文件后，拿旧 revision 保存必须冲突而不是覆盖。
        File(store.root, "a.md").writeText(
            MemoryParser.format("a", "d", "external")
        )
        val result = store.save(
            "a", "d", "mine",
            MemorySaveOptions(expectedRevision = loaded.revision)
        )
        assertEquals("CONFLICT", errorCode(result))
        assertEquals("external", store.load("a")?.content)
    }

    @Test
    fun rename_movesFileAndRejectsExistingTarget() {
        val store = store()
        assertTrue(store.save("old", "d", "body").isSuccess)
        assertTrue(store.save("taken", "d", "x").isSuccess)

        val clash = store.rename("old", "taken", "d", "body")
        assertEquals("DUPLICATE_NAME", errorCode(clash))
        assertEquals("body", store.load("old")?.content)

        assertTrue(store.rename("old", "new", "d2", "body2").isSuccess)
        assertEquals(null, store.load("old"))
        assertEquals("body2", store.load("new")?.content)
        assertFalse(File(store.root, "old.md").exists())
    }

    @Test
    fun duplicates_areListedConsolidatedAndDeletedTogether() {
        val store = store()
        store.root.mkdirs()
        File(store.root, "dup.md").writeText(MemoryParser.format("dup", "main", "v1"))
        File(store.root, "copy.md").writeText(MemoryParser.format("dup", "copy", "v2"))

        val listed = store.list(includeContent = true)
        assertEquals(1, listed.size)
        assertEquals(listOf("copy.md"), listed.single().duplicateFileNames)

        // 保存整合删除普通重复文件，不留旧版复活。
        assertTrue(store.save("dup", "main", "v3").isSuccess)
        assertFalse(File(store.root, "copy.md").exists())
        assertEquals("v3", store.load("dup")?.content)

        // 删除同名重复：再造一份后整条删除，两份都不剩。
        File(store.root, "copy.md").writeText(MemoryParser.format("dup", "copy", "v2"))
        assertTrue(store.delete("dup").isSuccess)
        assertFalse(File(store.root, "dup.md").exists())
        assertFalse(File(store.root, "copy.md").exists())
    }

    @Test
    fun deleteDuplicates_keepsPreferredFile() {
        val store = store()
        store.root.mkdirs()
        File(store.root, "dup.md").writeText(MemoryParser.format("dup", "main", "v1"))
        File(store.root, "copy.md").writeText(MemoryParser.format("dup", "copy", "v2"))

        assertTrue(store.deleteDuplicates("dup").isSuccess)
        assertTrue(File(store.root, "dup.md").exists())
        assertFalse(File(store.root, "copy.md").exists())
        assertEquals("v1", store.load("dup")?.content)
    }

    @Test
    fun blockedDuplicate_preventsSaveUntilCleaned() {
        val store = store()
        store.root.mkdirs()
        File(store.root, "keep.md").writeText(MemoryParser.format("dup", "main", "v1"))
        // 同名的问题文件（坏编码）：保存不得静默处理，要求先清理。
        File(store.root, "dup.md").writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))

        val result = store.save("dup", "main", "v2")
        assertEquals("DUPLICATE_BLOCKED", errorCode(result))
        assertEquals("v1", store.load("dup")?.content)
    }

    @Test
    fun symlinkStoreComponent_refusesReadAndWrite() {
        val base = tempFolder.newFolder("linkbase")
        val elsewhere = tempFolder.newFolder("elsewhere")
        val created = runCatching {
            Files.createSymbolicLink(
                File(base, ".hulicode").toPath(), elsewhere.toPath()
            )
        }.isSuccess
        assumeTrue(created)
        val store = MemoryStore(
            root = File(base, ".hulicode/memory"),
            trustedBase = base,
            scope = MemoryScope.PROJECT
        )
        assertEquals(MemoryStoreIssue.ROOT_SYMLINK, store.issue())
        assertTrue(store.list().isEmpty())
        assertEquals("STORE_SYMLINK", errorCode(store.save("a", "d", "body")))
        assertFalse(File(elsewhere, "memory").exists())
    }

    @Test
    fun missingBase_isNotResurrectedOnSave() {
        val base = File(tempFolder.root, "deleted-workspace")
        val store = MemoryStore(
            root = File(base, ".hulicode/memory"),
            trustedBase = base,
            scope = MemoryScope.PROJECT
        )
        assertEquals(MemoryStoreIssue.BASE_MISSING, store.issue())
        assertFalse(store.save("a", "d", "body").isSuccess)
        assertFalse(base.exists())
    }

    @Test
    fun summaryList_hasNoContent_fullListDoes() {
        val store = store()
        assertTrue(store.save("a", "desc", "body text").isSuccess)
        val summary = store.list(includeContent = false).single()
        assertEquals("desc", summary.description)
        assertEquals("", summary.content)
        val full = store.list(includeContent = true).single()
        assertEquals("body text", full.content)
    }

    @Test
    fun externalChange_invalidatesListCache() {
        val store = store()
        assertTrue(store.save("a", "d", "v1").isSuccess)
        assertEquals("v1", store.list(includeContent = true).single().content)
        // 外部进程改文件（大小变化）：指纹失效，列表看到新内容。
        File(store.root, "a.md").writeText(
            MemoryParser.format("a", "d", "v2-external-longer")
        )
        assertEquals(
            "v2-external-longer",
            store.list(includeContent = true).single().content
        )
    }

    @Test
    fun problemFile_saveRefused_deleteRemovesLinkOnly() {
        val store = store()
        store.root.mkdirs()
        val outside = File(tempFolder.root, "outside.md")
        outside.writeText(MemoryParser.format("evil", "secret", "body"))
        val created = runCatching {
            Files.createSymbolicLink(
                File(store.root, "evil.md").toPath(), outside.toPath()
            )
        }.isSuccess
        assumeTrue(created)

        val listed = store.list(includeContent = true).single()
        assertEquals(MemoryIssue.SYMLINK, listed.issue)
        assertEquals(
            "MEMORY_SYMLINK", errorCode(store.save("evil", "d", "overwrite"))
        )
        assertTrue(outside.exists())

        assertTrue(store.delete("evil").isSuccess)
        assertFalse(File(store.root, "evil.md").exists())
        assertTrue(outside.exists())
    }

    @Test
    fun canonicalFileOccupiedByOtherMemory_isNotOverwritten() {
        val store = store()
        store.root.mkdirs()
        // a.md 里装的是名为 b 的记忆；新建 a 不得覆盖它。
        File(store.root, "a.md").writeText(MemoryParser.format("b", "d", "body-b"))
        val result = store.save("a", "d", "body-a")
        assertEquals("DUPLICATE_NAME", errorCode(result))
        assertEquals("body-b", store.load("b")?.content)
    }
}
