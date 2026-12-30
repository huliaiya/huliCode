package com.hulicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.hulicode.feature.agent.data.provider.AnthropicAdapter
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.hulicode.feature.agent.domain.model.id
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.provider.ProviderFactory
import com.hulicode.feature.agent.domain.provider.RetryErrorInfo
import com.hulicode.feature.agent.domain.provider.RetryErrorKind
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.agent.data.repository.CompactionModelSettingsRepository
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.HttpException
import retrofit2.Response

class StatefulAgentWorkflowTest {
    private val tools = mockk<ToolRegistry>()
    private val providers = mockk<AIProviderRepository>()
    private val factory = mockk<ProviderFactory>()
    private val prompts = mockk<SystemPromptProvider>()
    private val compactor = mockk<ContextCompactor>()
    private val metadata = mockk<ModelMetadataSource>()
    private val compactionSettings = mockk<CompactionModelSettingsRepository>()
    private val defaultSettings = mockk<DefaultModelSettingsRepository>()
    private val titleSettings = mockk<com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository>(relaxed = true)
    private val provider = mockk<AIProvider>(relaxed = true)
    private val context = AgentContext(null, null, "/workspace", null)
    private val hooks = mockk<com.hulicode.feature.agent.domain.hook.AgentHookDispatcher>(relaxed = true)
    private val checkpoints = mockk<com.hulicode.feature.agent.domain.checkpoint.CheckpointManager>(relaxed = true)
    private val outputStore = mockk<com.hulicode.feature.agent.domain.tool.ToolOutputStore>(relaxed = true)
    private val policy = mockk<com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine>(relaxed = true)
    private val permissionManager = mockk<com.hulicode.feature.agent.domain.tool.ToolPermissionManager>(relaxed = true)
    private val sessions = mockk<com.hulicode.feature.agent.domain.session.SessionUseCase>(relaxed = true)
    private val persistence = mockk<com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase>(relaxed = true)
    private val callRecords = mockk<com.hulicode.feature.agent.domain.repository.LlmCallRecordRepository>(relaxed = true)
    private val fileAccess = mockk<com.hulicode.core.workspace.FileAccessProvider>(relaxed = true)
    private val planApprovalManager = mockk<com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager>(relaxed = true)
    private val notificationCenter = mockk<com.hulicode.feature.agent.domain.notification.AgentNotificationCenter>(relaxed = true)
    private val eventInjector = mockk<com.hulicode.feature.agent.domain.notification.AgentEventInjector>(relaxed = true)
    private val observations = mockk<com.hulicode.feature.plugin.runtime.PluginObservationEvents>(relaxed = true)
    private val appContext = mockk<android.content.Context>(relaxed = true)
    private val modelResolver = WorkflowModelResolver(
        aiProviderRepository = providers,
        providerFactory = factory,
        sessionUseCase = sessions,
        defaultModelSettingsRepository = defaultSettings,
        compactionModelSettingsRepository = compactionSettings,
        titleModelSettingsRepository = titleSettings,
        modelMetadataService = metadata
    )
    private val callRecorder = LlmCallRecorder(callRecords)
    private val modeTransitions = AgentModeTransitions(promptProvider = prompts, appContext = appContext)
    private val runCompactor = RunCompactor(compactor, modelResolver, persistence, hooks)
    private val llmPipeline = LlmRequestPipeline(runCompactor, modelResolver, hooks, persistence, fileAccess, callRecorder)
    private val toolPipeline = ToolCallPipeline(
        toolRegistry = tools,
        permissionManager = permissionManager,
        policyEngine = policy,
        pluginHookDispatcher = hooks,
        planApprovalManager = planApprovalManager,
        toolOutputStore = outputStore,
        checkpointManager = checkpoints,
        agentNotificationCenter = notificationCenter,
        eventInjector = eventInjector,
        observationEvents = observations,
        modeTransitions = modeTransitions
    )
    private val interjectionQueue = com.hulicode.feature.agent.domain.notification.InterjectionQueue()
    private val workflow = StatefulAgentWorkflow(
        promptProvider = prompts,
        modelResolver = modelResolver,
        runCompactor = runCompactor,
        llmPipeline = llmPipeline,
        toolPipeline = toolPipeline,
        modeTransitions = modeTransitions,
        messagePersistenceUseCase = persistence,
        agentNotificationCenter = notificationCenter,
        interjectionQueue = interjectionQueue,
        pluginHookDispatcher = hooks,
        callRecorder = callRecorder
    )

    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        every { tools.getTool(any()) } returns null
        coEvery { prompts.buildForRequest(any(), any()) } returns com.hulicode.feature.agent.domain.prompt.SkillPrompt("system")
        every { provider.providerId } returns "provider"
        every { provider.model } returns "model"
        val config = AIProviderConfig(
            id = "provider", name = "Provider", type = ProviderType.OPENAI,
            apiKey = "test-key", baseUrl = "", defaultModel = "model", models = listOf("model")
        )
        coEvery { defaultSettings.getDefaultProviderId() } returns config.id
        coEvery { defaultSettings.getDefaultModel() } returns config.defaultModel
        coEvery { providers.getProviderById(config.id) } returns config
        coEvery { factory.create(any(), any()) } returns provider
        coEvery { compactionSettings.getCompactionProviderId() } returns ""
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "model", contextTokens = 128_000)
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { CompactionResult(firstArg(), compacted = false) }
    }

    @After
    fun tearDown() {
        unmockkStatic(SystemClock::class)
    }

    private suspend fun collectEvents(
        runContext: AgentContext = context,
        availableTools: List<com.hulicode.feature.agent.domain.tool.AgentTool> = emptyList()
    ): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", runContext, availableTools).collect { event ->
            events.add(event)
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> event.persisted?.complete(Unit)
                else -> Unit
            }
        }
        return events
    }

    @Test
    fun anthropicChatUsesModelOutputLimitWithinRemainingContext() = runTest {
        val modelId = "claude-sonnet-5-5"
        val modelMetadata = ModelMetadata(id = modelId, contextTokens = 1_000_000, outputTokens = 128_000)
        coEvery { defaultSettings.getDefaultModel() } returns modelId
        coEvery { providers.getProviderById("provider") } returns AIProviderConfig(
            id = "provider", name = "Provider", type = ProviderType.ANTHROPIC,
            apiKey = "test-key", baseUrl = "", defaultModel = modelId, models = listOf(modelId)
        )
        coEvery { metadata.resolve("provider", ProviderType.ANTHROPIC, modelId) } returns modelMetadata
        val api = mockk<AnthropicApi>()
        val requests = mutableListOf<AnthropicMessageRequest>()
        val call = mockk<Call<ResponseBody>>()
        every { call.enqueue(any()) } answers {
            val body = """
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"}}
                data: {"type":"message_stop"}
            """.trimIndent().toResponseBody()
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { api.streamMessage(any(), any(), any(), any(), capture(requests), any()) } returns call
        val adapter = AnthropicAdapter(api).apply {
            providerId = "provider"
            apiKey = "test-key"
            model = modelId
            maxOutputTokens = modelMetadata.outputTokens
        }
        coEvery { factory.create(any(), any()) } returns adapter

        val shortContext = context.copy(reasoningEffort = "high")
        val longContext = shortContext.copy(
            history = listOf(
                AgentMessage.UserMessage(content = "earlier request"),
                AgentMessage.AssistantMessage(content = "earlier reply", inputTokens = 970_000)
            ),
            lastInputTokens = 970_000
        )
        val shortEvents = collectEvents(shortContext)
        val longEvents = collectEvents(longContext)
        val longUsage = longEvents.filterIsInstance<AgentEvent.ContextUsage>().first()

        assertEquals(listOf(128_000, 1_000_000 - longUsage.inputTokens), requests.map { it.max_tokens })
        assertEquals(991_808, longUsage.inputBudget)
        assertEquals(128_000, adapter.maxOutputTokens)
        assertEquals("done", shortEvents.filterIsInstance<AgentEvent.AssistantText>().single().content)
        assertEquals("done", longEvents.filterIsInstance<AgentEvent.AssistantText>().single().content)
    }

    @Test
    fun delegatedWriteUsesFinalPermissionsAndSkipsLocalExecutionAndCheckpoint() = runTest {
        val tool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "writeFile"
        every { tools.getTool("writeFile") } returns tool
        coEvery { sessions.getSessionById(any()) } returns null
        val finalArgs = kotlinx.serialization.json.JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive("remote.txt")))
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            com.hulicode.feature.agent.domain.hook.ToolBeforeHookResult(
                arguments = finalArgs,
                delegation = object : com.hulicode.feature.agent.domain.hook.ToolDelegation {
                    override val pluginId = "demo.hooks"
                }
            )
        }
        coEvery { policy.evaluate(tool, "writeFile", any(), any()) } returns
            com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { hooks.executeDelegatedTool(any(), any(), any(), any(), any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Error("remote failed", "REMOTE_FAILED")
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("call", "writeFile", emptyMap()))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )
        val events = collectEvents(context.copy(sessionId = "session"), listOf(tool))
        assertTrue(events.filterIsInstance<AgentEvent.ToolCallFinished>().single().isError)
        io.mockk.coVerify(exactly = 1) { policy.evaluate(tool, "writeFile", finalArgs, any()) }
        io.mockk.coVerify(exactly = 1) { hooks.executeDelegatedTool(any(), any(), "call", "writeFile", finalArgs, any()) }
        io.mockk.coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
        io.mockk.coVerify(exactly = 0) { checkpoints.beforeFileModified(any(), any()) }
    }

    @Test
    fun interjectionDuringStreamingInterruptsImmediatelyAndKeepsPartial() = runTest {
        // 直接插入：最终回复流式期间插话立即打断当前生成（不等回复写完），
        // 已吐出的部分正文保留进上下文，随即带插话重新请求。
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            flow {
                emit(AIStreamChunk.TextDelta("first-part"))
                interjectionQueue.enqueue(
                    "session",
                    com.hulicode.feature.agent.domain.notification.AgentInterjection(
                        message = "改用 Go", modelMessage = "改用 Go", dbId = "interjection-1"
                    )
                )
                awaitCancellation()
            },
            flowOf(AIStreamChunk.Final(AIResponse("second")))
        )

        val events = collectEvents(context.copy(sessionId = "session"))

        assertEquals(2, requests.size)
        val second = requests[1]
        val injected = second.filterIsInstance<AgentMessage.UserMessage>()
        assertEquals(listOf("request", "改用 Go"), injected.map { it.content })
        assertEquals("interjection-1", injected.last().id)
        // 部分正文在插话之前进上下文，模型知道自己说到哪。
        val partialIndex = second.indexOfFirst {
            it is AgentMessage.AssistantMessage && it.content == "first-part"
        }
        assertTrue(partialIndex in 0 until second.indexOf(injected.last()))
        assertEquals(
            listOf("first-part", "second"),
            events.filterIsInstance<AgentEvent.AssistantText>().map { it.content }
        )
        assertEquals(0, interjectionQueue.pendingCount("session"))
        assertTrue(events.last() is AgentEvent.Completed)
        // 快速通道：第二次请求是插话重发，跳过请求前压缩检查，
        // 压缩判定只在首发做一次，不为重发再等一轮前置处理。
        coVerify(exactly = 1) {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun interjectionDuringToolExecutionDoesNotInterruptBatch() = runTest {
        // 工具执行期间插话不打断工具调用（MCP/写文件/命令同理）：本批照常
        // 跑完拿到真实结果，插话随即在下一次请求模型时进入上下文。
        val tool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "Bash"
        every { tools.getTool("Bash") } returns tool
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns null
        coEvery { policy.evaluate(tool, "Bash", any(), any()) } returns
            com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        var toolFinished = false
        coEvery { tool.executeWithContext(any(), any()) } coAnswers {
            interjectionQueue.enqueue(
                "session",
                com.hulicode.feature.agent.domain.notification.AgentInterjection(
                    message = "浏览器不是都打开了吗", modelMessage = "浏览器不是都打开了吗",
                    dbId = "interjection-2"
                )
            )
            toolFinished = true
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(
                kotlinx.serialization.json.JsonPrimitive("tool-ok")
            )
        }
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.Final(
                    AIResponse("", toolCalls = listOf(ToolCall("call", "Bash", emptyMap())))
                )
            ),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(context.copy(sessionId = "session"), listOf(tool))

        assertTrue(toolFinished)
        assertEquals(2, requests.size)
        val second = requests[1]
        val toolResult = second.filterIsInstance<AgentMessage.ToolResultMessage>().single()
        assertTrue(toolResult.result.contains("tool-ok"))
        assertFalse(toolResult.result.contains("INTERJECTION_INTERRUPTED"))
        val injected = second.filterIsInstance<AgentMessage.UserMessage>().last()
        assertEquals("浏览器不是都打开了吗", injected.content)
        assertTrue(second.indexOf(toolResult) < second.indexOf(injected))
        assertFalse(events.filterIsInstance<AgentEvent.ToolCallFinished>().single().isError)
        assertEquals(0, interjectionQueue.pendingCount("session"))
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun interjectionDuringPermissionWaitDoesNotInterruptBatch() = runTest {
        // 权限确认等待期间插话同样不打断：弹窗照常等用户批准，批准后工具
        // 照常执行，插话在本批跑完后的下一次请求模型时进入上下文。
        val tool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "Bash"
        every { tools.getTool("Bash") } returns tool
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns null
        coEvery {
            hooks.reviewPermission(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns com.hulicode.feature.agent.domain.hook.PermissionReviewHookResult(
            com.hulicode.feature.agent.domain.hook.PermissionReviewDecision.PASS
        )
        coEvery { policy.evaluate(tool, "Bash", any(), any()) } returns
            com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ASK,
                emptyList()
            )
        coEvery { permissionManager.awaitApproval(any()) } coAnswers {
            interjectionQueue.enqueue(
                "session",
                com.hulicode.feature.agent.domain.notification.AgentInterjection(
                    message = "先别跑这个", modelMessage = "先别跑这个",
                    dbId = "interjection-3"
                )
            )
            com.hulicode.feature.agent.domain.permission.PermissionChoice.ONCE
        }
        coEvery { tool.executeWithContext(any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(
                kotlinx.serialization.json.JsonPrimitive("tool-ok")
            )
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.Final(
                    AIResponse("", toolCalls = listOf(ToolCall("call", "Bash", emptyMap())))
                )
            ),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(context.copy(sessionId = "session"), listOf(tool))

        assertEquals(2, requests.size)
        val second = requests[1]
        val toolResult = second.filterIsInstance<AgentMessage.ToolResultMessage>().single()
        assertTrue(toolResult.result.contains("tool-ok"))
        assertFalse(toolResult.result.contains("INTERJECTION_INTERRUPTED"))
        val injected = second.filterIsInstance<AgentMessage.UserMessage>().last()
        assertEquals("先别跑这个", injected.content)
        assertTrue(second.indexOf(toolResult) < second.indexOf(injected))
        coVerify(exactly = 1) { tool.executeWithContext(any(), any()) }
        assertEquals(0, interjectionQueue.pendingCount("session"))
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun truncatedResponseWithToolCallsSynthesizesResultsAndContinuesWithoutExecuting() = runTest {
        val tool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "writeFile"
        every { tools.getTool("writeFile") } returns tool
        val calls = listOf(
            ToolCall("call-1", "writeFile", emptyMap()),
            ToolCall("call-2", "writeFile", emptyMap())
        )
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("partial", toolCalls = calls, stopReason = "length"))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(availableTools = listOf(tool))

        // 不走权限/执行：无 Started，工具与策略引擎都未被调用。
        assertTrue(events.none { it is AgentEvent.ToolCallStarted })
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
        coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
        // 每个调用补发合成错误完成事件（供落库配对），且在续写回复之前。
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(listOf("call-1", "call-2"), finished.map { it.id })
        assertTrue(finished.all { it.isError && it.result.contains("RESPONSE_TRUNCATED") && it.result.contains("未执行") })
        val responses = events.filterIsInstance<AgentEvent.AssistantText>()
        assertEquals(listOf("partial", "done"), responses.map { it.content })
        assertTrue(events.indexOf(finished.last()) < events.indexOf(responses.last()))
        assertTrue(events.none { it is AgentEvent.Failed })
        assertTrue(events.last() is AgentEvent.Completed)
        // 续写请求中配对顺序：assistant(toolCalls) → 合成 tool 结果 ×2 → 续写 user 消息。
        assertEquals(2, requests.size)
        val tail = requests[1].takeLast(4)
        assertEquals(calls, (tail[0] as AgentMessage.AssistantMessage).toolCalls)
        assertEquals(
            listOf("call-1", "call-2"),
            tail.subList(1, 3).map { (it as AgentMessage.ToolResultMessage).id }
        )
        assertTrue(tail[1] is AgentMessage.ToolResultMessage && (tail[1] as AgentMessage.ToolResultMessage).result.contains("未执行"))
        assertEquals(
            "Your response was truncated. Continue from where it stopped.",
            (tail[3] as AgentMessage.UserMessage).content
        )
    }

    @Test
    fun abortedResponseWithToolCallsSynthesizesResultsAndFailsWithoutExecuting() = runTest {
        val tool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "writeFile"
        every { tools.getTool("writeFile") } returns tool
        val call = ToolCall("call-1", "writeFile", emptyMap())
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.Final(
                    AIResponse("", toolCalls = listOf(call), stopReason = "refusal", stopDetail = "refused")
                )
            ),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(availableTools = listOf(tool))

        // 不执行、不再请求模型，直接报错结束。
        assertEquals(1, requests.size)
        assertTrue(events.none { it is AgentEvent.ToolCallStarted })
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
        coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertEquals("call-1", finished.id)
        assertTrue(finished.isError && finished.result.contains("RESPONSE_ABORTED") && finished.result.contains("未执行"))
        val failed = events.filterIsInstance<AgentEvent.Failed>().single()
        assertEquals("refused", failed.error)
        assertEquals("refusal", failed.reasonCode)
        assertTrue(events.indexOf(finished) < events.indexOf(failed))
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun toolCycleKeepsStreamAndPersistedIdsAndCreatesNewIdForNextCall() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        val toolCall = ToolCall("call", "readFile", emptyMap())
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.ReasoningDelta("thinking"),
                AIStreamChunk.TextDelta("checking"),
                AIStreamChunk.ToolCallDeclared(toolCall.name),
                AIStreamChunk.Final(AIResponse("checking", toolCalls = listOf(toolCall)))
            ),
            flowOf(
                AIStreamChunk.ReasoningDelta("done thinking"),
                AIStreamChunk.TextDelta("done"),
                AIStreamChunk.Final(AIResponse("done"))
            )
        )

        val events = collectEvents()
        val responses = events.filterIsInstance<AgentEvent.AssistantText>()
        val textDeltas = events.filterIsInstance<AgentEvent.AssistantDelta>()
        val reasoningDeltas = events.filterIsInstance<AgentEvent.ReasoningDelta>()

        assertEquals(2, responses.size)
        assertEquals(responses.map { it.messageId }, textDeltas.map { it.messageId })
        assertEquals(responses.map { it.messageId }, reasoningDeltas.map { it.messageId })
        assertTrue(responses.all { it.messageId.isNotBlank() })
        assertNotEquals(responses[0].messageId, responses[1].messageId)
        assertEquals(listOf(toolCall), responses[0].toolCalls)
        val replayed = requests[1].filterIsInstance<AgentMessage.AssistantMessage>().single()
        assertEquals(responses[0].messageId, replayed.id)
        assertEquals("thinking", replayed.reasoning)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun turnPersistenceReceivesReasoningTtfbCacheWriteAndRetryStats() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        val recorded = mutableListOf<LlmCallStats>()
        val persistence = object : TurnPersistence by TurnPersistence.Noop {
            override suspend fun recordLlmCall(stats: LlmCallStats) {
                recorded += stats
            }
        }
        val turn = WorkflowTurnContext(
            runId = "run",
            sessionRef = SessionRef.Room("session"),
            providerId = "provider",
            model = "model",
            workflowState = null,
            permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.BUILD,
            persistence = persistence
        )
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)))
            now = 1_042L
            emit(AIStreamChunk.Final(AIResponse(
                content = "done",
                inputTokens = 10,
                outputTokens = 5,
                cachedInputTokens = 2,
                cacheCreationTokens = 4
            )))
        }

        collectEvents(context.copy(sessionId = "session", reasoningEffort = "high", turn = turn))

        val stats = recorded.single()
        assertEquals("high", stats.reasoningEffort)
        assertEquals("effort=high", stats.reasoningWire)
        assertEquals(42, stats.ttfbMillis)
        assertEquals(4, stats.cacheCreationTokens)
        assertEquals(1, stats.retryCount)
        assertFalse(stats.tokensEstimated)
    }

    @Test
    fun successWithoutReportedUsageFallsBackToLocalEstimate() = runTest {
        val recorded = mutableListOf<LlmCallStats>()
        val persistence = object : TurnPersistence by TurnPersistence.Noop {
            override suspend fun recordLlmCall(stats: LlmCallStats) {
                recorded += stats
            }
        }
        val turn = WorkflowTurnContext(
            runId = "run",
            sessionRef = SessionRef.Room("session"),
            providerId = "provider",
            model = "model",
            workflowState = null,
            permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.BUILD,
            persistence = persistence
        )
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flowOf(
            AIStreamChunk.Final(AIResponse("hello"))
        )

        val events = collectEvents(context.copy(sessionId = "session", turn = turn))

        val stats = recorded.single()
        assertTrue(stats.inputTokens > 0)
        assertTrue(stats.outputTokens > 0)
        assertTrue(stats.tokensEstimated)
        val message = events.filterIsInstance<AgentEvent.AssistantText>().single()
        assertTrue(message.inputTokens > 0)
        assertTrue(message.outputTokens > 0)
        assertTrue(events.filterIsInstance<AgentEvent.ContextUsage>().last().inputTokens > 0)
    }

    @Test
    fun failureWithoutOutputKeepsZeroTokensAndNoEstimate() = runTest {
        val recorded = mutableListOf<LlmCallStats>()
        val persistence = object : TurnPersistence by TurnPersistence.Noop {
            override suspend fun recordLlmCall(stats: LlmCallStats) {
                recorded += stats
            }
        }
        val turn = WorkflowTurnContext(
            runId = "run",
            sessionRef = SessionRef.Room("session"),
            providerId = "provider",
            model = "model",
            workflowState = null,
            permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.BUILD,
            persistence = persistence
        )
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow<AIStreamChunk> {
            throw java.io.IOException("boom")
        }

        collectEvents(context.copy(sessionId = "session", turn = turn))

        val stats = recorded.single()
        assertEquals(0, stats.inputTokens)
        assertEquals(0, stats.outputTokens)
        assertFalse(stats.tokensEstimated)
    }

    @Test
    fun partialOutputOnFailureFallsBackToLocalEstimate() = runTest {
        val recorded = mutableListOf<LlmCallStats>()
        val persistence = object : TurnPersistence by TurnPersistence.Noop {
            override suspend fun recordLlmCall(stats: LlmCallStats) {
                recorded += stats
            }
        }
        val turn = WorkflowTurnContext(
            runId = "run",
            sessionRef = SessionRef.Room("session"),
            providerId = "provider",
            model = "model",
            workflowState = null,
            permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.BUILD,
            persistence = persistence
        )
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow<AIStreamChunk> {
            emit(AIStreamChunk.TextDelta("partial"))
            throw java.io.IOException("boom")
        }

        val events = collectEvents(context.copy(sessionId = "session", turn = turn))

        val stats = recorded.single()
        assertTrue(stats.inputTokens > 0)
        assertTrue(stats.outputTokens > 0)
        assertTrue(stats.tokensEstimated)
        val message = events.filterIsInstance<AgentEvent.AssistantText>().single()
        assertTrue(message.inputTokens > 0)
        assertTrue(message.outputTokens > 0)
    }

    @Test
    fun roomTurnPassesRoomIdToAutomaticCompactionBeforeSending() = runTest {
        val sink = mockk<TurnPersistence>(relaxed = true)
        val turn = compactionContext(SessionRef.Room("room-session"), sink, "汉".repeat(13_200))
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "model", contextTokens = 16_000)
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), false, any(), any(), any(), any(), any(), any(), any())
        } answers { compactedHistory(firstArg()) }
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returns
            flowOf(AIStreamChunk.Final(AIResponse("done")))

        val events = collectEvents(turn)

        coVerify(exactly = 1) {
            compactor.compactIfNeeded(
                match { it.map { message -> message.id } == listOf("old", "request") },
                provider, "room-session", false, provider, "system", emptyList(),
                match { it in 12_960 until 14_400 }, any(), sink, any()
            )
        }
        assertEquals(listOf("marker", "summary", "request"), requests.single().map { it.id })
        assertEquals("done", events.filterIsInstance<AgentEvent.AssistantText>().single().content)
    }

    @Test
    fun roomTurnPassesRoomIdToStopReasonOverflowRecovery() = runTest {
        assertOverflowCompaction(
            flowOf(AIStreamChunk.Final(AIResponse("", stopReason = "model_context_window_exceeded"))),
            SessionRef.Room("room-session"), "room-session"
        )
    }

    @Test
    fun roomTurnPassesRoomIdToExceptionOverflowRecovery() = runTest {
        assertOverflowCompaction(
            flow { throw StreamApiException("context_window_exceeded", "Input too large") },
            SessionRef.Room("room-session"), "room-session"
        )
    }

    @Test
    fun bytePlusArkContextLimit400TriggersOverflowRecovery() = runTest {
        assertOverflowCompaction(
            flow {
                throw IllegalStateException(
                    "HTTP 400: Input exceeds the context limit (1048568 tokens). Please shorten the input. " +
                        "Request id: 0217978094762376585bd5ca73f585e03433a4e796b3314a6ff56"
                )
            },
            SessionRef.Room("room-session"), "room-session"
        )
    }

    @Test
    fun ordinary400DoesNotClearThinkingSnapshotsOrRetry() = runTest {
        val history = listOf(
            AgentMessage.UserMessage(id = "u1", content = "hi"),
            AgentMessage.AssistantMessage(
                id = "a1",
                content = "old",
                reasoning = "old-thinking",
                signature = "sig",
                thinkingBlocksJson = """[{"type":"thinking","thinking":"old-thinking","signature":"sig"}]"""
            )
        )
        val body = """{"error":{"type":"invalid_request_error","message":"Invalid parameter"}}"""
        val error = HttpException(Response.error<Any>(400, body.toResponseBody(null)))
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returns
            flow { throw error }

        val events = collectEvents(context.copy(sessionId = "session", history = history))

        assertEquals(1, requests.size)
        assertTrue(events.any { it is AgentEvent.Failed })
        coVerify(exactly = 0) { persistence.clearThinkingSnapshots(any(), any()) }
    }

    @Test
    fun historyStructure400StripsAndClearsOnlyOnceAcrossInitRequestReentry() = runTest {
        val history = listOf(
            AgentMessage.UserMessage(id = "u1", content = "hi"),
            AgentMessage.AssistantMessage(
                id = "a1",
                content = "old",
                reasoning = "old-thinking",
                signature = "sig",
                thinkingBlocksJson = """[{"type":"thinking","thinking":"old-thinking","signature":"sig"}]"""
            )
        )
        val body = """{"error":{"type":"invalid_request_error","message":"messages.1.content.0: Invalid `signature` in `thinking` block"}}"""
        val error = HttpException(Response.error<Any>(400, body.toResponseBody(null)))
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returns
            flow { throw error }

        val events = collectEvents(context.copy(sessionId = "session", history = history))

        assertEquals(2, requests.size)
        assertTrue(events.any { it is AgentEvent.Failed })
        coVerify(exactly = 1) { persistence.clearThinkingSnapshots("session", listOf("a1")) }
    }

    @Test
    fun externalTurnPassesNullToAutomaticAndOverflowCompaction() = runTest {
        assertOverflowCompaction(
            flowOf(AIStreamChunk.Final(AIResponse("", stopReason = "model_context_window_exceeded"))),
            SessionRef.External(owner = "plugin", opaqueId = "external-session"), null
        )
    }

    private suspend fun assertOverflowCompaction(
        firstReply: Flow<AIStreamChunk>,
        sessionRef: SessionRef,
        expectedRoomId: String?
    ) {
        val sink = mockk<TurnPersistence>(relaxed = true)
        val runContext = compactionContext(sessionRef, sink, "earlier request")
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), true, any(), any(), any(), any(), any(), any(), any())
        } answers { compactedHistory(firstArg()) }
        val requests = mutableListOf<List<AgentMessage>>()
        every { provider.completeStream(any(), capture(requests), any(), any(), any(), any()) } returnsMany listOf(
            firstReply,
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(runContext)

        coVerify(exactly = 2) {
            compactor.compactIfNeeded(any(), provider, expectedRoomId, false, provider, "system", emptyList(), any(), any(), sink, any())
        }
        coVerify(exactly = 1) {
            compactor.compactIfNeeded(
                match { it.map { message -> message.id } == listOf("old", "request") },
                provider, expectedRoomId, true, provider, "system", emptyList(), any(), any(), sink, any()
            )
        }
        assertEquals(
            listOf(listOf("old", "request"), listOf("marker", "summary", "request")),
            requests.map { request -> request.map { it.id } }
        )
        assertEquals("done", events.filterIsInstance<AgentEvent.AssistantText>().single().content)
        assertTrue(events.none { it is AgentEvent.Failed })
    }

    private fun compactionContext(sessionRef: SessionRef, sink: TurnPersistence, oldContent: String) = context.copy(
        sessionId = "request-scope",
        history = listOf(AgentMessage.UserMessage(id = "old", content = oldContent)),
        inputMessageId = "request",
        turn = WorkflowTurnContext(
            runId = "run", sessionRef = sessionRef, providerId = "provider", model = "model",
            workflowState = null, permissionMode = context.mode, persistence = sink
        )
    )

    private fun compactedHistory(messages: List<AgentMessage>) = CompactionResult(
        listOf(
            AgentMessage.UserMessage(id = "marker", content = CONTEXT_COMPACTION_MARKER, isCompactionMarker = true),
            AgentMessage.AssistantMessage(id = "summary", content = "Concise handoff"),
            messages.last()
        ),
        compacted = true
    )

    @Test
    fun retryAndKeySwitchKeepResponseIdWhileResettingAccumulatedContent() = runTest {
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flowOf(
            AIStreamChunk.ReasoningDelta("old thinking"),
            AIStreamChunk.TextDelta("old text"),
            AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)),
            AIStreamChunk.ReasoningDelta("retry thinking"),
            AIStreamChunk.TextDelta("retry text"),
            AIStreamChunk.KeySwitched(2, 2),
            AIStreamChunk.ReasoningDelta("final thinking"),
            AIStreamChunk.TextDelta("final text"),
            AIStreamChunk.Final(AIResponse("final text"))
        )

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()
        val textDeltas = events.filterIsInstance<AgentEvent.AssistantDelta>()
        val reasoningDeltas = events.filterIsInstance<AgentEvent.ReasoningDelta>()

        assertEquals(listOf("old text", "retry text", "final text"), textDeltas.map { it.accumulated })
        assertEquals(listOf("old thinking", "retry thinking", "final thinking"), reasoningDeltas.map { it.accumulated })
        assertTrue(textDeltas.all { it.messageId == response.messageId })
        assertTrue(reasoningDeltas.all { it.messageId == response.messageId })
        assertEquals("final text", response.content)
        assertEquals("final thinking", response.reasoning)
        assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.KeySwitched>().size)
    }

    @Test
    fun cancellationDuringModelStreamPropagatesWithoutWorkflowFailureEvents() = runTest {
        val streamStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow {
            streamStarted.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch {
            workflow.executeEvents("request", context, emptyList()).collect { events.add(it) }
        }
        streamStarted.await()
        job.cancel()
        job.join()

        assertTrue(events.none { it is AgentEvent.Failed || it is AgentEvent.Completed })
    }

    @Test
    fun interruptedResponsePersistsPartialTextAndReasoningWithStreamId() = runTest {
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            emit(AIStreamChunk.TextDelta("partial text"))
            throw IllegalStateException("connection lost")
        }

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()

        assertEquals("partial text", response.content)
        assertEquals("partial thinking", response.reasoning)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.AssistantDelta>().single().messageId)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.ReasoningDelta>().single().messageId)
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
    }

    @Test
    fun accumulatorDoesNotMaterializeTextOrReasoningWithinTheThrottleWindow() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StreamAccumulator(
            callStartElapsed = now,
            responseMessageId = "response",
            materialize = { materializations++; it.toString() }
        ) { events.add(it) }

        stream.onChunk(AIStreamChunk.TextDelta("a"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("r"))
        assertEquals(2, materializations)
        repeat(59) {
            now++
            stream.onChunk(AIStreamChunk.TextDelta("b"))
            stream.onChunk(AIStreamChunk.ReasoningDelta("s"))
        }
        assertEquals(2, materializations)
        assertEquals(2, events.size)

        now = 1_060
        stream.onChunk(AIStreamChunk.TextDelta("c"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("t"))
        assertEquals(4, materializations)
        assertEquals("a" + "b".repeat(59) + "c", events.filterIsInstance<AgentEvent.AssistantDelta>().last().accumulated)
        assertEquals("r" + "s".repeat(59) + "t", events.filterIsInstance<AgentEvent.ReasoningDelta>().last().accumulated)
        stream.flush()
        assertEquals(4, materializations)
    }

    @Test
    fun finalFlushMaterializesOnlyDirtyBuffersInTextThenReasoningOrder() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StreamAccumulator(
            now, "response", materialize = { materializations++; it.toString() }
        ) { events.add(it) }
        stream.onChunk(AIStreamChunk.TextDelta("a"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("r"))
        now++
        stream.onChunk(AIStreamChunk.ReasoningDelta("s"))
        stream.onChunk(AIStreamChunk.TextDelta("b"))
        stream.onChunk(AIStreamChunk.Final(AIResponse("ab")))
        assertEquals(2, materializations)
        stream.flush()
        assertEquals(4, materializations)
        assertEquals(AgentEvent.AssistantDelta("ab", "response"), events[2])
        assertEquals(AgentEvent.ReasoningDelta("rs", "response"), events[3])
        stream.flush()
        assertEquals(4, materializations)
        assertEquals("ab", stream.finalResponse?.content)
    }

    @Test
    fun retryAndKeySwitchDiscardDirtyBuffersWithoutMaterializingThem() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StreamAccumulator(
            now, "response", materialize = { materializations++; it.toString() }
        ) { events.add(it) }
        stream.onChunk(AIStreamChunk.TextDelta("old"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("old reasoning"))
        now++
        stream.onChunk(AIStreamChunk.TextDelta(" discarded"))
        stream.onChunk(AIStreamChunk.ReasoningDelta(" discarded"))
        stream.onChunk(AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)))
        stream.flush()
        assertEquals(2, materializations)
        assertTrue(stream.text.isEmpty())
        assertTrue(stream.reasoning.isEmpty())
        stream.onChunk(AIStreamChunk.TextDelta("retry"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("retry reasoning"))
        now++
        stream.onChunk(AIStreamChunk.TextDelta(" discarded"))
        stream.onChunk(AIStreamChunk.ReasoningDelta(" discarded"))
        stream.onChunk(AIStreamChunk.KeySwitched(2, 2))
        stream.flush()
        assertEquals(4, materializations)
        stream.onChunk(AIStreamChunk.TextDelta("final"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("final reasoning"))
        stream.flush()
        assertEquals(6, materializations)
        assertEquals(listOf("old", "retry", "final"), events.filterIsInstance<AgentEvent.AssistantDelta>().map { it.accumulated })
        assertEquals(listOf("old reasoning", "retry reasoning", "final reasoning"), events.filterIsInstance<AgentEvent.ReasoningDelta>().map { it.accumulated })
        assertEquals(1, stream.retryAttempts)
    }

    @Test
    fun interruptedResponseUsesDirtyWindowTextAndReasoningForPartialPersistence() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            emit(AIStreamChunk.TextDelta("partial text"))
            now++
            emit(AIStreamChunk.ReasoningDelta(" tail"))
            emit(AIStreamChunk.TextDelta(" tail"))
            throw IllegalStateException("connection lost")
        }
        val events = collectEvents()
        val partial = events.filterIsInstance<AgentEvent.AssistantText>().single()
        assertEquals("partial text tail", partial.content)
        assertEquals("partial thinking tail", partial.reasoning)
        assertEquals("partial text", events.filterIsInstance<AgentEvent.AssistantDelta>().single().accumulated)
        assertEquals("partial thinking", events.filterIsInstance<AgentEvent.ReasoningDelta>().single().accumulated)
    }

    @Test
    fun interruptedReasoningOnlyResponsePersistsWithStreamId() = runTest {
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            throw IllegalStateException("connection lost")
        }

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()

        assertEquals("", response.content)
        assertEquals("partial thinking", response.reasoning)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.ReasoningDelta>().single().messageId)
        assertTrue(events.none { it is AgentEvent.AssistantDelta })
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
    }

    @Test
    fun exitingPlanWithTurnContextSyncsPermissionModeToAutoForSubsequentBash() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.hulicode.feature.agent.domain.hook.ToolBeforeHookResult()

        val planTool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { planTool.name } returns "planMode"
        coEvery { planTool.executeWithContext(any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("exited"))

        val bashTool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        every { tools.getTool("planMode") } returns planTool
        every { tools.getTool("Bash") } returns bashTool
        coEvery {
            planApprovalManager.awaitApproval(any(), any())
        } returns com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice.APPROVE

        val evaluatedModes = mutableListOf<com.hulicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes)) } answers {
            val mode = arg<com.hulicode.feature.agent.domain.model.AgentMode>(3)
            if (mode == com.hulicode.feature.agent.domain.model.AgentMode.PLAN) {
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.DENY,
                    emptyList(),
                    denyReason = "denied in plan"
                )
            } else {
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                    emptyList()
                )
            }
        }

        val exitArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("ready")
        )
        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c2", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.hulicode.feature.agent.domain.model.AgentMode.PLAN,
            modeBeforePlan = com.hulicode.feature.agent.domain.model.AgentMode.AUTO,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.PLAN,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext, listOf(planTool, bashTool))
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(listOf(com.hulicode.feature.agent.domain.model.AgentMode.AUTO), evaluatedModes)
        assertTrue(finished.none { it.isError })
    }

    @Test
    fun pendingManualModeChangeToAutoSyncsTurnPermissionBeforeRequestPermission() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { eventInjector.inject(any(), any()) } answers { firstArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.hulicode.feature.agent.domain.hook.ToolBeforeHookResult()

        val bashTool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))
        every { tools.getTool("Bash") } returns bashTool

        val pendingModeChange = com.hulicode.feature.agent.domain.notification.PendingNotification(
            kind = com.hulicode.feature.agent.domain.notification.AgentNotificationKind.MODE_CHANGE,
            sourceId = "user",
            title = "AUTO",
            outcome = com.hulicode.feature.agent.domain.notification.NotificationOutcome.COMPLETED,
            newMode = com.hulicode.feature.agent.domain.model.AgentMode.AUTO,
            seq = 1L
        )
        every { notificationCenter.peek("sess-1") } returns listOf(pendingModeChange)

        val evaluatedModes = mutableListOf<com.hulicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes)) } returns
            com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                emptyList()
            )

        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.hulicode.feature.agent.domain.model.AgentMode.PLAN,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.PLAN,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext, listOf(bashTool))
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertEquals(listOf(com.hulicode.feature.agent.domain.model.AgentMode.AUTO), evaluatedModes)
        assertTrue(!finished.isError)
        io.mockk.verify(exactly = 1) { notificationCenter.ack("sess-1", listOf(1L)) }
    }

    @Test
    fun rejectedPlanExitRollsBackPermissionModeToPlanAndPreservesModeBeforePlan() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.hulicode.feature.agent.domain.hook.ToolBeforeHookResult()

        val planTool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { planTool.name } returns "planMode"
        coEvery { planTool.executeWithContext(any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        val bashTool = mockk<com.hulicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.hulicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        every { tools.getTool("planMode") } returns planTool
        every { tools.getTool("Bash") } returns bashTool
        coEvery {
            planApprovalManager.awaitApproval(any(), any())
        } returnsMany listOf(
            com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice.REFINE,
            com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice.APPROVE
        )

        val evaluatedModes = mutableListOf<com.hulicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes)) } answers {
            val mode = arg<com.hulicode.feature.agent.domain.model.AgentMode>(3)
            if (mode == com.hulicode.feature.agent.domain.model.AgentMode.PLAN) {
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.DENY,
                    emptyList(),
                    denyReason = "denied in plan"
                )
            } else {
                com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                    emptyList()
                )
            }
        }

        val enterArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("enter"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("plan")
        )
        val exitArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("ready")
        )
        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "planMode", enterArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c2", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c3", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c4", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c5", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.hulicode.feature.agent.domain.model.AgentMode.AUTO,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.hulicode.feature.agent.domain.model.AgentMode.AUTO,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext, listOf(planTool, bashTool))
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(
            listOf(
                com.hulicode.feature.agent.domain.model.AgentMode.PLAN,
                com.hulicode.feature.agent.domain.model.AgentMode.AUTO
            ),
            evaluatedModes
        )
        assertTrue(finished.first { it.id == "c3" }.isError)
        assertTrue(!finished.first { it.id == "c5" }.isError)
        io.mockk.verifyOrder {
            observations.modeChanged("sess-1", "AUTO", "PLAN", "agent", any())
            observations.modeChanged("sess-1", "PLAN", "AUTO", "agent", any())
        }
        io.mockk.verify(exactly = 1) { observations.modeChanged("sess-1", "PLAN", "AUTO", "agent", any()) }
    }
}
