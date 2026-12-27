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
import dagger.hilt.android.lifecycle.HiltViewModel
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
    /** 工作区路径 → 该工作区的项目级记忆（同工作区的会话共享同一份）。 */
    val projectMemoriesByWorkspace: Map<String, List<Memory>> = emptyMap(),
    @param:StringRes val errorRes: Int? = null
) {
    fun memoriesFor(target: MemoryTarget): List<Memory> = when (target.scope) {
        MemoryScope.GLOBAL -> globalMemories
        MemoryScope.PROJECT -> projectMemoriesByWorkspace[target.projectRoot].orEmpty()
    }
}

/**
 * 设置页「记忆管理」状态：复用 AI 的 memory 工具同一套存储（[MemoryRepository]），
 * 全局记忆一份，会话记忆即各会话工作区的项目级记忆。文件读写都在 IO 线程。
 */
@HiltViewModel
class MemoryManagementViewModel @Inject constructor(
    private val memoryRepository: MemoryRepository,
    chatSessionRepository: ChatSessionRepository
) : ViewModel() {

    private val _state = MutableStateFlow(MemoryManagementUiState())
    val state: StateFlow<MemoryManagementUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            chatSessionRepository.getAllStandardSessionsFlow().collect { sessions ->
                _state.update { it.copy(sessions = MemoryManagementLogic.rootSessions(sessions)) }
                reloadMemories()
            }
        }
    }

    /** 进入页面时刷新：AI 可能刚通过 memory 工具增删改过文件。 */
    fun refresh() {
        viewModelScope.launch { reloadMemories() }
    }

    fun clearError() = _state.update { it.copy(errorRes = null) }

    /** 保存草稿（新增 / 编辑 / 改名）；成功回调 true，失败把错误文案放进状态。 */
    fun save(target: MemoryTarget, draft: MemoryDraft, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val saved = memoryRepository.saveMemory(
                    name = draft.name.trim(),
                    description = draft.description.trim(),
                    content = draft.content.trim(),
                    scope = target.scope,
                    projectRoot = target.projectRoot
                )
                if (!saved) return@withContext false
                // 改名：新文件已写好，再删旧文件（归一化后同名则无需删）。
                val original = draft.originalName
                if (original != null &&
                    !MemorySource.sanitizeName(original)
                        .equals(MemorySource.sanitizeName(draft.name.trim()), ignoreCase = true)
                ) {
                    memoryRepository.deleteMemory(original, target.scope, target.projectRoot)
                }
                true
            }
            if (ok) reloadMemories()
            else _state.update { it.copy(errorRes = R.string.memory_mgmt_error_save_failed) }
            onResult(ok)
        }
    }

    fun delete(target: MemoryTarget, memory: Memory) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                memoryRepository.deleteMemory(memory.name, target.scope, target.projectRoot)
            }
            if (ok) reloadMemories()
            else _state.update { it.copy(errorRes = R.string.memory_mgmt_error_delete_failed) }
        }
    }

    private suspend fun reloadMemories() {
        val workspaces = _state.value.sessions.map { it.workspacePath }
            .filter { it.isNotBlank() }.distinct()
        val (global, byWorkspace) = withContext(Dispatchers.IO) {
            memoryRepository.listGlobalMemories() to
                workspaces.associateWith { memoryRepository.listProjectMemories(it) }
        }
        _state.update {
            it.copy(loading = false, globalMemories = global, projectMemoriesByWorkspace = byWorkspace)
        }
    }
}
