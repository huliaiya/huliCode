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
        assertEquals(listOf("b", "a"), result.memberIds)
    }

    @Test
    fun parse_longerNameDoesNotMatchShorterPrefix() {
        val members = listOf(agent("short", "Ann"), agent("long", "Anna"))
        val result = GroupChatMentions.parse("@Anna 你来回答", members)
        assertEquals(listOf("long"), result.memberIds)
    }

    @Test
    fun parse_noBoundary_doesNotMatch() {
        val members = listOf(agent("a", "Alice"), agent("b", "工程师"))
        assertFalse(GroupChatMentions.parse("mail a@Alice.com", members).memberIds.contains("a"))
        assertFalse(GroupChatMentions.parse("@alloy 看一下", members).all)
        assertEquals(emptyList<String>(), GroupChatMentions.parse("@工程师傅 来", members).memberIds)
    }

    @Test
    fun parseDispatch_onlyStructuredLines() {
        val members = listOf(agent("a", "架构师"), agent("b", "工程师"))
        assertEquals(emptyList<String>(), GroupChatMentions.parseDispatch("@工程师 已完成", members).memberIds)
        assertEquals(listOf("b"), GroupChatMentions.parseDispatch("结论如下\n派发 @工程师：继续修复", members).memberIds)
    }

    @Test
    fun parse_sameNameMembers_allHit() {
        val members = listOf(agent("a", "工程师"), agent("b", "工程师"), agent("c", "架构师"))
        assertEquals(
            listOf("a", "b"),
            GroupChatMentions.parse("@工程师 来处理", members).memberIds
        )
    }

    @Test
    fun parseDispatch_toleratesMarkdownDecorations() {
        val members = listOf(agent("a", "架构师"), agent("b", "工程师"))
        listOf(
            "- 派发 @工程师：修复",
            "1. 派发 @工程师：修复",
            "> **派发** @工程师：修复",
            "派发：@工程师 修复",
            "请派发任务 @工程师：修复",
            "- **DISPATCH** @工程师: fix"
        ).forEach { text ->
            assertEquals(text, listOf("b"), GroupChatMentions.parseDispatch(text, members).memberIds)
        }
        // 正文中间提到派发不触发，避免自循环。
        assertEquals(
            emptyList<String>(),
            GroupChatMentions.parseDispatch("已派发 @工程师 处理", members).memberIds
        )
        assertEquals(
            emptyList<String>(),
            GroupChatMentions.parseDispatch("不要派发 @工程师", members).memberIds
        )
    }

    @Test
    fun parse_noMention_returnsEmpty() {
        val members = listOf(agent("a", "架构师"))
        val result = GroupChatMentions.parse("帮我看一下这个需求", members)
        assertFalse(result.all)
        assertEquals(emptyList<String>(), result.memberIds)
    }
}
