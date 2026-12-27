package com.hulicode.feature.groupchat.data

import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import org.junit.Assert.assertEquals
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
}
