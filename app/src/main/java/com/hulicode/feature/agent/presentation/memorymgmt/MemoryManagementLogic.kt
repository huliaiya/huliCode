package com.hulicode.feature.agent.presentation.memorymgmt

import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryParser
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.memory.OrphanMemoryStore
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
    val backendInstanceId: String? = null,
    /** 后端展示名，仅用于界面标注，避免用户分不清记忆写到了哪台服务器。 */
    val backendName: String? = null,
    /** 会话工作区根路径，仅用于界面标注（与工作树 projectRoot 区分）。 */
    val workspacePath: String? = null,
    /** 有效 projectRoot 是否为会话专属工作树。 */
    val isWorktree: Boolean = false
) {
    val storeKey: MemoryStoreKey?
        get() = if (scope == MemoryScope.PROJECT && !projectRoot.isNullOrBlank() &&
            !backendInstanceId.isNullOrBlank()
        ) {
            MemoryStoreKey(backendInstanceId, projectRoot)
        } else {
            null
        }

    /** 草稿缓存键：同一库同一条记忆的未保存草稿跨开关编辑器保留。 */
    fun draftKey(originalName: String?): String =
        listOf(
            scope.name,
            backendInstanceId.orEmpty(),
            projectRoot.orEmpty(),
            originalName?.let { MemorySource.sanitizeName(it).lowercase() } ?: "<new>"
        ).joinToString("\u0000")
}

/**
 * 编辑器草稿；[originalName] 为 null 表示新增。
 * [expectedRevision]/[extraFrontmatter] 来自打开编辑器时的文件快照，
 * 保存时做冲突检测与保留字段回写；草稿本身可被缓存，恢复后仍带原快照。
 */
data class MemoryDraft(
    val originalName: String?,
    val name: String,
    val description: String,
    val content: String,
    val expectedRevision: String? = null,
    val extraFrontmatter: String = "",
    /** 打开时文件 frontmatter 已损坏：保存即用户显式修复重写。 */
    val repairFrontmatter: Boolean = false
)

enum class MemoryDraftError {
    NAME_REQUIRED,
    NAME_INVALID,
    DESCRIPTION_REQUIRED,
    DESCRIPTION_TOO_LONG,
    CONTENT_REQUIRED,
    CONTENT_TOO_LARGE,
    DUPLICATE_NAME
}

/** 记忆管理页的纯逻辑：搜索过滤、草稿校验、会话挑选，便于单测。 */
object MemoryManagementLogic {

    /** 查询分词：空白分隔的多词需全部命中（AND），空查询返回空表。 */
    private fun tokens(query: String): List<String> =
        query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun matchesAll(haystacks: List<String>, query: String): Boolean {
        val parts = tokens(query)
        if (parts.isEmpty()) return true
        return parts.all { token ->
            haystacks.any { it.contains(token, ignoreCase = true) }
        }
    }

    /**
     * 按名称 / 描述 / 正文 / 文件名 / 重复文件名 / 作用域过滤；
     * 多词查询需全部命中，空查询返回全部。
     */
    fun filter(memories: List<Memory>, query: String): List<Memory> {
        if (query.isBlank()) return memories
        return memories.filter { memory ->
            matchesAll(
                listOf(
                    memory.name,
                    memory.description,
                    memory.content,
                    memory.file?.name.orEmpty(),
                    memory.duplicateFileNames.joinToString(" "),
                    memory.scope.name,
                    if (memory.scope == MemoryScope.GLOBAL) "全局" else "项目 会话"
                ),
                query
            )
        }
    }

    /**
     * 会话是否命中搜索（命中时该会话整组展示）：标题 / 工作区路径 /
     * 工作树路径 / 有效记忆库路径 / 后端名任一字段组合命中全部查询词。
     */
    fun sessionMatches(
        session: ChatSession,
        query: String,
        backendName: String = "",
        effectiveRoot: String = ""
    ): Boolean = matchesAll(
        listOf(
            session.title,
            session.workspacePath,
            session.repoPath.orEmpty(),
            backendName,
            effectiveRoot
        ),
        query
    )

    /** 孤儿库是否命中搜索：目录名或其内记忆字段命中。 */
    fun orphanMatches(store: OrphanMemoryStore, query: String): Boolean {
        if (query.isBlank()) return true
        if (matchesAll(listOf(store.dirName), query)) return true
        return filter(store.memories, query).isNotEmpty()
    }

