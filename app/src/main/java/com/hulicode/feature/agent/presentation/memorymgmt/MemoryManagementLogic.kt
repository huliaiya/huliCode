package com.hulicode.feature.agent.presentation.memorymgmt

import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.model.ChatSession

/**
 * 一个项目级记忆库的身份：后端实例 + 有效 projectRoot。
 * 同一路径在不同后端（两台 SSH 服务器）是两个库；同一工作区的不同
 * 会话工作树（repoPath）也是两个库，只按 workspacePath 分组会串店。
 */
data class MemoryStoreKey(
    /** 会话绑定的后端实例 ID；legacy 会话为当前后端实例。 */
    val backendInstanceId: String,
    /** 有效 projectRoot：可用工作树优先，否则工作区根。 */
    val projectRoot: String
)

/** 一条记忆的归属：全局，或某个会话所在工作区的项目级记忆。 */
data class MemoryTarget(
    val scope: MemoryScope,
    /** 项目级记忆的有效 projectRoot（含工作树）；全局为 null。 */
    val projectRoot: String? = null,
    /** 项目级记忆对应的会话标题，仅用于界面标注。 */
    val sessionTitle: String? = null,
    /** 项目级记忆所属后端实例；全局为 null。写入时按它解析后端，不跟随前台。 */
    val backendInstanceId: String? = null
) {
    val storeKey: MemoryStoreKey?
        get() = if (scope == MemoryScope.PROJECT && !projectRoot.isNullOrBlank() &&
            !backendInstanceId.isNullOrBlank()
        ) {
            MemoryStoreKey(backendInstanceId, projectRoot)
        } else {
            null
        }
}

/** 编辑器草稿；[originalName] 为 null 表示新增。 */
data class MemoryDraft(
    val originalName: String?,
    val name: String,
    val description: String,
    val content: String
)

enum class MemoryDraftError {
    NAME_REQUIRED,
    DESCRIPTION_REQUIRED,
    CONTENT_REQUIRED,
    DUPLICATE_NAME
}

/** 记忆管理页的纯逻辑：搜索过滤、草稿校验、会话挑选，便于单测。 */
object MemoryManagementLogic {

    /** 按名称 / 描述 / 正文过滤；空查询返回全部。 */
    fun filter(memories: List<Memory>, query: String): List<Memory> {
        val q = query.trim()
        if (q.isEmpty()) return memories
        return memories.filter {
            it.name.contains(q, ignoreCase = true) ||
                it.description.contains(q, ignoreCase = true) ||
                it.content.contains(q, ignoreCase = true)
        }
    }

    /** 会话标题 / 工作区路径是否命中搜索（命中时该会话整组展示）。 */
    fun sessionMatches(session: ChatSession, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return session.title.contains(q, ignoreCase = true) ||
            session.workspacePath.contains(q, ignoreCase = true)
    }

    /**
     * 会话运行时实际用的 projectRoot，与 RunContextResolver 同口径：
     * 会话专属工作树（repoPath）在工作区内且可用时用工作树，否则用工作区根。
     * [repoUsable] 由调用方按后端判定（本地查目录存在，远程只查路径归属）。
     * 工作区为空返回 null（无项目级记忆）。
     */
    fun effectiveProjectRoot(session: ChatSession, repoUsable: (String) -> Boolean): String? {
        val workspace = session.workspacePath.trim().trimEnd('/')
        if (workspace.isBlank()) return null
        val repo = session.repoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: return workspace
        if (repo != workspace && !repo.startsWith("$workspace/")) return workspace
        return if (repoUsable(repo)) repo else workspace
    }

    /** 会话的记忆库身份；后端解析不到或无工作区时返回 null（界面显示不可用，不串读）。 */
    fun storeKey(
        session: ChatSession,
        backendInstanceId: String?,
        repoUsable: (String) -> Boolean
    ): MemoryStoreKey? {
        if (backendInstanceId.isNullOrBlank()) return null
        val root = effectiveProjectRoot(session, repoUsable) ?: return null
        return MemoryStoreKey(backendInstanceId, root)
    }

    /** 只展示根会话（子代理会话与父会话同工作区，记忆相同），置顶与最近更新优先。 */
    fun rootSessions(sessions: List<ChatSession>): List<ChatSession> =
        sessions.filter { it.parentId == null }
            .sortedWith(compareByDescending<ChatSession> { it.isPinned }.thenByDescending { it.updatedAt })

    /**
     * 校验草稿。[existingNames] 为同一作用域现有记忆名；改名时与自身原名相同不算重复。
     * 名称按落盘文件名归一化后比较，避免「a b」与「a-b」写到同一文件互相覆盖。
     */
    fun validate(draft: MemoryDraft, existingNames: Collection<String>): MemoryDraftError? {
        if (draft.name.isBlank()) return MemoryDraftError.NAME_REQUIRED
        if (draft.description.isBlank()) return MemoryDraftError.DESCRIPTION_REQUIRED
        if (draft.content.isBlank()) return MemoryDraftError.CONTENT_REQUIRED
        val newKey = MemorySource.sanitizeName(draft.name.trim()).lowercase()
        val originalKey = draft.originalName?.let { MemorySource.sanitizeName(it).lowercase() }
        val duplicate = existingNames.any {
            val key = MemorySource.sanitizeName(it).lowercase()
            key == newKey && key != originalKey
        }
        return if (duplicate) MemoryDraftError.DUPLICATE_NAME else null
    }
}
