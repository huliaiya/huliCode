package com.hulicode.feature.agent.domain.memory

import com.hulicode.feature.execution.domain.ActiveWorkspacePathSource
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ExecutionModeHolder
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MemoryRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun repository(hulicodeDir: File): MemoryRepository {
        val installer = mockk<ContainerInstaller>()
        every { installer.hulicodeDir } returns hulicodeDir
        return MemoryRepository(
            globalMemorySource = GlobalMemorySource(installer),
            containerInstaller = installer,
            projectHuliCodeRoot = mockk(relaxed = true)
        )
    }

    @Test
    fun orphanStores_listedAndDeletable_knownOnesHidden() {
        val hulicodeDir = tempFolder.newFolder("hulicode")
        val projects = File(hulicodeDir, "memory/projects").apply { mkdirs() }
        val known = File(projects, "known-store").apply { mkdirs() }
        File(known, "a.md").writeText(MemoryParser.format("a", "d", "body"))
        val orphan = File(projects, "orphan-store").apply { mkdirs() }
        File(orphan, "b.md").writeText(MemoryParser.format("b", "desc-b", "body"))
        File(orphan, "junk.txt").writeText("not memory")

        val repo = repository(hulicodeDir)
        val orphans = repo.listOrphanStores(setOf("known-store"))
        assertEquals(listOf("orphan-store"), orphans.map { it.dirName })
        assertEquals(listOf("b"), orphans.single().memories.map { it.name })
        assertFalse(orphans.single().isSymlink)

        assertTrue(repo.deleteOrphanStore("orphan-store").isSuccess)
        assertFalse(orphan.exists())
        // 旧绑定目录的记忆库已整体迁到宿主私有目录，known 库在新位置保留。
        val migratedKnown = File(hulicodeDir.parentFile, "host-private/memory/projects/known-store")
        assertTrue(File(migratedKnown, "a.md").isFile)
        assertFalse(File(hulicodeDir, "memory").exists())
    }

    @Test
    fun deleteOrphanStore_rejectsTraversal() {
        val hulicodeDir = tempFolder.newFolder("hulicode2")
        File(hulicodeDir, "memory/projects").mkdirs()
        val repo = repository(hulicodeDir)
        val result = repo.deleteOrphanStore("../projects")
        assertTrue(result is MemoryWriteResult.Error)
        assertEquals(
            "INVALID_STORE", (result as MemoryWriteResult.Error).code
        )
    }

    @Test
    fun orphanSymlinkStore_listedWithoutFollowing_deleteRemovesLinkOnly() {
        val hulicodeDir = tempFolder.newFolder("hulicode3")
        val projects = File(hulicodeDir, "memory/projects").apply { mkdirs() }
        val outside = tempFolder.newFolder("outside-store")
        File(outside, "secret.md").writeText(
            MemoryParser.format("secret", "d", "body")
        )
        val created = runCatching {
            Files.createSymbolicLink(
                File(projects, "link-store").toPath(), outside.toPath()
            )
        }.isSuccess
        assumeTrue(created)

        val repo = repository(hulicodeDir)
        val orphans = repo.listOrphanStores(emptySet())
        assertEquals(1, orphans.size)
        assertTrue(orphans.single().isSymlink)
        assertTrue(orphans.single().memories.isEmpty())

        assertTrue(repo.deleteOrphanStore("link-store").isSuccess)
        assertFalse(File(projects, "link-store").exists())
        assertTrue(File(outside, "secret.md").exists())
    }

    @Test
    fun memoryProjectKey_differsByBackendInstanceAndPath() {
        val root = ProjectHuliCodeRoot(
            activeWorkspace = mockk<ActiveWorkspacePathSource>(relaxed = true),
            executionModeHolder = mockk<ExecutionModeHolder>(relaxed = true),
            containerInstaller = mockk(relaxed = true)
        )
        fun backend(id: String): ExecutionBackend {
            val backend = mockk<ExecutionBackend>()
            every { backend.instanceId } returns id
            return backend
        }
        val a = root.memoryProjectKey("/home/u/app", backend("srv-1"))
        val sameNameOtherServer = root.memoryProjectKey("/home/u/app", backend("srv-2"))
        val sameNameOtherPath = root.memoryProjectKey("/srv/app", backend("srv-1"))
        assertNotEquals(a, sameNameOtherServer)
        assertNotEquals(a, sameNameOtherPath)
        // 同一后端同一路径稳定（管理页与运行时口径一致）。
        assertEquals(a, root.memoryProjectKey("/home/u/app/", backend("srv-1")))
        assertTrue(a.startsWith("app-"))
    }
}
