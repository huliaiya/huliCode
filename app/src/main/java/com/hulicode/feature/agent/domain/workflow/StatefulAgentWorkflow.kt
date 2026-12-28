package com.hulicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.hook.AgentHookDispatcher
import com.hulicode.feature.agent.domain.hook.ToolDelegation
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.notification.AgentNotificationKind
import com.hulicode.feature.agent.domain.notification.InterjectionQueue
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.model.ModelContextPolicy
import com.hulicode.feature.agent.domain.provider.toReasoningCapability
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.attachmentContextText
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.agent.domain.tool.modelToolResultText
import com.hulicode.feature.agent.domain.tool.toTransportString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import javax.inject.Inject

/**
 * 阶段三重构 (完全版)：基于不可变状态 (Immutable State) 与 MVI 架构的 Agent 工作流引擎。
 * 通过定义明确的 AgentSessionState, AgentAction 与 AgentSideEffect，
 * 采用 Reducer 来进行状态扭转，将纯函数的业务逻辑与带有副作用的外部环境操作完全解耦。
 *
 * 本类只做编排与状态持有：模型解析交给 [WorkflowModelResolver]，压缩触发交给 [RunCompactor]，
 * 单次模型请求交给 [LlmRequestPipeline]，工具调用交给 [ToolCallPipeline]，模式切换交给 [AgentModeTransitions]。
 */
