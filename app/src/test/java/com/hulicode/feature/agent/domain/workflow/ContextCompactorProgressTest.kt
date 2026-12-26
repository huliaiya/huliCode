package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.repository.LlmCallRecordRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * 上下文压缩进度事件：真实分块/token 进度、速度/ETA、完成摘要、本地兜底阶段与取消不落库。
 */
class ContextCompactorProgressTest {
    private val messages = mockk<MessageRepository>(relaxed = true)
    private val records = mockk<LlmCallRecordRepository>(relaxed = true)
    private val metadata = mockk<ModelMetadataSource>()
    private val prompts = mockk<SystemPromptProvider>()
    private val settings = mockk<AgentRuntimeSettings>()
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val provider = mockk<AIProvider>(relaxed = true)
    private val compactor = ContextCompactor(messages, metadata, prompts, records, settings, persistence)

    private var now = 0L
    private val events = mutableListOf<AgentEvent>()

    @Before
    fun setUp() {
        now = 0L
        events.clear()
        compactor.clock = { now }
    }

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

    private fun compactionRows() = listOf(
        AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 50),
        AgentMessageRecord(id = "answer", sessionId = "session", role = MessageRole.ASSISTANT, content = "done", timestamp = 200),
        AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 250)
    )

    @Test
    fun progressIsMonotonicAndCountsRealChunkTokens() = runTest {
        prepare()
        var requests = 0
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            requests++
            now += 1_000
            AIResponse("Concise handoff", stopReason = "stop")
        }
        val original = history(30_000)
        val result = compactor.compactIfNeeded(original, provider, force = true, onEvent = { events.add(it) })
        assertTrue(result.compacted)
        assertTrue("历史应拆成多块", requests >= 2)

        val started = events.filterIsInstance<AgentEvent.CompactionStarted>().single()
        assertEquals(original.size, started.messageCount)
        assertEquals("summary", started.model)
        assertEquals("provider", started.provider)

        val progress = events.filterIsInstance<AgentEvent.CompactionProgress>()
        assertTrue(progress.isNotEmpty())
        // percent 单调递增并在 DONE 到 100
        assertTrue(progress.zipWithNext().all { (a, b) -> a.percent <= b.percent })
        assertEquals(100, progress.last().percent)
        assertEquals(CompactionPhase.DONE, progress.last().phase)

        val phases = progress.map { it.phase }
        assertTrue(phases.indexOf(CompactionPhase.PREPARE) in 0 until phases.indexOf(CompactionPhase.SUMMARIZING))
        assertTrue(phases.indexOf(CompactionPhase.SUMMARIZING) < phases.indexOf(CompactionPhase.MERGING))
        assertTrue(phases.indexOf(CompactionPhase.MERGING) < phases.indexOf(CompactionPhase.DONE))

        // 分块开始/完成均有真实 token 与耗时
        val summarizing = progress.filter { it.phase == CompactionPhase.SUMMARIZING }
        val firstRunning = summarizing.first { ev ->
            ev.chunks.any { it.state == CompactionChunkState.RUNNING && it.tokens > 0 }
        }
        if (firstRunning.totalChunks > 1) {
            assertTrue(firstRunning.chunks.any { it.state == CompactionChunkState.QUEUED })
        }
        val doneChunks = summarizing.last().chunks.filter { it.state == CompactionChunkState.DONE }
        assertEquals(requests, doneChunks.size)
        assertTrue(doneChunks.all { it.tokens > 0 && it.elapsedMs > 0 })
        assertEquals(doneChunks.sumOf { it.tokens }, summarizing.last().processedTokens)
        assertTrue(progress.all { it.processedTokens <= it.totalTokens })
        assertEquals(summarizing.last().totalTokens, summarizing.last().processedTokens)

        // 第一块完成后的速度/ETA 按真实累计 token 与耗时计算
        val afterFirst = summarizing.first { it.processedChunks == 1 }
        assertTrue(afterFirst.processedTokens > 0)
        assertEquals(1_000L, afterFirst.elapsedMs)
        val expectedSpeed = afterFirst.processedTokens * 1000.0 / afterFirst.elapsedMs
        assertEquals(expectedSpeed, afterFirst.speedTokensPerSecond!!, 1e-6)
        val remaining = afterFirst.totalTokens - afterFirst.processedTokens
        assertTrue(remaining > 0)
        assertEquals((remaining * 1000.0 / expectedSpeed).toLong(), afterFirst.etaMs!!)

        // 完成事件在 DONE 进度之后、CompactionFinished 之前
        val completedIndex = events.indexOfFirst { it is AgentEvent.CompactionCompleted }
        val finishedIndex = events.indexOfFirst { it is AgentEvent.CompactionFinished }
        assertTrue(completedIndex in 0 until finishedIndex)
        assertTrue(events.none { it is AgentEvent.CompactionFailed || it is AgentEvent.CompactionCancelled })
    }

    @Test
    fun completedSummaryCarriesRealFieldsAndTruncatedPreview() = runTest {
        prepare()
        var requests = 0
        val longSummary = "Concise handoff " + "长".repeat(500)
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            requests++
            now += 750
            AIResponse(longSummary, stopReason = "stop")
        }
        val original = history(30_000)
        val result = compactor.compactIfNeeded(original, provider, force = true, onEvent = { events.add(it) })
        assertTrue(result.compacted)

        val completed = events.filterIsInstance<AgentEvent.CompactionCompleted>().single()
        val summary = completed.summary
        assertEquals(ContextTokenEstimator.estimate("", original, emptyList()), summary.originalTokens)
        assertEquals(ContextTokenEstimator.estimate("", result.messages, emptyList()), summary.compactedTokens)
        assertTrue(summary.compactedTokens < summary.originalTokens)
        assertEquals(now, summary.elapsedMs)
        assertFalse(summary.usedLocalFallback)
        assertEquals("summary", summary.model)
        assertEquals("provider", summary.provider)
        assertEquals(original.size, summary.messageCount)
        assertEquals(requests, summary.chunkCount)
        assertTrue(summary.summaryPreview.isNotEmpty())
        assertTrue(summary.summaryPreview.length <= COMPACTION_SUMMARY_PREVIEW_CHARS)
        val storedSummary = (result.messages[1] as AgentMessage.AssistantMessage).content
        assertEquals(compactionSummaryPreview(storedSummary), summary.summaryPreview)

        val done = events.filterIsInstance<AgentEvent.CompactionProgress>().last()
        assertEquals(CompactionPhase.DONE, done.phase)
        assertEquals(100, done.percent)
        assertEquals(summary.originalTokens, done.originalTokens)
        assertEquals(summary.compactedTokens, done.compactedTokens)
        assertEquals(summary.elapsedMs, done.elapsedMs)
        assertEquals(summary.chunkCount, requests)
    }

    @Test
    fun modelFailureEmitsLocalFallbackPhaseAndMarksSummary() = runTest {
        prepare()
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            now += 500
            throw IllegalStateException("HTTP 503")
        }
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, force = true, onEvent = { events.add(it) })
        assertTrue(result.compacted)

        val progress = events.filterIsInstance<AgentEvent.CompactionProgress>()
        assertTrue(progress.zipWithNext().all { (a, b) -> a.percent <= b.percent })
        val fallback = progress.filter { it.phase == CompactionPhase.LOCAL_FALLBACK }
        assertTrue(fallback.isNotEmpty())
        assertTrue(fallback.any { it.detail?.contains("已降级本地兜底摘要") == true })
        // 模型失败重试真实反映为分块 FAILED_RETRY；本地兜底完成时已处理 token 与总数对齐
        val retryStates = progress.flatMap { it.chunks }.map { it.state }
        assertTrue(retryStates.contains(CompactionChunkState.FAILED_RETRY))
        assertTrue(progress.last().totalTokens > 0)
        assertEquals(progress.last().totalTokens, progress.last().processedTokens)
        assertTrue(progress.filter { it.phase == CompactionPhase.SUMMARIZING }.all { it.percent <= 95 })
        assertEquals(CompactionPhase.DONE, progress.last().phase)
        assertEquals(100, progress.last().percent)

        val summary = events.filterIsInstance<AgentEvent.CompactionCompleted>().single().summary
        assertTrue(summary.usedLocalFallback)
        assertTrue(summary.summaryPreview.contains("本地兜底摘要"))
        assertTrue(events.none { it is AgentEvent.CompactionFailed })
    }

    @Test
    fun tooManyBlocksEmitsLocalFallbackWithoutModelCalls() = runTest {
        prepare(2_000)
        val original = history(100_000)
        val result = compactor.compactIfNeeded(original, provider, force = true, onEvent = { events.add(it) })
        assertTrue(result.compacted)
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any(), any()) }

        val fallback = events.filterIsInstance<AgentEvent.CompactionProgress>()
            .last { it.phase == CompactionPhase.LOCAL_FALLBACK }
        assertTrue(fallback.detail!!.contains("已降级本地兜底摘要"))
        val summary = events.filterIsInstance<AgentEvent.CompactionCompleted>().single().summary
        assertTrue(summary.usedLocalFallback)
        assertEquals(0, summary.chunkCount)
    }

    @Test
    fun noProgressWarningOnlyAfterThreshold() = runTest {
        prepare()
        var call = 0
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            call++
            now += if (call == 1) 10_000 else 25_000
            throw IllegalStateException("HTTP 503")
        }
        val result = compactor.compactIfNeeded(history(), provider, force = true, onEvent = { events.add(it) })
        assertTrue(result.compacted)

        val progress = events.filterIsInstance<AgentEvent.CompactionProgress>()
        // 10 秒（< 30 秒阈值）：有失败重试说明但没有无进展 warning
        val firstRetry = progress.first { it.detail?.contains("第 1 次尝试失败") == true }
        assertFalse(firstRetry.detail!!.contains("无进展"))
        // 累计 35 秒（>= 30 秒阈值）：重试事件附带 warning
        val secondRetry = progress.first { it.detail?.contains("第 2 次尝试失败") == true }
        assertTrue(secondRetry.detail!!.contains("已 35 秒无进展，正在重试"))
        // 降级本地兜底：warning 切换为已降级文案
        val fallback = progress.last { it.phase == CompactionPhase.LOCAL_FALLBACK }
        assertTrue(fallback.detail!!.contains("已 35 秒无进展，已降级本地摘要"))
        assertEquals(30_000L, COMPACTION_NO_PROGRESS_WARN_MS)
    }

    @Test
    fun thrownCancellationPropagatesAndEmitsCancelledWithoutCommit() = runTest {
        prepare()
        coEvery { messages.getCompactionCandidates("session") } returns compactionRows()
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            now += 1_500
            throw CancellationException("cancelled by user")
        }
        val original = history()
        val snapshot = original.toList()
        try {
            compactor.compactIfNeeded(original, provider, sessionId = "session", force = true, onEvent = { events.add(it) })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            // expected
        }
        val cancelled = events.filterIsInstance<AgentEvent.CompactionCancelled>().single()
        assertEquals(1_500L, cancelled.elapsedMs)
        val cancelledProgress = events.filterIsInstance<AgentEvent.CompactionProgress>()
            .last { it.phase == CompactionPhase.CANCELLED }
        assertEquals(1_500L, cancelledProgress.elapsedMs)
        assertTrue(events.none { it is AgentEvent.CompactionCompleted || it is AgentEvent.CompactionFailed })
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { persistence.invalidateHistory(any()) }
        assertEquals(snapshot, original)
    }

    @Test
    fun cancellationBeforeRetryStopsLoopWithoutCommit() = runTest {
        prepare()
        coEvery { messages.getCompactionCandidates("session") } returns compactionRows()
        var calls = 0
        var compactorJob: Job? = null
        coEvery { provider.complete(any(), any(), any(), any(), any()) } coAnswers {
            calls++
            now += 1_000
            compactorJob?.cancel()
            throw IllegalStateException("HTTP 503")
        }
        val job = launch {
            try {
                compactor.compactIfNeeded(history(), provider, sessionId = "session", force = true, onEvent = { events.add(it) })
            } catch (_: CancellationException) {
                // expected
            }
        }
        compactorJob = job
        job.join()

        // 分块循环在下一次尝试前 ensureActive，不再发第二次模型调用
        assertEquals(1, calls)
        assertEquals(1_000L, events.filterIsInstance<AgentEvent.CompactionCancelled>().single().elapsedMs)
        assertTrue(events.any { it is AgentEvent.CompactionProgress && it.phase == CompactionPhase.CANCELLED })
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { persistence.invalidateHistory(any()) }
        coVerify(exactly = 1) { records.record(any(), match { it.status == "error" }) }
    }

    @Test
    fun summaryPreviewClampsLengthAndWhitespace() {
        val text = "  第一行\n\n第二行  " + "长".repeat(500)
        val preview = compactionSummaryPreview(text, maxChars = 20)
        assertEquals(20, preview.length)
        assertTrue(preview.startsWith("第一行 第二行"))
        assertEquals("", compactionSummaryPreview("   \n ", maxChars = 20))
        assertTrue(compactionSummaryPreview("长".repeat(500)).length == COMPACTION_SUMMARY_PREVIEW_CHARS)
    }
}