    /**
     * 会话运行时实际用的 projectRoot，与 RunContextResolver 同口径：
     * - 只有带 WorkspaceRef 的会话才用专属工作树（repoPath 在工作区内且可用时）；
     * - legacy 会话（无 WorkspaceRef）运行时忽略 repoPath，只用工作区根，
     *   管理页若按工作树分组就会与 AI 实际记忆库串店、改了不生效。
     * [workspacePath] 为解析后的真实工作区路径（注册表为准），
     * [repoUsable] 由调用方按后端判定（远程只查路径归属，本地查目录存在）。
     */
    fun effectiveProjectRoot(
        session: ChatSession,
        workspacePath: String,
        repoUsable: (String) -> Boolean
    ): String? {
        val workspace = workspacePath.trim().trimEnd('/')
        if (workspace.isBlank()) return null
        if (session.workspaceRef == null) return workspace
        val repo = session.repoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: return workspace
        if (repo != workspace && !repo.startsWith("$workspace/")) return workspace
        return if (repoUsable(repo)) repo else workspace
    }

    /** 以会话保存的 workspacePath 为准的便捷重载（单测/无注册表解析时用）。 */
    fun effectiveProjectRoot(
        session: ChatSession,
        repoUsable: (String) -> Boolean
    ): String? = effectiveProjectRoot(session, session.workspacePath, repoUsable)

    /** 会话的记忆库身份；后端解析不到或无工作区时返回 null（界面显示不可用，不串读）。 */
    fun storeKey(
        session: ChatSession,
        backendInstanceId: String?,
        workspacePath: String,
        repoUsable: (String) -> Boolean
    ): MemoryStoreKey? {
        if (backendInstanceId.isNullOrBlank()) return null
        val root = effectiveProjectRoot(session, workspacePath, repoUsable) ?: return null
        return MemoryStoreKey(backendInstanceId, root)
    }

    fun storeKey(
        session: ChatSession,
        backendInstanceId: String?,
        repoUsable: (String) -> Boolean
    ): MemoryStoreKey? = storeKey(session, backendInstanceId, session.workspacePath, repoUsable)

    /** 只展示根会话（子代理会话与父会话同工作区，记忆相同），置顶与最近更新优先。 */
    fun rootSessions(sessions: List<ChatSession>): List<ChatSession> =
        sessions.filter { it.parentId == null }
            .sortedWith(
                compareByDescending<ChatSession> { it.isPinned }
                    .thenByDescending { it.updatedAt }
            )

    /**
     * 校验草稿。[existingNames] 为同一作用域现有记忆名（界面快照，仅作即时提示；
     * 落盘时存储层会在写入瞬间复核重名/冲突，快照过期不会静默覆盖）。
     * 改名时与自身原名相同不算重复；名称按落盘文件名归一化后比较。
     */
    fun validate(draft: MemoryDraft, existingNames: Collection<String>): MemoryDraftError? {
        if (draft.name.isBlank()) return MemoryDraftError.NAME_REQUIRED
        val isRenameOrNew = draft.originalName == null ||
            !MemorySource.matchesName(draft.originalName, draft.name.trim())
        if (isRenameOrNew && !MemorySource.isUsableNewName(draft.name.trim())) {
            return MemoryDraftError.NAME_INVALID
        }
        if (draft.description.isBlank()) return MemoryDraftError.DESCRIPTION_REQUIRED
        if (draft.description.length > MemoryParser.MAX_DESCRIPTION_CHARS) {
            return MemoryDraftError.DESCRIPTION_TOO_LONG
        }
        if (draft.content.isBlank()) return MemoryDraftError.CONTENT_REQUIRED
        if (draft.content.length > MemoryParser.MAX_CONTENT_CHARS) {
            return MemoryDraftError.CONTENT_TOO_LARGE
        }
        val newKey = MemorySource.sanitizeName(draft.name.trim()).lowercase()
        val originalKey = draft.originalName?.let {
            MemorySource.sanitizeName(it).lowercase()
        }
        val duplicate = existingNames.any {
            val key = MemorySource.sanitizeName(it).lowercase()
            key == newKey && key != originalKey
        }
        return if (duplicate) MemoryDraftError.DUPLICATE_NAME else null
    }
}