class StatefulAgentWorkflow @Inject constructor(
    private val promptProvider: SystemPromptProvider,
    private val modelResolver: WorkflowModelResolver,
    private val runCompactor: RunCompactor,
    private val llmPipeline: LlmRequestPipeline,
    private val toolPipeline: ToolCallPipeline,
    private val modeTransitions: AgentModeTransitions,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val interjectionQueue: InterjectionQueue,
    private val pluginHookDispatcher: AgentHookDispatcher,
    private val callRecorder: LlmCallRecorder,
    private val runtimeSettings: com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings? = null
) : AgentWorkflow {

    private companion object {
        const val TAG = "StatefulAgentWorkflow"
        const val USER_REJECTED_CODE = "USER_REJECTED"
        const val RESPONSE_TRUNCATED_CODE = "RESPONSE_TRUNCATED"
        const val RESPONSE_ABORTED_CODE = "RESPONSE_ABORTED"
        const val INTERJECTION_INTERRUPTED_CODE = "INTERJECTION_INTERRUPTED"
        const val TITLE_GENERATOR_FILE = "agent/title-generator.md"
        const val TITLE_MAX_CHARS = 50
        const val COMMIT_GENERATOR_FILE = "agent/commit-generator.md"
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")

        /** 单轮对话的默认最大 LLM 迭代次数（也覆盖 truncated 自动续写）；可在设置里调高，绝对上限见 AgentRuntimeSettings。 */
        const val MAX_ITERATIONS_PER_RUN = com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings.DEFAULT_MAX_ITERATIONS_PER_RUN
    }

    // 实测输入量只对同一份技能前缀有效。按回复 id 匹配，回滚/重启缺少指纹时重新估算。
    private val measuredSkills = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Map<String, String>>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>) = size > 32
        }
    )

    override suspend fun estimateContextUsage(context: AgentContext, tools: List<AgentTool>): ContextUsageEstimate {
        val config = modelResolver.providerConfig(context)
        val metadata = modelResolver.metadataFor(config)
        val prompt = promptProvider.buildForRequest(context)
        val parts = withContext(Dispatchers.Default) { ContextTokenEstimator.breakdown(prompt, context.history, tools) }
        val usage = AgentEvent.ContextUsage(parts.total, ModelContextPolicy.effectiveInputBudget(metadata), true, parts)
        return ContextUsageEstimate(config.id, config.effectiveModel, usage)
    }

    override suspend fun compactSession(sessionId: String, onEvent: suspend (AgentEvent) -> Unit): Boolean =
        runCompactor.compactSession(sessionId, onEvent)

    /** 核心 Reducer，接收旧状态与 Action，返回新状态以及触发的副作用列表 (纯函数) */
    private fun reduce(
        state: AgentSessionState,
        action: AgentAction
    ): Pair<AgentSessionState, List<AgentSideEffect>> {
        var newState = state
        val effects = mutableListOf<AgentSideEffect>()

        when (action) {
            is AgentAction.InitRequest -> {
                newState = state.copy(messages = action.initialMessages)
                effects.add(AgentSideEffect.CallLlm)
            }
            is AgentAction.LlmResponse -> {
                val assistantMsg = AgentMessage.AssistantMessage(
                    id = action.messageId,
                    content = action.response.content,
                    toolCalls = action.response.toolCalls,
                    reasoning = action.response.reasoning ?: "",
                    signature = action.response.signature ?: "",
                    thinkingBlocksJson = action.response.thinkingBlocksJson ?: "",
                    images = action.response.images,
                    inputTokens = action.response.inputTokens
                )
                newState = state.copy(
                    messages = state.messages + assistantMsg,
                    iterations = state.iterations + 1
                )

                if (action.response.isAborted || action.response.isTruncated) {
                    // 截断/中止时 toolCalls 可能残缺（参数未写完）或不可信，绝不能执行：
                    // 与用户拒绝整批同理，为每个调用补合成错误结果保持 assistant(toolCalls)
                    // 与 tool 消息配对，并补发完成事件落库（见 PublishSyntheticToolResults）。
                    val aborted = action.response.isAborted
                    val syntheticResults = action.response.toolCalls.map { call ->
                        AgentMessage.ToolResultMessage(
                            id = call.id,
                            toolName = call.name,
                            result = ToolResult.Error(
                                if (aborted) {
                                    "模型响应已中止，该工具调用未执行。"
                                } else {
                                    "模型响应被截断，该工具调用可能不完整，未执行；如仍需调用，请重新发出完整的工具调用。"
                                },
                                if (aborted) RESPONSE_ABORTED_CODE else RESPONSE_TRUNCATED_CODE
                            ).toTransportString()
                        )
                    }
                    newState = newState.copy(
                        messages = newState.messages + syntheticResults,
                        batchToolCalls = emptyList(),
                        pendingPermissionCalls = emptyList(),
                        approvedToolCalls = emptyList(),
                        rejectedToolResults = emptyMap()
                    )
                    if (syntheticResults.isNotEmpty()) {
                        effects.add(PublishSyntheticToolResults(action.response.toolCalls, syntheticResults))
                    }
                    if (aborted) {
                        // 拒答/上下文超限：正文可能为空，静默结束会让用户看到空白气泡以为卡死。
                        newState = newState.copy(
                            isFinished = true,
                            error = action.response.stopDetail ?: action.response.stopReason ?: "",
                            errorCode = action.response.stopReason
                        )
                    } else {
                        val continuation = AgentMessage.UserMessage(content = "Your response was truncated. Continue from where it stopped.")
                        newState = newState.copy(messages = newState.messages + continuation)
                        effects.add(AgentSideEffect.PersistUser(continuation))
                        effects.add(AgentSideEffect.CallLlm)
                    }
                } else if (action.response.toolCalls.isEmpty()) {
                    newState = newState.copy(isFinished = true)
                } else {
                    // 本批多个 tool_call：全部进入待权限队列，逐个弹窗收集批准；
                    // 全部批准后才进入并行执行阶段（见 PermissionEvaluated / ToolBatchFinished）。
                    val toolCalls = action.response.toolCalls.toList()
                    newState = newState.copy(
                        batchToolCalls = toolCalls,
                        pendingPermissionCalls = toolCalls,
                        approvedToolCalls = emptyList(),
                        rejectedToolResults = emptyMap()
                    )
                    effects.add(AgentSideEffect.RequestPermission(toolCalls.first()))
                }
            }
            is AgentAction.LlmError -> {
                newState = state.copy(isFinished = true, error = action.error, errorCode = action.reasonCode)
            }
            is AgentAction.PermissionEvaluated -> {
                if (action.approved) {
                    // 批准：当前 toolCall 移入已批准集合；若还有待请求权限的则继续弹窗，否则开始并行执行。
                    val remaining = newState.pendingPermissionCalls.filterNot { it.id == action.toolCall.id }
                    val approved = newState.approvedToolCalls + action.toolCall
                    newState = newState.copy(
                        pendingPermissionCalls = remaining,
                        approvedToolCalls = approved
                    )
                    if (remaining.isNotEmpty()) {
                        effects.add(AgentSideEffect.RequestPermission(remaining.first()))
                    } else {
                        effects.add(AgentSideEffect.ExecuteToolBatch(approved))
                    }
                } else {
                    val rawResult = ToolResult.Error(action.denyReason, action.errorCode).toTransportString()
                    if (action.errorCode == USER_REJECTED_CODE) {
                        // 模型一次可能返回多个 tool_calls。用户拒绝批次中任意一个 → 整批取消：
                        // 按 batchToolCalls 原始顺序为所有调用补上 tool 响应（不重复不遗漏），
                        // 否则 assistant(toolCalls=N) 后只有部分 tool 消息，OpenAI 会报 400
                        // "insufficient tool messages following tool_calls"。
                        val cancelled = newState.batchToolCalls.map { call ->
                            AgentMessage.ToolResultMessage(
                                id = call.id,
                                toolName = call.name,
                                result = ToolResult.Error(
                                    "用户拒绝了本轮工具调用，该调用未执行。",
                                    USER_REJECTED_CODE
                                ).toTransportString()
                            )
                        }
                        newState = state.copy(
                            messages = state.messages + cancelled,
                            batchToolCalls = emptyList(),
                            pendingPermissionCalls = emptyList(),
                            approvedToolCalls = emptyList(),
                            isFinished = true
                        )
                        // 已批准未执行（已收到 ToolCallStarted）的工具需补发完成事件，
                        // 否则 UI 与落库消息会一直停留在「执行中」。
                        if (state.approvedToolCalls.isNotEmpty()) {
                            effects.add(AgentSideEffect.CancelToolBatch(state.approvedToolCalls))
                        }
                        return newState to effects
                    }
                    // 策略/系统拒绝（如 PLAN 模式禁止执行）：记录拒绝结果，继续收集后续权限。
                    val remaining = newState.pendingPermissionCalls.filterNot { it.id == action.toolCall.id }
                    newState = newState.copy(
                        pendingPermissionCalls = remaining,
                        rejectedToolResults = newState.rejectedToolResults + (
                            action.toolCall.id to ToolBatchResult(
                                id = action.toolCall.id,
                                toolName = action.toolCall.name,
                                result = rawResult,
                                isError = true
                            )
                            )
                    )
                    if (remaining.isNotEmpty()) {
                        effects.add(AgentSideEffect.RequestPermission(remaining.first()))
                    } else {
                        effects.add(AgentSideEffect.ExecuteToolBatch(newState.approvedToolCalls))
                    }
                }
            }
            is AgentAction.ToolBatchFinished -> {
                // 本批工具全部执行完，按 batchToolCalls 原始顺序组装 tool 响应：
                // 优先取策略拒绝结果，其次取并行执行结果，保证与 assistant(toolCalls) 顺序一致。
                val resultsById = action.results.associateBy { it.id }
                val appendedMessages = mutableListOf<AgentMessage>()
                newState.batchToolCalls.forEach { call ->
                    val batchResult = newState.rejectedToolResults[call.id] ?: resultsById[call.id] ?: return@forEach
                    appendedMessages.add(
                        AgentMessage.ToolResultMessage(
                            id = batchResult.id,
                            toolName = batchResult.toolName,
                            result = batchResult.result,
                            images = batchResult.images,
                            modelResult = modelToolResultText(batchResult.toolName, batchResult.result)
                        )
                    )
                }
                newState = state.copy(
                    messages = state.messages + appendedMessages,
                    batchToolCalls = emptyList(),
                    pendingPermissionCalls = emptyList(),
                    approvedToolCalls = emptyList(),
                    rejectedToolResults = emptyMap()
                )
                effects.add(AgentSideEffect.CallLlm)
            }
            is AgentAction.ContinueAfterInterjection -> {
                effects.add(AgentSideEffect.CallLlm)
            }
            is AgentAction.InterjectionInterrupted -> {
                // 部分正文/思考进上下文（与已落库气泡同 id），插话在 CallLlm 前
                // 紧随其后注入，模型能看到自己说到哪、用户又补充了什么。
                val partial = if (action.content.isNotBlank() || action.reasoning.isNotBlank()) {
                    listOf(
                        AgentMessage.AssistantMessage(
                            id = action.messageId,
                            content = action.content,
                            reasoning = action.reasoning
                        )
                    )
                } else {
                    emptyList()
                }
                newState = state.copy(
                    messages = state.messages + partial,
                    iterations = state.iterations + 1
                )
                effects.add(AgentSideEffect.CallLlm)
            }
        }

        return Pair(newState, effects)
    }

    /** 构造有界参数预览（同 [ToolCallPipeline] 的 authorize 路径），避免巨型参数整段进事件/落库。 */
    private fun boundedArgsPreview(arguments: Map<String, JsonElement>): String {
        val preview = JsonObject(arguments.mapValues { (_, value) ->
            if (value is JsonPrimitive) {
                if (value.isString && value.content.length > 160) {
                    JsonPrimitive(value.content.take(160) + "…")
                } else value
            } else {
                val raw = value.toString()
                if (raw.length > 160) JsonPrimitive(raw.take(160) + "…") else value
            }
        })
        return preview.toString().take(500)
    }

    /**
     * 直接插入：[block]（一次模型请求或一批工具执行）运行期间有插话入队，
     * 立即以 [InterjectionInterrupt] 取消该子协程，调用方随即带插话重新
     * 请求模型——不等工具跑完/回复写完再多等一轮首字节。整轮父协程不取消；
     * 用户点停止时父协程取消照常传播，捕获方以 isActive 区分。
     */
    private suspend fun <T> interruptOnInterjection(
        sessionId: String?,
        block: suspend () -> T
    ): T {
        if (sessionId == null) return block()
        return coroutineScope {
            val deferred = async { block() }
            val watcher = launch {
                interjectionQueue.awaitPending(sessionId)
                deferred.cancel(InterjectionInterrupt())
            }
            try {
                deferred.await()
            } finally {
                watcher.cancel()
            }
        }
    }

    override fun executeEvents(
        userRequest: String,
        context: AgentContext,
        tools: List<AgentTool>
    ): Flow<AgentEvent> {
        val hook = RunHookContext(
            sessionId = context.sessionId,
            runId = if (context.sessionId == null) "" else UUID.randomUUID().toString(),
            scope = if (context.agentDefinition != null) "subagent" else "main",
            agentName = context.agentDefinition?.name
        )
        var hookStarted = false
        var hookCompleted = false
        var hookTerminalError = false
        var runProvider: AIProvider? = null
        var hookErrorCode: String? = null
        var hookToolCalls = 0
        var hookMode = context.mode.name

        return channelFlow {
            val delegations = mutableMapOf<String, ToolDelegation>()
            val runStartElapsed = SystemClock.elapsedRealtime()
            if (hook.sessionId != null) {
                hookStarted = true
                pluginHookDispatcher.dispatchRunStarted(
                    sessionId = hook.sessionId,
                    runId = hook.runId,
                    mode = hookMode,
                    scope = hook.scope,
                    agentName = hook.agentName
                )
            }
        var currentContext = context
        var state = AgentSessionState()
        var currentTools = tools
        val availableToolNames = currentTools.mapTo(HashSet()) { it.name }
        val actionQueue = ArrayDeque<AgentAction>()
        // 模式提醒仅在模式变化时随最新用户消息注入一次（不进 system，避免切换时 system 前缀变化打断缓存）。
        val modeReminder = modeTransitions.takeModeReminderIfChanged(currentContext.sessionId, currentContext.mode)
        actionQueue.addLast(
            AgentAction.InitRequest(
                currentContext.history + AgentMessage.UserMessage(
                    id = currentContext.inputMessageId,
                    content = if (modeReminder == null) userRequest else "$userRequest\n\n$modeReminder",
                    images = currentContext.inputImages
                )
            )
        )

        // 提示词构建会读取技能/子代理/记忆等文件（远程模式经 SFTP），必须离开收集本工作流的线程（Main），
        // 否则远程模式下每次会话首次发消息都会在主线程做多次文件/网络往返。
        val promptStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(TAG, "prompt.start", details = "operation=$promptStartedNs")
        var prompt = promptProvider.buildForRequest(currentContext)
        FileLogger.memoryCheckpoint(
            TAG,
            "prompt.ready",
            elapsedMs = (System.nanoTime() - promptStartedNs) / 1_000_000,
            details = "operation=$promptStartedNs promptChars=${prompt.text.length}"
        )
        val providerStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(TAG, "provider.start", details = "operation=$providerStartedNs")
        val aiProvider = modelResolver.effectiveProvider(currentContext)
        runProvider = aiProvider
        FileLogger.memoryCheckpoint(
            TAG,
            "provider.ready",
            elapsedMs = (System.nanoTime() - providerStartedNs) / 1_000_000,
            details = "operation=$providerStartedNs"
        )
        // 压缩失败计数：达到上限后本轮不再尝试请求前压缩，避免每次 LLM 调用都白试；
        // 超限恢复走独立计数，失败过也不堵死恢复路径。
        var compactionFailureCount = 0
        val metadata = modelResolver.metadataFor(aiProvider)
        // 思考能力随模型走：每次请求刷新，切模型后档位集合立即变化（resolver 用它判断能否关闭与降级目标）。
        aiProvider.reasoningCapability = metadata.toReasoningCapability()
        val lastAssistantIndex = currentContext.history.indexOfLast { it is AgentMessage.AssistantMessage && it.inputTokens > 0 }
        var baselineEstimate = withContext(Dispatchers.Default) {
            ContextTokenEstimator.estimate(prompt.text,
                currentContext.history.take(lastAssistantIndex.coerceAtLeast(0)), currentTools)
        }
        var baselineUsage = if (currentContext.lastInputTokens > 0 && lastAssistantIndex >= 0) {
            val last = currentContext.history[lastAssistantIndex] as AgentMessage.AssistantMessage
            if (!prompt.hasEvents || measuredSkills[last.id] == prompt.versions) last.inputTokens else 0
        } else 0
        var firstCall = true
        // 插话重发快速通道锚点：上一请求预测输入量 + 当时发送的消息条数 +
        // 上下文构成。重发时只估算新增尾部（部分输出/合成工具结果/插话），
        // 跳过提示词刷新与全量构成估算，流水线据此跳过压缩检查等前置处理，
        // 插话一到就发请求，不再多等一轮本地处理才等首字节。
        var lastPredictedInput = 0
        var lastSentMessageCount = -1
        var lastBreakdown: ContextTokenEstimator.Breakdown? = null
        var interjectionResendPending = false
        var overflowRecoveryCount = 0
        var snapshotRecoveryTried = false
        val maxIterationsPerRun = runCatching { runtimeSettings?.maxIterationsPerRun() }
            .getOrNull() ?: MAX_ITERATIONS_PER_RUN

        while (!state.isFinished && actionQueue.isNotEmpty()) {
            if (state.iterations >= maxIterationsPerRun) {
                // 到达单轮迭代上限时先收尾本轮已产出内容，再明确提示用户如何继续，
                // 而不是给模型下达「报告进度」的英文指令（直接终止不会再调用模型，该句永远不会被执行）。
                // error 留空：文案由 RunStreamState.describeFailure 按 errorCode 本地化渲染，
                // 避免与本地化文案重复拼接（中英混杂）。
                state = state.copy(
                    isFinished = true,
                    error = "",
                    errorCode = "ITERATION_LIMIT"
                )
                break
            }
            val action = actionQueue.removeFirst()
            if (action is AgentAction.InterjectionInterrupted ||
                action is AgentAction.ContinueAfterInterjection
            ) {
                interjectionResendPending = true
            }
            val (newState, effects) = reduce(state, action)
            state = newState

            for (effect in effects) {
                when (effect) {
                    is AgentSideEffect.PersistUser -> {
                        if (currentContext.turn != null) {
                            currentContext.turn.persistence.persistUserContinuation(effect.message)
                        } else {
                            currentContext.sessionId?.let { sessionId ->
                                messagePersistenceUseCase.persist(sessionId, com.hulicode.feature.agent.domain.model.MessageRole.USER,
                                    effect.message.content, id = effect.message.id)
                                messagePersistenceUseCase.invalidateHistory(sessionId)
                            }
                        }
                    }
                    is AgentSideEffect.CallLlm -> {
                        // 运行中插入的消息在请求模型前按序进入上下文，作为普通 user 消息；
                        // 插入时若正在生成/执行工具，当前步骤已被直接打断（见 interruptOnInterjection）。
                        val sid = currentContext.sessionId
                        val pendingInterjections = sid?.let { interjectionQueue.peek(it) }.orEmpty()
                        if (pendingInterjections.isNotEmpty()) {
                            val knownIds = state.messages.mapTo(HashSet()) { message ->
                                when (message) {
                                    is AgentMessage.UserMessage -> message.id
                                    is AgentMessage.AssistantMessage -> message.id
                                    is AgentMessage.ToolResultMessage -> message.id
                                }
                            }
                            val fresh = pendingInterjections.filter { it.dbId !in knownIds }
                            if (fresh.isNotEmpty()) {
                                state = state.copy(
                                    messages = state.messages + fresh.map { item ->
                                        AgentMessage.UserMessage(
                                            id = item.dbId,
                                            // 插话附件与普通发送一致进上下文（文本清单），
                                            // 只带图片会让模型看不到插话附带的文件路径。
                                            content = attachmentContextText(item.modelMessage, item.inputAttachments),
                                            images = item.inputImages
                                        )
                                    }
                                )
                            }
                            sid?.let { interjectionQueue.ack(it, pendingInterjections.map { item -> item.seq }) }
                        }
                        val fastResend = interjectionResendPending && !firstCall &&
                            lastPredictedInput > 0 && lastSentMessageCount >= 0 &&
                            state.messages.size >= lastSentMessageCount
                        interjectionResendPending = false
                        if (!fastResend && !firstCall && prompt.hasEvents) {
                            val refreshed = promptProvider.buildForRequest(currentContext, prompt)
                            if (refreshed.versions != prompt.versions) baselineUsage = 0
                            prompt = refreshed
                        }
                        firstCall = false
                        val tailDelta = if (fastResend) {
                            withContext(Dispatchers.Default) {
                                ContextTokenEstimator.estimate(
                                    "",
                                    state.messages.drop(lastSentMessageCount),
                                    emptyList()
                                )
                            }
                        } else {
                            0
                        }
                        val knownPredictedInput = if (fastResend) {
                            (lastPredictedInput.toLong() + tailDelta)
                                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        } else {
                            0
                        }
                        val cachedBreakdown = lastBreakdown
                        val parts = if (fastResend && cachedBreakdown != null) {
                            cachedBreakdown.copy(
                                conversation = cachedBreakdown.conversation + tailDelta
                            )
                        } else {
                            withContext(Dispatchers.Default) {
                                ContextTokenEstimator.breakdown(prompt, state.messages, currentTools)
                            }
                        }
                        lastBreakdown = parts
                        val sentMessageCount = state.messages.size
                        var lastUsage: AgentEvent.ContextUsage? = null
                        val result = try {
                            interruptOnInterjection(sid) {
                                llmPipeline.call(
                            state = state,
                            context = currentContext,
                            tools = currentTools,
                            provider = aiProvider,
                            systemPrompt = prompt.text,
                            modelMetadata = metadata,
                            baselineEstimate = baselineEstimate,
                            baselineUsage = baselineUsage,
                            compactionFailureCount = compactionFailureCount,
                            overflowRecoveryCount = overflowRecoveryCount,
                            hook = hook,
                            snapshotRecoveryTried = snapshotRecoveryTried,
                            knownPredictedInput = knownPredictedInput
                        ) { event ->
                                    if (event is AgentEvent.ContextUsage) {
                                        lastUsage = event
                                        send(event.copy(breakdown = parts))
                                    } else send(event)
                                }
                            }
                        } catch (interrupted: CancellationException) {
                            // 压缩等请求前阶段被插话打断（流式阶段由流水线保留部分
                            // 输出并返回 InterjectionInterrupted）：直接带插话重发。
                            // 取消原因在子协程链里可能被包装成普通 CancellationException，
                            // 以「父协程活跃且确有待读插话」兜底判定，用户停止照常传播。
                            val byInterjection = interrupted is InterjectionInterrupt ||
                                (sid != null && interjectionQueue.pendingCount(sid) > 0)
                            if (!currentCoroutineContext().isActive || !byInterjection) {
                                throw interrupted
                            }
                            null
                        }
                        if (result == null) {
                            interjectionResendPending = true
                            actionQueue.addLast(AgentAction.ContinueAfterInterjection)
                        } else {
                        val usage = lastUsage
                        if (usage != null && result.state.messages !== state.messages) {
                            val compacted = withContext(Dispatchers.Default) {
                                ContextTokenEstimator.breakdown(prompt, result.state.messages, currentTools)
                            }
                            send(usage.copy(breakdown = compacted))
                        }
                        val response = result.nextAction as? AgentAction.LlmResponse
                        if (response != null && prompt.hasEvents) measuredSkills[response.messageId] = prompt.versions
                        val messagesRewritten = result.state.messages !== state.messages
                        state = result.state
                        if (result.predictedInputTokens > 0) {
                            lastPredictedInput = result.predictedInputTokens
                            // 压缩改写过消息时锚点条数以压缩后为准，尾部增量才对得上。
                            lastSentMessageCount = if (messagesRewritten) {
                                result.state.messages.size
                            } else {
                                sentMessageCount
                            }
                        }
                        baselineEstimate = result.baselineEstimate
                        baselineUsage = result.baselineUsage
                        compactionFailureCount = result.compactionFailureCount
                        overflowRecoveryCount = result.overflowRecoveryCount
                        snapshotRecoveryTried = result.snapshotRecoveryTried
                        hookToolCalls += result.toolCalls
                        actionQueue.addLast(result.nextAction)
                        }
                    }
                    is AgentSideEffect.RequestPermission -> {
                        if (hook.sessionId != null) {
                            agentNotificationCenter.peek(hook.sessionId)
                                .lastOrNull { it.kind == AgentNotificationKind.MODE_CHANGE }
                                ?.newMode
                                ?.let { newMode ->
                                    currentContext = modeTransitions.applyExternalModeChange(currentContext, newMode)
                                }
                        }
                        // 权限判定/等待弹窗期间插话同样直接打断：此前这段不在
                        // 打断覆盖内，插话要等用户处理完弹窗、工具批启动后才
                        // 生效，表现为插入后迟迟没反应（概率性多等）。
                        try {
                            actionQueue.addLast(
                                interruptOnInterjection(currentContext.sessionId) {
                                    toolPipeline.authorize(
                                        effect.toolCall, currentContext, hook, delegations,
                                        availableToolNames
                                    ) { send(it) }
                                }
                            )
                        } catch (interrupted: CancellationException) {
                            val sid = currentContext.sessionId
                            val byInterjection = interrupted is InterjectionInterrupt ||
                                (sid != null && interjectionQueue.pendingCount(sid) > 0)
                            if (!currentCoroutineContext().isActive || !byInterjection) {
                                throw interrupted
                            }
                            // 整批未执行：合成中断结果保持 tool 配对，立即带插话
                            // 重发；已策略拒绝的调用保留原拒绝结果（reducer 优先取）。
                            val batch = state.batchToolCalls.ifEmpty {
                                listOf(effect.toolCall)
                            }
                            toolPipeline.forgetAuthorized(
                                hook,
                                (state.approvedToolCalls + effect.toolCall).map { it.id }
                            )
                            val synthetic = batch
                                .filter { it.id !in state.rejectedToolResults }
                                .map { call ->
                                    delegations.remove(call.id)
                                    ToolBatchResult(
                                        id = call.id,
                                        toolName = call.name,
                                        result = ToolResult.Error(
                                            "用户插话打断了本批工具的权限确认，该调用未执行；" +
                                                "请先读用户插话，再决定是否重做。",
                                            INTERJECTION_INTERRUPTED_CODE
                                        ).toTransportString(),
                                        isError = true
                                    )
                                }
                            synthetic.forEach { result ->
                                send(
                                    AgentEvent.ToolCallFinished(
                                        id = result.id,
                                        toolName = result.toolName,
                                        result = result.result,
                                        isError = true,
                                        persisted = CompletableDeferred()
                                    )
                                )
                            }
                            interjectionResendPending = true
                            actionQueue.addLast(AgentAction.ToolBatchFinished(synthetic))
                        }
                    }
                    is AgentSideEffect.CancelToolBatch -> {
                        toolPipeline.forgetAuthorized(hook, effect.toolCalls.map { it.id })
                        // 整批取消：已批准未执行的工具补发完成事件（内容为未执行），
                        // 让 ViewModel 清理 runningTool 并 REPLACE 掉「执行中」占位消息。
                        effect.toolCalls.forEach { toolCall ->
                            delegations.remove(toolCall.id)
                            send(
                                AgentEvent.ToolCallFinished(
                                    id = toolCall.id,
                                    toolName = toolCall.name,
                                    result = ToolResult.Error(
                                        "用户拒绝了本轮工具调用，该调用未执行。",
                                        USER_REJECTED_CODE
                                    ).toTransportString(),
                                    isError = true
                                )
                            )
                        }
                    }
                    is PublishSyntheticToolResults -> {
                        // 这些调用未走 authorize、没有 ToolCallStarted 占位：逐个补发完成事件
                        // （同 authorize 拒绝路径），收集器据此落库 TOOL 消息，与已落库的
                        // assistant(toolCalls) 保持配对，UI 也能看到「未执行」的错误卡片。
                        effect.results.forEachIndexed { index, result ->
                            send(
                                AgentEvent.ToolCallFinished(
                                    id = result.id,
                                    toolName = result.toolName,
                                    result = result.result,
                                    isError = true,
                                    argsPreview = effect.toolCalls.getOrNull(index)
                                        ?.let { boundedArgsPreview(it.arguments) }
                                )
                            )
                        }
                    }
                    is AgentSideEffect.ExecuteToolBatch -> {
                        // 工具重复调用不检测不打断；但用户插话直接打断本批执行，
                        // 立即带插话重新请求模型，不等长命令跑完。
                        try {
                            val (updatedContext, batchResults) = interruptOnInterjection(
                                currentContext.sessionId
                            ) {
                                toolPipeline.executeBatch(
                                    effect.toolCalls, currentContext, delegations, hook
                                ) { send(it) }
                            }
                            currentContext = updatedContext
                            actionQueue.addLast(AgentAction.ToolBatchFinished(batchResults))
                        } catch (interrupted: CancellationException) {
                            val sid = currentContext.sessionId
                            val byInterjection = interrupted is InterjectionInterrupt ||
                                (sid != null && interjectionQueue.pendingCount(sid) > 0)
                            if (!currentCoroutineContext().isActive || !byInterjection) {
                                throw interrupted
                            }
                            // 已完成但结果未回传的调用与未执行的调用一律合成中断结果：
                            // 保持 assistant(toolCalls) 与 tool 消息配对，并明确告诉
                            // 模型结果未知、勿假设已生效，需要时按插话重新决定。
                            toolPipeline.forgetAuthorized(
                                hook, effect.toolCalls.map { it.id }
                            )
                            val synthetic = effect.toolCalls.map { call ->
                                delegations.remove(call.id)
                                ToolBatchResult(
                                    id = call.id,
                                    toolName = call.name,
                                    result = ToolResult.Error(
                                        "用户插话打断了本批工具执行，该调用被中断、结果未知" +
                                            "（可能已部分生效）；请先读用户插话，再决定是否重做。",
                                        INTERJECTION_INTERRUPTED_CODE
                                    ).toTransportString(),
                                    isError = true
                                )
                            }
                            // 不逐个等落库确认：事件入 channel 后收集方按序落库，
                            // 等 persisted 只会把重发首字节往后推（批越大越明显）。
                            synthetic.forEach { result ->
                                send(
                                    AgentEvent.ToolCallFinished(
                                        id = result.id,
                                        toolName = result.toolName,
                                        result = result.result,
                                        isError = true,
                                        persisted = CompletableDeferred()
                                    )
                                )
                            }
                            interjectionResendPending = true
                            actionQueue.addLast(AgentAction.ToolBatchFinished(synthetic))
                        }
                    }
                }
            }
            // 插话不生效的主因：用户在最终回复（无工具调用）流式期间插入，
            // 本轮随后直接结束、没有下一次模型请求，插话永远留在队列里无人读。
            // 收尾前复查：有待读插话就续跑一次模型请求（CallLlm 前会注入），
            // 仍在同一轮内，不重开轮次。迭代已达上限时不在此续跑，
            // 交运行器在轮次结束后补发新一轮，避免突破上限死循环。
            if (state.isFinished && state.iterations < maxIterationsPerRun &&
                action is AgentAction.LlmResponse &&
                action.response.toolCalls.isEmpty() &&
                !action.response.isAborted && !action.response.isTruncated
            ) {
                val sid = currentContext.sessionId
                if (sid != null && interjectionQueue.pendingCount(sid) > 0) {
                    state = state.copy(isFinished = false)
                    actionQueue.addLast(AgentAction.ContinueAfterInterjection)
                }
            }
        }

        state.error?.let {
            hookTerminalError = true
            hookErrorCode = state.errorCode
            send(AgentEvent.Failed(it, state.errorCode))
        }
        hookMode = currentContext.mode.name
        send(AgentEvent.Completed)
        hookCompleted = true
    }.onCompletion { cause ->
        runCatching { runProvider?.close() }
        if (!hookStarted || hook.sessionId == null) return@onCompletion
        val status = when {
            hookCompleted -> if (hookTerminalError) "error" else "success"
            cause is CancellationException -> "cancelled"
            cause != null -> "error"
            hookTerminalError -> "error"
            else -> "success"
        }
        val code = if (status == "error" && hookErrorCode == null) {
            cause?.javaClass?.simpleName
        } else {
            hookErrorCode
        }
        pluginHookDispatcher.dispatchRunFinished(
            sessionId = hook.sessionId,
            runId = hook.runId,
            mode = hookMode,
            scope = hook.scope,
            agentName = hook.agentName,
            status = status,
            toolCalls = hookToolCalls,
            errorCode = code
        )
    }
    }

    /**
     * 为新建会话生成标题：默认跟随当前聊天模型，配置了标题总结专用模型则用之。
     * 提示词来自 [SystemPromptProvider] 的 `agent/title-generator.md`。
     * 生成失败或取不到标题时返回 null（调用方保留临时标题）。
     */
    override suspend fun generateTitle(sessionId: String, request: String): String? = runCatching {
        val provider = modelResolver.titleProvider(sessionId) ?: modelResolver.effectiveProvider(sessionId)
        val prompt = promptProvider.resolvePrompt(TITLE_GENERATOR_FILE)
            .replace(LEADING_COMMENT, "")
        val callStartWall = System.currentTimeMillis()
        val callStartElapsed = SystemClock.elapsedRealtime()
        var callCompleted = false
        var callError: String? = null
        var usage: AIResponse? = null
        val messages = listOf(AgentMessage.UserMessage(content = request))
        val response = try {
            val resp = provider.complete(
                systemPrompt = prompt,
                messages = messages,
                tools = emptyList()
            )
            usage = resp
            callCompleted = true
            resp
        } catch (e: CancellationException) {
            callError = "cancelled"
            throw e
        } catch (e: Exception) {
            callError = e.message ?: e.javaClass.simpleName
            throw e
        } finally {
            val durationMillis = (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
            val status = if (callCompleted) "success" else "error"
            val resolution = ContextTokenEstimator.resolveUsage(
                reported = usage,
                status = status,
                hasOutputContent = !usage?.content.isNullOrEmpty() ||
                    !usage?.reasoning.isNullOrEmpty() ||
                    usage?.toolCalls?.isNotEmpty() == true,
                estimateInput = { ContextTokenEstimator.estimateRequest(prompt, messages, emptyList(), provider.model) },
                estimateOutput = {
                    ContextTokenEstimator.estimateAssistantOutput(
                        usage?.content.orEmpty(),
                        usage?.reasoning.orEmpty(),
                        usage?.toolCalls.orEmpty(),
                        provider.model
                    )
                }
            )
            runCatching {
                callRecorder.recordLocally(
                    LlmCallStats(
                        providerId = provider.providerId.ifBlank { null },
                        model = provider.model,
                        kind = "title",
                        inputTokens = resolution.inputTokens,
                        outputTokens = resolution.outputTokens,
                        cachedInputTokens = usage?.cachedInputTokens ?: 0,
                        durationMillis = durationMillis,
                        status = status,
                        errorMessage = callError,
                        stopReason = usage?.stopReason,
                        createdAt = callStartWall,
                        cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                        tokensEstimated = resolution.estimated
                    ),
                    sessionId
                )
            }
        }
        response.content.trim().take(TITLE_MAX_CHARS).ifBlank { null }
    }.onFailure { e ->
        FileLogger.w(TAG, "生成会话标题失败", e)
    }.getOrNull()

    override suspend fun generateCommitMessage(diff: String): String? = runCatching {
        if (diff.isBlank()) return@runCatching null
        val provider = modelResolver.effectiveProvider(sessionId = null)
        val prompt = promptProvider.resolvePrompt(COMMIT_GENERATOR_FILE)
            .replace(LEADING_COMMENT, "")
        val truncatedDiff = diff.take(12000)
        val resp = provider.complete(
            systemPrompt = prompt,
            messages = listOf(AgentMessage.UserMessage(content = "git diff:\n```diff\n$truncatedDiff\n```")),
            tools = emptyList()
        )
        val line = resp.content.lines().firstOrNull { it.isNotBlank() }?.trim()
            ?.removeSurrounding("`")
            ?.removePrefix("\"")
            ?.removeSuffix("\"")
            ?.trim()
        line?.take(100)?.ifBlank { null }
    }.onFailure { e ->
        FileLogger.w(TAG, "生成提交信息失败", e)
    }.getOrNull()
}

/**
 * 截断/中止时合成的未执行工具结果的发布副作用：逐个补发 [AgentEvent.ToolCallFinished]
 * 供收集器落库。仅本工作流产生与消费，故定义在本文件而非 AgentWorkflowModels。
 * [toolCalls] 与 [results] 同序同长，前者仅用于生成参数预览。
 */
internal data class PublishSyntheticToolResults(
    val toolCalls: List<ToolCall>,
    val results: List<AgentMessage.ToolResultMessage>
) : AgentSideEffect
