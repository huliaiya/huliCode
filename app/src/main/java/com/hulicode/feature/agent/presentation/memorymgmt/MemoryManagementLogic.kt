package com.hulicode.feature.agent.presentation.memorymgmt

import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.model.ChatSession

/** 一条记忆的归属：全局，或某个会话所在工作区的项目级记忆。 */
data class MemoryTarget(
    val scope: MemoryScope,
    /** 项目级记忆的工作区路径（会话 projectRoot）；全局为 null。 */
    val projectRoot: String? = null,
    /** 项目级记忆对应的会话标题，仅用于界面标注。 */
    val sessionTitle: String? = null
)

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
