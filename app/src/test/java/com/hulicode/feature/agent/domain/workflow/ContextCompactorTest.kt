package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.repository.LlmCallRecordRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.workflow.LlmCallStats
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ContextCompactorTest {
    private val messages = mockk<MessageRepository>(relaxed = true)
    private val records = mockk<LlmCallRecordRepository>(relaxed = true)
    private val metadata = mockk<ModelMetadataSource>()
    private val prompts = mockk<SystemPromptProvider>()
    private val settings = mockk<AgentRuntimeSettings>()
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val provider = mockk<AIProvider>(relaxed = true)
    private val compactor = ContextCompactor(messages, metadata, prompts, records, settings, persistence)

    private fun prepare(context: Int = 16_000) {
        every { provider.providerId } returns "provider"
        every { provider.model } returns "summary"
        every { provider.maxOutputTokens } returns 8_000
        every { provider.maxNetworkRetries } returns 6
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "summary", contextTokens = context)
        coEvery { settings.compactionThresholdPercent() } returns 90
        every { prompts.resolvePrompt(any()) } returns "{{INSTRUCTION}}"
        coEvery { provider.complete(any(), any(), any(), any(), any()) } returns AIResponse("Concise handoff", stopReason = "stop")
    }

    private fun history(size: Int = 20_000): List<AgentMessage> = listOf(
        AgentMessage.UserMessage(id = "old", content = "汉".repeat(size)),
        AgentMessage.AssistantMessage(id = "answer", content = "done"),
        AgentMessage.UserMessage(id = "goal", content = "continue the task")
    )

    @Test
    fun projectionUsesModelResultAndPreservesBothEnds() {
        val message = AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "not sent to model",
            modelResult = "BEGIN" + "x".repeat(3_000) + "END")
        val text = CompactionText.project(message)
        assertTrue(text.contains("BEGIN"))
        assertTrue(text.endsWith("END"))
        assertFalse(text.contains("not sent to model"))
        assertEquals(3_008, message.modelResult!!.length)
    }

    @Test
    fun projectionRemovesMediaAndProtocolThinkingForEveryRole() {
        val image = AgentImage("image/png", "secret-media")
        val messages = listOf(
            AgentMessage.UserMessage(content = "data:image/png;base64,c2VjcmV0", images = listOf(image)),
            AgentMessage.AssistantMessage(content = "answer", reasoning = "private-thinking", signature = "signature",
                thinkingBlocksJson = "snapshot", images = listOf(image)),
            AgentMessage.ToolResultMessage(toolName = "image", result = "{\"images\":[{\"base64Data\":\"secret-media\"}],\"value\":\"kept\"}", images = listOf(image))
        )
        val text = messages.joinToString { CompactionText.project(it) }
        assertFalse(text.contains("secret-media"))
        assertFalse(text.contains("c2VjcmV0"))
        assertFalse(text.contains("private-thinking"))
        assertFalse(text.contains("signature"))
        assertFalse(text.contains("snapshot"))
        assertTrue(text.contains("kept"))
    }

    @Test
    fun splitKeepsAllToolResultsWithAssistant() {
        val messages = listOf(
            AgentMessage.UserMessage(content = "goal"),
            AgentMessage.AssistantMessage(content = "", toolCalls = listOf(ToolCall("one", "read", emptyMap()), ToolCall("two", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "one", toolName = "read", result = "one"),
            AgentMessage.ToolResultMessage(id = "two", toolName = "read", result = "two")
        )
        assertEquals(1, CompactionText.adjustSplitIndex(messages, 3))
        assertEquals(2, CompactionText.units(messages).size)
    }

    @Test
    fun splitDoesNotSeparatePreviousSummaryPair() {
        val messages = listOf(
            AgentMessage.UserMessage(content = com.hulicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER, isCompactionMarker = true),
            AgentMessage.AssistantMessage(content = "summary"),
            AgentMessage.UserMessage(content = "continue")
        )
        assertEquals(0, CompactionText.adjustSplitIndex(messages, 1))
    }

    @Test
    fun cursorNeverDiscardsOversizedOrLeadingAssistantMaterial() {
        val source = "汉".repeat(1_000)
        val cursor = CompactionText.Cursor(listOf(source, "LAST"))
        val chunks = mutableListOf<String>()
        repeat(32) { if (!cursor.finished) chunks.add(cursor.next(100)) }
        assertTrue(cursor.finished)
        assertEquals(1_000, chunks.sumOf { chunk -> chunk.count { it == '汉' } })
        assertTrue(chunks.last().contains("LAST"))
        assertTrue(chunks.all { CompactionText.tokens(it) <= 100 })
        assertTrue(CompactionText.units(listOf(AgentMessage.AssistantMessage(content = "leading"))).single().contains("leading"))
    }

    @Test
    fun cursorIncrementalBudgetMatchesWholeTextCounting() {
        val units = List(120) { index -> if (index % 2 == 0) "ascii-$index" else "混合-$index" }
        val cursor = CompactionText.Cursor(units)
        val chunks = mutableListOf<String>()
        while (!cursor.finished) chunks.add(cursor.next(160))
        assertTrue(chunks.all { CompactionText.tokens(it) <= 160 })
        assertEquals(units.size, chunks.sumOf { chunk -> Regex("\\[history-unit ").findAll(chunk).count() })
        units.forEach { unit -> assertTrue(chunks.any { it.contains("\n$unit\n") }) }
    }

    @Test
    fun cursorConsumedTokensSumToMaterialTotal() {
        val units = listOf("汉".repeat(1_000), "ascii material ".repeat(50), "混合 mixed ".repeat(50))
        val cursor = CompactionText.Cursor(units)
        var consumed = 0
        while (!cursor.finished) {
            cursor.next(120)
            consumed += cursor.lastConsumedTokens
        }
        assertEquals(units.sumOf { CompactionText.tokens(it) }, consumed)
    }

    @Test
    fun trimToTokensPrefersLineBoundary() {
        val text = "第一行结论。\n" + "汉".repeat(500)
        val trimmed = CompactionText.trimToTokens(text, 10)
        assertTrue(CompactionText.tokens(trimmed) <= 10)
        assertTrue(trimmed.startsWith("第一行结论。"))
    }

    @Test
    fun localFallbackKeepsRecentItemsWhenPreviousSummaryIsHuge() {
        val material = listOf(
            AgentMessage.UserMessage(content = "旧要求"),
            AgentMessage.AssistantMessage(content = "TODO: 修复登录超时"),
            AgentMessage.UserMessage(content = "最新要求：保留这个目标")
        )
        val summary = LocalFallbackSummary.build(material, "旧摘要".repeat(2_000), maxTokens = 400)
        assertTrue(CompactionText.tokens(summary) <= 400)
        assertTrue(summary.contains("最新要求：保留这个目标"))
        // 覆盖范围可核对，早期要求也进摘要。
        assertTrue(summary.contains("覆盖范围：共 3 条早期消息"))
        assertTrue(summary.contains("旧要求"))
        assertTrue(summary.contains("未完成与待办"))
        assertTrue(summary.contains("修复登录超时"))
    }

    @Test
    fun trimToTokensKeepsTokenCountWithinBudget() {
        val text = "汉".repeat(500) + "a".repeat(500)
        val trimmed = CompactionText.trimToTokens(text, 100)
        assertTrue(CompactionText.tokens(trimmed) <= 100)
        assertTrue(trimmed.endsWith("…"))
    }

    @Test
    fun multipleBlocksFusePreviousSummaryAndRetainLatestGoal() = runTest {
        prepare()
        // 并行分块从多个线程捕获请求，捕获列表须线程安全。
        val requests = Collections.synchronizedList(mutableListOf<List<AgentMessage>>())
        coEvery { provider.complete(any(), capture(requests), any(), any(), any()) } returns AIResponse("Concise handoff", stopReason = "stop")
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertTrue(result.compacted)
        // 多块走 map-reduce：2 份独立分块摘要 + 1 次合并调用，不再逐块带上一份完整摘要串行滚动。
        assertEquals(3, requests.size)
        val contents = requests.map { (it.single() as AgentMessage.UserMessage).content }
        val partialRequests = contents.filter { it.contains("<history-material") }
        assertEquals(2, partialRequests.size)
        assertTrue(partialRequests.none { it.contains("<previous-summary>") })
        // 合并调用在屏障之后发出，必为最后一次，且按块序带两份分块摘要。
        val mergeRequest = contents.last()
        assertTrue(mergeRequest.contains("<partial-summary block=\"1/2\">\nConcise handoff"))
        assertTrue(mergeRequest.contains("<partial-summary block=\"2/2\">\nConcise handoff"))
        assertTrue(requests.flatten().all { it is AgentMessage.UserMessage })
        assertSame(original.last(), result.messages.last())
        coVerify { provider.maxOutputTokens = 8_000 }
        coVerify(exactly = requests.size) { records.record(any(), any()) }
    }

    @Test
    fun largeWindowUsesFewLargeChunksInParallel() = runTest {
        prepare(context = 256_000)
        val requests = Collections.synchronizedList(mutableListOf<List<AgentMessage>>())
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        coEvery { provider.complete(any(), capture(requests), any(), any(), any()) } answers {
            val content = (invocation.args[1] as List<*>).single() as AgentMessage.UserMessage
            if (content.content.contains("<history-material")) {
                val now = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                // 等其余分块也进来再返回：串行实现会在此超时、maxInFlight 停在 1。
                var waited = 0
                while (inFlight.get() < 3 && waited < 500) {
                    delay(10)
                    waited++
                }
                inFlight.decrementAndGet()
            }
            AIResponse("Concise handoff", stopReason = "stop")
        }
        // 15 万 token 材料：旧固定 24k 块要 7 块串行；新口径按预算放大到 72k 块，
        // 3 块并行 + 1 次合并，共 4 次调用。
        val result = compactor.compactIfNeeded(history(150_000), provider, force = true)
        assertTrue(result.compacted)
        assertEquals(4, requests.size)
        assertEquals(3, maxInFlight.get())
    }

    @Test
    fun currentUsageTriggersBeforeSending() = runTest {
        prepare()
        // 历史量须超过可压缩量门槛（512），否则自动压缩按无收益跳过。
        val original = history(2_000)
        assertFalse(compactor.compactIfNeeded(original, provider).compacted)
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }
        val events = mutableListOf<AgentEvent>()
        val result = compactor.compactIfNeeded(original, provider, currentInputTokens = 99_999, onEvent = { events.add(it) })
        // 用量锚点显示已超预算（切小窗口模型场景）：哪怕历史全部属于保留段，
        // 也要后移 split 把旧消息压成摘要，不能因 splitIndex == 0 直接放弃。
        assertTrue(result.compacted)
        assertTrue(events.any { it is AgentEvent.CompactionStarted })
        assertSame(original.last(), result.messages.last())
        coVerify(atLeast = 1) { provider.complete(any(), any(), any(), any(), any()) }
    }

    @Test
    fun skipsWhenFixedOverheadMakesCompactionUseless() = runTest {
        prepare(30_000)
        // 预算 27k、触发线 90% = 24.3k：系统提示词估算 ~25k，历史再怎么压也降不到触发线以下。
        val original = history()
        val events = mutableListOf<AgentEvent>()
        val result = compactor.compactIfNeeded(original, provider, systemPrompt = "汉".repeat(25_000),
            currentInputTokens = 25_000, onEvent = { events.add(it) })
        assertFalse(result.compacted)
        assertTrue(events.none { it is AgentEvent.CompactionStarted })
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }
    }

    @Test
    fun invalidResponsesFallBackToLocalSummaryAndCountCalls() = runTest {
        prepare()
        // 空响应与拒答：保守参数重试一次仍失败后转本地兜底；截断但正文非空：接受正文并标注。
        val expectations = listOf(
            AIResponse("") to true,
            AIResponse("partial", stopReason = "length") to false,
            AIResponse("blocked", stopReason = "refusal") to true
        )
        for ((response, expectLocal) in expectations) {
            coEvery { provider.complete(any(), any(), any(), any(), any()) } returns response
            val original = history()
            val result = compactor.compactIfNeeded(original, provider, force = true)
            assertTrue(result.compacted)
            assertNotSame(original, result.messages)
            val summary = (result.messages[1] as AgentMessage.AssistantMessage).content
            if (expectLocal) {
                assertTrue(summary.contains("本地兜底摘要"))
            } else {
                assertTrue(summary.contains("partial"))
                assertTrue(summary.contains("截断"))
            }
            assertSame(original.last(), result.messages.last())
        }
        // 空/拒答：2 块并行、每块首次+保守重试；首块失败即取消其余在途分块，
        // 错误记录数在 2~4 之间（两例合计 4~8），不精确断言。
        // 截断正文被接受：2 份分块摘要 + 1 次合并，共 3 次成功。
        coVerify(atLeast = 4) { records.record(any(), match { it.status == "error" }) }
        coVerify(exactly = 3) { records.record(any(), match { it.status == "success" }) }
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
    }

    @Test
    fun missingUsageFallsBackToLocalEstimate() = runTest {
        prepare()
        val inserted = mutableListOf<LlmCallStats>()
        coEvery { records.record(any(), capture(inserted)) } returns Unit
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        assertTrue(inserted.isNotEmpty())
        assertTrue(inserted.all { it.tokensEstimated })
        assertTrue(inserted.all { it.inputTokens > 0 && it.outputTokens > 0 })
    }

    @Test
    fun tooManyBlocksUseLocalFallbackWithoutModelCalls() = runTest {
        prepare(2_000)
        val original = history(100_000)
        val result = compactor.compactIfNeeded(original, provider, force = true)
        // 分块过多不再整轮放弃：不白跑几十次模型调用，直接本地兜底压下去。
        assertTrue(result.compacted)
        val summary = (result.messages[1] as AgentMessage.AssistantMessage).content
        assertTrue(summary.contains("本地兜底摘要"))
        assertSame(original.last(), result.messages.last())
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
    }

    @Test
    fun missingPersistedAnchorCompactsInMemoryOnly() = runTest {
        prepare()
        coEvery { messages.getCompactionCandidates("session") } returns emptyList()
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, sessionId = "session", force = true)
        // 锚点缺失只影响落库，不影响压缩本身：内存态结果照样返回。
        assertTrue(result.compacted)
        assertSame(original.last(), result.messages.last())
        coVerify(atLeast = 1) { provider.complete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
    }

    @Test
    fun commitUsesHeadIdsAndCompactionTriggerTimestamp() = runTest {
        prepare()
        every { persistence.nextTimestamp() } returnsMany listOf(300L, 301L)
        val expectedHistory = listOf(
            AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 50),
            AgentMessageRecord(id = "answer", sessionId = "session", role = MessageRole.ASSISTANT, content = "done", timestamp = 200),
            AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 250)
        )
        coEvery { messages.getCompactionCandidates("session") } returns expectedHistory
        val result = compactor.compactIfNeeded(history(), provider, sessionId = "session", force = true)
        assertTrue(result.compacted)
        coVerify(exactly = 1) {
            messages.commitCompaction(
                "session", listOf("old"), match { it.map { row -> row.timestamp } == listOf(300L, 301L) },
                any(), expectedHistory
            )
        }
        coVerify(exactly = 1) { persistence.invalidateHistory("session") }
    }

    @Test
    fun shortHistoryWithoutSavingsIsOnlyCommittedWhenForced() = runTest {
        prepare()
        val original = history(1)
        val rows = listOf(
            AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "汉", timestamp = 50),
            AgentMessageRecord(id = "answer", sessionId = "session", role = MessageRole.ASSISTANT, content = "done", timestamp = 100),
            AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "continue the task", timestamp = 150)
        )
        coEvery { messages.getCompactionCandidates("session") } returns rows
        // 可压缩量低于门槛：自动路径（哪怕用量锚点超预算）不跑无收益摘要、不落库。
        val automatic = compactor.compactIfNeeded(original, provider, sessionId = "session", currentInputTokens = 99_999)
        assertFalse(automatic.compacted)
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }

        // 手动 /compress 不受门槛限制，用户明确要求就压并落库。
        val forced = compactor.compactIfNeeded(original, provider, sessionId = "session", force = true, manual = true)
        assertTrue(forced.compacted)
        assertSame(original.last(), forced.messages.last())
        coVerify(exactly = 1) { messages.commitCompaction("session", listOf("old", "answer"), any(), any(), rows) }
    }

    @Test
    fun adjustedEmptyHeadFailsWithoutCallingModel() = runTest {
        prepare()
        val original = listOf(
            AgentMessage.AssistantMessage(id = "assistant", content = "", toolCalls = listOf(ToolCall("call", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "result")
        )
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }
    }

    @Test
    fun fixedOverheadOverBudgetStillCompactsHistoryToMinimum() = runTest {
        prepare()
        val original = history()
        // 系统提示词本身已超输入预算：历史照样压到最小并返回 compacted=true，
        // 上层据此报固定开销超限，而不是在这里静默跳过。
        val result = compactor.compactIfNeeded(original, provider, force = true, systemPrompt = "汉".repeat(20_000))
        assertTrue(result.compacted)
        assertEquals(3, result.messages.size)
        assertSame(original.last(), result.messages.last())
    }

    @Test
    fun transactionFailureReturnsInMemoryResult() = runTest {
        prepare()
        coEvery { messages.getCompactionCandidates("session") } returns listOf(
            AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 50),
            AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 100)
        )
        coEvery { messages.commitCompaction(any(), any(), any(), any(), any()) } throws IllegalStateException("transaction failed")
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, sessionId = "session", force = true)
        // 落库事务失败不整轮失败：内存态压缩结果照样返回，本轮请求能发出去。
        assertTrue(result.compacted)
        assertSame(original.last(), result.messages.last())
        coVerify(exactly = 1) { messages.commitCompaction(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { persistence.invalidateHistory(any()) }
    }

    @Test
    fun cancellationPropagatesAndRecordsFailure() = runTest {
        prepare()
        coEvery { provider.complete(any(), any(), any(), any(), any()) } throws CancellationException("cancelled")
        try {
            compactor.compactIfNeeded(history(), provider, force = true)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            // 并行分块可能各记录一次失败，至少一次。
            coVerify(atLeast = 1) { records.record(any(), match { it.status == "error" }) }
            coVerify { provider.maxOutputTokens = 8_000 }
        }
    }

    @Test
    fun oversizedLatestMessageIsSummarizedAndTailTruncated() = runTest {
        prepare()
        val original = history() + AgentMessage.UserMessage(id = "huge-tail", content = "汉".repeat(30_000))
        val result = compactor.compactIfNeeded(original, provider, force = true)
        // 最新一条本身超预算：原文进摘要材料，保留段放截断副本（新 id、注明截断）。
        assertTrue(result.compacted)
        val tail = result.messages.last() as AgentMessage.UserMessage
        assertNotEquals("huge-tail", tail.id)
        assertTrue(tail.content.length < 30_000)
        assertTrue(tail.content.contains("已截断"))
        assertTrue(ContextTokenEstimator.estimate("", result.messages, emptyList()) < 14_400)
    }

    @Test
    fun contextLimitHintClampsOversizedMetadataWindow() = runTest {
        prepare(context = 64_000)
        val original = history()
        assertFalse(compactor.compactIfNeeded(original, provider).compacted)
        val result = compactor.compactIfNeeded(original, provider, contextLimitHint = 16_000)
        assertTrue(result.compacted)
    }

    @Test
    fun switchingToSmallWindowModelCompactsBelowBudget() = runTest {
        prepare(context = 8_000)
        val original = history()
        // 切到 8k 小窗口模型：不 force 也要按超预算激进压缩，压到预算内保留最新目标。
        val result = compactor.compactIfNeeded(original, provider)
        assertTrue(result.compacted)
        assertSame(original.last(), result.messages.last())
        assertTrue(ContextTokenEstimator.estimate("", result.messages, emptyList()) < 7_200)
    }

    @Test
    fun summaryFailureRetriesWithConservativeParameters() = runTest {
        prepare()
        val reasoningArgs = Collections.synchronizedList(mutableListOf<String?>())
        val fastModeArgs = Collections.synchronizedList(mutableListOf<Boolean>())
        val calls = AtomicInteger(0)
        coEvery { provider.complete(any(), any(), any(), any(), any()) } answers {
            val call = calls.incrementAndGet()
            reasoningArgs.add(invocation.args[3] as String?)
            fastModeArgs.add(invocation.args[4] as Boolean)
            if (call == 1) throw IllegalStateException("HTTP 400: unknown parameter service_tier")
            AIResponse("Concise handoff", stopReason = "stop")
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        // history() 共 2 个摘要分块并行 + 1 次合并：某块首次失败→保守重试成功，其余正常。
        // 每次都不带 fastMode；只有保守重试连 reasoningEffort 都不发。并行下顺序不定，按集合断言。
        assertEquals(listOf(false, false, false, false), fastModeArgs.toList())
        assertEquals(listOf(null, "none", "none", "none"), reasoningArgs.sortedBy { it ?: "" })
        val summary = (result.messages[1] as AgentMessage.AssistantMessage).content
        assertEquals("Concise handoff", summary)
    }

    @Test
    fun allModelFailuresUseLocalFallbackWithExtractedFacts() = runTest {
        prepare()
        coEvery { provider.complete(any(), any(), any(), any(), any()) } throws
            IllegalStateException("HTTP 503: upstream unavailable")
        // answer 后再跟一条大消息，把 answer 顶进摘要材料（否则它属于保留段原文保留，
        // 不会出现在本地兜底摘要里）；保留段只剩最新 goal。
        val original = listOf(
            AgentMessage.UserMessage(id = "old", content = "修复 /home/user/project/Main.kt 的启动崩溃 " + "汉".repeat(20_000)),
            AgentMessage.AssistantMessage(id = "answer", content = "已定位到空指针。后续还要补单测。"),
            AgentMessage.UserMessage(id = "more", content = "汉".repeat(20_000)),
            AgentMessage.UserMessage(id = "goal", content = "continue the task")
        )
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertTrue(result.compacted)
        val summary = (result.messages[1] as AgentMessage.AssistantMessage).content
        assertTrue(summary.contains("本地兜底摘要"))
        assertTrue(summary.contains("/home/user/project/Main.kt"))
        assertTrue(summary.contains("已定位到空指针"))
        assertSame(original.last(), result.messages.last())
        // 每个分块首次+保守重试都失败才转本地，错误调用如实计数。
        coVerify(atLeast = 2) { records.record(any(), match { it.status == "error" }) }
    }

    @Test
    fun localFallbackDoesNotCommitOrMarkHistoryCompacted() = runTest {
        prepare()
        coEvery { provider.complete(any(), any(), any(), any(), any()) } throws
            IllegalStateException("HTTP 503: upstream unavailable")
        val rows = listOf(
            AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 50),
            AgentMessageRecord(id = "answer", sessionId = "session", role = MessageRole.ASSISTANT, content = "done", timestamp = 200),
            AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 250)
        )
        coEvery { messages.getCompactionCandidates("session") } returns rows
        val result = compactor.compactIfNeeded(history(), provider, sessionId = "session", force = true)
        // 模型摘要失败转本地兜底：内存态结果照样返回，但绝不落库标记原文已压缩，
        // 否则原文从回放/搜索/导航消失，等于压缩失败丢历史；下轮可重试模型摘要。
        assertTrue(result.compacted)
        val summary = (result.messages[1] as AgentMessage.AssistantMessage).content
        assertTrue(summary.contains("本地兜底摘要"))
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { persistence.invalidateHistory(any()) }
    }

    @Test
    fun singleOversizedMessageCompactsToSummaryPlusTruncatedCopy() = runTest {
        prepare()
        val original = listOf(AgentMessage.UserMessage(id = "only", content = "汉".repeat(30_000)))
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertTrue(result.compacted)
        assertEquals(3, result.messages.size)
        val tail = result.messages.last() as AgentMessage.UserMessage
        assertNotEquals("only", tail.id)
        assertTrue(tail.content.length < 30_000)
        assertTrue(ContextTokenEstimator.estimate("", result.messages, emptyList()) < 14_400)
    }

    @Test
    fun fixedOverheadFillingBudgetSkipsUselessSummaryWithoutFailureEvent() = runTest {
        prepare()
        // 固定开销（系统提示估算 2 万）已占满预算、对话只有约 3k：force 恢复路径
        // 也不跑注定无收益的摘要、不弹压缩失败，上层据固定开销超限报明确错误。
        val original = history(3_000)
        val events = mutableListOf<AgentEvent>()
        val result = compactor.compactIfNeeded(
            original, provider, sessionId = "fixed-full", force = true,
            systemPrompt = "汉".repeat(20_000), onEvent = { events.add(it) }
        )
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        assertTrue(events.none { it is AgentEvent.CompactionStarted })
        assertTrue(events.none { it is AgentEvent.CompactionFailed })
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }
    }

    @Test
    fun fallbackEntersBackoffAndManualBypassesIt() = runTest {
        prepare()
        var now = 0L
        compactor.clock = { now }
        val calls = AtomicInteger(0)
        coEvery { provider.complete(any(), any(), any(), any(), any()) } answers {
            calls.incrementAndGet()
            throw IllegalStateException("HTTP 503: upstream unavailable")
        }
        val original = history()
        val first = compactor.compactIfNeeded(original, provider, sessionId = "backoff", force = true)
        assertTrue(first.compacted)
        assertTrue((first.messages[1] as AgentMessage.AssistantMessage).content.contains("本地兜底摘要"))
        val callsAfterFirst = calls.get()
        assertTrue(callsAfterFirst > 0)
        assertEquals(1, compactor.backoff.failures("backoff"))

        // 冷却期内复用未落库的本地兜底摘要+保留段：不重试模型摘要、
        // 不重跑本地兜底、不弹压缩进度，新消息拼在摘要之后。
        val secondEvents = mutableListOf<AgentEvent>()
        val appended = original + AgentMessage.UserMessage(id = "next", content = "上下文是不是消失了")
        val second = compactor.compactIfNeeded(
            appended, provider, sessionId = "backoff", force = true,
            onEvent = { secondEvents.add(it) }
        )
        assertTrue(second.compacted)
        assertFalse(second.committed)
        assertEquals(callsAfterFirst, calls.get())
        assertEquals(1, compactor.backoff.failures("backoff"))
        assertTrue(secondEvents.none { it is AgentEvent.CompactionStarted })
        assertEquals(
            (first.messages[1] as AgentMessage.AssistantMessage).content,
            (second.messages[1] as AgentMessage.AssistantMessage).content
        )
        assertEquals("next", second.messages.last().id)

        // 手动压缩不受退避限制，立即重试模型摘要。
        val manual = compactor.compactIfNeeded(original, provider, sessionId = "backoff", force = true, manual = true)
        assertTrue(manual.compacted)
        assertTrue(calls.get() > callsAfterFirst)

        // 冷却到期后模型摘要成功，退避清零。
        now += CompactionBackoff.BASE_COOLDOWN_MS * 4
        coEvery { provider.complete(any(), any(), any(), any(), any()) } returns
            AIResponse("Concise handoff", stopReason = "stop")
        val recovered = compactor.compactIfNeeded(original, provider, sessionId = "backoff", force = true)
        assertTrue(recovered.compacted)
        assertEquals(0, compactor.backoff.failures("backoff"))
    }
}
