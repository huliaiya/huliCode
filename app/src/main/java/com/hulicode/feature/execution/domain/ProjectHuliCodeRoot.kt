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
 * 与项目级记忆 `ProjectMemorySource` 使用同一套标识算法。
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

    private companion object {
        const val HULICODE_DIR = ".hulicode"
        const val PROJECTS_DIR = "projects"
    }
}
