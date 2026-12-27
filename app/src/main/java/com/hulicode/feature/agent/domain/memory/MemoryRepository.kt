package com.hulicode.feature.agent.domain.memory

import com.hulicode.core.security.HostPrivateDir
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 一个无人认领的私有项目记忆库（会话/工作区/后端已消失后留下的目录）。 */
data class OrphanMemoryStore(
    /** memory/projects 下的目录名。 */
    val dirName: String,
    /** 库内记忆摘要（不含正文）；目录是符号链接时为空且 [isSymlink] 为 true。 */
    val memories: List<Memory>,
    val totalBytes: Long,
    val lastModified: Long,
    val isSymlink: Boolean
)

@Singleton
class MemoryRepository @Inject constructor(
    private val globalMemorySource: GlobalMemorySource,
    private val containerInstaller: ContainerInstaller,
    private val projectHuliCodeRoot: ProjectHuliCodeRoot
) {
    /**
     * 记忆变更版本：任一保存/编辑/改名/删除（含部分落盘）后递增。
     * 系统提示词的记忆清单缓存以此失效，同一会话内改完下一轮即可见，
     * 不再等新开会话。
     */
    private val versionCounter = AtomicLong(0)
    val version: Long get() = versionCounter.get()

    private fun bumpVersion() {
        versionCounter.incrementAndGet()
    }

    /** 备份还原等外部批量写入记忆文件后调用，失效提示词清单缓存。 */
    fun notifyExternalChange() = bumpVersion()

    /**
     * 按 projectRoot 创建项目级数据源。[backend] 非空时按该后端实例解析
     * 存储位置（管理页传会话绑定后端）；为空时按运行期绑定/当前后端。
     */
    private fun projectSource(projectRoot: String, backend: ExecutionBackend? = null) =
        ProjectMemorySource(projectRoot, containerInstaller, projectHuliCodeRoot, backend)

    private fun sourceFor(
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null
    ): MemorySource? = when (scope) {
        MemoryScope.GLOBAL -> globalMemorySource
        MemoryScope.PROJECT ->
            if (projectRoot.isNullOrBlank()) null else projectSource(projectRoot, backend)
    }

    /**
     * 生效口径的记忆摘要：全局 + 项目，同名项目级优先（被遮蔽的全局不出现）。
     * 问题文件不进生效清单（提示词/工具默认列表），管理页另行展示。
     */
    fun listMemories(projectRoot: String?): List<Memory> {
        val all = mutableListOf<Memory>()
        all.addAll(globalMemorySource.listMemories())
        if (!projectRoot.isNullOrBlank()) {
            all.addAll(projectSource(projectRoot).listMemories())
        }
        return all.filter { it.issue == null }
            .groupBy { MemorySource.sanitizeName(it.name).lowercase() }
            .map { it.value.last() }
            .sortedBy { it.name.lowercase() }
    }

    /** 指定作用域的全部记忆摘要（含问题文件），供工具 list scope 与管理页使用。 */
    fun listMemories(
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null
    ): List<Memory> = sourceFor(scope, projectRoot, backend)?.listMemories().orEmpty()

    /** 仅全局记忆全文（不与项目级合并去重），供记忆管理页逐条查看/编辑。 */
    fun listGlobalMemories(): List<Memory> = globalMemorySource.listMemoriesWithContent()

    /**
     * 仅指定工作区（会话有效 projectRoot，含工作树）的项目级记忆全文；
     * [backend] 为会话绑定的后端实例，管理页必传，否则会串到另一后端的库。
     */
    fun listProjectMemories(
        projectRoot: String?,
        backend: ExecutionBackend? = null
    ): List<Memory> =
        if (projectRoot.isNullOrBlank()) emptyList()
        else projectSource(projectRoot, backend).listMemoriesWithContent()

    fun globalStoreIssue(): MemoryStoreIssue? = globalMemorySource.storeIssue()

    fun projectStoreIssue(
        projectRoot: String?,
        backend: ExecutionBackend? = null
    ): MemoryStoreIssue? =
        if (projectRoot.isNullOrBlank()) MemoryStoreIssue.BASE_MISSING
        else projectSource(projectRoot, backend).storeIssue()

    /**
     * 读取指定记忆全文。[scope] 为 null 时按生效口径（项目优先、全局兜底，
     * 问题文件不算命中）；指定作用域时只读该作用域，被遮蔽的全局也可读到，
     * 问题文件以占位条目返回供调用方报错。
     */
    fun loadMemory(
        name: String,
        projectRoot: String?,
        scope: MemoryScope? = null
    ): Memory? {
        if (scope != null) {
            return sourceFor(scope, projectRoot)?.loadMemory(name)
        }
        if (!projectRoot.isNullOrBlank()) {
            projectSource(projectRoot).loadMemory(name)
                ?.takeIf { it.issue == null }
                ?.let { return it }
        }
        return globalMemorySource.loadMemory(name)?.takeIf { it.issue == null }
    }

    fun loadContent(name: String, projectRoot: String?): String? =
        loadMemory(name, projectRoot)?.content

    fun saveMemory(
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null,
        options: MemorySaveOptions = MemorySaveOptions()
    ): MemoryWriteResult {
        val source = sourceFor(scope, projectRoot, backend)
            ?: return MemoryWriteResult.Error(
                "NO_WORKSPACE", "当前未选择工作区，无法保存项目级记忆"
            )
        return source.saveMemory(name, description, content, options)
            .also { if (it.hasChanged) bumpVersion() }
    }

    fun renameMemory(
        originalName: String,
        newName: String,
        description: String,
        content: String,
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null,
        options: MemorySaveOptions = MemorySaveOptions()
    ): MemoryWriteResult {
        val source = sourceFor(scope, projectRoot, backend)
            ?: return MemoryWriteResult.Error(
                "NO_WORKSPACE", "当前未选择工作区，无法保存项目级记忆"
            )
        return source.renameMemory(originalName, newName, description, content, options)
            .also { if (it.hasChanged) bumpVersion() }
    }

    fun editMemory(
        name: String,
        edits: List<MemoryEdit>,
        scope: MemoryScope,
        projectRoot: String?
    ): MemoryEditResult {
        val source = sourceFor(scope, projectRoot)
            ?: return MemoryEditResult.Error(
                "NO_WORKSPACE", "当前未选择工作区，无法编辑项目级记忆"
            )
        return source.editMemory(name, edits).also {
            if (it is MemoryEditResult.Success) bumpVersion()
        }
    }

    fun deleteMemory(
        name: String,
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null,
        expectedRevision: String? = null
    ): MemoryWriteResult {
        val source = sourceFor(scope, projectRoot, backend)
            ?: return MemoryWriteResult.Error(
                "NO_WORKSPACE", "当前未选择工作区，无法删除项目级记忆"
            )
        return source.deleteMemory(name, expectedRevision)
            .also { if (it.hasChanged) bumpVersion() }
    }

    fun deleteDuplicates(
        name: String,
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null,
        expectedRevision: String? = null
    ): MemoryWriteResult {
        val source = sourceFor(scope, projectRoot, backend)
            ?: return MemoryWriteResult.Error(
                "NO_WORKSPACE", "当前未选择工作区，无法清理项目级记忆"
            )
        return source.deleteDuplicates(name, expectedRevision)
            .also { if (it.hasChanged) bumpVersion() }
    }

    /** 某会话记忆库在私有目录下可能的目录名集合；本地库返回空集。 */
    fun privateDirNames(projectRoot: String, backend: ExecutionBackend): Set<String> =
        projectSource(projectRoot, backend).privateDirNames()

    private fun projectsDir(): File =
        File(HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, "memory"), "projects")

    /**
     * 列出孤儿私有记忆库：memory/projects 下不属于任何已知会话库的目录。
     * [knownDirNames] 为全部已知会话库的强/旧目录名；后端已不可用的会话
     * 无法认领其库，也会出现在这里，删除前由界面强提示。
     */
    fun listOrphanStores(knownDirNames: Set<String>): List<OrphanMemoryStore> {
        val projects = projectsDir()
        if (Files.isSymbolicLink(projects.toPath()) || !projects.isDirectory) return emptyList()
        val children = projects.listFiles { file ->
            file.isDirectory || Files.isSymbolicLink(file.toPath())
        } ?: return emptyList()
        return children
            .filter { it.name !in knownDirNames }
            .map { dir ->
                val symlink = Files.isSymbolicLink(dir.toPath())
                val memories = if (symlink) {
                    emptyList()
                } else {
                    MemoryStore(dir, projects, MemoryScope.PROJECT)
                        .list(includeContent = false)
                }
                var totalBytes = 0L
                var lastModified = dir.lastModified()
                if (!symlink) {
                    dir.listFiles()?.forEach { file ->
                        if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                            totalBytes += file.length()
                        }
                        lastModified = maxOf(lastModified, file.lastModified())
                    }
                }
                OrphanMemoryStore(
                    dirName = dir.name,
                    memories = memories,
                    totalBytes = totalBytes,
                    lastModified = lastModified,
                    isSymlink = symlink
                )
            }
            .sortedByDescending { it.lastModified }
    }

    /**
     * 删除一个孤儿库目录：只允许 memory/projects 的直接子目录；
     * 符号链接只删链接本身，真实目录递归删除但不跟随内部链接。
     */
    fun deleteOrphanStore(dirName: String): MemoryWriteResult {
        if (dirName.isBlank() || dirName.contains('/') || dirName.contains('\\') ||
            dirName == "." || dirName == ".."
        ) {
            return MemoryWriteResult.Error("INVALID_STORE", "孤儿记忆库名称无效")
        }
        val projects = projectsDir()
        if (Files.isSymbolicLink(projects.toPath()) || !projects.isDirectory) {
            return MemoryWriteResult.Error("STORE_UNAVAILABLE", "私有记忆目录不可用")
        }
        val target = File(projects, dirName)
        if (target.absoluteFile.parentFile?.normalize() != projects.absoluteFile.normalize()) {
            return MemoryWriteResult.Error("INVALID_STORE", "孤儿记忆库名称无效")
        }
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) {
            return MemoryWriteResult.NotFound(dirName)
        }
        val store = MemoryStore(target, projects, MemoryScope.PROJECT)
        val result = MemorySource.withStoreLock(store) {
            try {
                if (Files.isSymbolicLink(target.toPath()) || !target.isDirectory) {
                    if (Files.deleteIfExists(target.toPath())) {
                        MemoryWriteResult.Success
                    } else {
                        MemoryWriteResult.Error("DELETE_FAILED", "删除孤儿记忆库失败")
                    }
                } else {
                    var failed = false
                    Files.walk(target.toPath())
                        .sorted(Comparator.reverseOrder())
                        .forEach { path ->
                            // walk 不跟随链接（未传 FOLLOW_LINKS），链接本身被删。
                            runCatching { Files.deleteIfExists(path) }
                                .onFailure { failed = true }
                        }
                    if (failed || target.exists()) {
                        MemoryWriteResult.Error(
                            "DELETE_FAILED", "删除孤儿记忆库失败", changed = true
                        )
                    } else {
                        MemoryWriteResult.Success
                    }
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "删除孤儿记忆库失败: $dirName", e)
                MemoryWriteResult.Error("DELETE_FAILED", "删除孤儿记忆库失败", changed = true)
            }
        }
        if (result.hasChanged) bumpVersion()
        return result
    }

    private companion object {
        const val TAG = "MemoryRepository"
    }
}
