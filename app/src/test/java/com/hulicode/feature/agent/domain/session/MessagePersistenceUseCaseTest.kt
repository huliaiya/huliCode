package com.hulicode.feature.agent.domain.session

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证落库前的内容净化与按字节限长：剥离内嵌 base64 图片 data URL、超长内容按 UTF-8 字节截断，
 * 防止超大字段撑爆单行触发 SQLite CursorWindow 崩溃。
 */
class MessagePersistenceUseCaseTest {

    @Test
    fun historyPlacesSummaryBeforeRetainedMessagesWithoutChangingDisplayTimestamps() {
        val retained = AgentMessageRecord(id = "retained", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 100)
        val marker = AgentMessageRecord(id = "marker", sessionId = "session", role = MessageRole.USER, content = "marker", timestamp = 200, isCompactionMarker = true)
        val summary = AgentMessageRecord(id = "summary", sessionId = "session", role = MessageRole.ASSISTANT, content = "summary", timestamp = 201, isContextSummary = true)
        val latest = retained.copy(id = "latest", timestamp = 300)
        val display = listOf(retained, marker, summary, latest)
        val history = MessagePersistenceUseCase.orderHistoryRecords(display)
        assertEquals(listOf("marker", "summary", "retained", "latest"), history.map { it.id })
        assertEquals(listOf(200L, 201L, 100L, 300L), history.map { it.timestamp })
        assertEquals(listOf("retained", "marker", "summary", "latest"), display.map { it.id })
    }

    @Test
    fun sanitizeContent_stripsInlineBase64Image() {
        val input = "这是回复。看图：![截图](data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==) 结束。"

        val result = MessagePersistenceUseCase.sanitizeContent(input)

        assertTrue(result.contains("图片已省略"))
        assertFalse(result.contains("iVBORw0KGgo"))
        assertTrue(result.contains("这是回复"))
    }

    @Test
    fun sanitizeContent_stripsBareDataUrl() {
        val input = "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQ=="

        val result = MessagePersistenceUseCase.sanitizeContent(input)

        assertTrue(result.contains("图片已省略"))
        assertFalse(result.contains("/9j/4AAQSk"))
    }

