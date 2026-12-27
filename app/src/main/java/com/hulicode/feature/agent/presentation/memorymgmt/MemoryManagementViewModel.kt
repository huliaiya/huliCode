package com.hulicode.feature.agent.presentation.memorymgmt

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryRepository
import com.hulicode.feature.agent.domain.memory.MemorySaveOptions
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.memory.MemoryStoreIssue
import com.hulicode.feature.agent.domain.memory.MemoryWriteResult
import com.hulicode.feature.agent.domain.memory.OrphanMemoryStore
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ProjectConfigLocation
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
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

/** 会话行展示信息：后端、工作区根、有效记忆库路径与库状态。 */
data class SessionMemoryInfo(
    val backendName: String,
    val workspacePath: String,
    val effectiveRoot: String,
    val isWorktree: Boolean,
    val storeIssue: MemoryStoreIssue? = null
)

data class MemoryManagementUiState(
    val loading: Boolean = true,
    val globalMemories: List<Memory> = emptyList(),
    val globalStoreIssue: MemoryStoreIssue? = null,
    val sessions: List<ChatSession> = emptyList(),
    /** 记忆库（后端实例 + 有效 projectRoot）→ 项目级记忆；同库会话共享同一份。 */
    val projectMemoriesByStore: Map<MemoryStoreKey, List<Memory>> = emptyMap(),
    /** 会话 id → 其记忆库身份；不在表内且有工作区表示后端/工作区已不可用。 */
    val storeKeyBySessionId: Map<String, MemoryStoreKey> = emptyMap(),
    val infoBySessionId: Map<String, SessionMemoryInfo> = emptyMap(),
    /** 无人认领的私有项目记忆库，可见可清理。 */
    val orphanStores: List<OrphanMemoryStore> = emptyList(),
    @param:StringRes val errorRes: Int? = null
) {
    fun memoriesFor(target: MemoryTarget): List<Memory> = when (target.scope) {
        MemoryScope.GLOBAL -> globalMemories
        MemoryScope.PROJECT -> target.storeKey?.let { projectMemoriesByStore[it] }.orEmpty()
    }

    fun memoriesFor(session: ChatSession): List<Memory> =
        storeKeyBySessionId[session.id]?.let { projectMemoriesByStore[it] }.orEmpty()

    fun infoFor(session: ChatSession): SessionMemoryInfo? = infoBySessionId[session.id]

    /** 会话绑定后端/工作区已不可用：不串读当前后端，界面提示不可用。 */
    fun isBackendUnavailable(session: ChatSession): Boolean =
        session.workspacePath.isNotBlank() && session.id !in storeKeyBySessionId

    fun targetFor(session: ChatSession): MemoryTarget? {
        val key = storeKeyBySessionId[session.id] ?: return null
        val info = infoBySessionId[session.id]
        return MemoryTarget(
            scope = MemoryScope.PROJECT,
            projectRoot = key.projectRoot,
            sessionTitle = session.title,
            backendInstanceId = key.backendInstanceId,
            backendName = info?.backendName,
            workspacePath = info?.workspacePath ?: session.workspacePath,
            isWorktree = info?.isWorktree ?: false
        )
    }
}

/**
 * 设置页「记忆管理」状态：复用 AI 的 memory 工具同一套存储（[MemoryRepository]），
 * 全局记忆一份，会话记忆即各会话运行时有效 projectRoot 的项目级记忆。
 *
 * 与运行时同口径解析，杜绝串店/改了不生效：
 * - legacy 会话忽略 repoPath，且路径必须能在当前后端确认为已知工作区
 *   （含冲突检查），否则显示不可用；
 * - 带 WorkspaceRef 的会话以注册表解析出的真实工作区路径为准，
 *   当前后端下工作区已删/不可用时显示不可用，绝不 mkdirs 复活；
 * - 非当前后端的会话按绑定后端实例读私有库（路径以会话保存值为准），
 *   行内标注后端与工作树，用户能分辨写到了哪台服务器；
 * - 绑定后端已不存在的会话显示不可用，绝不串读/串写另一后端同路径目录，
 *   其私有库会以孤儿库形式可见可清理。
 * 文件读写都在 IO 线程；刷新带代次，旧刷新晚到不得覆盖新结果。
 */
