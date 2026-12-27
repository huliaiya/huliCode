package com.hulicode.feature.agent.presentation.memorymgmt

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryRepository
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ProjectConfigLocation
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MemoryManagementUiState(
    val loading: Boolean = true,
    val globalMemories: List<Memory> = emptyList(),
    val sessions: List<ChatSession> = emptyList(),
    /** 记忆库（后端实例 + 有效 projectRoot）→ 项目级记忆；同库会话共享同一份。 */
    val projectMemoriesByStore: Map<MemoryStoreKey, List<Memory>> = emptyMap(),
    /** 会话 id → 其记忆库身份；不在表内且有工作区表示绑定后端已不可用。 */
    val storeKeyBySessionId: Map<String, MemoryStoreKey> = emptyMap(),
    @param:StringRes val errorRes: Int? = null
) {
    fun memoriesFor(target: MemoryTarget): List<Memory> = when (target.scope) {
        MemoryScope.GLOBAL -> globalMemories
        MemoryScope.PROJECT -> target.storeKey?.let { projectMemoriesByStore[it] }.orEmpty()
    }

    fun memoriesFor(session: ChatSession): List<Memory> =
        storeKeyBySessionId[session.id]?.let { projectMemoriesByStore[it] }.orEmpty()

    /** 会话绑定后端已不存在（服务器已换/插件后端已卸载）：不串读当前后端，界面提示不可用。 */
    fun isBackendUnavailable(session: ChatSession): Boolean =
        session.workspacePath.isNotBlank() && session.id !in storeKeyBySessionId

    fun targetFor(session: ChatSession): MemoryTarget? {
        val key = storeKeyBySessionId[session.id] ?: return null
        return MemoryTarget(
            scope = MemoryScope.PROJECT,
            projectRoot = key.projectRoot,
            sessionTitle = session.title,
            backendInstanceId = key.backendInstanceId
        )
    }
}

/**
 * 设置页「记忆管理」状态：复用 AI 的 memory 工具同一套存储（[MemoryRepository]），
 * 全局记忆一份，会话记忆即各会话有效 projectRoot（工作树优先）的项目级记忆。
 * 项目级存储位置按会话绑定的后端实例解析，不跟随前台当前后端；
 * 绑定后端已不存在的会话显示不可用，绝不串读/串写另一后端的同路径目录。
 * 文件读写都在 IO 线程；刷新带代次，旧刷新晚到不得覆盖新结果。
 */
