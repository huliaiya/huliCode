package com.hulicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.hook.AgentHookDispatcher
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.hook.ToolDelegation
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.id
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.notification.AgentNotificationKind
import com.hulicode.feature.agent.domain.notification.InterjectionQueue
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty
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
    private val callRecorder: LlmCallRecorder
) : AgentWorkflow {

    private companion object {
        const val TAG = "StatefulAgentWorkflow"
        const val USER_REJECTED_CODE = "USER_REJECTED"
        const val RESPONSE_TRUNCATED_CODE = "RESPONSE_TRUNCATED"
        const val RESPONSE_ABORTED_CODE = "RESPONSE_ABORTED"
        const val TITLE_GENERATOR_FILE = "agent/title-generator.md"
        const val TITLE_MAX_CHARS = 50
        /** 标题旁路请求级输出封顶：标题只需一行，不继承模型 64k/640k 能力上限。 */
        const val TITLE_MAX_OUTPUT_TOKENS = 256
        const val COMMIT_GENERATOR_FILE = "agent/commit-generator.md"
        /** 提交信息旁路请求级输出封顶：只取首行，不继承模型能力上限。 */
        const val COMMIT_MAX_OUTPUT_TOKENS = 1024
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")

    }

    // 压缩连续失败计数按会话跨轮保留：此前每条新消息清零，摘要失败后每轮都重试
    // 并刷屏。计数只由压缩成功清零（见 LlmRequestPipeline）；新一轮最多探活一次，
    // 实际是否调用摘要模型由 ContextCompactor 的退避冷却把关。
    private val compactionFailureCounts = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Int>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>) = size > 64
        }
    )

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

    /** 手动压缩带上会话上下文，让固定开销（系统提示+工具）按真实请求口径计入预算。 */
    override suspend fun compactSession(context: AgentContext, onEvent: suspend (AgentEvent) -> Unit): Boolean {
        val sessionId = (context.turn?.sessionRef as? SessionRef.Room)?.opaqueId
            ?: context.sessionId
            ?: return false
        return runCompactor.compactSession(sessionId, context, onEvent)
    }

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
                // 插话重发同样计入迭代计数（仅作统计，单轮不设上限）。
                newState = state.copy(iterations = state.iterations + 1)
                effects.add(AgentSideEffect.CallLlm)
            }
            is AgentAction.InterjectionInterrupted -> {
                // 部分正文/思考进上下文（与已落库气泡同 id），插话在 CallLlm 前
                // 紧随其后注入，模型能看到自己说到哪、用户又补充了什么。
                val partial = if ((action.content.isNotBlank() || action.reasoning.isNotBlank()) &&
                    state.messages.none { it.id == action.messageId }
                ) {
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
     * 直接插入（仅模型请求阶段）：[block]（一次模型请求）运行期间有插话入队，
     * 立即以 [InterjectionInterrupt] 取消该子协程，调用方随即带插话重新
     * 请求模型——不等回复写完再多等一轮首字节。整轮父协程不取消；
     * 用户点停止时父协程取消照常传播，捕获方以 isActive 区分。
     *
     * 工具阶段（权限确认 + 工具批执行，含 MCP、写文件、命令、子代理）不走
     * 这里：插话只入队，绝不打断正在执行的工具调用，本批自然跑完后在下一次
     * CallLlm 前注入（见 CallLlm 分支的 peek/ack），模型随即读到。
     */
    private suspend fun <T> interruptOnInterjection(
        sessionId: String?,
        afterSeq: Long,
        block: suspend () -> T
    ): T {
        if (sessionId == null) return block()
        return coroutineScope {
            // 结果经独立 outcome 回传，不能直接 await 被取消的 async：
            // 已取消 Deferred 的 await 必抛 CancellationException，流水线
            // catch 插话后正常 return 的 InterjectionInterrupted 会被丢弃，
            // 部分正文不进上下文、迭代不计数、恢复计数不回写，每次插话
            // 都走无预算的 Continue 重发。outcome 无父 Job，block 在取消后
            // 收尾 return 时仍可 complete。
            val outcome = CompletableDeferred<T>()
            val deferred = async {
                try {
                    outcome.complete(block())
                } catch (error: Throwable) {
                    outcome.completeExceptionally(error)
                }
            }
            val watcher = launch {
                interjectionQueue.awaitPendingAfter(sessionId, afterSeq)
                deferred.cancel(InterjectionInterrupt())
            }
            try {
                outcome.await()
            } finally {
                watcher.cancel()
                // 父协程停止时 outcome.await 抛取消，这里把取消传给 block；
                // 正常完成时 deferred 已结束，cancel 无副作用。
                deferred.cancel()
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
        // 压缩失败计数：从该会话上一轮的连续失败数续起，不每轮清零。达到上限后
        // 本轮不再尝试请求前压缩；新一轮回落一格探活一次，避免永久跳过自动压缩。
        // 超限恢复走独立计数，失败过也不堵死恢复路径。
        val compactionSessionKey = currentContext.sessionId
        var compactionFailureCount = compactionSessionKey
            ?.let { compactionFailureCounts[it] ?: 0 }
            ?.coerceAtMost(2) ?: 0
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
        // 上下文构成。重发时只估算新增尾部（部分输出/插话），
        // 跳过提示词刷新与全量构成估算，流水线据此跳过压缩检查等前置处理，
        // 插话一到就发请求，不再多等一轮本地处理才等首字节。
        var lastPredictedInput = 0
        var lastSentMessageCount = -1
        var lastBreakdown: ContextTokenEstimator.Breakdown? = null
        var interjectionResendPending = false
        var overflowRecoveryCount = 0
        var snapshotRecoveryTried = false
        // 共享用户重试预算：内层瘦身与外层压缩 InitRequest 重发共用，
        // 重入时带入已消耗次数不重置；非 InitRequest 结果（成功/工具/
        // 报错/插话）后清零，下一逻辑请求重新计。
        var retriesConsumed = 0
        // 已因请求失败放回队列补发过的插话 seq：每批只补发一次，
        // 确定性错误（鉴权等）下不无界 claim→失败→放回循环。
        val interjectionRetrySeqs = mutableSetOf<Long>()
        // 单轮迭代次数不设上限：工具调用、truncated 自动续写与插话续跑
        // 一直跑到模型给出最终回复、用户停止或请求出错为止。
        while (!state.isFinished && actionQueue.isNotEmpty()) {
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
                        // 生成阶段插入会打断当前生成随即重发（见 interruptOnInterjection），
                        // 工具阶段插入不打断工具，本批跑完走到这里时同样在此注入。
                        val sid = currentContext.sessionId
                        // watcher 基线在 peek 前取：已待读的本轮注入，基线之后
                        // 新入队的才打断本次请求，restore 放回的旧插话不误伤。
                        var interjectionBaselineSeq =
                            sid?.let { interjectionQueue.currentSeq() } ?: 0L
                        val pendingInterjections = sid?.let { interjectionQueue.peek(it) }.orEmpty()
                        var injectedInterjections: List<com.hulicode.feature.agent.domain.notification.AgentInterjection> =
                            emptyList()
                        if (pendingInterjections.isNotEmpty()) {
                            val knownIds = state.messages.mapTo(HashSet()) { message ->
                                when (message) {
                                    is AgentMessage.UserMessage -> message.id
                                    is AgentMessage.AssistantMessage -> message.id
                                    is AgentMessage.ToolResultMessage -> message.id
                                }
                            }
                            // 基线与 peek 之间入队的已被本批注入，基线须
                            // 推进到本批最大 seq，否则 watcher 立即打断
                            // 这个已带插话的请求（自打断空转）。
                            interjectionBaselineSeq = maxOf(
                                interjectionBaselineSeq,
                                pendingInterjections.maxOf { it.seq }
                            )
                            val fresh = pendingInterjections
                                .filter { it.dbId.isBlank() || it.dbId !in knownIds }
                                .distinctBy { it.dbId.ifBlank { "seq:" + it.seq } }
                            injectedInterjections = fresh
                            if (fresh.isNotEmpty()) {
                                state = state.copy(
                                    messages = state.messages + fresh.map { item ->
                                        AgentMessage.UserMessage(
                                            id = item.dbId.ifBlank { UUID.randomUUID().toString() },
                                            // 插话附件与普通发送一致进上下文（文本清单），
                                            // 只带图片会让模型看不到插话附带的文件路径。
                                            content = attachmentContextText(item.modelMessage, item.inputAttachments),
                                            images = item.inputImages
                                        )
                                    }
                                )
                            }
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
                        // ack 推迟到真正发请求前：提示词刷新/估算抛错时
                        // 插话仍在队列，收尾补发不被吞。
                        sid?.let { interjectionQueue.ack(it, pendingInterjections.map { item -> item.seq }) }
                        val result = try {
                            interruptOnInterjection(sid, interjectionBaselineSeq) {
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
                            retriesAlreadyConsumed = retriesConsumed,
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
                            // 只认确切的插话取消原因（含包装链）：此前以
                            // pendingCount>0 兜底会把恰逢插话入队的 provider
                            // 超时误判为插话，吞掉超时绕过重试上限无界重发。
                            val byInterjection = generateSequence<Throwable>(interrupted) {
                                it.cause
                            }.any { it is InterjectionInterrupt }
                            if (!currentCoroutineContext().isActive || !byInterjection) {
                                throw interrupted
                            }
                            null
                        } catch (error: Exception) {
                            // ack 后流水线抛错（非 LlmError 结果）：本批
                            // 插话放回队列收尾补发，每批只放回一次。
                            if (sid != null && injectedInterjections.isNotEmpty() &&
                                injectedInterjections.none { it.seq in interjectionRetrySeqs }
                            ) {
                                interjectionRetrySeqs.addAll(injectedInterjections.map { it.seq })
                                interjectionQueue.restore(sid, injectedInterjections)
                            }
                            throw error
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
                        compactionSessionKey?.let { key ->
                            if (compactionFailureCount > 0) {
                                compactionFailureCounts[key] = compactionFailureCount
                            } else {
                                compactionFailureCounts.remove(key)
                            }
                        }
                        overflowRecoveryCount = result.overflowRecoveryCount
                        snapshotRecoveryTried = result.snapshotRecoveryTried
                        retriesConsumed = if (result.nextAction is AgentAction.InitRequest) {
                            result.retriesConsumed
                        } else {
                            0
                        }
                        hookToolCalls += result.toolCalls
                        // 插话注入即 ack：本请求失败时队列已空、收尾补发
                        // 无从认领，插话本轮被吞（只剩气泡）。失败时把
                        // 本批放回队列，运行收尾补发一轮；每批只放回
                        // 一次，确定性错误不循环。上下文类确定性错误
                        // （预算/拦截）重发同结果，不放回。
                        val llmError = result.nextAction as? AgentAction.LlmError
                        if (llmError != null && sid != null &&
                            injectedInterjections.isNotEmpty() &&
                            llmError.reasonCode !in setOf(
                                "CONVERSATION_BLOCKED",
                                "model_context_too_small",
                                "input_budget_exceeded",
                                "model_context_window_exceeded"
                            ) &&
                            injectedInterjections.none { it.seq in interjectionRetrySeqs }
                        ) {
                            interjectionRetrySeqs.addAll(
                                injectedInterjections.map { it.seq }
                            )
                            val dropped = interjectionQueue.restore(
                                sid, injectedInterjections
                            )
                            FileLogger.w(
                                TAG,
                                "插话注入后请求失败，放回队列补发: count=" +
                                    "${injectedInterjections.size}, dropped=$dropped, " +
                                    "error=${llmError.error.take(120)}"
                            )
                        }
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
                        // 权限判定/等待弹窗期间插话不打断：插话只入队，弹窗与
                        // 随后的工具执行照常进行，本批跑完后在下一次 CallLlm
                        // 前注入。用户点停止仍整轮取消（父协程传播）。
                        actionQueue.addLast(
                            toolPipeline.authorize(
                                effect.toolCall, currentContext, hook, delegations,
                                availableToolNames
                            ) { send(it) }
                        )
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
                        // 工具重复调用不检测不打断，用户插话同样不打断本批执行：
                        // MCP、写文件、命令、子代理等调用一律跑完拿到真实结果，
                        // 插话在本批结束后的下一次 CallLlm 前注入，模型读到后
                        // 再调整后续步骤，不再合成「结果未知」的中断结果。
                        val (updatedContext, batchResults) = toolPipeline.executeBatch(
                            effect.toolCalls, currentContext, delegations, hook
                        ) { send(it) }
                        currentContext = updatedContext
                        actionQueue.addLast(AgentAction.ToolBatchFinished(batchResults))
                    }
                }
            }
            // 插话不生效的主因：用户在最终回复（无工具调用）流式期间插入，
            // 本轮随后直接结束、没有下一次模型请求，插话永远留在队列里无人读。
            // 收尾前复查：有待读插话就续跑一次模型请求（CallLlm 前会注入），
            // 仍在同一轮内，不重开轮次。
            if (state.isFinished &&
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
        // onCompletion 抛错会把 cancelled 换成真异常给收集方，隔离。
        runCatching { pluginHookDispatcher.dispatchRunFinished(
            sessionId = hook.sessionId,
            runId = hook.runId,
            mode = hookMode,
            scope = hook.scope,
            agentName = hook.agentName,
            status = status,
            toolCalls = hookToolCalls,
            errorCode = code
        ) }
    }
    }

    /**
     * 为新建会话生成标题：默认跟随当前聊天模型，配置了标题总结专用模型则用之。
     * 提示词来自 [SystemPromptProvider] 的 `agent/title-generator.md`。
     * 生成失败或取不到标题时返回 null（调用方保留临时标题）。
     */
    override suspend fun generateTitle(sessionId: String, request: String): String? = runCatchingCancellable {
        val provider = modelResolver.titleProvider(sessionId) ?: modelResolver.effectiveProvider(sessionId)
        val prompt = promptProvider.resolvePrompt(TITLE_GENERATOR_FILE)
            .replace(LEADING_COMMENT, "")
        val callStartWall = System.currentTimeMillis()
        val callStartElapsed = SystemClock.elapsedRealtime()
        var callCompleted = false
        var callError: String? = null
        var usage: AIResponse? = null
        val messages = listOf(AgentMessage.UserMessage(content = request))
        // 旁路封顶：输出压到标题量级且不带重复惩罚；provider 为独立实例，
        // 仍在 finally 恢复原值，避免复用时把封顶带进主对话。
        val originalMaxOutputTokens = provider.maxOutputTokens
        val originalPenalty = provider.repetitionPenalty
        provider.maxOutputTokens = minOf(
            originalMaxOutputTokens?.takeIf { it > 0 } ?: TITLE_MAX_OUTPUT_TOKENS,
            TITLE_MAX_OUTPUT_TOKENS
        )
        provider.repetitionPenalty = RepetitionPenalty.DISABLED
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
            provider.maxOutputTokens = originalMaxOutputTokens
            provider.repetitionPenalty = originalPenalty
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
            runCatchingCancellable {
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

    override suspend fun generateCommitMessage(diff: String): String? = runCatchingCancellable {
        if (diff.isBlank()) return@runCatchingCancellable null
        val provider = modelResolver.effectiveProvider(sessionId = null)
        val prompt = promptProvider.resolvePrompt(COMMIT_GENERATOR_FILE)
            .replace(LEADING_COMMENT, "")
        val truncatedDiff = diff.take(12000)
        // 旁路封顶同标题：输出压到提交信息量级且不带重复惩罚，调用后恢复原值。
        val originalMaxOutputTokens = provider.maxOutputTokens
        val originalPenalty = provider.repetitionPenalty
        provider.maxOutputTokens = minOf(
            originalMaxOutputTokens?.takeIf { it > 0 } ?: COMMIT_MAX_OUTPUT_TOKENS,
            COMMIT_MAX_OUTPUT_TOKENS
        )
        provider.repetitionPenalty = RepetitionPenalty.DISABLED
        val resp = try {
            provider.complete(
                systemPrompt = prompt,
                messages = listOf(AgentMessage.UserMessage(content = "git diff:\n```diff\n$truncatedDiff\n```")),
                tools = emptyList()
            )
        } finally {
            provider.maxOutputTokens = originalMaxOutputTokens
            provider.repetitionPenalty = originalPenalty
        }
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
