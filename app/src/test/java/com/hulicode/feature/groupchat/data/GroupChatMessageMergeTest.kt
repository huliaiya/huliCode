package com.hulicode.feature.groupchat.data

import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupChatMessageMergeTest {

    private fun msg(id: String, content: String, ts: Long) = GroupChatMessage(
        id = id, groupId = "g1", role = GroupMessageRole.USER,
        content = content, timestamp = ts
    )

    @Test
    fun merge_emptyJsonl_doesNotShadowEmbedded() {
        val embedded = listOf(msg("1", "a", 1), msg("2", "b", 2))
        assertEquals(embedded, mergeGroupMessages(embedded, emptyList()))
    }

    @Test
    fun merge_partialJsonl_unionsWithEmbedded_jsonlWinsSameId() {
        val embedded = listOf(msg("1", "a", 1), msg("2", "old", 2), msg("3", "c", 3))
        val fromFile = listOf(msg("2", "new", 2))
        val merged = mergeGroupMessages(embedded, fromFile)
        assertEquals(listOf("1", "2", "3"), merged.map { it.id })
        assertEquals("new", merged[1].content)
    }

    @Test
    fun dedupe_supersedingLine_lastWinsKeepsFirstPosition() {
        val lines = listOf(msg("1", "占位", 1), msg("2", "b", 2), msg("1", "正式", 1))
        val deduped = dedupeMessagesById(lines)
        assertEquals(listOf("1", "2"), deduped.map { it.id })
        assertEquals("正式", deduped[0].content)
    }

    @Test
    fun dirtyRetry_skipsGroupAbsentFromSnapshot_soDeleteRollbackKeepsHistory() {
        // 删群进行中快照已无该群：补写会把消息文件截断，落盘失败
        // 回滚后历史永久丢失，必须跳过（P1-11）。
        val retry = dirtyGroupsToRetry(
            dirty = setOf("deleted", "alive", "withMessages"),
            groupIds = setOf("alive"),
            messageGroupIds = setOf("withMessages")
        )
        assertEquals(setOf("alive", "withMessages"), retry.toSet())
    }

    @Test
    fun safeGroupDirName_noTraversalAndNoCollision() {
        val traversal = safeGroupDirName("../../etc/passwd")
        assertFalse(traversal.contains('/'))
        assertFalse(traversal.contains('\\'))
        assertFalse(traversal.startsWith("."))
        // 清洗后同名不同 id 靠摘要区分。
        assertNotEquals(safeGroupDirName("a/b"), safeGroupDirName("a_b"))
        assertNotEquals(safeGroupDirName(".."), safeGroupDirName("."))
        // 安全 id 保持原目录名（已存绝对路径不失效），危险 id 清洗。
        assertEquals("default", groupFilesDirName("default"))
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000",
            groupFilesDirName("550e8400-e29b-41d4-a716-446655440000")
        )
        assertFalse(groupFilesDirName("../../x").contains('/'))
        assertFalse(groupFilesDirName("a..b").contains(".."))
    }

    @Test
    fun isPathUnderRoot_rejectsTraversal() {
        val dir = Files.createTempDirectory("group-files").toFile()
        try {
            val root = File(dir, "root").apply { mkdirs() }
            assertTrue(isPathUnderRoot(File(root, "a.txt").path, root))
            assertFalse(isPathUnderRoot(File(dir, "outside.txt").path, root))
            assertFalse(isPathUnderRoot(File(root, "../outside.txt").path, root))
            assertFalse(isPathUnderRoot(root.path, root))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun salvage_keepsGoodEntriesDropsBadOnes() {
        val json = Json { ignoreUnknownKeys = true }
        val text = """
            {
              "agents": [
                {"id": "a1", "name": "甲"},
                {"id": 123, "name": "坏条目"},
                {"id": "a2", "name": "乙"}
              ],
              "groups": [
                {"id": "g1", "name": "原群", "memberIds": ["a1"]},
                "not-an-object"
              ],
              "messages": {
                "g1": [{"id": "m1", "groupId": "g1", "role": "USER", "content": "hi"}]
              }
            }
        """.trimIndent()
        val salvaged = salvageGroupChatSnapshot(json, text)
        assertEquals(listOf("a1", "a2"), salvaged?.agents?.map { it.id })
        assertEquals(listOf("g1"), salvaged?.groups?.map { it.id })
        assertEquals(1, salvaged?.messages?.get("g1")?.size)
        // 彻底救不回返回 null，调用方禁止用默认快照覆盖原文件。
        assertNull(salvageGroupChatSnapshot(json, "not json at all"))
        assertNull(salvageGroupChatSnapshot(json, """{"agents": [], "groups": []}"""))
    }

    @Test
    fun capMessageAndFiles_boundAllFields() {
        val capped = capGroupChatMessage(
            msg("1", "x".repeat(200_000), 1).copy(
                senderName = "n".repeat(500),
                reasoning = "r".repeat(200_000),
                mentions = (1..1_000).map { "a$it" }
            )
        )
        assertEquals(64 * 1024, capped.content.length)
        assertEquals(64 * 1024, capped.reasoning!!.length)
        assertEquals(80, capped.senderName.length)
        assertEquals(256, capped.mentions.size)
        val files = capGroupChatFiles(
            (1..1_000).map {
                GroupChatFile(id = "f$it", name = "n".repeat(500), path = "p".repeat(10_000))
            }
        )
        assertEquals(512, files.size)
        assertEquals(256, files.first().name.length)
        assertEquals(4_096, files.first().path.length)
    }
}