@HiltViewModel
class MemoryManagementViewModel @Inject constructor(
    private val memoryRepository: MemoryRepository,
    chatSessionRepository: ChatSessionRepository,
    private val backendRegistry: ExecutionBackendRegistry
) : ViewModel() {

    private val _state = MutableStateFlow(MemoryManagementUiState())
    val state: StateFlow<MemoryManagementUiState> = _state.asStateFlow()

    /** 刷新代次：每次 reload 递增，只有最新一代的结果可以落状态。 */
    private val reloadGeneration = AtomicLong(0)

    init {
        viewModelScope.launch {
            chatSessionRepository.getAllStandardSessionsFlow().collect { sessions ->
                val roots = MemoryManagementLogic.rootSessions(sessions)
                _state.update { it.copy(sessions = roots) }
                reloadMemories(roots)
            }
        }
        // 后端集合变化（切服务器/插件后端注册注销）后重算各会话记忆库归属。
        viewModelScope.launch {
            backendRegistry.backends.collect { reloadMemories(_state.value.sessions) }
        }
    }

    /** 进入页面时刷新：AI 可能刚通过 memory 工具增删改过文件。 */
    fun refresh() {
        viewModelScope.launch { reloadMemories(_state.value.sessions) }
    }

    fun clearError() = _state.update { it.copy(errorRes = null) }

    /** 保存草稿（新增 / 编辑 / 改名）；成功回调 true，失败把错误文案放进状态。 */
    fun save(target: MemoryTarget, draft: MemoryDraft, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val backend = resolveTargetBackend(target)
            if (target.scope == MemoryScope.PROJECT && backend == null) {
                _state.update { it.copy(errorRes = R.string.memory_mgmt_error_backend_unavailable) }
                onResult(false)
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                val saved = memoryRepository.saveMemory(
                    name = draft.name.trim(),
                    description = draft.description.trim(),
                    content = draft.content.trim(),
                    scope = target.scope,
                    projectRoot = target.projectRoot,
                    backend = backend
                )
                if (!saved) return@withContext false
                // 改名：新文件已写好，再删旧文件（归一化后同名则无需删）；
                // 旧文件删不掉时如实报失败，避免同名双份残留还报成功。
                val original = draft.originalName
                if (original != null &&
                    !MemorySource.sanitizeName(original)
                        .equals(MemorySource.sanitizeName(draft.name.trim()), ignoreCase = true)
                ) {
                    memoryRepository.deleteMemory(original, target.scope, target.projectRoot, backend)
                } else {
                    true
                }
            }
            if (ok) reloadMemories(_state.value.sessions)
            else _state.update { it.copy(errorRes = R.string.memory_mgmt_error_save_failed) }
            onResult(ok)
        }
    }

    fun delete(target: MemoryTarget, memory: Memory) {
        viewModelScope.launch {
            val backend = resolveTargetBackend(target)
            if (target.scope == MemoryScope.PROJECT && backend == null) {
                _state.update { it.copy(errorRes = R.string.memory_mgmt_error_backend_unavailable) }
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                memoryRepository.deleteMemory(memory.name, target.scope, target.projectRoot, backend)
            }
            if (ok) reloadMemories(_state.value.sessions)
            else _state.update { it.copy(errorRes = R.string.memory_mgmt_error_delete_failed) }
        }
    }

    /**
     * 会话绑定的后端实例：有 WorkspaceRef 必须精确匹配 instanceId，
     * 找不到即不可用（不回退当前后端）；legacy 会话无绑定，与运行期一致
     * 归当前后端。
     */
    private fun backendFor(session: ChatSession): ExecutionBackend? {
        val ref = session.workspaceRef ?: return backendRegistry.currentBackend()
        return backendRegistry.backends.value.firstOrNull { it.instanceId == ref.backendInstanceId }
            ?: backendRegistry.currentBackend().takeIf { it.instanceId == ref.backendInstanceId }
    }

    private fun resolveTargetBackend(target: MemoryTarget): ExecutionBackend? {
        val instanceId = target.backendInstanceId ?: return null
        return backendRegistry.backends.value.firstOrNull { it.instanceId == instanceId }
            ?: backendRegistry.currentBackend().takeIf { it.instanceId == instanceId }
    }

    private suspend fun reloadMemories(sessions: List<ChatSession>) {
        val generation = reloadGeneration.incrementAndGet()
        // 先快照各会话的后端与库身份，IO 只做文件扫描。
        val storeBySession = LinkedHashMap<String, MemoryStoreKey>()
        val backendByStore = LinkedHashMap<MemoryStoreKey, ExecutionBackend>()
        sessions.forEach { session ->
            val backend = backendFor(session) ?: return@forEach
            val key = MemoryManagementLogic.storeKey(session, backend.instanceId) { repo ->
                // 与 RunContextResolver 同口径：远程/私有后端路径无法本地校验，只查归属；
                // 本地后端工作树目录不存在则回退工作区根。
                backend.capabilities.projectConfigLocation == ProjectConfigLocation.APP_PRIVATE_DIR ||
                    backend.capabilities.isRemoteEnvironment ||
                    File(repo).isDirectory
            } ?: return@forEach
            storeBySession[session.id] = key
            backendByStore[key] = backend
        }
        val (global, byStore) = withContext(Dispatchers.IO) {
            memoryRepository.listGlobalMemories() to
                backendByStore.mapValues { (key, backend) ->
                    memoryRepository.listProjectMemories(key.projectRoot, backend)
                }
        }
        // 并发刷新（会话流 + 进入页面 + 保存后）只认最新一代，
        // 旧扫描晚完成不得把新结果覆盖回旧数据。
        if (generation != reloadGeneration.get()) return
        _state.update {
            it.copy(
                loading = false,
                globalMemories = global,
                projectMemoriesByStore = byStore,
                storeKeyBySessionId = storeBySession
            )
        }
    }
}
