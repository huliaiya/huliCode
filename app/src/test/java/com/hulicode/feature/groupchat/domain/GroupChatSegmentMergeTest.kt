package com.hulicode.feature.groupchat.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class GroupChatSegmentMergeTest {

    @Test
    fun `多段正文拼接不覆盖前段`() {
        assertEquals("第一段\n\n第二段", mergeGroupSegment("第一段", "第二段"))
    }

    @Test
    fun `延续与重复段不重复拼接`() {
        assertEquals("第一段续", mergeGroupSegment("第一段", "第一段续"))
        assertEquals("第一段", mergeGroupSegment("第一段", "一段"))
        assertEquals("第一段", mergeGroupSegment("第一段", ""))
        assertEquals("第二段", mergeGroupSegment("", "第二段"))
    }
}
