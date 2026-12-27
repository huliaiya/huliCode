package com.hulicode.feature.agent.presentation.memorymgmt

import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.feature.agent.domain.memory.MemoryParser
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.OrphanMemoryStore
import java.io.File
import com.hulicode.feature.agent.domain.model.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryManagementLogicTest {

    private fun memory(name: String, description: String, content: String) =
        Memory(name = name, description = description, scope = MemoryScope.GLOBAL, content = content)

    private fun session(
        id: String,
        title: String = id,
        workspacePath: String = "/ws/$id",
        updatedAt: Long = 0,
        isPinned: Boolean = false,
        parentId: String? = null
    ) = ChatSession(
        id = id,
        title = title,
        createdAt = 0,
        updatedAt = updatedAt,
        workspacePath = workspacePath,
        isPinned = isPinned,
        parentId = parentId
    )

    @Test
    fun filter_matchesNameDescriptionAndContent_caseInsensitive() {
        val memories = listOf(
            memory("conventions", "代码规范", "使用四空格缩进"),
            memory("preference", "User prefers Dark Mode", "theme"),
            memory("deploy", "发布流程", "先跑 smoke test")
        )
        assertEquals(listOf("conventions"), MemoryManagementLogic.filter(memories, "规范").map { it.name })
        assertEquals(listOf("preference"), MemoryManagementLogic.filter(memories, "dark").map { it.name })
        assertEquals(listOf("deploy"), MemoryManagementLogic.filter(memories, "SMOKE").map { it.name })
        assertEquals(memories, MemoryManagementLogic.filter(memories, "  "))
        assertTrue(MemoryManagementLogic.filter(memories, "不存在").isEmpty())
    }

    @Test
    fun sessionMatches_titleOrWorkspacePath() {
        val s = session("1", title = "修构建", workspacePath = "/home/user/huliCode")
        assertTrue(MemoryManagementLogic.sessionMatches(s, "构建"))
        assertTrue(MemoryManagementLogic.sessionMatches(s, "hulicode"))
        assertTrue(MemoryManagementLogic.sessionMatches(s, ""))
        assertFalse(MemoryManagementLogic.sessionMatches(s, "其他"))
    }

    @Test
    fun rootSessions_excludesSubagents_pinnedAndRecentFirst() {
        val sessions = listOf(
            session("old", updatedAt = 1),
            session("child", updatedAt = 99, parentId = "old"),
            session("pinned", updatedAt = 2, isPinned = true),
            session("recent", updatedAt = 50)
        )
        assertEquals(
            listOf("pinned", "recent", "old"),
            MemoryManagementLogic.rootSessions(sessions).map { it.id }
        )
    }

    @Test
    fun storeKey_separatesBackendsAndWorktrees() {
        val base = session("1", workspacePath = "/home/u/ws")
        // legacy 会话（无 WorkspaceRef）运行时忽略 repoPath，管理页同口径，
        // 否则与 AI 实际记忆库串店、改了不生效。
        val legacyWorktree = base.copy(repoPath = "/home/u/ws/.hulicode/repos/1")
        assertEquals(
            "/home/u/ws",
            MemoryManagementLogic.effectiveProjectRoot(legacyWorktree) { true }
        )
        val worktree = base.copy(
            workspaceRef = WorkspaceRef("ssh:a", "ws-1"),
            repoPath = "/home/u/ws/.hulicode/repos/1"
        )
        // 同路径不同后端实例是两个记忆库，不得串店。
        assertEquals(
            MemoryStoreKey("ssh:a", "/home/u/ws"),
            MemoryManagementLogic.storeKey(base, "ssh:a") { true }
        )
        assertEquals(
            MemoryStoreKey("ssh:b", "/home/u/ws"),
            MemoryManagementLogic.storeKey(base, "ssh:b") { true }
        )
        // 专属工作树可用时用工作树，与运行时 projectRoot 同口径。
        assertEquals(
            "/home/u/ws/.hulicode/repos/1",
            MemoryManagementLogic.effectiveProjectRoot(worktree) { true }
        )
        // 工作树已删（本地不可用）回退工作区根；工作树越出工作区同样回退。
        assertEquals("/home/u/ws", MemoryManagementLogic.effectiveProjectRoot(worktree) { false })
        assertEquals(
            "/home/u/ws",
            MemoryManagementLogic.effectiveProjectRoot(
                worktree.copy(repoPath = "/etc/x")
            ) { true }
        )
        // 后端解析不到 / 无工作区：无库身份，界面显示不可用而非串读。
        assertNull(MemoryManagementLogic.storeKey(base, null) { true })
        assertNull(MemoryManagementLogic.storeKey(session("2", workspacePath = ""), "ssh:a") { true })
    }

    @Test
    fun validate_requiresAllFields() {
        assertEquals(
            MemoryDraftError.NAME_REQUIRED,
            MemoryManagementLogic.validate(MemoryDraft(null, " ", "d", "c"), emptyList())
        )
        assertEquals(
            MemoryDraftError.DESCRIPTION_REQUIRED,
            MemoryManagementLogic.validate(MemoryDraft(null, "n", "", "c"), emptyList())
        )
        assertEquals(
            MemoryDraftError.CONTENT_REQUIRED,
            MemoryManagementLogic.validate(MemoryDraft(null, "n", "d", " "), emptyList())
        )
        assertNull(MemoryManagementLogic.validate(MemoryDraft(null, "n", "d", "c"), emptyList()))
    }

    @Test
    fun validate_duplicateUsesSanitizedName_butAllowsKeepingOwnName() {
        // 「a b」落盘为 a-b.md，与已有 a-b 同文件，必须判重。
        assertEquals(
            MemoryDraftError.DUPLICATE_NAME,
            MemoryManagementLogic.validate(MemoryDraft(null, "a b", "d", "c"), listOf("a-b"))
        )
        assertEquals(
            MemoryDraftError.DUPLICATE_NAME,
            MemoryManagementLogic.validate(MemoryDraft("old", "OTHER", "d", "c"), listOf("old", "other"))
        )
        // 编辑时保留原名（大小写不同也算同一文件）不判重。
        assertNull(
            MemoryManagementLogic.validate(MemoryDraft("conventions", "Conventions", "d", "c"), listOf("conventions"))
        )
    }

    @Test
    fun filter_multiTokenAnd_scopeAndFileName() {
        val memories = listOf(
            memory("conventions", "代码规范", "使用四空格缩进")
                .copy(file = File("/x/conventions.md")),
            memory("deploy", "发布流程", "先跑 smoke test")
                .copy(scope = MemoryScope.PROJECT, duplicateFileNames = listOf("deploy-copy.md"))
        )
        // 多词 AND：两词分别命中不同字段才算命中。
        assertEquals(
            listOf("conventions"),
            MemoryManagementLogic.filter(memories, "规范 缩进").map { it.name }
        )
        assertTrue(MemoryManagementLogic.filter(memories, "规范 smoke").isEmpty())
        // 作用域与文件名/重复文件名可搜。
        assertEquals(
            listOf("conventions"),
            MemoryManagementLogic.filter(memories, "全局").map { it.name }
        )
        assertEquals(
            listOf("deploy"),
            MemoryManagementLogic.filter(memories, "deploy-copy").map { it.name }
        )
    }

    @Test
    fun sessionMatches_backendNameAndEffectiveRoot() {
        val s = session("1", title = "修构建", workspacePath = "/home/user/huliCode")
        assertTrue(
            MemoryManagementLogic.sessionMatches(
                s, "构建 服务器A", backendName = "服务器A",
                effectiveRoot = "/home/user/huliCode/.hulicode/repos/1"
            )
        )
        assertTrue(
            MemoryManagementLogic.sessionMatches(
                s, "repos/1", backendName = "服务器A",
                effectiveRoot = "/home/user/huliCode/.hulicode/repos/1"
            )
        )
        assertFalse(
            MemoryManagementLogic.sessionMatches(
                s, "服务器B", backendName = "服务器A", effectiveRoot = "/x"
            )
        )
    }

    @Test
    fun orphanMatches_dirNameOrInnerMemory() {
        val store = OrphanMemoryStore(
            dirName = "oldproj-abc123",
            memories = listOf(memory("deploy", "发布流程", "")),
            totalBytes = 10, lastModified = 0, isSymlink = false
        )
        assertTrue(MemoryManagementLogic.orphanMatches(store, "oldproj"))
        assertTrue(MemoryManagementLogic.orphanMatches(store, "发布"))
        assertTrue(MemoryManagementLogic.orphanMatches(store, ""))
        assertFalse(MemoryManagementLogic.orphanMatches(store, "不存在"))
    }

    @Test
    fun validate_newErrors() {
        assertEquals(
            MemoryDraftError.NAME_INVALID,
            MemoryManagementLogic.validate(MemoryDraft(null, "!!!", "d", "c"), emptyList())
        )
        assertEquals(
            MemoryDraftError.DESCRIPTION_TOO_LONG,
            MemoryManagementLogic.validate(
                MemoryDraft(
                    null, "n",
                    "x".repeat(MemoryParser.MAX_DESCRIPTION_CHARS + 1), "c"
                ),
                emptyList()
            )
        )
        assertEquals(
            MemoryDraftError.CONTENT_TOO_LARGE,
            MemoryManagementLogic.validate(
                MemoryDraft(
                    null, "n", "d",
                    "x".repeat(MemoryParser.MAX_CONTENT_CHARS + 1)
                ),
                emptyList()
            )
        )
    }
}
