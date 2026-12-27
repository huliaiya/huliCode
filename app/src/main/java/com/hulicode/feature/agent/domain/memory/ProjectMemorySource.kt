package com.hulicode.feature.agent.domain.memory

import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import java.io.File

/**
 * 项目级记忆数据源。由 Repository 动态创建（依赖当前会话的 projectRoot）。
 *
 * 本地模式：存 `<projectRoot>/.hulicode/memory/`（跟随工作区目录）；
 * 远程模式：projectRoot 是远程服务器路径，java.io.File 无法在本地创建该目录（保存必失败），
 * 故改存全局配置目录下 `memory/projects/<项目名>-<标识哈希>/`（本地可写、跨连接稳定）。
 * 标识哈希基于「IP:端口:路径」计算，不同服务器上的同名路径（如都叫 /home/u/workspace/default）
 * 也会落到不同目录，不会混淆。
 *
 * [backend] 非空时按该后端解析存储位置（记忆管理页传会话绑定的后端实例，
 * 不跟随前台当前后端，避免切后端后把 A 服务器的记忆读/写到 B 的目录）；
 * 为空时沿用运行期语义（绑定上下文优先、否则当前后端）。
 */
class ProjectMemorySource(
    private val projectRoot: String,
    private val containerInstaller: ContainerInstaller,
    private val projectHuliCodeRoot: ProjectHuliCodeRoot,
    private val backend: ExecutionBackend? = null
) : MemorySource {

    private val memoryRoot: File by lazy {
        val privateStorage = backend?.let { projectHuliCodeRoot.usesAppPrivateStorage(it) }
            ?: projectHuliCodeRoot.usesAppPrivateStorage()
        if (privateStorage) {
            val key = backend?.let { projectHuliCodeRoot.projectKey(projectRoot, it) }
                ?: projectHuliCodeRoot.projectKey(projectRoot)
            File(File(containerInstaller.hulicodeDir, "memory/projects"), key)
        } else {
            File(projectRoot, ".hulicode/memory")
        }
    }

    override fun listMemories(): List<Memory> =
        if (projectRoot.isBlank()) emptyList()
        else MemorySource.listFrom(memoryRoot, MemoryScope.PROJECT)

    override fun loadContent(name: String): String? {
        if (projectRoot.isBlank()) return null
        return listMemories()
            .firstOrNull { MemorySource.matchesName(it.name, name) }
            ?.content
    }

    override fun saveMemory(name: String, description: String, content: String): Boolean {
        if (projectRoot.isBlank()) return false
        return MemorySource.saveTo(memoryRoot, MemoryScope.PROJECT, name, description, content)
    }

    override fun deleteMemory(name: String): Boolean {
        if (projectRoot.isBlank()) return false
        return MemorySource.deleteFrom(memoryRoot, MemoryScope.PROJECT, name)
    }
}
