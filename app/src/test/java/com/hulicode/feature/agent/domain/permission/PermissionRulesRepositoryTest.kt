package com.hulicode.feature.agent.domain.permission

import android.content.Context
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.workspace.watch.FileChangeHub
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.execution.domain.PathHomeResolver
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import com.hulicode.feature.execution.domain.WorkspacePathMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PermissionRulesRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var repository: PermissionRulesRepository
    private lateinit var workspace: WorkspaceRepository
    private lateinit var projectRoot: ProjectHuliCodeRoot
    private lateinit var workspaceDir: File
    private lateinit var target: File
    private lateinit var link: File

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any()) } returns Unit
        val context: Context = mockk()
        workspace = mockk()
        val installer: ContainerInstaller = mockk()
        val settings: ContainerSettings = mockk()
        val home: PathHomeResolver = mockk()
        projectRoot = mockk()
        val changes: FileChangeHub = mockk()
        val filesDir = tmp.newFolder("files")
        workspaceDir = tmp.newFolder("workspace")
        target = File(workspaceDir, "project/.hulicode").apply { mkdirs() }
        link = File(workspaceDir, ".hulicode")
        Files.createSymbolicLink(link.toPath(), File("/root/workspace/project/.hulicode").toPath())
        every { context.filesDir } returns filesDir
        every { workspace.currentPath() } returns workspaceDir.absolutePath
        every { workspace.current } returns MutableStateFlow(null)
        every { installer.hulicodeDir } returns File(filesDir, "hulicode")
        every { installer.rootfsDirFor(any()) } returns File(filesDir, "rootfs")
        every { settings.activeProfileFlow } returns emptyFlow()
        every { home.home() } returns "/root"
        every { home.expandHome(any()) } answers { firstArg<String>().replaceFirst("~/", "/root/") }
        every { projectRoot.forPath(workspaceDir.absolutePath) } returns link
        val mapper = WorkspacePathMapper(workspace, installer, settings, home)
        repository = PermissionRulesRepository(context, workspace, projectRoot, changes, mapper)
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun loadEffectiveRules_absoluteProjectLink_loadsExistingRules() = runBlocking {
        File(target, "permissions.json").writeText("""{"permissions":{"allow":["readFile"],"deny":["writeFile"]}}""")
        assertEquals(
            listOf(
                PermissionRule("readFile", "*"),
                PermissionRule("writeFile", "*", PermissionDecision.DENY)
            ),
            repository.loadEffectiveForCurrentProject()
        )
    }

    @Test
    fun explicitProjectRules_keepCapturedTargetAfterWorkspaceAndEnvironmentChange() = runBlocking {
        val existing = PermissionRule("readFile", "*")
        File(target, "permissions.json").writeText("""{"permissions":{"allow":["readFile"]}}""")
        val project = repository.captureProject(workspaceDir.absolutePath)
        val otherWorkspace = tmp.newFolder("other-workspace")
        val otherConfig = tmp.newFolder("other-server-config")
        every { workspace.currentPath() } returns otherWorkspace.absolutePath
        every { projectRoot.forPath(workspaceDir.absolutePath) } returns otherConfig
        every { projectRoot.forPath(otherWorkspace.absolutePath) } returns otherConfig

        assertEquals(listOf(existing), repository.loadEffectiveForProject(project))
        val remembered = PermissionRule("writeFile", "*")
        repository.addToProject(project, remembered)

        assertEquals(listOf(existing, remembered), repository.loadEffectiveForProject(project))
        assertTrue(File(target, "permissions.json").readText().contains("writeFile"))
        assertTrue(!File(otherConfig, "permissions.json").exists())
        assertTrue(repository.loadEffectiveForCurrentProject().isEmpty())
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test
    fun explicitProjectRules_separateCachesForSamePathOnDifferentServers() = runBlocking {
        val original = repository.captureProject(workspaceDir.absolutePath)
        val otherConfig = tmp.newFolder("other-server-config")
        every { projectRoot.forPath(workspaceDir.absolutePath) } returns otherConfig
        val other = repository.captureProject(workspaceDir.absolutePath)
        val originalRule = PermissionRule("readFile", "*")
        val otherRule = PermissionRule("writeFile", "*")

        repository.addToProject(original, originalRule)
        repository.addToProject(other, otherRule)

        assertEquals(listOf(originalRule), repository.loadEffectiveForProject(original))
        assertEquals(listOf(otherRule), repository.loadEffectiveForProject(other))
        assertEquals(listOf(otherRule), repository.loadEffectiveForCurrentProject())
        every { projectRoot.forPath(workspaceDir.absolutePath) } returns link
        assertEquals(listOf(originalRule), repository.loadEffectiveForCurrentProject())
    }

    @Test
    fun untrustedProjectAllow_filteredButDenyKept_untilTrusted() = runBlocking {
        File(target, "permissions.json").writeText(
            """{"permissions":{"allow":["Bash(git push)"],"deny":["writeFile"]}}"""
        )
        val before = repository.loadEffectiveRulesForCurrentProject()
        assertEquals(
            listOf(PermissionRule("writeFile", "*", PermissionDecision.DENY)),
            before.rules
        )
        assertEquals(listOf(PermissionRule("Bash", "git push")), before.untrustedProjectAllow)
        assertTrue(!repository.isCurrentProjectTrusted())

        repository.trustCurrentProject()
        val after = repository.loadEffectiveRulesForCurrentProject()
        assertTrue(after.rules.contains(PermissionRule("Bash", "git push")))
        assertTrue(after.untrustedProjectAllow.isEmpty())
        assertTrue(repository.isCurrentProjectTrusted())
    }

    @Test
    fun corruptProjectFile_reportsLoadFailed() = runBlocking {
        File(target, "permissions.json").writeText("{not json")
        val effective = repository.loadEffectiveRulesForCurrentProject()
        assertTrue(effective.loadFailed)
    }

    @Test
    fun addRule_absoluteProjectLink_createsFileAndPreservesLink() = runBlocking {
        val rule = PermissionRule("readFile", "*")
        repository.add(PermissionScope.PROJECT, rule)
        val saved = File(target, "permissions.json")
        assertTrue(saved.isFile)
        assertTrue(saved.readText().contains("readFile"))
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals(listOf(rule), repository.loadEffectiveForCurrentProject())
    }

    @Test
    fun alwaysAllow_trustsOnlyApprovedRule_notWholeProject() = runBlocking {
        File(target, "permissions.json").writeText(
            """{"permissions":{"allow":["Bash(git push)","Bash(curl *)"]}}"""
        )
        val project = repository.captureProject(workspaceDir.absolutePath)
        repository.addToProject(project, PermissionRule("Bash", "git status"))
        val effective = repository.loadEffectiveRulesForProject(project)
        assertTrue(effective.rules.contains(PermissionRule("Bash", "git status")))
        assertTrue(!effective.rules.contains(PermissionRule("Bash", "git push")))
        assertEquals(2, effective.untrustedProjectAllow.size)
    }

    @Test
    fun addProjectRule_trustsOnlyAddedRule_alwaysAllowEffective() = runBlocking {
        // 聊天弹窗「始终允许」走 add(PROJECT)：写进文件的那条必须同时已信任，
        // 否则评估时被剔除、下次仍弹窗；预置的其他 ALLOW 仍未信任。
        File(target, "permissions.json").writeText(
            """{"permissions":{"allow":["Bash(git push)"]}}"""
        )
        repository.add(PermissionScope.PROJECT, PermissionRule("Bash", "git status"))
        val effective = repository.loadEffectiveRulesForCurrentProject()
        assertTrue(effective.rules.contains(PermissionRule("Bash", "git status")))
        assertTrue(!effective.rules.contains(PermissionRule("Bash", "git push")))
        assertEquals(
            listOf(PermissionRule("Bash", "git push")),
            effective.untrustedProjectAllow
        )
    }

    @Test
    fun externalEdit_pickedUpOnNextEvaluation() = runBlocking {
        val file = File(target, "permissions.json")
        file.writeText("""{"permissions":{"allow":[],"deny":["writeFile"]}}""")
        assertEquals(1, repository.loadEffectiveRulesForCurrentProject().rules.size)
        // 外部直接改文件（不经仓库/监听）：下一次评估必须读到新 DENY，不能用缓存。
        file.writeText("""{"permissions":{"allow":[],"deny":["writeFile","Bash(rm)"]}}""")
        val after = repository.loadEffectiveRulesForCurrentProject()
        assertTrue(after.rules.contains(PermissionRule("Bash", "rm", PermissionDecision.DENY)))
    }
}
