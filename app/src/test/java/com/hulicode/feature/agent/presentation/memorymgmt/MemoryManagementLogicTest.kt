package com.hulicode.feature.agent.presentation.memorymgmt

import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryScope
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
}
