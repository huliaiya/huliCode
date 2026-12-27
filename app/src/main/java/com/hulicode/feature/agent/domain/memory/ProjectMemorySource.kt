package com.hulicode.feature.agent.domain.memory

import com.hulicode.core.security.HostPrivateDir
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import java.io.File
import java.nio.file.Files

/**
 * 项目级记忆数据源。由 Repository 动态创建（依赖当前会话的 projectRoot）。
 *
 * 本地模式：存 `<projectRoot>/.hulicode/memory/`（跟随工作区目录）；
 * 私有模式（远程/插件后端）：projectRoot 是远端路径，改存 App 配置目录下
 * `memory/projects/<项目名>-<强标识哈希>/`，标识含后端实例身份与路径，
 * 不同服务器同名路径互不串库（见 ProjectHuliCodeRoot.memoryProjectKey）。
 * 旧版弱哈希目录首次访问时整体迁移到强标识目录；两者并存时以强标识为准，
 * 旧目录留作孤儿库在管理页可见可清理，不静默合并（可能含碰撞串入的他人记忆）。
 *
 * [backend] 非空时按该后端解析存储位置（记忆管理页传会话绑定的后端实例，
 * 不跟随前台当前后端）；为空时按运行期绑定/当前后端，与 AI 实际读写同口径。
 * 本地模式以 projectRoot 为可信根：工作区已删时禁止新增，不 mkdirs 复活；
 * `.hulicode` 或 `memory` 是符号链接时拒绝读写，防仓库预埋链接串到全局库。
 */
