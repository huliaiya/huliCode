package com.hulicode.feature.agent.domain.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InterjectionQueueTest {

    @Test
    fun `多条插话按到达顺序读取且按序号确认不误删新入队`() {
        val queue = InterjectionQueue()
        val s1 = queue.enqueue("s1", AgentInterjection(message = "第一条", modelMessage = "第一条"))
        val s2 = queue.enqueue("s1", AgentInterjection(message = "第二条", modelMessage = "第二条"))
        assertEquals(listOf("第一条", "第二条"), queue.peek("s1").map { it.message })

        val s3 = queue.enqueue("s1", AgentInterjection(message = "第三条", modelMessage = "第三条"))
        queue.ack("s1", listOf(s1, s2))
        assertEquals(listOf("第三条"), queue.peek("s1").map { it.message })
        assertTrue(s3 > s2)
    }

    @Test
    fun `不同会话互不串消息`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "会话一"))
        queue.enqueue("s2", AgentInterjection(message = "会话二"))
        assertEquals(listOf("会话一"), queue.peek("s1").map { it.message })
        assertEquals(listOf("会话二"), queue.peek("s2").map { it.message })
        queue.ack("s1", queue.peek("s1").map { it.seq })
        assertEquals(0, queue.pendingCount("s1"))
        assertEquals(1, queue.pendingCount("s2"))
    }

    @Test
    fun `插话保留用户原文与模型文本不添加元信息前缀`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "改用 Go", modelMessage = "改用 Go", dbId = "msg-1"))
        val item = queue.peek("s1").single()
        assertEquals("改用 Go", item.message)
        assertEquals("改用 Go", item.modelMessage)
        assertEquals("msg-1", item.dbId)
        assertEquals("改用 Go", AgentInterjection(message = "改用 Go").modelMessage)
    }

    @Test
    fun `补发认领原子移除且启动失败可原序放回`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "第一条"))
        queue.enqueue("s1", AgentInterjection(message = "第二条"))
        val claimed = queue.claim("s1")
        assertEquals(listOf("第一条", "第二条"), claimed.map { it.message })
        assertEquals(0, queue.pendingCount("s1"))
        queue.enqueue("s1", AgentInterjection(message = "第三条"))
        queue.restore("s1", claimed)
        assertEquals(listOf("第一条", "第二条", "第三条"), queue.peek("s1").map { it.message })
    }

    @Test
    fun `停止后只认领停止时刻之后新发的插话`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "停止前", enqueuedAtMs = 100L))
        queue.enqueue("s1", AgentInterjection(message = "停止后", enqueuedAtMs = 300L))
        val claimed = queue.claim("s1", onlyAfterMs = 200L)
        assertEquals(listOf("停止后"), claimed.map { it.message })
        assertEquals(listOf("停止前"), queue.peek("s1").map { it.message })
    }
}
