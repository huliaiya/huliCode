package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolLoopDetectorTest {

    private fun call(id: String, name: String, path: String, extra: String? = null): ToolCall {
        val args = buildMap {
            put("path", JsonPrimitive(path))
            if (extra != null) put("detail", JsonPrimitive(extra))
        }
        return ToolCall(id = id, name = name, arguments = args)
    }

    @Test
    fun sameToolSameArgsThreeTimesTriggers() {
        val detector = ToolLoopDetector(ToolLoopConfig(repeatLimit = 3))
        val tool = call("1", "readFile", "a.txt")
        assertNull(detector.record(listOf(tool)))
        assertNull(detector.record(listOf(tool.copy(id = "2"))))
        val detection = detector.record(listOf(tool.copy(id = "3")))
        assertNotNull(detection)
        assertEquals("same_tool_repeat", detection!!.reason)
        assertTrue(detection.excerpt.contains("readFile"))
        assertTrue(detection.excerpt.contains("a.txt"))
        assertEquals(listOf("readFile"), detection.toolNames)
    }

    @Test
    fun sameToolDifferentArgsDoesNotTrigger() {
        val detector = ToolLoopDetector(ToolLoopConfig(repeatLimit = 3))
        for (i in 1..6) {
            assertNull(detector.record(listOf(call("$i", "readFile", "file-$i.txt"))))
        }
    }

    @Test
    fun alternatingTwoToolsWithSameArgsTriggers() {
        val detector = ToolLoopDetector(ToolLoopConfig(repeatLimit = 5, alternateCycles = 2))
        val read = call("r", "readFile", "a.txt")
        val write = call("w", "writeFile", "b.txt")
        assertNull(detector.record(listOf(read)))
        assertNull(detector.record(listOf(write)))
        assertNull(detector.record(listOf(read.copy(id = "r2"))))
        val detection = detector.record(listOf(write.copy(id = "w2")))
        assertNotNull(detection)
        assertEquals("alternating_tools", detection!!.reason)
        assertTrue(detection.excerpt.contains("readFile"))
        assertTrue(detection.excerpt.contains("writeFile"))
        assertEquals(listOf("readFile", "writeFile"), detection.toolNames)
    }

    @Test
    fun alternatingToolsWithChangingArgsDoesNotTrigger() {
        val detector = ToolLoopDetector(ToolLoopConfig(repeatLimit = 5, alternateCycles = 2))
        for (i in 1..8) {
            val name = if (i % 2 == 0) "writeFile" else "readFile"
            assertNull(detector.record(listOf(call("$i", name, "file-$i.txt"))))
        }
    }

    @Test
    fun resetClearsHistory() {
        val detector = ToolLoopDetector(ToolLoopConfig(repeatLimit = 3))
        val tool = call("1", "readFile", "a.txt")
        assertNull(detector.record(listOf(tool)))
        assertNull(detector.record(listOf(tool.copy(id = "2"))))
        detector.reset()
        assertNull(detector.record(listOf(tool.copy(id = "3"))))
        assertNull(detector.record(listOf(tool.copy(id = "4"))))
    }
}