    @Test
    fun sanitizeContent_truncatesOversizedPlainText() {
        val oversized = "a".repeat(300_000)

        val result = MessagePersistenceUseCase.sanitizeContent(oversized)

        assertTrue(result.endsWith(MessagePersistenceUseCase.CONTENT_TRUNCATED_MARKER))
        val kept = result.removeSuffix(MessagePersistenceUseCase.CONTENT_TRUNCATED_MARKER)
        assertTrue(kept.toByteArray(Charsets.UTF_8).size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
    }

    @Test
    fun sanitizeContent_boundsBytesForMultibyteText() {
        // 中文单字符 3 字节：字符数上限约束不住真实占用，必须按字节截断。
        val oversized = "汉".repeat(100_000)

        val result = MessagePersistenceUseCase.sanitizeContent(oversized)

        assertTrue(result.endsWith(MessagePersistenceUseCase.CONTENT_TRUNCATED_MARKER))
        val kept = result.removeSuffix(MessagePersistenceUseCase.CONTENT_TRUNCATED_MARKER)
        assertTrue(kept.toByteArray(Charsets.UTF_8).size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
    }

    @Test
    fun sanitizeContent_keepsNormalTextUnchanged() {
        val normal = "普通消息，不需要处理。".repeat(10)

        assertEquals(normal, MessagePersistenceUseCase.sanitizeContent(normal))
    }

    @Test
    fun capBytes_truncatesOversizedJson() {
        val oversized = "[{\"id\":\"" + "a".repeat(300_000) + "\"}]"

        val result = MessagePersistenceUseCase.capBytes(
            oversized,
            MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES
        )

        assertTrue(result.toByteArray(Charsets.UTF_8).size <= MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES)
    }

    @Test
    fun capBytes_doesNotSplitSurrogatePair() {
        val oversized = "😀".repeat(50_000)

        val result = MessagePersistenceUseCase.capBytes(
            oversized,
            MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES
        )

        assertTrue(result.toByteArray(Charsets.UTF_8).size <= MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES)
        assertEquals(0, result.length % 2)
    }

    @Test
    fun capBytes_keepsNormalJsonUnchanged() {
        val normal = "[{\"id\":\"call_1\",\"name\":\"writeFile\"}]"

        assertEquals(
            normal,
            MessagePersistenceUseCase.capBytes(normal, MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES)
        )
    }

    @Test
    fun snapshotPersistence_degradesWholeWhenTruncatedOrUnparseable() {
        val oversizedJson = "[{\"type\":\"thinking\",\"thinking\":\"" +
            "a".repeat(MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES) + "\"}]"

        assertNull(
            MessagePersistenceUseCase.boundedJsonOrNull(
                oversizedJson,
                MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES
            )
        )
        assertNull(
            MessagePersistenceUseCase.boundedJsonOrNull(
                "[{\"type\":\"thinking\",\"thinking\":\"trunc",
                MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES
            )
        )
        val valid = "[{\"type\":\"thinking\",\"thinking\":\"ok\",\"signature\":\"sig\"}]"
        assertEquals(valid, MessagePersistenceUseCase.boundedJsonOrNull(valid, MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES))
        assertNull(
            MessagePersistenceUseCase.fitBytesOrNull(
                "s".repeat(MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES + 1),
                MessagePersistenceUseCase.MAX_SNAPSHOT_BYTES
            )
        )
    }

    @Test
    fun historyPairing_dropsIndividualMissingCallWithoutDeletingWholeRound() {
        val records = listOf(
            AgentMessageRecord(
                id = "a1", sessionId = "s", role = MessageRole.ASSISTANT, content = "", timestamp = 1,
                toolCallsJson = toolCallsJson(ToolCall("callA", "read", emptyMap()), ToolCall("callB", "read", emptyMap())),
                reasoning = "thinking"
            ),
            AgentMessageRecord(
                id = "tA", sessionId = "s", role = MessageRole.TOOL, content = "result-a",
                timestamp = 2, toolCallId = "callA", toolName = "read"
            )
        )

        val history = assembleHistoryMessages(records, listOf("[running]", "\u23F3"))

        val assistant = history.filterIsInstance<AgentMessage.AssistantMessage>().single()
        assertEquals(listOf("callA"), assistant.toolCalls.map { it.id })
        assertEquals("thinking", assistant.reasoning)
        val tools = history.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(listOf("callA"), tools.map { it.id })
        assertEquals(listOf("result-a"), tools.map { it.result })
    }

    @Test
    fun historyPairing_excludesPendingPlaceholdersAndBlankIds() {
        val records = listOf(
            AgentMessageRecord(
                id = "a1", sessionId = "s", role = MessageRole.ASSISTANT, content = "", timestamp = 1,
                toolCallsJson = toolCallsJson(
                    ToolCall("pending", "bash", emptyMap()),
                    ToolCall("legacyPending", "bash", emptyMap()),
                    ToolCall("done", "bash", emptyMap()),
                    ToolCall("", "bash", emptyMap())
                )
            ),
            AgentMessageRecord(
                id = "t1", sessionId = "s", role = MessageRole.TOOL, content = "[running] 执行中",
                timestamp = 2, toolCallId = "pending", toolName = "bash"
            ),
            AgentMessageRecord(
                id = "t2", sessionId = "s", role = MessageRole.TOOL, content = "\u23F3 执行中",
                timestamp = 3, toolCallId = "legacyPending", toolName = "bash"
            ),
            AgentMessageRecord(
                id = "t3", sessionId = "s", role = MessageRole.TOOL, content = "ok",
                timestamp = 4, toolCallId = "done", toolName = "bash"
            ),
            AgentMessageRecord(
                id = "t4", sessionId = "s", role = MessageRole.TOOL, content = "blank",
                timestamp = 5, toolCallId = "", toolName = "bash"
            )
        )

        val history = assembleHistoryMessages(records, listOf("[running]", "\u23F3"))

        val assistant = history.filterIsInstance<AgentMessage.AssistantMessage>().single()
        assertEquals(listOf("done"), assistant.toolCalls.map { it.id })
        assertEquals(listOf("done"), history.filterIsInstance<AgentMessage.ToolResultMessage>().map { it.id })
    }

    @Test
    fun historyReplay_movesInterjectionAfterToolResultsAndKeepsReasoningOnly() {
        val records = listOf(
            AgentMessageRecord(
                id = "a0", sessionId = "s", role = MessageRole.ASSISTANT, content = "",
                timestamp = 0, reasoning = "only thinking"
            ),
            AgentMessageRecord(
                id = "a1", sessionId = "s", role = MessageRole.ASSISTANT, content = "",
                timestamp = 1,
                toolCallsJson = toolCallsJson(ToolCall("c1", "read", emptyMap()))
            ),
            AgentMessageRecord(
                id = "u1", sessionId = "s", role = MessageRole.USER, content = "插话",
                timestamp = 2
            ),
            AgentMessageRecord(
                id = "t1", sessionId = "s", role = MessageRole.TOOL, content = "ok",
                timestamp = 3, toolCallId = "c1", toolName = "read"
            )
        )

        val history = assembleHistoryMessages(records, emptyList())

        // reasoning-only 轮次保留；插话挪到工具结果之后保持配对相邻。
        assertEquals(4, history.size)
        assertEquals("only thinking", (history[0] as AgentMessage.AssistantMessage).reasoning)
        assertTrue(history[1] is AgentMessage.AssistantMessage)
        assertTrue(history[2] is AgentMessage.ToolResultMessage)
        assertEquals("插话", (history[3] as AgentMessage.UserMessage).content)
    }

    @Test
    fun historyPairing_handlesDuplicateIdsOneToOnePerAssistantRound() {
        val records = listOf(
            AgentMessageRecord(
                id = "a1", sessionId = "s", role = MessageRole.ASSISTANT, content = "first", timestamp = 1,
                toolCallsJson = toolCallsJson(ToolCall("same", "read", emptyMap()))
            ),
            AgentMessageRecord(
                id = "t1", sessionId = "s", role = MessageRole.TOOL, content = "r1",
                timestamp = 2, toolCallId = "same", toolName = "read"
            ),
            AgentMessageRecord(
                id = "a2", sessionId = "s", role = MessageRole.ASSISTANT, content = "", timestamp = 3,
                toolCallsJson = toolCallsJson(
                    ToolCall("dup", "read", emptyMap()),
                    ToolCall("dup", "read", emptyMap())
                )
            ),
            AgentMessageRecord(
                id = "t2", sessionId = "s", role = MessageRole.TOOL, content = "dup-result",
                timestamp = 4, toolCallId = "dup", toolName = "read"
            )
        )

        val history = assembleHistoryMessages(records, listOf("[running]"))

        val assistants = history.filterIsInstance<AgentMessage.AssistantMessage>()
        assertEquals(listOf("same"), assistants[0].toolCalls.map { it.id })
        assertEquals(listOf("dup"), assistants[1].toolCalls.map { it.id })
        val tools = history.filterIsInstance<AgentMessage.ToolResultMessage>()
        assertEquals(listOf("same", "dup"), tools.map { it.id })
        assertEquals(listOf("r1", "dup-result"), tools.map { it.result })
    }

    @Test
    fun snapshotGeminiParts_trimsUnpairedFunctionCallAndKeepsThought() {
        val snapshot = """[
            {"text":"thought","thought":true,"thoughtSignature":"sig"},
            {"functionCall":{"name":"callA","args":{}}},
            {"functionCall":{"name":"callB","args":{}}}
        ]""".trimIndent()
        val calls = listOf(
            ToolCall("callA", "callA", emptyMap()),
            ToolCall("callB", "callB", emptyMap())
        )

        val trimmed = syncThinkingBlocksSnapshot(snapshot, calls, setOf(0))
        val parts = Json.parseToJsonElement(trimmed) as JsonArray

        assertEquals(2, parts.size)
        assertTrue((parts[0] as JsonObject).containsKey("thoughtSignature"))
        val fnCall = (parts[1] as JsonObject).getValue("functionCall").jsonObject
        assertEquals("callA", fnCall["name"].toString().trim('"'))
    }

    @Test
    fun snapshotInteractionsSteps_trimsUnpairedFunctionCallStep() {
        val snapshot = """[
            {"type":"thought","signature":"sig","summary":[]},
            {"type":"function_call","id":"callA","name":"callA","arguments":{}},
            {"type":"function_call","id":"callB","name":"callB","arguments":{}}
        ]""".trimIndent()
        val calls = listOf(
            ToolCall("callA", "callA", emptyMap()),
            ToolCall("callB", "callB", emptyMap())
        )

        val trimmed = syncThinkingBlocksSnapshot(snapshot, calls, setOf(0))
        val steps = Json.parseToJsonElement(trimmed) as JsonArray

        assertEquals(2, steps.size)
        assertEquals("thought", (steps[0] as JsonObject)["type"].toString().trim('"'))
        assertEquals("callA", (steps[1] as JsonObject)["id"].toString().trim('"'))
    }

    @Test
    fun snapshotAnthropicAndResponsesStayValidAndMismatchDropsWholeSnapshot() {
        val calls = listOf(ToolCall("callA", "read", emptyMap()), ToolCall("callB", "read", emptyMap()))
        val anthropic = """[{"type":"thinking","thinking":"t","signature":"s"},{"type":"redacted_thinking","data":"d"}]"""
        assertEquals(anthropic, syncThinkingBlocksSnapshot(anthropic, calls, setOf(0)))

        val responses = """{"type":"reasoning","encrypted_content":"enc","summary":[]}"""
        assertEquals(responses, syncThinkingBlocksSnapshot(responses, calls, setOf(0)))
        assertEquals("", syncThinkingBlocksSnapshot("{\"type\":\"reasoning\"}", calls, setOf(0)))

        val mismatchedGemini = """[{"functionCall":{"name":"other","args":{}}}]"""
        assertEquals("", syncThinkingBlocksSnapshot(mismatchedGemini, calls, setOf(0)))
        assertEquals("", syncThinkingBlocksSnapshot("[{\"truncated\":", calls, setOf(0)))
    }

    @Test
    fun historyPartialToolResultTrimsGeminiSnapshotToMatchedCall() {
        val snapshot = """[
            {"text":"thought","thought":true,"thoughtSignature":"sig"},
            {"functionCall":{"name":"callA","args":{}}},
            {"functionCall":{"name":"callB","args":{}}}
        ]""".trimIndent()
        val records = listOf(
            AgentMessageRecord(
                id = "a1", sessionId = "s", role = MessageRole.ASSISTANT, content = "answer", timestamp = 1,
                toolCallsJson = toolCallsJson(
                    ToolCall("callA", "callA", emptyMap()),
                    ToolCall("callB", "callB", emptyMap())
                ),
                reasoning = "thought-text",
                thinkingBlocksJson = snapshot
            ),
            AgentMessageRecord(
                id = "t1", sessionId = "s", role = MessageRole.TOOL, content = "ok",
                timestamp = 2, toolCallId = "callA", toolName = "callA"
            )
        )

        val assistant = assembleHistoryMessages(records, listOf("[running]"))
            .filterIsInstance<AgentMessage.AssistantMessage>().single()
        val parts = Json.parseToJsonElement(assistant.thinkingBlocksJson) as JsonArray

        assertEquals(listOf("callA"), assistant.toolCalls.map { it.id })
        assertEquals("thought-text", assistant.reasoning)
        assertEquals(2, parts.size)
        val fnCall = (parts[1] as JsonObject).getValue("functionCall").jsonObject
        assertEquals("callA", fnCall["name"].toString().trim('"'))
    }

    @Test
    fun historySnapshotMismatch_dropsSnapshotButKeepsContentAndReasoning() {
        val records = listOf(
            AgentMessageRecord(
                id = "a1", sessionId = "s", role = MessageRole.ASSISTANT, content = "answer", timestamp = 1,
                toolCallsJson = toolCallsJson(ToolCall("callA", "read", emptyMap())),
                reasoning = "thinking-text",
                thinkingBlocksJson = """[{"functionCall":{"name":"unexpected","args":{}}}]"""
            ),
            AgentMessageRecord(
                id = "t1", sessionId = "s", role = MessageRole.TOOL, content = "ok",
                timestamp = 2, toolCallId = "callA", toolName = "read"
            )
        )

        val assistant = assembleHistoryMessages(records, listOf("[running]"))
            .filterIsInstance<AgentMessage.AssistantMessage>().single()

        assertEquals("answer", assistant.content)
        assertEquals("thinking-text", assistant.reasoning)
        assertEquals("", assistant.thinkingBlocksJson)
        assertNotNull(assistant)
    }

    private fun toolCallsJson(vararg calls: ToolCall): String =
        calls.joinToString(prefix = "[", postfix = "]") { call ->
            """{"id":"${call.id}","name":"${call.name}","arguments":{}}"""
        }
}
