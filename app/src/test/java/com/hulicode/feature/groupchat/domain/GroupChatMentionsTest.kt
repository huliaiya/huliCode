package com.hulicode.feature.groupchat.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupChatMentionsTest {

    private fun agent(id: String, name: String) = GroupAgentProfile(id = id, name = name)

    @Test
    fun parse_allKeywords_marksAll() {
        val members = listOf(agent("a", "代码审查员"), agent("b", "工程师"))
        listOf("@all 看一下", "@全体 看一下", "@所有人 看一下", "@everyone check").forEach { text ->
            val result = GroupChatMentions.parse(text, members)
            assertTrue(text, result.all)
        }
    }

    @Test
    fun parse_specificMember_matchesById() {
        val members = listOf(agent("a", "代码审查员"), agent("b", "工程师"))
        val result = GroupChatMentions.parse("@代码审查员 请审查这个改动", members)
        assertFalse(result.all)
        assertEquals(listOf("a"), result.memberIds)
    }

    @Test
    fun parse_multipleMembers_keepsOrderAndDeduplicates() {
        val members = listOf(agent("a", "架构师"), agent("b", "工程师"))
        val result = GroupChatMentions.parse("@工程师 @架构师 @工程师", members)
        assertEquals(listOf("a", "b"), result.memberIds)
    }

    @Test
    fun parse_longerNameDoesNotMatchShorterPrefix() {
        val members = listOf(agent("short", "Ann"), agent("long", "Anna"))
        val result = GroupChatMentions.parse("@Anna 你来回答", members)
        assertEquals(listOf("long"), result.memberIds)
    }

    @Test
    fun parse_noMention_returnsEmpty() {
        val members = listOf(agent("a", "架构师"))
        val result = GroupChatMentions.parse("帮我看一下这个需求", members)
        assertFalse(result.all)
        assertEquals(emptyList<String>(), result.memberIds)
    }
}
