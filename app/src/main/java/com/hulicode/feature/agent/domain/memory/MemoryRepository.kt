package com.hulicode.feature.agent.domain.memory

import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MemoryRepository @Inject constructor(
    private val globalMemorySource: GlobalMemorySource,
    private val containerInstaller: ContainerInstaller,
    private val projectHuliCodeRoot: ProjectHuliCodeRoot
) {
    /**
     * 按 projectRoot 创建项目级数据源。[backend] 非空时按该后端实例解析
     * 存储位置（管理页传会话绑定后端）；为空时按运行期绑定/当前后端。
     */
    private fun projectSource(projectRoot: String, backend: ExecutionBackend? = null) =
        ProjectMemorySource(projectRoot, containerInstaller, projectHuliCodeRoot, backend)

    /** 扫描并聚合全局和项目级的 memory。同名 memory 项目级优先。 */
    fun listMemories(projectRoot: String?): List<Memory> {
        val allMemories = mutableListOf<Memory>()

        // 1. 加载全局记忆
        allMemories.addAll(globalMemorySource.listMemories())

        // 2. 加载项目记忆（如果有）
        if (!projectRoot.isNullOrBlank()) {
            allMemories.addAll(projectSource(projectRoot).listMemories())
        }

        // 去重：按 sanitize 后名称分组，保留最后加入的（即项目级优先覆盖全局级）
        return allMemories
            .groupBy { MemorySource.sanitizeName(it.name).lowercase() }
            .map { it.value.last() }
    }

    /** 仅全局记忆（不与项目级合并去重），供设置页「记忆管理」逐条查看/编辑。 */
    fun listGlobalMemories(): List<Memory> = globalMemorySource.listMemories()

    /**
     * 仅指定工作区（会话有效 projectRoot，含工作树）的项目级记忆；
     * 未绑定工作区返回空。[backend] 为会话绑定的后端实例，管理页必传，
     * 否则前台切到另一后端时同路径会串到另一台服务器的记忆目录。
     */
    fun listProjectMemories(projectRoot: String?, backend: ExecutionBackend? = null): List<Memory> =
        if (projectRoot.isNullOrBlank()) emptyList()
        else projectSource(projectRoot, backend).listMemories()

    /** 读取指定 memory 的完整指令正文；不存在 / 解析失败返回 null。 */
    fun loadContent(name: String, projectRoot: String?): String? {
        // 优先从项目级读取
        if (!projectRoot.isNullOrBlank()) {
            val content = projectSource(projectRoot).loadContent(name)
            if (content != null) return content
        }
        // 回退到全局读取
        return globalMemorySource.loadContent(name)
    }

    fun saveMemory(
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null
    ): Boolean {
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.saveMemory(name, description, content)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) false
                else projectSource(projectRoot, backend).saveMemory(name, description, content)
            }
        }
    }

    fun editMemory(name: String, edits: List<MemoryEdit>, scope: MemoryScope, projectRoot: String?): MemoryEditResult {
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.editMemory(name, edits)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) MemoryEditResult.Error("NO_WORKSPACE", "当前未选择工作区，无法编辑项目级记忆")
                else projectSource(projectRoot).editMemory(name, edits)
            }
        }
    }

    fun deleteMemory(
        name: String,
        scope: MemoryScope,
        projectRoot: String?,
        backend: ExecutionBackend? = null
    ): Boolean {
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.deleteMemory(name)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) false
                else projectSource(projectRoot, backend).deleteMemory(name)
            }
        }
    }
}