@HiltViewModel
class MemoryManagementViewModel @Inject constructor(
    private val memoryRepository: MemoryRepository,
    chatSessionRepository: ChatSessionRepository,
    private val backendRegistry: ExecutionBackendRegistry,
    private val workspaceRepository: WorkspaceRepository
) : ViewModel() {

    private val _state = MutableStateFlow(MemoryManagementUiState())
    val state: StateFlow<MemoryManagementUiState> = _state.asStateFlow()

    private val reloadGeneration = AtomicLong(0)

    /** 未保存草稿缓存：关掉编辑器再打开仍在，保存/删除/主动丢弃后清除。 */
    private val drafts = mutableMapOf<String, MemoryDraft>()

    init {
        viewModelScope.launch {
            chatSessionRepository.getAllStandardSessionsFlow().collect { sessions ->
                val roots = MemoryManagementLogic.rootSessions(sessions)
                _state.update { it.copy(sessions = roots) }
                reloadMemories(roots)
            }
        }
        viewModelScope.launch {
            backendRegistry.backends.collect { reloadMemories(_state.value.sessions) }
        }
        viewModelScope.launch {
            workspaceRepository.workspaces.collect { reloadMemories(_state.value.sessions) }
        }
    }

    /** 进入页面时刷新：AI 可能刚通过 memory 工具增删改过文件。 */
    fun refresh() {
        viewModelScope.launch { reloadMemories(_state.value.sessions) }
    }

    fun clearError() = _state.update { it.copy(errorRes = null) }

    fun draftFor(target: MemoryTarget, originalName: String?): MemoryDraft? =
        drafts[target.draftKey(originalName)]

    fun saveDraft(target: MemoryTarget, draft: MemoryDraft) {
        drafts[target.draftKey(draft.originalName)] = draft
    }

    fun clearDraft(target: MemoryTarget, originalName: String?) {
        drafts.remove(target.draftKey(originalName))
    }

    /**
     * 保存草稿（新增 / 编辑 / 改名）：新增走 createOnly、编辑带版本冲突检测、
     * 改名走存储层单锁改名，全部在写入瞬间判定，不靠打开编辑器时的快照。
     */
    fun save(target: MemoryTarget, draft: MemoryDraft, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val backend = resolveTargetBackend(target)
            if (target.scope == MemoryScope.PROJECT && backend == null) {
                _state.update {
                    it.copy(errorRes = R.string.memory_mgmt_error_backend_unavailable)
                }
                onResult(false)
                return@launch
            }
            val options = MemorySaveOptions(
                createOnly = draft.originalName == null,
                expectedRevision = draft.expectedRevision,
                allowFrontmatterRepair = draft.repairFrontmatter,
                extraFrontmatter = draft.extraFrontmatter
            )
            val result = withContext(Dispatchers.IO) {
                val original = draft.originalName
                if (original != null &&
                    !MemorySource.matchesName(original, draft.name.trim())
                ) {
                    memoryRepository.renameMemory(
                        originalName = original,
                        newName = draft.name.trim(),
                        description = draft.description.trim(),
                        content = draft.content.trim(),
                        scope = target.scope,
                        projectRoot = target.projectRoot,
                        backend = backend,
                        options = options
                    )
                } else {
                    memoryRepository.saveMemory(
                        name = draft.name.trim(),
                        description = draft.description.trim(),
                        content = draft.content.trim(),
                        scope = target.scope,
                        projectRoot = target.projectRoot,
                        backend = backend,
                        options = options
                    )
                }
            }
            if (result.isSuccess) {
                clearDraft(target, draft.originalName)
                reloadMemories(_state.value.sessions)
            } else {
                if (result.hasChanged) reloadMemories(_state.value.sessions)
                _state.update { it.copy(errorRes = errorResFor(result, save = true)) }
            }
            onResult(result.isSuccess)
        }
    }

    fun delete(target: MemoryTarget, memory: Memory) {
        viewModelScope.launch {
            val backend = resolveTargetBackend(target)
            if (target.scope == MemoryScope.PROJECT && backend == null) {
                _state.update {
                    it.copy(errorRes = R.string.memory_mgmt_error_backend_unavailable)
                }
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                memoryRepository.deleteMemory(
                    name = memory.name,
                    scope = target.scope,
                    projectRoot = target.projectRoot,
                    backend = backend,
                    expectedRevision = memory.revision.takeIf { it.isNotEmpty() }
                )
            }
            if (result.isSuccess) {
                clearDraft(target, memory.name)
                reloadMemories(_state.value.sessions)
            } else {
                if (result.hasChanged) reloadMemories(_state.value.sessions)
                _state.update { it.copy(errorRes = errorResFor(result, save = false)) }
            }
        }
    }

    /** 只清理同名重复文件，保留当前展示的首选文件。 */
    fun deleteDuplicates(target: MemoryTarget, memory: Memory) {
        viewModelScope.launch {
            val backend = resolveTargetBackend(target)
            if (target.scope == MemoryScope.PROJECT && backend == null) {
                _state.update {
                    it.copy(errorRes = R.string.memory_mgmt_error_backend_unavailable)
                }
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                memoryRepository.deleteDuplicates(
                    name = memory.name,
                    scope = target.scope,
                    projectRoot = target.projectRoot,
                    backend = backend,
                    expectedRevision = memory.revision.takeIf { it.isNotEmpty() }
                )
            }
            if (result.hasChanged) reloadMemories(_state.value.sessions)
            if (!result.isSuccess) {
                _state.update { it.copy(errorRes = errorResFor(result, save = false)) }
            }
        }
    }

    fun deleteOrphanStore(store: OrphanMemoryStore) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                memoryRepository.deleteOrphanStore(store.dirName)
            }
            if (result.hasChanged) reloadMemories(_state.value.sessions)
            if (!result.isSuccess) {
                _state.update { it.copy(errorRes = errorResFor(result, save = false)) }
            }
        }
    }

    @StringRes
    private fun errorResFor(result: MemoryWriteResult, save: Boolean): Int =
        when ((result as? MemoryWriteResult.Error)?.code) {
            "CONFLICT" -> R.string.memory_mgmt_error_conflict
            "DUPLICATE_NAME", "DUPLICATE_BLOCKED" -> R.string.memory_mgmt_error_duplicate
            "STORE_SYMLINK", "MEMORY_SYMLINK" -> R.string.memory_mgmt_error_symlink
            "STORE_BASE_MISSING" -> R.string.memory_mgmt_error_workspace_gone
            "MEMORY_OVERSIZED", "CONTENT_TOO_LARGE" -> R.string.memory_mgmt_error_too_large
            else -> if (save) {
                R.string.memory_mgmt_error_save_failed
            } else {
                R.string.memory_mgmt_error_delete_failed
            }
        }

    /**
     * 会话绑定的后端实例：有 WorkspaceRef 必须精确匹配 instanceId，
     * 找不到即不可用（不回退当前后端）；legacy 会话无绑定，与运行期一致
     * 归当前后端。
     */
    private fun backendFor(session: ChatSession): ExecutionBackend? {
        val ref = session.workspaceRef ?: return backendRegistry.currentBackend()
        return backendRegistry.backends.value.firstOrNull {
            it.instanceId == ref.backendInstanceId
        } ?: backendRegistry.currentBackend()
            .takeIf { it.instanceId == ref.backendInstanceId }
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
        val infoBySession = LinkedHashMap<String, SessionMemoryInfo>()
        val backendByStore = LinkedHashMap<MemoryStoreKey, ExecutionBackend>()
        val currentBackend = backendRegistry.currentBackend()
        sessions.forEach { session ->
            if (session.workspacePath.isBlank()) return@forEach
            val backend = backendFor(session) ?: return@forEach
            val ref = session.workspaceRef
            val workspacePath: String = if (ref == null) {
                // legacy：与运行期一致，路径必须能在当前后端确认为已知工作区
                // 且无归属冲突，否则不可用；repoPath 一律忽略。
                val resolved = workspaceRepository
                    .resolveLegacyRunWorkspace(session.workspacePath)
                    ?: return@forEach
                if (!resolved.available || resolved.instanceId != backend.instanceId) {
                    return@forEach
                }
                resolved.path
            } else {
                val resolved = workspaceRepository.resolveWorkspace(ref)
                when {
                    resolved != null -> {
                        if (!resolved.available) return@forEach
                        resolved.path
                    }
                    backend.instanceId == currentBackend.instanceId -> {
                        // 当前后端下解析不到 = 工作区已删/不可用：显示不可用，
                        // 绝不按会话旧路径读/写，更不 mkdirs 复活已删目录。
                        return@forEach
                    }
                    backend.capabilities.projectConfigLocation !=
                        ProjectConfigLocation.APP_PRIVATE_DIR -> {
                        // 非当前后端且记忆不在私有目录：本地路径无法核实归属，不串读。
                        return@forEach
                    }
                    else -> {
                        // 非当前后端的私有库：按会话保存路径 + 绑定后端实例定位，
                        // 与该后端成为当前后端后运行期的库一致。
                        session.workspacePath
                    }
                }
            }
            val key = MemoryManagementLogic.storeKey(
                session, backend.instanceId, workspacePath
            ) { repo ->
                // 与 RunContextResolver.isUsableSessionRepo 同口径：
                // 远程路径只查归属，本地（含私有配置的本地插件后端）查目录存在。
                backend.capabilities.isRemoteEnvironment || File(repo).isDirectory
            } ?: return@forEach
            storeBySession[session.id] = key
            infoBySession[session.id] = SessionMemoryInfo(
                backendName = backend.displayName,
                workspacePath = workspacePath.trimEnd('/'),
                effectiveRoot = key.projectRoot,
                isWorktree = key.projectRoot != workspacePath.trimEnd('/')
            )
            backendByStore[key] = backend
        }
        data class Loaded(
            val global: List<Memory>,
            val globalIssue: MemoryStoreIssue?,
            val byStore: Map<MemoryStoreKey, List<Memory>>,
            val issueByStore: Map<MemoryStoreKey, MemoryStoreIssue?>,
            val orphans: List<OrphanMemoryStore>
        )
        val loaded = withContext(Dispatchers.IO) {
            val byStore = backendByStore.mapValues { (key, backend) ->
                memoryRepository.listProjectMemories(key.projectRoot, backend)
            }
            val issueByStore = backendByStore.mapValues { (key, backend) ->
                memoryRepository.projectStoreIssue(key.projectRoot, backend)
            }
            val knownDirNames = backendByStore.entries.flatMap { (key, backend) ->
                memoryRepository.privateDirNames(key.projectRoot, backend)
            }.toSet()
            Loaded(
                global = memoryRepository.listGlobalMemories(),
                globalIssue = memoryRepository.globalStoreIssue(),
                byStore = byStore,
                issueByStore = issueByStore,
                orphans = memoryRepository.listOrphanStores(knownDirNames)
            )
        }
        if (generation != reloadGeneration.get()) return
        val infos = infoBySession.mapValues { (sessionId, info) ->
            val key = storeBySession[sessionId]
            info.copy(storeIssue = key?.let { loaded.issueByStore[it] })
        }
        _state.update {
            it.copy(
                loading = false,
                globalMemories = loaded.global,
                globalStoreIssue = loaded.globalIssue,
                projectMemoriesByStore = loaded.byStore,
                storeKeyBySessionId = storeBySession,
                infoBySessionId = infos,
                orphanStores = loaded.orphans
            )
        }
    }
}