class ProjectMemorySource(
    private val projectRoot: String,
    private val containerInstaller: ContainerInstaller,
    private val projectHuliCodeRoot: ProjectHuliCodeRoot,
    private val backend: ExecutionBackend? = null
) : MemorySource {

    private fun resolvedBackend(): ExecutionBackend =
        backend ?: projectHuliCodeRoot.boundOrCurrentBackend()

    val isPrivateStorage: Boolean
        get() = projectRoot.isNotBlank() &&
            projectHuliCodeRoot.usesAppPrivateStorage(resolvedBackend())

    /** 私有模式下本库可能的目录名（强标识 + 旧弱哈希），孤儿判定排除用。 */
    fun privateDirNames(): Set<String> {
        if (!isPrivateStorage) return emptySet()
        val resolved = resolvedBackend()
        return setOf(
            projectHuliCodeRoot.memoryProjectKey(projectRoot, resolved),
            projectHuliCodeRoot.projectKey(projectRoot, resolved)
        )
    }

    override val store: MemoryStore
        get() {
            if (!isPrivateStorage) {
                return MemoryStore(
                    root = File(projectRoot, ".hulicode/memory"),
                    trustedBase = File(projectRoot),
                    scope = MemoryScope.PROJECT
                )
            }
            val resolved = resolvedBackend()
            // 私有项目库与全局记忆同迁宿主私有目录，容器不可读写。
            val memoryRoot = HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, "memory")
            val projectsDir = File(memoryRoot, "projects")
            val strongDir = File(
                projectsDir,
                projectHuliCodeRoot.memoryProjectKey(projectRoot, resolved)
            )
            val legacyDir = File(
                projectsDir,
                projectHuliCodeRoot.projectKey(projectRoot, resolved)
            )
            val root = migrateLegacyIfNeeded(strongDir, legacyDir)
            return MemoryStore(
                root = root,
                trustedBase = HostPrivateDir.fromBoundDir(containerInstaller.hulicodeDir)
                    .apply { mkdirs() },
                scope = MemoryScope.PROJECT
            )
        }

    /**
     * 旧弱哈希目录迁移：强标识目录不存在且旧目录是真实目录时整体改名。
     * 任一父级组件是符号链接、旧目录是链接或改名失败时不迁移，
     * 继续使用旧目录读写（数据不丢），下次访问再试。
     */
    private fun migrateLegacyIfNeeded(strongDir: File, legacyDir: File): File {
        if (strongDir.absoluteFile.normalize() == legacyDir.absoluteFile.normalize()) {
            return strongDir
        }
        if (strongDir.exists() || Files.isSymbolicLink(strongDir.toPath())) return strongDir
        if (!legacyDir.isDirectory || Files.isSymbolicLink(legacyDir.toPath())) return strongDir
        val projectsDir = strongDir.parentFile ?: return legacyDir
        val memoryDir = projectsDir.parentFile ?: return legacyDir
        if (Files.isSymbolicLink(projectsDir.toPath()) ||
            Files.isSymbolicLink(memoryDir.toPath())
        ) {
            return legacyDir
        }
        val strongStore = MemoryStore(
            strongDir,
            HostPrivateDir.fromBoundDir(containerInstaller.hulicodeDir).apply { mkdirs() },
            MemoryScope.PROJECT
        )
        return MemorySource.withStoreLock(strongStore) {
            // 锁内复查，避免并发迁移/新建竞态。
            if (strongDir.exists() || Files.isSymbolicLink(strongDir.toPath())) {
                strongDir
            } else {
                try {
                    Files.move(legacyDir.toPath(), strongDir.toPath())
                    FileLogger.i(TAG, "项目记忆库已迁移到强标识目录: ${strongDir.name}")
                    strongDir
                } catch (e: Exception) {
                    FileLogger.w(TAG, "项目记忆库旧目录迁移失败，继续使用旧目录", e)
                    legacyDir
                }
            }
        }
    }

    override fun listMemories(): List<Memory> =
        if (projectRoot.isBlank()) emptyList() else store.list(includeContent = false)

    override fun listMemoriesWithContent(): List<Memory> =
        if (projectRoot.isBlank()) emptyList() else store.list(includeContent = true)

    override fun storeIssue(): MemoryStoreIssue? =
        if (projectRoot.isBlank()) MemoryStoreIssue.BASE_MISSING else store.issue()

    override fun loadMemory(name: String): Memory? =
        if (projectRoot.isBlank()) null else store.load(name)

    override fun saveMemory(
        name: String,
        description: String,
        content: String,
        options: MemorySaveOptions
    ): MemoryWriteResult =
        if (projectRoot.isBlank()) {
            MemoryWriteResult.Error("NO_WORKSPACE", "当前未选择工作区，无法保存项目级记忆")
        } else {
            store.save(name, description, content, options)
        }

    override fun renameMemory(
        originalName: String,
        newName: String,
        description: String,
        content: String,
        options: MemorySaveOptions
    ): MemoryWriteResult =
        if (projectRoot.isBlank()) {
            MemoryWriteResult.Error("NO_WORKSPACE", "当前未选择工作区，无法保存项目级记忆")
        } else {
            store.rename(originalName, newName, description, content, options)
        }

    override fun editMemory(
        name: String,
        edits: List<MemoryEdit>,
        expectedRevision: String?
    ): MemoryEditResult =
        if (projectRoot.isBlank()) {
            MemoryEditResult.Error("NO_WORKSPACE", "当前未选择工作区，无法编辑项目级记忆")
        } else {
            store.edit(name, edits, expectedRevision)
        }

    override fun deleteMemory(
        name: String,
        expectedRevision: String?
    ): MemoryWriteResult =
        if (projectRoot.isBlank()) {
            MemoryWriteResult.Error("NO_WORKSPACE", "当前未选择工作区，无法删除项目级记忆")
        } else {
            store.delete(name, expectedRevision)
        }

    override fun deleteDuplicates(
        name: String,
        expectedRevision: String?
    ): MemoryWriteResult =
        if (projectRoot.isBlank()) {
            MemoryWriteResult.Error("NO_WORKSPACE", "当前未选择工作区，无法清理项目级记忆")
        } else {
            store.deleteDuplicates(name, expectedRevision)
        }

    private companion object {
        const val TAG = "ProjectMemorySource"
    }
}
