package com.hulicode.feature.agent.domain.workflow.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLoopDetectorTest {

    private fun assertNoDetection(update: StreamLoopUpdate) {
        assertNull("不应误判：${update.detection}", update.detection)
    }

    @Test
    fun normalLongProseIsNotFlagged() {
        val detector = StreamLoopDetector()
        val text = "先查看项目结构，再定位到请求流水线与供应商适配层。" +
            "接下来确认压缩流程和工具执行链路的调用关系，然后整理测试计划。" +
            "如果发现边界条件，需要补充对应断言并检查中文注释是否准确。" +
            "最后整理变更文件列表，说明尚未验证的范围和后续步骤。"
        val update = detector.onReasoningDelta(text)
        assertNoDetection(update)
    }

    @Test
    fun codeBlockRepeatedLinesAreExcluded() {
        val detector = StreamLoopDetector()
        val text = """
            下面是代码示例：
            ```kotlin
            println("重复内容")
            println("重复内容")
            println("重复内容")
            println("重复内容")
            ```
            示例结束。
        """.trimIndent()
        for (chunk in text.chunked(16)) {
            val update = detector.onTextDelta(chunk)
            assertNoDetection(update)
        }
    }

    @Test
    fun markdownListAndTableAndLogLinesAreExcluded() {
        val detector = StreamLoopDetector()
        val lines = listOf(
            "- 重复列表项",
            "- 重复列表项",
            "- 重复列表项",
            "1. 编号条目",
            "1. 编号条目",
            "1. 编号条目",
            "| cell | cell |",
            "| cell | cell |",
            "| cell | cell |",
            "2026-12-26 12:00:00 重复日志行",
            "2026-12-26 12:00:00 重复日志行",
            "2026-12-26 12:00:00 重复日志行",
            "INFO 重复日志信息",
            "INFO 重复日志信息",
            "INFO 重复日志信息"
        )
        for (line in lines) {
            val update = detector.onTextDelta("$line\n")
            assertNoDetection(update)
        }
    }

    @Test
    fun repeatedSentenceThreeTimesIsDetectedAndTrimmed() {
        val detector = StreamLoopDetector()
        val sentence = "我需要再次检查这个问题"
        val update = detector.onReasoningDelta("$sentence。$sentence。$sentence。")
        val detection = update.detection
        assertNotNull(detection)
        assertEquals("repeated_segment", detection!!.kind)
        assertEquals(sentence, detection.excerpt)
        assertEquals(LoopChannel.REASONING, detection.channel)
        // 保留第一句（含句号），从第二句开始截断。
        assertEquals((sentence.length + 1).toLong(), detection.trimRawLength)
    }

    @Test
    fun consecutiveSimilarChunksAreDetected() {
        val detector = StreamLoopDetector()
        val chunk = "这是一个重复的增量内容"
        assertNoDetection(detector.onReasoningDelta(chunk))
        val update = detector.onReasoningDelta(chunk)
        val detection = update.detection
        assertNotNull(detection)
        assertEquals("consecutive_similar", detection!!.kind)
        assertEquals(chunk.length.toLong(), detection.trimRawLength)
    }

    @Test
    fun periodicPhraseFourTimesIsDetected() {
        val detector = StreamLoopDetector()
        val phrase = "重复短语"
        val update = detector.onTextDelta(phrase.repeat(4))
        val detection = update.detection
        assertNotNull(detection)
        assertEquals("periodic_phrase", detection!!.kind)
        assertEquals(phrase, detection.excerpt)
        assertEquals(phrase.length.toLong(), detection.trimRawLength)
    }

    @Test
    fun slidingWindowForgetsOldRepeats() {
        val detector = StreamLoopDetector()
        val sentence = "这一句只出现两次然后被窗口淘汰"
        assertNoDetection(detector.onReasoningDelta("$sentence。$sentence。"))
        val filler = buildString {
            for (i in 0 until 260) {
                append(('\u4e00' + (i % 1800)).toChar())
                if (i % 20 == 19) append('，')
            }
        }
        assertNoDetection(detector.onReasoningDelta("$filler。"))
        assertNoDetection(detector.onReasoningDelta("$sentence。"))
    }

    @Test
    fun reasoningAndTextChannelsDoNotShareWindows() {
        val detector = StreamLoopDetector()
        val sentence = "两个通道之间不应该互相影响"
        // 每个通道单独看这句只出现两次（不足 3 次）；如果两个通道共享窗口则合计 3 次会误判。
        // 两条推理增量的其余内容完全不同，避免命中「连续 2 个增量块相似」规则。
        val first = "第一条比较长的前缀用于说明为何需要独立窗口与计数，并且把内容拉开到足够不同，$sentence。"
        val second = "另一段完全不同的叙述内容包含许多无关词汇与描述信息，确保两次增量相似度很低，$sentence。"
        assertNoDetection(detector.onReasoningDelta(first))
        assertNoDetection(detector.onReasoningDelta(second))
        assertNoDetection(detector.onTextDelta("正文通道单独出现一次，$sentence。"))
    }

    @Test
    fun cumulativeInputFeedsOnlyNewSuffix() {
        val detector = StreamLoopDetector()
        val sentence = "累计文本输入也应识别重复句子"
        val full = "$sentence。$sentence。$sentence。"
        var last: StreamLoopUpdate? = null
        // 以 5 字为步长追加累计文本，避免连续增量块相似规则先于句子重复规则触发。
        for (end in 5..full.length step 5) {
            last = detector.onReasoningCumulative(full.substring(0, end))
            if (end < full.length) assertNoDetection(last)
        }
        if (full.length % 5 != 0) {
            last = detector.onReasoningCumulative(full)
        }
        val detection = last?.detection
        assertNotNull(detection)
        assertEquals("repeated_segment", detection!!.kind)
        assertTrue(detection.trimRawLength > 0)
    }
}
