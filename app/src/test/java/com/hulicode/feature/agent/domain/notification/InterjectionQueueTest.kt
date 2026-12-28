package com.hulicode.feature.agent.domain.notification

import org.junit.Assert.assertEquals
import com.hulicode.feature.agent.domain.model.AgentImage
import org.junit.Assert.assertFalse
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
    fun `停止丢弃水位过滤残留且停止后同毫秒新发照常认领`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "停止前", enqueuedAtMs = 100L))
        queue.discardUpToNow("s1")
        // 任何收尾路径的 peek/claim/计数都看不到停止前残留，不会被复活。
        assertEquals(0, queue.pendingCount("s1"))
        assertTrue(queue.peek("s1").isEmpty())
        assertTrue(queue.claim("s1").isEmpty())

        // 停止后新发即便与停止前同一毫秒，seq 在水位之后，照常补发。
        queue.enqueue("s1", AgentInterjection(message = "停止后", enqueuedAtMs = 100L))
        assertEquals(listOf("停止后"), queue.claim("s1").map { it.message })
    }

    @Test
    fun `已claim的停止前插话restore不复活`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "补发中"))
        val claimed = queue.claim("s1")
        // 补发轮次启动前用户停止/回滚：水位越过已 claim 的 seq，
        // 启动被拒后的 restore 不能把这批放回队列等下一次收尾复活。
        queue.discardUpToNow("s1")
        queue.restore("s1", claimed)
        assertEquals(0, queue.pendingCount("s1"))

        queue.enqueue("s1", AgentInterjection(message = "停止后新发"))
        queue.restore("s1", claimed)
        assertEquals(listOf("停止后新发"), queue.peek("s1").map { it.message })
    }

    @Test
    fun `回滚clear与clearAll推进水位且之后新发不受影响`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "回滚前"))
        val claimedOther = run {
            queue.enqueue("s2", AgentInterjection(message = "另一会话"))
            queue.claim("s2")
        }
        queue.clear("s1")
        assertTrue(queue.claim("s1").isEmpty())
        queue.enqueue("s1", AgentInterjection(message = "回滚后"))
        assertEquals(listOf("回滚后"), queue.claim("s1").map { it.message })

        queue.clearAll()
        queue.restore("s2", claimedOther)
        assertEquals(0, queue.pendingCount("s2"))
        queue.enqueue("s2", AgentInterjection(message = "全停后新发"))
        assertEquals(listOf("全停后新发"), queue.peek("s2").map { it.message })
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

    @Test
    fun `插话队列满时拒绝新入队并回报不静默丢最旧`() {
        val queue = InterjectionQueue()
        repeat(64) {
            val result = queue.enqueueWithResult("s1", AgentInterjection(message = "m$it"))
            assertTrue(result.accepted)
        }
        // 第 65 条起被拒并明确回报，先到的插话保留不被挤掉。
        val rejected = queue.enqueueWithResult("s1", AgentInterjection(message = "m64"))
        assertFalse(rejected.accepted)
        assertEquals("queue_full", rejected.rejectReason)
        assertEquals(64, queue.pendingCount("s1"))
        assertEquals("m0", queue.peek("s1").first().message)
        assertEquals("m63", queue.peek("s1").last().message)
    }

    @Test
    fun `图片base64计入插话上限`() {
        val queue = InterjectionQueue()
        // 单条图片 base64 超过总字符预算：拒绝并回报 too_large。
        val huge = AgentInterjection(
            message = "看图",
            inputImages = listOf(AgentImage("image/png", "a".repeat(2_100_000)))
        )
        val rejected = queue.enqueueWithResult("s1", huge)
        assertFalse(rejected.accepted)
        assertEquals("too_large", rejected.rejectReason)
        assertEquals(0, queue.pendingCount("s1"))

        // 待处理图片张数上限：32 张后新图片插话被拒，纯文本仍可入队。
        repeat(32) {
            val result = queue.enqueueWithResult(
                "s2",
                AgentInterjection(
                    message = "图$it",
                    inputImages = listOf(AgentImage("image/png", "abcd"))
                )
            )
            assertTrue(result.accepted)
        }
        val overImages = queue.enqueueWithResult(
            "s2",
            AgentInterjection(
                message = "再来一张",
                inputImages = listOf(AgentImage("image/png", "abcd"))
            )
        )
        assertFalse(overImages.accepted)
        assertTrue(queue.enqueueWithResult("s2", AgentInterjection(message = "纯文本")).accepted)
    }

    @Test
    fun `restore过期残留不复活且重复restore去重`() {
        val queue = InterjectionQueue()
        val now = System.currentTimeMillis()
        queue.enqueue("s1", AgentInterjection(message = "旧插话", enqueuedAtMs = now - 16 * 60 * 1000L))
        queue.enqueue("s1", AgentInterjection(message = "新插话", enqueuedAtMs = now))
        val claimed = queue.claim("s1")
        // 过期一条不放回并计入舍弃回报；未过期照常放回。
        assertEquals(1, queue.restore("s1", claimed, nowMs = now))
        assertEquals(listOf("新插话"), queue.peek("s1").map { it.message })
        // 同批重复 restore 不产生副本。
        assertEquals(0, queue.restore("s1", claimed, nowMs = now))
        assertEquals(1, queue.pendingCount("s1"))
    }

    @Test
    fun `restore放不下时回报舍弃条数`() {
        val queue = InterjectionQueue()
        queue.enqueue("s1", AgentInterjection(message = "先到"))
        val claimed = queue.claim("s1")
        // 期间队列被新插话填满，放回的旧插话放不下：回报舍弃数不静默丢。
        repeat(64) { queue.enqueue("s1", AgentInterjection(message = "新$it")) }
        assertEquals(1, queue.restore("s1", claimed))
        assertEquals(64, queue.pendingCount("s1"))
    }
}
