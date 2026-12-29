package com.hulicode.feature.execution.domain
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.feature.execution.domain.TerminalSessionProvider
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement

/**
 * 一次后台运行固定下来的执行上下文：后端实例 + 工作区。
 *
 * 绑定后不再跟随 UI 的工作区选择；但执行后端仍必须是当前激活的同一实例。
 * 后端切换或运行环境变化会让绑定失效；内置后端同实例 refresh（SSH 重连等）不失效，任务继续。
 */
class BackendExecutionBinding(
    val backend: ExecutionBackend,
    val workspace: Workspace? = null
) {
    val instanceId: String = backend.instanceId
    val backendId: String = backend.id
    val environmentCacheKey: String = backend.environmentCacheKey()
    val commandEngine: CommandEngine = backend.commandEngine
    val fileAccess: FileAccessProvider = backend.fileAccess
    val terminalSessionProvider: TerminalSessionProvider? = backend.terminalSessionProvider

    /** 后端仍激活且实例/环境未变化。工作区必须属于同一后端实例。 */
    fun isAvailable(registry: ExecutionBackendRegistry): Boolean {
        if (workspace != null && workspace.instanceId != instanceId) return false
        val current = registry.currentBackend()
        if (current.id != backendId || current.instanceId != instanceId) return false
        // 内置后端是单例引擎/连接，wrapper 被 refresh/update 换对象（revision
        // 环境键变化）不代表环境变了：SSH 断线重连、实例同步期间若按对象身份
        // 判失效，正在跑的整轮任务会以 backend unavailable 异常中断，且重连
        // 后也恢复不了。内置同 ID/同实例即视为可用，命令经同一引擎自动重连。
        // 插件 delegate 可能是重新注册的不同对象，仍按对象身份严格校验。
        if (backendId !in BUILTIN_BACKEND_IDS) {
            if (current !== backend) return false
            if (current.environmentCacheKey() != environmentCacheKey) return false
        }
        // 插件后端把选中工作区保存在适配器内部，不支持同一后端的并发工作区；
        // UI 切走后必须 fail closed，避免把 A 的调用落到 B。内置后端不依赖该状态。
        if (workspace != null && backendId !in BUILTIN_BACKEND_IDS) {
            return registry.isWorkspaceCurrent(workspace.ref)
        }
        return true
    }

    private companion object {
        val BUILTIN_BACKEND_IDS = setOf(
            ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
            ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
        )
    }

    fun checkActive(registry: ExecutionBackendRegistry) {
        check(isAvailable(registry)) { "Execution backend is no longer available" }
    }

    /** 严格校验传入后端就是绑定后端（用于仍以当前后端为入口的委托层）。 */
    fun checkActive(current: ExecutionBackend) {
        val sameBuiltin = backendId in BUILTIN_BACKEND_IDS &&
            current.id == backendId && current.instanceId == instanceId
        check(sameBuiltin || (current === backend && current.instanceId == instanceId &&
            current.environmentCacheKey() == environmentCacheKey)) {
            "Execution backend changed during the operation"
        }
    }
}

object BackendExecutionContext {
    private val current = ThreadLocal<BackendExecutionBinding?>()

    fun binding(): BackendExecutionBinding? = current.get()

    fun bind(backend: ExecutionBackend, workspace: Workspace? = null): ThreadContextElement<BackendExecutionBinding?> =
        current.asContextElement(BackendExecutionBinding(backend, workspace))

    /**
     * 把当前线程已有的绑定快照带进 runBlocking / 新线程；不重新创建绑定，也不在此处校验环境。
     * 用于同步文件工具这类会跨线程切换、但必须先保持同一运行上下文的入口。
     */
    fun inherit(): ThreadContextElement<BackendExecutionBinding?> =
        current.asContextElement(current.get())
}