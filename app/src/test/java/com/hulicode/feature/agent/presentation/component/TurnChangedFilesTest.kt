package com.hulicode.feature.agent.presentation.component

import com.hulicode.feature.agent.domain.model.AgentUIMessage
import com.hulicode.feature.agent.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本轮改动文件推导（[computeTurnChangedFiles]）：只收成功写文件工具，挂轮末结果消息。 */
class TurnChangedFilesTest {

    private fun user(id: String) = AgentUIMessage(id = id, role = MessageRole.USER, content = "hi")

    private fun assistant(id: String, content: String = "done") =
        AgentUIMessage(id = id, role = MessageRole.ASSISTANT, content = content)

    private fun tool(id: String, name: String, args: String, error: Boolean = false) =
        AgentUIMessage(
            id = id,
            role = MessageRole.TOOL,
            content = "result",
            toolName = name,
            toolArgs = args,
            isError = error
        )

    @Test
    fun collects_write_and_edit_deduped_on_final_reply() {
        val messages = listOf(
            user("u1"),
            assistant("a1", content = ""),
            tool("t1", "writeFile", """{"path":"~/workspace/a.kt","content":"x"}"""),
            tool("t2", "readFile", """{"path":"~/workspace/read-only.kt"}"""),
            tool("t3", "editFile", """{"path":"~/workspace/b.md","old":"1","new":"2"}"""),
            tool("t4", "editFile", """{"path":"~/workspace/a.kt","old":"x","new":"y"}"""),
            tool("t5", "writeFile", """{"path":"~/workspace/failed.kt"}""", error = true),
            tool("t6", "sendFile", """{"paths":["~/workspace/sent.pdf"]}"""),
            assistant("a2")
        )
        val result = computeTurnChangedFiles(messages, lastTurnFinished = true)
        assertEquals(
            listOf("~/workspace/b.md", "~/workspace/a.kt"),
            result["a2"]?.map { it.path }
        )
    }

    @Test
    fun unfinished_last_turn_has_no_cards() {
        val messages = listOf(
            user("u1"),
            tool("t1", "writeFile", """{"path":"~/workspace/a.kt"}"""),
            assistant("a1")
        )
        assertTrue(computeTurnChangedFiles(messages, lastTurnFinished = false).isEmpty())
    }

    @Test
    fun truncated_tool_args_still_yield_path() {
        // toolArgs 落库截断后 JSON 残缺：正则兜底捞 path。
        val messages = listOf(
            user("u1"),
            tool("t1", "writeFile", """{"path":"~/workspace/big.kt","content":"xxxx"""),
            assistant("a1")
        )
        val result = computeTurnChangedFiles(messages, lastTurnFinished = true)
        assertEquals(listOf("~/workspace/big.kt"), result["a1"]?.map { it.path })
    }

    @Test
    fun each_turn_keeps_its_own_files() {
        val messages = listOf(
            user("u1"),
            tool("t1", "writeFile", """{"path":"~/workspace/one.kt"}"""),
            assistant("a1"),
            user("u2"),
            tool("t2", "generateImage", """{"prompt":"cat","output_path":"~/workspace/cat.png"}"""),
            assistant("a2")
        )
        val result = computeTurnChangedFiles(messages, lastTurnFinished = true)
        assertEquals(listOf("~/workspace/one.kt"), result["a1"]?.map { it.path })
        assertEquals(listOf("~/workspace/cat.png"), result["a2"]?.map { it.path })
    }
}
