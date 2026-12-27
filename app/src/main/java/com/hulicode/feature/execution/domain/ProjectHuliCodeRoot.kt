package com.hulicode.feature.execution.domain
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 项目级 `.hulicode` 配置目录的归属解析。
 *
 * - 本地工作区随目录走（`<workspacePath>/.hulicode`），可被 AI 直接编辑、可 git 追踪；
 * - 远端或声明为 [ProjectConfigLocation.APP_PRIVATE_DIR] 的后端：宿主 [java.io.File] 无法在本地直接创建目录，
 *   故改存 App 私有目录 `filesDir/hulicode/projects/<项目名-标识哈希>/`，标识由后端 [projectKey] 生成。
 *
 * 项目级记忆的私有库另用强标识 [memoryProjectKey]（旧标识哈希太短会碰撞串库）。
 */
@Singleton
class ProjectHuliCodeRoot @Inject constructor(
    private val activeWorkspace: ActiveWorkspacePathSource,
    private val executionModeHolder: ExecutionModeHolder,
    private val containerInstaller: ContainerInstaller
) {
    /** 当前工作区的项目级配置目录。 */
    fun current(): File = forPath(activeWorkspace.currentPath())

    /** 绑定运行使用绑定后端，前台调用仍跟随当前执行模式。 */
    private fun backend(): ExecutionBackend =
        BackendExecutionContext.binding()?.backend ?: executionModeHolder.currentBackend()

    /** 指定工作区路径对应的项目级配置目录（按绑定/当前后端）。 */
    fun forPath(workspacePath: String): File = forPath(workspacePath, backend())

    /** 指定后端下工作区路径对应的项目级配置目录；管理类页面必须传会话绑定的后端，不得跟随前台切换。 */
    fun forPath(workspacePath: String, backend: ExecutionBackend): File =
        if (backend.capabilities.projectConfigLocation == ProjectConfigLocation.APP_PRIVATE_DIR) {
            File(File(containerInstaller.hulicodeDir, PROJECTS_DIR), backend.projectConfigKey(workspacePath))
        } else {
            File(workspacePath, HULICODE_DIR)
        }

    /** 项目级配置是否存放在 App 私有目录（远程/插件远端后端）；绑定上下文中按绑定后端判断。 */
    fun usesAppPrivateStorage(): Boolean = usesAppPrivateStorage(backend())

    fun usesAppPrivateStorage(backend: ExecutionBackend): Boolean =
        backend.capabilities.projectConfigLocation == ProjectConfigLocation.APP_PRIVATE_DIR

    /** 远程/私有项目级资源在私有目录下的标识：由当前执行后端按身份与路径生成。 */
    fun projectKey(workspacePath: String): String = projectKey(workspacePath, backend())

    fun projectKey(workspacePath: String, backend: ExecutionBackend): String =
        backend.projectConfigKey(workspacePath)

    /** 运行期实际后端：绑定上下文优先，否则当前后端。管理页传显式后端时不用此值。 */
    fun boundOrCurrentBackend(): ExecutionBackend = backend()

    /**
     * 项目记忆私有库的强标识：清洗后的项目名 + SHA-256(后端实例身份 + 路径) 前 32 位。
     * 旧 [projectKey] 只有 MD5 前 8 位（32 bit），同名项目生日碰撞可串库；
     * 记忆库改用强标识，旧目录由 ProjectMemorySource 首次访问时迁移。
     * 后端实例身份取 [ExecutionBackend.instanceId]：运行期绑定与管理页解析
     * 都来自注册表同一实例，口径一致；服务器/配置档变化即新库，旧库成孤儿可清理。
     */
    fun memoryProjectKey(workspacePath: String, backend: ExecutionBackend): String {
        val rawName = workspacePath.trimEnd('/').substringAfterLast('/')
        val name = rawName.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '-'
        }.joinToString("").trim('-').take(48).ifBlank { "project" }
        val identity = backend.instanceId + "\u0000" + workspacePath.trimEnd('/')
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return "$name-$digest"
    }

    private companion object {
        const val HULICODE_DIR = ".hulicode"
        const val PROJECTS_DIR = "projects"
    }
}
