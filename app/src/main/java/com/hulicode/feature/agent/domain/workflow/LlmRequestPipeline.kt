package com.hulicode.feature.agent.domain.workflow

import android.os.SystemClock
import android.util.Base64
import com.hulicode.core.util.FileLogger
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.agent.domain.hook.AgentHookDispatcher
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.id
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.AgentHttpRequestContext
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty
import com.hulicode.feature.agent.domain.provider.EnrichedHttpException
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.provider.ThinkingSignatureInvalidException
import com.hulicode.feature.agent.domain.provider.extractRawErrorBody
import com.hulicode.feature.agent.domain.provider.isBadRequestError
import com.hulicode.feature.agent.domain.provider.isConversationBlocked
import com.hulicode.feature.agent.domain.provider.ContextLimitLearning
import com.hulicode.feature.agent.domain.provider.contextLimitFromOverflowError
import com.hulicode.feature.agent.domain.provider.contextLimitFromOverflowText
import com.hulicode.feature.agent.domain.provider.isContextOverflowError
import com.hulicode.feature.agent.domain.provider.isGatewayTimeoutError
import com.hulicode.feature.agent.domain.provider.isRecoverableInvalidParamsError
import com.hulicode.feature.agent.domain.provider.isMultimodalNotEnabledError
import com.hulicode.feature.agent.domain.provider.isUnsupportedPenaltyError
import com.hulicode.feature.agent.domain.provider.PenaltyLearning
import com.hulicode.feature.agent.domain.provider.maxOutputTokensLimitFromError
import com.hulicode.feature.agent.domain.provider.MaxTokensLearning
import com.hulicode.feature.agent.domain.provider.isUnsupportedMaxTokensFieldError
import com.hulicode.feature.agent.domain.provider.toRetryErrorInfo
import com.hulicode.feature.agent.domain.provider.RetryErrorInfo
import com.hulicode.feature.agent.domain.provider.RetryErrorKind
import com.hulicode.feature.agent.domain.provider.clampedFrom
import com.hulicode.feature.agent.domain.provider.model.ModelContextPolicy
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopPreferences
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopSettings
import com.hulicode.feature.agent.domain.workflow.loop.LoopAbort
import com.hulicode.feature.agent.domain.workflow.loop.LoopGuardConfig
import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.agent.domain.workflow.loop.LoopJudge
import com.hulicode.feature.agent.domain.workflow.loop.LoopJudgeAction
import com.hulicode.feature.agent.domain.workflow.loop.LoopKinds
import com.hulicode.feature.agent.domain.workflow.loop.LoopRetryPolicy
import com.hulicode.feature.agent.domain.workflow.loop.ReasoningLoopGuard
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.reasoningPlanFor
import com.hulicode.feature.agent.domain.provider.wireSummary
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.model.AgentAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val HISTORY_STRUCTURE_MARKERS = listOf(
    "invalid `signature` in `thinking` block",
    "invalid signature in thinking block",
    "thinking block",
    "thinking signature",
    "thought signature",
    "redacted_thinking",
    "thought_signature",
    "thoughtsignature",
    "encrypted_content",
    "encrypted content",
    "reasoning_text",
    "reasoning text",
    "reasoning_content",
    "reasoning item",
    "tool_use",
    "tool_result",
    "tool_calls",
    "tool_call_id",
    "tool call id",
    "tool_call",
    "function_call",
    "function_call_output",
    "function_response",
    "functionresponse",
    "call_id",
    "content block",
    "messages with role 'tool'",
    "messages with role \"tool\"",
    "must be followed by tool messages",
    "insufficient tool messages",
    "function call turn",
    "function response turn",
    "function call is missing",
    "tool call is missing"
)

private val HISTORY_STRUCTURE_POSITION = Regex("""(?:messages|input)(?:\.\d+|\[\d+\])""")

private fun historyStructureErrorText(error: Throwable): String = buildString {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6) {
        val node = current
        node.message?.let { append(it).append('\n') }
        when (node) {
            is EnrichedHttpException -> node.upstreamErrorBody?.let { append(it).append('\n') }
            is StreamApiException -> node.code?.let { append(it).append('\n') }
            is HttpException -> runCatching { node.extractRawErrorBody() }.getOrNull()?.let { append(it).append('\n') }
            else -> {}
        }
        current = node.cause
        depth++
    }
}.lowercase()

/**
 * 判断 400/无效请求错误是否明确指向历史结构（thinking 签名、工具配对或快照结构字段）。
 * 普通 400（参数错误、模型不存在等）不得据此清库剥快照；上下文超限与拦截错误另有恢复路径。
 */
internal fun isHistoryStructureError(error: Throwable): Boolean {
    if (isConversationBlocked(error)) return false
    if (isContextOverflowError(error)) return false
    if (!isBadRequestError(error)) return false
    val text = historyStructureErrorText(error)
    if (HISTORY_STRUCTURE_MARKERS.any { it in text }) return true
    return HISTORY_STRUCTURE_POSITION.containsMatchIn(text) &&
        (text.contains("thinking") || text.contains("signature") || text.contains("tool") ||
            text.contains("function") || text.contains("reasoning") || text.contains("block"))
}


/**
 * 用户重试预算共享判定：内层超窗瘦身、参数纠正、provider 原样重试
 * 与外层压缩后 InitRequest 重发共用同一份 [consumed] 计数，
 * 总重发次数不超过用户设置。填 0 永不自动重发。
 */
internal fun sharedRetryBudgetAllows(consumed: Int, userMaxRetries: Int): Boolean =
    userMaxRetries > 0 && consumed.coerceAtLeast(0) < userMaxRetries

/** 消费一次共享预算；预算不足返回 null（调用方不得重发）。 */
internal fun consumeSharedRetryBudget(consumed: Int, userMaxRetries: Int): Int? =
    if (sharedRetryBudgetAllows(consumed, userMaxRetries)) consumed.coerceAtLeast(0) + 1 else null

/**
 * 单次模型请求的流水线：请求前压缩与输入预算判定、派发请求级 hook、流式调用与用量结算、
 * 签名失效 / 上下文超限的恢复重发、失败时的部分输出落库，以及调用统计记录与模型直出图片落盘。
 */
@Singleton
class LlmRequestPipeline @Inject constructor(
    private val runCompactor: RunCompactor,
    private val modelResolver: WorkflowModelResolver,
    private val pluginHookDispatcher: AgentHookDispatcher,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val fileAccess: FileAccessProvider,
    private val callRecorder: LlmCallRecorder,
    private val loopPreferences: ReasoningLoopPreferences = ReasoningLoopPreferences.Default
) {
    private companion object {
        const val TAG = "LlmRequestPipeline"
        /** 模型直出图片落盘目录（与 GenerateImageTool 保持一致）。 */
        const val GENERATED_IMAGE_DIR = "~/.hulicode/generated-images"
        const val MAX_GENERATED_IMAGE_BYTES = 20L * 1024 * 1024
        /** 本轮请求前压缩最多失败几次；达到后跳过请求前压缩，超限恢复仍可走。 */
        const val MAX_COMPACTION_FAILURES = 3
        /** 上下文超限最多恢复几轮，每轮目标预算逐轮收紧，保证 InitRequest 循环有界。 */
        const val MAX_OVERFLOW_RECOVERIES = 3
        /** 等收集方落库完成信号的上限；正常落库远快于此，超时说明收集方漏完成。 */
        // 收集方正常落库远快于此；8 秒仍未完成说明收集方漏信号，
        // 不再白等 30 秒才继续（工具结果保序靠收集方顺序处理）。
        const val PERSISTED_AWAIT_TIMEOUT_MS = 8_000L
        /** 插话部分输出发送上限：缓冲满/收集方卡住时不无界挂死整轮。 */
        const val PARTIAL_EMIT_TIMEOUT_MS = 5_000L
        /**
         * 主对话单轮请求级输出封顶：元数据 outputTokens 是模型能力上限（如免费模型 640k），
         * 不是每轮该发的 max_tokens；请求实际下发 min(元数据上限, 本值)，再叠加已学上限、
         * 预瘦身与输入 clamp 的既有收紧。仅封顶本轮请求，不改模型元数据本身。
         */
        const val MAIN_REQUEST_MAX_OUTPUT_TOKENS = 32_768
    }

    suspend fun call(
        state: AgentSessionState,
        context: AgentContext,
        tools: List<AgentTool>,
        provider: AIProvider,
        systemPrompt: String,
        modelMetadata: ModelMetadata,
        baselineEstimate: Int,
        baselineUsage: Int,
        compactionFailureCount: Int,
        overflowRecoveryCount: Int,
        hook: RunHookContext,
        snapshotRecoveryTried: Boolean = false,
        // 上一轮 InitRequest 重发带入的已消耗用户重试次数：内层瘦身与
        // 外层压缩重发共用预算，重入不重置（见 LlmCallResult.retriesConsumed）。
        retriesAlreadyConsumed: Int = 0,
        // 插话重发快速通道：上一请求刚以同一提示词/工具/历史前缀发送过，
        // 工作流给出锚点预测量+新增尾部增量。>0 且未超预算时跳过固定开销
        // 估算、请求前压缩检查与首发预压缩——这些在上一请求已判定过，
        // 重发再跑一遍只会推迟首字节（大上下文时压缩检查/估算尤其明显，
        // 偶发触发压缩还会多等一轮摘要调用）。超预算则回落完整路径。
        knownPredictedInput: Int = 0,
        sendEvent: suspend (AgentEvent) -> Unit
    ): LlmCallResult {
        val prep = when (val outcome = prepareRequest(
            state, context, tools, provider, systemPrompt, modelMetadata,
            baselineEstimate, baselineUsage, compactionFailureCount,
            overflowRecoveryCount, hook, snapshotRecoveryTried,
            retriesAlreadyConsumed, knownPredictedInput, sendEvent
        )) {
            is PrepareOutcome.Early -> return outcome.result
            is PrepareOutcome.Ready -> outcome.prep
        }
        val roomSessionId = prep.roomSessionId
        val effectiveSystemPrompt = prep.effectiveSystemPrompt
        val effectiveReasoningEffort = prep.effectiveReasoningEffort
        val loopSettings = prep.loopSettings
        val learnedContextLimit = prep.learnedContextLimit
        val effectiveMetadata = prep.effectiveMetadata
        val loopGuardConfig = prep.loopGuardConfig
        var currentState = prep.currentState
        var currentBaselineEstimate = prep.currentBaselineEstimate
        var currentBaselineUsage = prep.currentBaselineUsage
        var compactionFailures = prep.compactionFailures
        // 请求前阶段的 compactionEvent 捕获的是 prepareRequest 内的计数变量，
        // 此后恢复路径改用捕获本函数计数变量的新 lambda，计数口径不变。
        val compactionEvent: suspend (AgentEvent) -> Unit = { event ->
            when (event) {
                is AgentEvent.CompactionFailed -> compactionFailures++
                // 本地兜底只进内存不落库：按失败计数，否则每轮清零、
                // 请求前压缩每轮重跑摘要计费，退避形同虚设。
                is AgentEvent.CompactionCompleted ->
                    if (event.summary.usedLocalFallback) compactionFailures++
                    else compactionFailures = 0
                else -> Unit
            }
            sendEvent(event)
        }
        var overflowRecoveries = prep.overflowRecoveries
        var snapshotRecoveryTriedState = prep.snapshotRecoveryTriedState
        var compactedMessages = prep.compactedMessages
        val inputBudget = prep.inputBudget
        val configuredContext = prep.configuredContext
        val fastResend = prep.fastResend
        var requestEstimate = prep.requestEstimate
        var predictedInput = prep.predictedInput
        val gatewayOriginalPredicted = prep.gatewayOriginalPredicted
        val fixedOverhead = prep.fixedOverhead
        val compactionProvider = prep.compactionProvider


        val requestId = UUID.randomUUID().toString()
        pluginHookDispatcher.dispatchRequestStarted(
            sessionId = hook.sessionId,
            runId = hook.runId,
            requestId = requestId,
            mode = context.mode.name,
            scope = hook.scope,
            agentName = hook.agentName,
            messageCount = compactedMessages.size,
            toolCount = tools.size,
            estimatedInputTokens = predictedInput
        )
        // 没有可信会话上下文时不创建请求身份，HTTP hook 中相关字段保持 null。
        val httpContext = hook.sessionId?.let { sessionId ->
            AgentHttpRequestContext(
                runId = hook.runId,
                sessionId = sessionId,
                scope = hook.scope,
                agentName = hook.agentName,
                mode = context.mode.name,
                requestId = requestId
            )
        }

        val callStartElapsed = SystemClock.elapsedRealtime()
        val callStartWall = System.currentTimeMillis()
        var callError: String? = null
        var callCompleted = false
        var hookToolCalls = 0
        var callDurationMillis: Int? = null
        val responseMessageId = UUID.randomUUID().toString()
        val stream = StreamAccumulator(callStartElapsed, responseMessageId, emit = sendEvent)
        var nextAction: AgentAction? = null
        var messageUsageForEvent: ContextTokenEstimator.TokenUsageResolution? = null
        var messageUsageStatus: String? = null
        // 提交点：最终 AssistantText 已发出后插话只入队等下一次请求注入，
        // 不得再发同 id 部分消息覆盖已落库的 toolCalls/签名/附件。
        var finalAssistantEmitted = false
        var judgeProvider: AIProvider? = null
        // 本轮发送包被瘦身过（字节/预瘦身/网关恢复）：返回给工作流的
        // 插话锚点预测必须按未瘦身历史复估，不能用瘦身副本的体量——
        // 否则插话快速通道跳过压缩、实际重发全量再撞 504。
        var slimmedAttempt = false
        // 用户设置的重试总次数（不含首次请求）：填 1000 就是 1000、
        // 填 0 不自动重发。内层超窗瘦身/参数纠正/provider 原样重试
        // 与外层压缩 InitRequest 重发共用这一份预算（retriesConsumed
        // 跨重入带入不重置），此前外层只看 >0 且重入清零，内+外
        // 叠加可远超用户设置。504 网关瘦身重发不计入（级数单独预留）。
        val userMaxRetries = provider.maxNetworkRetries.coerceAtLeast(0)
        var retriesConsumed = retriesAlreadyConsumed.coerceAtLeast(0)

        try {
            val supportsVision = modelResolver.supportsVision(context)
            var messagesToSend = sanitizeImagesForModel(compactedMessages, supportsVision)
            // 字节守卫：token 预算不含图片 base64 与签名快照字节，压缩后
            // token 已降到几万、请求体仍可超 16 MiB 被转换器直接拒绝且
            // 此前无恢复路径。发送前按字节瘦身副本（剥旧图/裁工具输出），
            // 不落库、不动历史，最新一条带图消息优先保留。
            val byteFit = withContext(Dispatchers.Default) {
                GatewayTimeoutRecovery.fitRequestBodyBytes(
                    effectiveSystemPrompt, messagesToSend, tools
                )
            }
            if (byteFit.first !== messagesToSend) {
                FileLogger.w(
                    TAG,
                    "请求体字节瘦身: beforeBytes=${byteFit.second}, " +
                        "afterBytes=${GatewayTimeoutRecovery.estimateRequestBytes(effectiveSystemPrompt, byteFit.first, tools)}, " +
                        "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                )
                messagesToSend = byteFit.first
                slimmedAttempt = true
            }
            // 部分 Messages 端点会在生成前校验输入与 max_tokens 的总和：按本轮预测输入临时收紧输出上限。
            val contextWindow = effectiveMetadata.contextTokens.takeIf { it > 0 } ?: ModelContextPolicy.DEFAULT_CONTEXT_TOKENS
            var outputLimit = minOf(
                provider.maxOutputTokens?.takeIf { it > 0 }
                    ?: ModelContextPolicy.outputReserveTokens(effectiveMetadata),
                MAIN_REQUEST_MAX_OUTPUT_TOKENS
            )
            // 跨轮学到的部署实际上限：首发就压到该值，不再每轮先撞一次 400。
            MaxTokensLearning.learnedLimit(provider.providerId, provider.baseUrl, provider.model)
                ?.let { outputLimit = minOf(outputLimit, it) }
            // 辅助判定模型（深度思考设置）：未选/装配失败为 null，回退本地规则。
            judgeProvider = if (loopSettings.detectionEnabled &&
                LoopJudge.needsJudge(loopSettings.detectionMode, loopSettings.judgeModel.isNotBlank())
            ) {
                runCatchingCancellable {
                    modelResolver.loopJudgeProvider(
                        loopSettings.judgeProviderId, loopSettings.judgeModel, context.sessionId
                    )?.also { judge ->
                        // judge 在主流暂停期间被调用：与主请求同供应商且并发上限=1 时，
                        // judge 会排在主请求后面、主请求等 judge 结论，死等到判定超时。
                        // 同供应商的 judge 实例绕过并发限流（它本就是主请求的一部分）。
                        if (judge.providerId.isNotBlank() && judge.providerId == provider.providerId) {
                            judge.requestConcurrencyLimiter = null
                        }
                    }
                }.getOrNull()
            } else {
                null
            }
            if (loopSettings.detectionEnabled && loopSettings.detectionMode != LoopDetectionMode.LOCAL_ONLY &&
                judgeProvider == null
            ) {
                FileLogger.w(
                    LoopJudge.LOG_TAG,
                    "疑似判定回退本地规则: 未选辅助模型或装配失败, mode=${loopSettings.detectionMode}, " +
                        "judgeModel=${loopSettings.judgeModel}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                )
            }
            var autoRetriesUsed = 0
            var gatewayRecoveriesUsed = 0
            // 上游 400 invalid params（code 11133 等 server_error 包装）降参恢复级数，
            // 与网关瘦身共用三级动作但独立计数、不限体量。
            var invalidParamsRecoveriesUsed = 0
            // 本地请求体 16 MiB 守卫（request_too_large）瘦身重发级数，独立计数。
            var requestTooLargeRecoveriesUsed = 0
            // 上下文超窗 400 内层逐级瘦身/压缩重发级数，独立计数。
            var overflowRecoveriesUsed = 0
            var multimodalStripped = false
            var maxTokensCorrections = 0
            var maxTokensFieldSwitched = false
            // 跨轮学习：此前已确认该渠道该模型不接受惩罚参数时，首发就不下发，
            // 工具循环每轮/新会话不再各撞一次 400（见 PenaltyLearning）。
            var disableRepetitionPenalty = PenaltyLearning.shouldDisable(
                provider.providerId, provider.baseUrl, provider.model
            )
            // 本轮已消耗的已吐字断流重发次数：限次按整轮计数，纠正/瘦身进入
            // 新阶段时不清零（此前每阶段各拿一份限次，重复生成重复计费）。
            var postContentResendsUsed = 0
            var retryPrefixText = ""
            var attemptContext = context
            // 首发前预瘦身：大体量先裁工具输出/激进裁剪，思考档强制 low
            // 落到请求，不等第一次 504。裁后复估：仍 >60k 就全量最小包
            // （含最近工具结果与数组入参），不带着未验收的大包首发。
            // 纯裁剪只改喂模型副本；>=150k 的压缩已在上方落库。
            val preSlim = GatewayTimeoutRecovery.preSlimLevel(predictedInput, inputBudget)
            var attemptMessages = when {
                preSlim >= 2 -> GatewayTimeoutRecovery.aggressiveTrim(messagesToSend).first
                preSlim == 1 -> GatewayTimeoutRecovery.trimOldToolOutputs(
                    messagesToSend, keepRecent = 1, maxChars = 600
                ).first
                else -> messagesToSend
            }
            var attemptPrompt = effectiveSystemPrompt
            if (preSlim > 0) slimmedAttempt = true
            if (preSlim > 0) {
                var preSlimEstimate =
                    ContextTokenEstimator.estimate(attemptPrompt, attemptMessages, tools)
                if (preSlimEstimate > GatewayTimeoutRecovery.COMPACT_TARGET_TOKENS) {
                    attemptMessages = GatewayTimeoutRecovery.trimOldToolOutputs(
                        GatewayTimeoutRecovery.aggressiveTrim(
                            attemptMessages, keepRecentMessages = 0
                        ).first,
                        keepRecent = 0, maxChars = 400
                    ).first
                    preSlimEstimate =
                        ContextTokenEstimator.estimate(attemptPrompt, attemptMessages, tools)
                }
                FileLogger.w(
                    TAG,
                    "大上下文首发前预瘦身(level=$preSlim): predictedInput=$predictedInput, " +
                        "attemptEstimate=$preSlimEstimate, inputBudget=$inputBudget, " +
                        "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                )
            }
            var attemptEffort = if (preSlim > 0) {
                GatewayTimeoutRecovery.lowerEffort(effectiveReasoningEffort)
            } else {
                effectiveReasoningEffort
            }
            // 大包同时压输出上限：网关窗口耗在首字节+生成时长上，
            // 64k/640k 输出上限与大输入叠加只会更慢撞 504。
            if (preSlim >= 2) outputLimit = minOf(outputLimit, 16_384)
            else if (preSlim == 1) outputLimit = minOf(outputLimit, 32_768)
            // 确认循环后自动重试本轮：不清空会话历史与工具结果（attemptMessages 始终以
            // messagesToSend 为底），只截断复读、保留已生成有效内容并追加防循环指令续跑。
            var firstAttempt = true
            while (true) {
            val loopGuard = ReasoningLoopGuard(loopGuardConfig, callStartElapsed)
            val basePenalty = provider.repetitionPenalty ?: RepetitionPenalty.DEFAULT
            provider.repetitionPenalty = if (disableRepetitionPenalty) {
                // 降参恢复：惩罚参数是上游最常拒收的可选参数之一，整组不下发。
                RepetitionPenalty.DISABLED
            } else {
                basePenalty.copy(
                    frequencyPenalty = attemptContext.loopGuard.frequencyPenalty ?: basePenalty.frequencyPenalty,
                    presencePenalty = attemptContext.loopGuard.presencePenalty ?: basePenalty.presencePenalty
                )
            }
            // 插话重发快速通道首尝试复用锚点预测，不再全量估算历史：
            // 第二次插话时历史叠加 partial/插话，全量估算与请求序列化、
            // 落库峰值叠加易 OOM 闪退。瘦身/重试改动后仍重新估算。
            val attemptPredicted = if (firstAttempt && fastResend && preSlim == 0) {
                predictedInput
            } else {
                ContextTokenEstimator.estimate(attemptPrompt, attemptMessages, tools)
            }
            firstAttempt = false
            provider.clampOutputTokensForInput(attemptPredicted, contextWindow, outputLimit)
            // 大上下文 504 先原样退避重试 2 次（瞬时拥堵手动重发常能过，
            // 计入用户次数），连续失败才抛回这里换更小的包；已瘦身阶段
            // 不再原样重试。锁定口径取原始预测与本阶段体量较大者：
            // 预瘦身/瘦身后 attemptPredicted 跌破阈值也不解除锁定、不回落
            // 原样重发。瘦身五级用完后解除阶段预算，以最小包按用户剩余
            // 次数重试（用户自定义次数在此生效）。
            val stagePredicted = maxOf(gatewayOriginalPredicted, predictedInput, attemptPredicted)
            provider.gatewayStageRetries = if (
                GatewayTimeoutRecovery.shouldRecover(
                    stagePredicted, gatewayRecoveriesUsed, gatewayOriginalPredicted,
                    inputBudget, fixedOverhead
                )
            ) {
                GatewayTimeoutRecovery.stageIdenticalRetries(gatewayRecoveriesUsed)
            } else {
                null
            }
            provider.alreadyUsedRetries = retriesConsumed
            provider.alreadyUsedPostContentResends = postContentResendsUsed
            try {
                try {
                    provider.completeStream(
                        systemPrompt = attemptPrompt,
                        messages = attemptMessages,
                        tools = tools,
                        reasoningEffort = attemptEffort,
                        fastMode = context.fastMode,
                        httpContext = httpContext
                    ).collect { chunk ->
                        val now = SystemClock.elapsedRealtime()
                        if (chunk is AIStreamChunk.Retrying) {
                            retriesConsumed++
                            loopGuard.resetForRetry()
                        } else if (chunk is AIStreamChunk.KeySwitched) {
                            // Key 切换也是一次实际重发：计入用户重试总次数，
                            // 否则跨瘦身阶段 alreadyUsedRetries 漏计、实际请求超设置。
                            retriesConsumed++
                            loopGuard.resetForRetry()
                        } else if (loopSettings.detectionEnabled) {
                            val abort = when (chunk) {
                                is AIStreamChunk.ReasoningDelta -> loopGuard.onReasoningDelta(chunk.text, now)
                                is AIStreamChunk.TextDelta -> loopGuard.onTextDelta(chunk.text, now)
                                is AIStreamChunk.ToolCallDeclared -> {
                                    loopGuard.onToolCallDeclared(now)
                                    null
                                }
                                AIStreamChunk.RequestStarted -> {
                                    loopGuard.onRequestStarted(now)
                                    null
                                }
                                else -> null
                            }
                            if (loopGuard.takeWatchdogWarning(now)) {
                                FileLogger.w(
                                    TAG,
                                    "无进展看门狗预警: model=${provider.model}, elapsedMs=${now - callStartElapsed}, " +
                                        "reasoningTokens=${loopGuard.reasoningTokens}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                                )
                            }
                            if (abort != null) {
                                val judgedNormal = judgeSuspectedLoop(
                                    judgeProvider, abort, chunk, stream, provider.model, hook
                                )
                                if (judgedNormal) {
                                    // 辅助模型判定正常：抑制本请求后续检测，继续原流，已生成内容不丢。
                                    loopGuard.suppressDetection()
                                } else {
                                    throw ReasoningLoopInterrupted(abort)
                                }
                            }
                        }
                        stream.onChunk(chunk)
                    }
                } finally {
                    provider.restoreOutputTokens()
                    provider.repetitionPenalty = basePenalty
                    // 阶段预算/已用次数只对本次流式尝试有效，清掉防污染复用的 provider
                    // （压缩摘要、下一轮调用都应从用户总次数重新算）。
                    provider.gatewayStageRetries = null
                    provider.alreadyUsedRetries = 0
                    // 已吐字重发计数读回整轮预算再清 provider 字段：纠正/瘦身
                    // 下一阶段从已用次数续起，不清零；清字段防污染复用的 provider。
                    postContentResendsUsed = provider.alreadyUsedPostContentResends
                    provider.alreadyUsedPostContentResends = 0
                }
                break
            } catch (interrupted: ReasoningLoopInterrupted) {
                when (val outcome = handleLoopInterrupt(
                    interrupted, autoRetriesUsed, attemptContext, systemPrompt,
                    context, gatewayRecoveriesUsed, gatewayOriginalPredicted,
                    inputBudget, fixedOverhead,
                    messagesToSend, stream, judgeProvider, callStartElapsed,
                    effectiveSystemPrompt, compactedMessages, tools, provider,
                    hook, responseMessageId, currentState,
                    currentBaselineEstimate, currentBaselineUsage,
                    compactionFailures, overflowRecoveries,
                    snapshotRecoveryTriedState, predictedInput, retriesConsumed, sendEvent
                )) {
                    is LoopInterruptOutcome.Retry -> {
                        autoRetriesUsed = outcome.autoRetriesUsed
                        retryPrefixText = outcome.retryPrefixText
                        attemptContext = outcome.attemptContext
                        attemptPrompt = outcome.attemptPrompt
                        attemptEffort = outcome.attemptEffort
                        attemptMessages = outcome.attemptMessages
                        continue
                    }
                    is LoopInterruptOutcome.Terminal -> {
                        callDurationMillis = outcome.callDurationMillis
                        messageUsageForEvent = outcome.messageUsageForEvent
                        messageUsageStatus = outcome.messageUsageStatus
                        callError = outcome.callError
                        return outcome.result
                    }
                }

            } catch (gatewayError: CancellationException) {
                // 停止/插话取消绝不进网关恢复重发。
                throw gatewayError
            } catch (gatewayError: Exception) {
                val recoveryState = GatewayRecoveryState(
                    messagesToSend, attemptMessages, attemptEffort, outputLimit,
                    multimodalStripped, maxTokensCorrections,
                    maxTokensFieldSwitched, disableRepetitionPenalty,
                    retriesConsumed, invalidParamsRecoveriesUsed,
                    requestTooLargeRecoveriesUsed, overflowRecoveriesUsed,
                    gatewayRecoveriesUsed, compactedMessages, currentState,
                    currentBaselineUsage, currentBaselineEstimate, predictedInput
                )
                try {
                    recoverFromGatewayError(
                        gatewayError, recoveryState, stream, provider, context,
                        tools, attemptPrompt, attemptPredicted,
                        gatewayOriginalPredicted, inputBudget, fixedOverhead,
                        userMaxRetries, supportsVision,
                        roomSessionId, compactionEvent, compactionProvider, hook
                    )
                } finally {
                    // 恢复中途抛错时已改状态也要写回，外层 catch 按更新后
                    // 的 currentState/compactedMessages/predictedInput 恢复。
                    messagesToSend = recoveryState.messagesToSend
                    attemptMessages = recoveryState.attemptMessages
                    attemptEffort = recoveryState.attemptEffort
                    outputLimit = recoveryState.outputLimit
                    multimodalStripped = recoveryState.multimodalStripped
                    maxTokensCorrections = recoveryState.maxTokensCorrections
                    maxTokensFieldSwitched = recoveryState.maxTokensFieldSwitched
                    disableRepetitionPenalty = recoveryState.disableRepetitionPenalty
                    retriesConsumed = recoveryState.retriesConsumed
                    invalidParamsRecoveriesUsed = recoveryState.invalidParamsRecoveriesUsed
                    requestTooLargeRecoveriesUsed = recoveryState.requestTooLargeRecoveriesUsed
                    overflowRecoveriesUsed = recoveryState.overflowRecoveriesUsed
                    gatewayRecoveriesUsed = recoveryState.gatewayRecoveriesUsed
                    compactedMessages = recoveryState.compactedMessages
                    currentState = recoveryState.currentState
                    currentBaselineUsage = recoveryState.currentBaselineUsage
                    currentBaselineEstimate = recoveryState.currentBaselineEstimate
                    predictedInput = recoveryState.predictedInput
                }
                slimmedAttempt = true
                continue

            }
            }
            runCatching { judgeProvider?.close() }
            callDurationMillis = stream.durationElapsed?.toInt()
                ?: (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
            stream.flush()
            val rawFinal = stream.finalResponse ?: AIResponse(content = stream.text.toString())
            // 自动重试续跑时 Final 只含续跑段正文，拼回截断保留的有效前缀。
            val aiResponse = if (retryPrefixText.isNotBlank() &&
                !rawFinal.content.startsWith(retryPrefixText)
            ) {
                rawFinal.copy(content = retryPrefixText + rawFinal.content)
            } else {
                rawFinal
            }
            hookToolCalls = aiResponse.toolCalls.size
            val (persistedImages, attachments) = if (aiResponse.images.isNotEmpty()) {
                persistModelImages(aiResponse.images)
            } else {
                emptyList<AgentImage>() to emptyList()
            }
            callCompleted = true

            var contextExceededUnrecovered = false
            if (aiResponse.stopReason == "model_context_window_exceeded") {
              // 外层压缩重发与内层瘦身共用用户预算：填 0 或预算已被
              // 内层吃光时不重发（此前此处连 >0 都不查，填 0 也重发）。
              if (overflowRecoveries < MAX_OVERFLOW_RECOVERIES &&
                sharedRetryBudgetAllows(retriesConsumed, userMaxRetries)
              ) {
                overflowRecoveries++
                val knownLimit = ContextLimitLearning.observeText(
                    provider.providerId, provider.baseUrl, provider.model, aiResponse.stopDetail
                ) ?: contextLimitFromOverflowText(aiResponse.stopDetail.orEmpty())
                    ?: learnedContextLimit
                val recovery = runCompactor.recoverFromOverflow(
                    currentState.messages,
                    context,
                    compactionProvider(),
                    provider,
                    effectiveSystemPrompt,
                    tools,
                    predictedInput,
                    roomSessionId,
                    compactionEvent,
                    contextLimitHint = GatewayTimeoutRecovery.overflowRecoveryHint(
                        knownLimit, overflowRecoveries, predictedInput, configuredContext
                    )
                )
                if (recovery.compacted) {
                    retriesConsumed = consumeSharedRetryBudget(retriesConsumed, userMaxRetries)
                        ?: retriesConsumed
                    currentState = currentState.copy(messages = recovery.messages)
                    currentBaselineUsage = 0
                    currentBaselineEstimate = 0
                    nextAction = AgentAction.InitRequest(recovery.messages)
                }
              }
              // 恢复失败/次数用完仍按成功收尾会把截断回复当完整结论且清零恢复计数：
              // 改按错误收尾（部分内容照常落库），reasonCode 由 UI 本地化提示压缩/新会话。
              if (nextAction == null) {
                  contextExceededUnrecovered = true
                  callCompleted = false
                  callError = "model_context_window_exceeded"
              }
            }

            if (nextAction == null) {
                val messageUsage = resolveUsageForMessage(
                    reported = aiResponse,
                    status = if (contextExceededUnrecovered) "error" else "success",
                    content = aiResponse.content,
                    reasoning = stream.reasoning.toString(),
                    toolCalls = aiResponse.toolCalls,
                    systemPrompt = effectiveSystemPrompt,
                    messages = compactedMessages,
                    tools = tools,
                    provider = provider
                )
                messageUsageForEvent = messageUsage
                messageUsageStatus = if (contextExceededUnrecovered) "error" else "success"
                currentBaselineEstimate = requestEstimate
                currentBaselineUsage = aiResponse.inputTokens
                sendEvent(
                    AgentEvent.ContextUsage(
                        if (currentBaselineUsage > 0) currentBaselineUsage else messageUsage.inputTokens,
                        inputBudget,
                        currentBaselineUsage <= 0
                    )
                )
                val responseWithReasoning = if (stream.reasoning.isNotEmpty()) {
                    aiResponse.copy(reasoning = stream.reasoning.toString())
                } else {
                    aiResponse
                }

                if (aiResponse.content.isNotBlank() || aiResponse.toolCalls.isNotEmpty() ||
                    attachments.isNotEmpty() || stream.reasoning.isNotBlank()
                ) {
                    val persisted = CompletableDeferred<Unit>()
                    // 提交点在 send 之前置位：send 挂起期间被第二次插话
                    // 取消时 final 元素可能已入 channel，若标志仍为 false
                    // catch 会再发同 id partial，两条同 id AssistantText
                    // 撞收集方/UI（duplicate key 等）闪退。
                    finalAssistantEmitted = true
                    sendEvent(
                        AgentEvent.AssistantText(
                            aiResponse.content,
                            aiResponse.toolCalls,
                            stream.reasoning.toString(),
                            aiResponse.signature ?: "",
                            messageUsage.inputTokens,
                            messageUsage.outputTokens,
                            aiResponse.cachedInputTokens,
                            aiResponse.thinkingBlocksJson ?: "",
                            attachments = attachments,
                            messageId = responseMessageId,
                            persisted = persisted,
                            ttfbMillis = stream.ttfbElapsed?.toInt(),
                            generationWindowMillis = stream.generationWindowMillis(callDurationMillis)
                        )
                    )
                    // 收集方漏完成信号时不能永久卡死整轮：超时后继续，
                    // 落库保序由收集方正常完成信号保证，超时仅作防死锁兜底。
                    withTimeoutOrNull(PERSISTED_AWAIT_TIMEOUT_MS) { persisted.await() }
                }
                if (contextExceededUnrecovered) {
                    nextAction = AgentAction.LlmError(
                        error = aiResponse.stopDetail?.takeIf { it.isNotBlank() }
                            ?: "model_context_window_exceeded",
                        reasonCode = "model_context_window_exceeded"
                    )
                } else {
                    nextAction = AgentAction.LlmResponse(
                        if (persistedImages.isNotEmpty()) responseWithReasoning.copy(images = persistedImages)
                        else responseWithReasoning,
                        messageId = responseMessageId
                    )
                    // 本次调用已成功，允许后续轮次再次发生超限时重新走强制压缩。
                    // compactionFailures 不在此清零：它记录压缩本身的连续失败，
                    // 只由压缩成功事件清零并跨轮保留，配合退避防止每轮重试摘要。
                    overflowRecoveries = 0
                    snapshotRecoveryTriedState = false
                    // 成功实测超过学到的上限即证明误学/渠道放宽，撤销学习。
                    ContextLimitLearning.observeSuccess(
                        provider.providerId, provider.baseUrl, provider.model,
                        aiResponse.inputTokens
                    )
                }
            }
        } catch (interrupted: InterjectionInterrupt) {
            // 用户插话直接打断当前生成：保留已吐出的部分正文/思考落库并进上下文，
            // 随即由工作流带插话重新请求；未写完的工具调用不执行（参数可能残缺），
            // 模型读到插话后自行决定是否重发。父协程已被停止取消时不吞取消。
            // 本协程已被 watcher 取消（isActive 必为 false），以父协程是否活跃
            // 区分插话打断与用户停止整轮：停止时父协程一并取消，不吞取消。
            val parentActive = kotlinx.coroutines.currentCoroutineContext()[
                kotlinx.coroutines.Job
            ]?.parent?.isActive ?: true
            if (!parentActive) throw interrupted
            callDurationMillis = (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
            if (stream.finalResponse != null && !finalAssistantEmitted) {
                // Final 已到但最终气泡还没发就被插话打断：补发同 id
                // 最终消息（NonCancellable 有界），否则气泡不落库、
                // 工具照常执行成孤儿、重启后配对错乱。
                val final = stream.finalResponse!!
                finalAssistantEmitted = true
                withContext(NonCancellable) {
                    runCatching {
                        withTimeoutOrNull(PARTIAL_EMIT_TIMEOUT_MS) {
                            sendEvent(
                                AgentEvent.AssistantText(
                                    content = final.content,
                                    toolCalls = final.toolCalls,
                                    reasoning = stream.reasoning.toString(),
                                    signature = final.signature ?: "",
                                    inputTokens = final.inputTokens,
                                    outputTokens = final.outputTokens,
                                    cachedInputTokens = final.cachedInputTokens,
                                    thinkingBlocksJson = final.thinkingBlocksJson ?: "",
                                    messageId = responseMessageId,
                                    ttfbMillis = stream.ttfbElapsed?.toInt()
                                )
                            )
                        }
                    }
                }
            }
            if (finalAssistantEmitted || stream.finalResponse != null) {
                // 流已完成、最终消息（含 toolCalls）已发出，插话恰在等落库
                // 确认时到达：按正常响应收尾，工具照常执行，插话留在队列
                // 由下一次 CallLlm 注入。此前无条件再发同 id 部分消息，
                // 覆盖落库的 toolCalls/签名/附件并整段重生成。
                val final = stream.finalResponse
                nextAction = nextAction ?: if (final != null) {
                    AgentAction.LlmResponse(
                        if (stream.reasoning.isNotEmpty()) {
                            final.copy(reasoning = stream.reasoning.toString())
                        } else {
                            final
                        },
                        messageId = responseMessageId
                    )
                } else {
                    AgentAction.InterjectionInterrupted(
                        stream.text.toString(),
                        stream.reasoning.toString(),
                        responseMessageId
                    )
                }
            } else {
            callError = "interjection_interrupt"
            // 已取消协程里挂起发送/等落库会立刻抛 CancellationException，
            // 部分输出落库须在 NonCancellable 里完成；但发送必须有界：
            // channel 缓冲满时无界挂起会让停止也停不掉（NonCancellable
            // 不响应父取消）卡死到 ANR，通道已关闭时抛错还会逃逸。
            // 超时/关闭只丢这条部分气泡，部分正文仍经 nextAction 进上下文。
            val (partial, reasoning) = withContext(NonCancellable) {
            runCatching { withTimeoutOrNull(PARTIAL_EMIT_TIMEOUT_MS) { stream.flush() } }
            val partial = stream.text.toString()
            val reasoning = stream.reasoning.toString()
            if (partial.isNotBlank() || reasoning.isNotBlank()) {
                val messageUsage = resolveUsageForMessage(
                    reported = stream.finalResponse,
                    status = "cancelled",
                    content = partial,
                    reasoning = reasoning,
                    toolCalls = emptyList(),
                    systemPrompt = effectiveSystemPrompt,
                    messages = compactedMessages,
                    tools = tools,
                    provider = provider
                )
                messageUsageForEvent = messageUsage
                messageUsageStatus = "cancelled"
                // 不等落库确认就重发：事件已入 channel，收集方按序落库保序，
                // 本轮上下文走内存 state 不读库；等 persisted 只推迟首字节。
                runCatching {
                    withTimeoutOrNull(PARTIAL_EMIT_TIMEOUT_MS) {
                        sendEvent(
                            AgentEvent.AssistantText(
                                content = partial,
                                toolCalls = emptyList(),
                                reasoning = reasoning,
                                inputTokens = messageUsage.inputTokens,
                                outputTokens = messageUsage.outputTokens,
                                messageId = responseMessageId,
                                persisted = CompletableDeferred(),
                                ttfbMillis = stream.ttfbElapsed?.toInt()
                            )
                        )
                    }
                }
            }
            partial to reasoning
            }
            nextAction = AgentAction.InterjectionInterrupted(partial, reasoning, responseMessageId)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            callDurationMillis = (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
            val noPartialOutput = stream.text.isEmpty() && stream.reasoning.isEmpty()
            // 签名校验失败：按官方恢复步骤清掉报错位置及其后的 thinking 快照、落库，再重发一次。
            if (!snapshotRecoveryTriedState && error is ThinkingSignatureInvalidException && noPartialOutput &&
                sharedRetryBudgetAllows(retriesConsumed, userMaxRetries)
            ) {
                val (stripped, changedIds) = stripThinkingSnapshots(currentState.messages, error.fromMessageId)
                if (changedIds.isNotEmpty()) {
                    retriesConsumed = consumeSharedRetryBudget(retriesConsumed, userMaxRetries)
                        ?: retriesConsumed
                    snapshotRecoveryTriedState = true
                    currentState = currentState.copy(messages = stripped)
                    // 只清 Room 会话的快照：外部会话 id 与 Room 共用
                    // id 空间时，按外部 id 清会串到同名 Room 会话。
                    roomSessionId?.let { sessionId ->
                        runCatchingCancellable { messagePersistenceUseCase.clearThinkingSnapshots(sessionId, changedIds) }
                    }
                    callError = error.message
                    nextAction = AgentAction.InitRequest(stripped)
                }
            }
            // 上下文超限恢复优先于历史结构 400 恢复（同一个 400 可能同时命中两种文案）。
            // 先学习上游明示上限（已吐字不恢复也要学）：下一轮发送前预算
            // 与手动压缩直接按真实上限封顶，不再重复「压完仍 400」。
            val learnedFromError = if (isContextOverflowError(error)) {
                ContextLimitLearning.observe(
                    provider.providerId, provider.baseUrl, provider.model, error
                ) ?: contextLimitFromOverflowError(error) ?: learnedContextLimit
            } else {
                learnedContextLimit
            }
            // 已吐字后超限同样恢复：部分输出先落库并带进压缩后上下文
            // 续跑（不是原样重发已吐内容），此前直接报错整轮结束、
            // 用户只能手动重发再撞一次。内层已吐字不瘦身重发的口径
            // 不变。预算与内层共用：此前只查 maxNetworkRetries > 0，
            // 内层瘦身已吃光预算后外层仍压缩重发、重入再清零叠加超发。
            if (nextAction == null &&
                sharedRetryBudgetAllows(retriesConsumed, userMaxRetries) &&
                overflowRecoveries < MAX_OVERFLOW_RECOVERIES && isContextOverflowError(error)
            ) {
                overflowRecoveries++
                val recovery = runCompactor.recoverFromOverflow(
                    currentState.messages,
                    context,
                    compactionProvider(),
                    provider,
                    effectiveSystemPrompt,
                    tools,
                    predictedInput,
                    roomSessionId,
                    compactionEvent,
                    contextLimitHint = GatewayTimeoutRecovery.overflowRecoveryHint(
                        learnedFromError, overflowRecoveries, predictedInput, configuredContext
                    )
                )
                if (recovery.compacted) {
                    val partial = stream.text.toString()
                    val partialReasoning = stream.reasoning.toString()
                    val resumed = if (partial.isNotEmpty() || partialReasoning.isNotBlank()) {
                        // 部分气泡落库（与续跑上下文同 id），模型从断点续写。
                        val messageUsage = resolveUsageForMessage(
                            reported = stream.finalResponse,
                            status = "error",
                            content = partial,
                            reasoning = partialReasoning,
                            toolCalls = emptyList(),
                            systemPrompt = effectiveSystemPrompt,
                            messages = compactedMessages,
                            tools = tools,
                            provider = provider
                        )
                        messageUsageForEvent = messageUsage
                        messageUsageStatus = "error"
                        finalAssistantEmitted = true
                        sendEvent(
                            AgentEvent.AssistantText(
                                partial,
                                emptyList(),
                                partialReasoning,
                                inputTokens = messageUsage.inputTokens,
                                outputTokens = messageUsage.outputTokens,
                                messageId = responseMessageId
                            )
                        )
                        recovery.messages + AgentMessage.AssistantMessage(
                            id = responseMessageId,
                            content = partial,
                            reasoning = partialReasoning
                        ) + AgentMessage.UserMessage(
                            content = "上一回复因上下文超限中断，历史已压缩。" +
                                "请保留已完成的工作，从中断处继续，不要重复已说过的内容。"
                        )
                    } else {
                        recovery.messages
                    }
                    retriesConsumed = consumeSharedRetryBudget(retriesConsumed, userMaxRetries)
                        ?: retriesConsumed
                    currentState = currentState.copy(messages = resumed)
                    currentBaselineUsage = 0
                    currentBaselineEstimate = 0
                    callError = error.message
                    nextAction = AgentAction.InitRequest(resumed)
                }
            }
            // 仅当错误体明确指向历史结构（thinking 签名、工具/快照结构字段）才全量剥快照并清库重发一次；
            // 普通 400 直接报错，避免误清历史。
            if (nextAction == null && !snapshotRecoveryTriedState && noPartialOutput &&
                error !is ThinkingSignatureInvalidException &&
                sharedRetryBudgetAllows(retriesConsumed, userMaxRetries) &&
                isHistoryStructureError(error)
            ) {
                val (stripped, changedIds) = stripThinkingSnapshots(currentState.messages, null)
                if (changedIds.isNotEmpty()) {
                    retriesConsumed = consumeSharedRetryBudget(retriesConsumed, userMaxRetries)
                        ?: retriesConsumed
                    snapshotRecoveryTriedState = true
                    currentState = currentState.copy(messages = stripped)
                    // 只清 Room 会话的快照：外部会话 id 与 Room 共用
                    // id 空间时，按外部 id 清会串到同名 Room 会话。
                    roomSessionId?.let { sessionId ->
                        runCatchingCancellable { messagePersistenceUseCase.clearThinkingSnapshots(sessionId, changedIds) }
                    }
                    callError = error.message
                    nextAction = AgentAction.InitRequest(stripped)
                }
            }
            if (nextAction == null) {
                val partial = stream.text.toString()
                val reasoning = stream.reasoning.toString()
                if (!finalAssistantEmitted && (partial.isNotEmpty() || reasoning.isNotBlank())) {
                    val messageUsage = resolveUsageForMessage(
                        reported = stream.finalResponse,
                        status = "error",
                        content = partial,
                        reasoning = reasoning,
                        toolCalls = emptyList(),
                        systemPrompt = effectiveSystemPrompt,
                        messages = compactedMessages,
                        tools = tools,
                        provider = provider
                    )
                    messageUsageForEvent = messageUsage
                    messageUsageStatus = "error"
                    finalAssistantEmitted = true
                    // 发送中被插话取消时 CE 从 catch 逃逸会丢 partial
                    // 并使 DB/state 分叉：NonCancellable 有界发送。
                    withContext(NonCancellable) {
                        runCatching {
                            withTimeoutOrNull(PARTIAL_EMIT_TIMEOUT_MS) {
                                sendEvent(AgentEvent.AssistantText(
                                    partial,
                                    emptyList(),
                                    reasoning,
                                    inputTokens = messageUsage.inputTokens,
                                    outputTokens = messageUsage.outputTokens,
                                    messageId = responseMessageId
                                ))
                            }
                        }
                    }
                }
                nextAction = if (isConversationBlocked(error)) {
                    // 上游明确拒绝继续本会话：不再走任何恢复重发，错误文案由 reasonCode 本地化，不回显原文。
                    AgentAction.LlmError("", "CONVERSATION_BLOCKED")
                } else {
                    AgentAction.LlmError("LLM 调用失败: ${error.message}")
                }
                callError = error.message ?: error.javaClass.simpleName
            }
        } finally {
            // 插话打断/异常路径此前不关 judgeProvider，每次插话泄漏一个
            // 实例（连接池/限流器），第二次插话再建易资源耗尽闪退。
            runCatching { judgeProvider?.close() }
            runCatching { prep.closeCompactionProvider() }
            // finally 抛错会替换停止的 CancellationException 逃逸闪退，记录失败只隔离。
            runCatching { recordRequestFinished(
                stream = stream,
                context = context,
                provider = provider,
                callStartElapsed = callStartElapsed,
                callStartWall = callStartWall,
                callDurationMillis = callDurationMillis,
                callCompleted = callCompleted,
                callError = callError,
                messageUsageForEvent = messageUsageForEvent,
                messageUsageStatus = messageUsageStatus,
                requestId = requestId,
                hook = hook,
                systemPrompt = effectiveSystemPrompt,
                messages = compactedMessages,
                tools = tools
            ) }
        }

        // 插话已取消本协程时普通挂起点会抛 CancellationException，
        // catch 里算好的 partial/nextAction 整个丢失。锚点复估走
        // NonCancellable 有界执行，超时回落 predictedInput。
        val anchorPredicted = if (slimmedAttempt) {
            val reestimated = withContext(NonCancellable) {
                withTimeoutOrNull(2_000L) {
                    withContext(Dispatchers.Default) {
                        ContextTokenEstimator.estimate(
                            effectiveSystemPrompt, compactedMessages, tools
                        )
                    }
                }
            }
            maxOf(predictedInput, reestimated ?: predictedInput)
        } else {
            predictedInput
        }
        return LlmCallResult(
            currentState,
            currentBaselineEstimate,
            currentBaselineUsage,
            compactionFailures,
            overflowRecoveries,
            hookToolCalls,
            checkNotNull(nextAction),
            snapshotRecoveryTried = snapshotRecoveryTriedState,
            predictedInputTokens = anchorPredicted,
            retriesConsumed = retriesConsumed
        )
    }

    /**
     * 本地疑似命中后请辅助模型定性。返回 true 表示判定正常、继续原流；
     * false 表示确认循环或本地降级（无辅助模型/调用失败/超时/回复不可解析），走自动重试。
     * 疑似、请求摘要、原始回复与结论都记入 [LoopJudge.LOG_TAG] 日志（不记 API Key）。
     * 时长/token 硬上限不送判定，直接按本地规则处理。
     */

    // 以下三组 holder/outcome 仅为拆分 call 方法体量（JVM 64KB 方法上限）：
    // 请求前准备、循环中断处理、网关错误恢复各自成函数，状态经 holder 进出，
    // 语义与原内联代码一致。
    private class PreparedRequest(
        val roomSessionId: String?,
        val effectiveSystemPrompt: String,
        val effectiveReasoningEffort: String?,
        val loopSettings: ReasoningLoopSettings,
        val learnedContextLimit: Int?,
        val effectiveMetadata: ModelMetadata,
        val loopGuardConfig: LoopGuardConfig,
        val currentState: AgentSessionState,
        val currentBaselineEstimate: Int,
        val currentBaselineUsage: Int,
        val compactionFailures: Int,
        val overflowRecoveries: Int,
        val snapshotRecoveryTriedState: Boolean,
        val compactedMessages: List<AgentMessage>,
        val inputBudget: Int,
        val configuredContext: Int,
        val fastResend: Boolean,
        val requestEstimate: Int,
        val predictedInput: Int,
        val gatewayOriginalPredicted: Int,
        val fixedOverhead: Int,
        val compactionProvider: suspend () -> AIProvider,
        /** 关闭懒装配的压缩 provider（未装配时无操作）；call 结束时调用。 */
        val closeCompactionProvider: suspend () -> Unit
    )

    private sealed interface PrepareOutcome {
        class Early(val result: LlmCallResult) : PrepareOutcome
        class Ready(val prep: PreparedRequest) : PrepareOutcome
    }

    private sealed interface LoopInterruptOutcome {
        class Retry(
            val autoRetriesUsed: Int,
            val retryPrefixText: String,
            val attemptContext: AgentContext,
            val attemptPrompt: String,
            val attemptEffort: String?,
            val attemptMessages: List<AgentMessage>
        ) : LoopInterruptOutcome

        class Terminal(
            val result: LlmCallResult,
            val callDurationMillis: Int?,
            val messageUsageForEvent: ContextTokenEstimator.TokenUsageResolution?,
            val messageUsageStatus: String?,
            val callError: String?
        ) : LoopInterruptOutcome
    }

    private class GatewayRecoveryState(
        var messagesToSend: List<AgentMessage>,
        var attemptMessages: List<AgentMessage>,
        var attemptEffort: String?,
        var outputLimit: Int,
        var multimodalStripped: Boolean,
        var maxTokensCorrections: Int,
        var maxTokensFieldSwitched: Boolean,
        var disableRepetitionPenalty: Boolean,
        var retriesConsumed: Int,
        var invalidParamsRecoveriesUsed: Int,
        var requestTooLargeRecoveriesUsed: Int,
        var overflowRecoveriesUsed: Int,
        var gatewayRecoveriesUsed: Int,
        var compactedMessages: List<AgentMessage>,
        var currentState: AgentSessionState,
        var currentBaselineUsage: Int,
        var currentBaselineEstimate: Int,
        var predictedInput: Int
    )


    /** 请求前准备：压缩、预算判定与大上下文强制压缩；提前结束走 [PrepareOutcome.Early]。 */
    private suspend fun prepareRequest(
        state: AgentSessionState,
        context: AgentContext,
        tools: List<AgentTool>,
        provider: AIProvider,
        systemPrompt: String,
        modelMetadata: ModelMetadata,
        baselineEstimate: Int,
        baselineUsage: Int,
        compactionFailureCount: Int,
        overflowRecoveryCount: Int,
        hook: RunHookContext,
        snapshotRecoveryTried: Boolean,
        retriesAlreadyConsumed: Int,
        knownPredictedInput: Int,
        sendEvent: suspend (AgentEvent) -> Unit
    ): PrepareOutcome {

        // 压缩会临时改 provider 的 maxOutputTokens/maxNetworkRetries（见 ContextCompactor）：
        // 无专用压缩模型时也装配独立实例，绝不与主对话共享同一实例，
        // 否则并发轮次/子代理会读到被压缩收紧的输出上限与重试数。
        // 懒装配：插话快速通道不走压缩检查，没必要为重发再装配一个
        // provider 实例（读配置+工厂创建）；真要压缩/恢复时才装配。
        // 不能用 by lazy：compactionProvider/effectiveProvider 均为 suspend
        // 函数，而 lazy 初始化器不是协程体，编译报 Suspension functions can
        // only be called within coroutine body。改本地 suspend 函数 + 缓存，
        // 首次调用才装配、之后复用同一独立实例，语义与 lazy 一致。
        var compactionProviderCache: AIProvider? = null
        suspend fun compactionProvider(): AIProvider =
            compactionProviderCache ?: (modelResolver.compactionProvider(context.sessionId)
                ?: modelResolver.effectiveProvider(context))
                .also { compactionProviderCache = it }
        // 装配出的独立实例归本流水线关闭：此前从不 close，每轮压缩/
        // 恢复泄漏一个实例。Early 返回在此关闭，Ready 移交 call 关闭。
        suspend fun closeCompactionProvider() {
            val cached = compactionProviderCache ?: return
            compactionProviderCache = null
            runCatching { cached.close() }
        }
        // 插话在压缩/发送期间取消时关闭懒装配的压缩 provider，
        // 此前无 try-finally，每次插话泄漏一个实例。
        try {
            val roomSessionId = when (val turn = context.turn) {
                null -> context.sessionId
                else -> (turn.sessionRef as? SessionRef.Room)?.opaqueId
            }
            val effectiveSystemPrompt = LoopRetryPolicy.effectiveSystemPrompt(systemPrompt, context.loopGuard)
            val effectiveReasoningEffort = LoopRetryPolicy.effectiveReasoningEffort(
                context.reasoningEffort,
                context.loopGuard
            )
            val loopSettings = runCatchingCancellable { loopPreferences.reasoningLoopSettings() }
                .getOrDefault(ReasoningLoopSettings())
            // 已学到的上游单请求上限封顶元数据窗口：元数据 1M、上游只收
            // 100k 时，发送前预算/压缩阈值都按 100k 算，不再每轮先压到
            // 136k 撞一次 400 才恢复。
            val learnedContextLimit = ContextLimitLearning.learnedLimit(
                provider.providerId, provider.baseUrl, provider.model
            )
            val effectiveMetadata = if (learnedContextLimit != null &&
                learnedContextLimit < ModelContextPolicy.configuredContextTokens(modelMetadata)
            ) {
                modelMetadata.copy(
                    contextTokens = learnedContextLimit,
                    inputTokens = modelMetadata.inputTokens?.coerceAtMost(learnedContextLimit)
                )
            } else {
                modelMetadata
            }
            val loopGuardConfig = LoopGuardConfig.resolve(loopSettings, effectiveReasoningEffort, effectiveMetadata)
            var currentState = state
            var currentBaselineEstimate = baselineEstimate
            var currentBaselineUsage = baselineUsage
            var compactionFailures = compactionFailureCount
            // 压缩失败计数由压缩事件驱动并跨轮保留（工作流按会话存取）：失败累加、
            // 压缩成功清零；普通 LLM 调用成功不清零，否则每轮计数归零、退避形同虚设。
            val compactionEvent: suspend (AgentEvent) -> Unit = { event ->
                when (event) {
                    is AgentEvent.CompactionFailed -> compactionFailures++
                    // 本地兜底只进内存不落库：按失败计数，否则每轮清零、
                    // 请求前压缩每轮重跑摘要计费，退避形同虚设。
                    is AgentEvent.CompactionCompleted ->
                        if (event.summary.usedLocalFallback) compactionFailures++
                        else compactionFailures = 0
                    else -> Unit
                }
                sendEvent(event)
            }
            var overflowRecoveries = overflowRecoveryCount
            var snapshotRecoveryTriedState = snapshotRecoveryTried
            var compactedMessages = currentState.messages
            var preCompactionEstimate: Int? = null
            val inputBudget = ModelContextPolicy.effectiveInputBudget(effectiveMetadata)
            val configuredContext = ModelContextPolicy.configuredContextTokens(effectiveMetadata)

            if (configuredContext < ModelContextPolicy.MIN_CONTEXT_TOKENS) {
                val detail = "contextTokens=$configuredContext, inputBudget=$inputBudget"
                sendEvent(AgentEvent.ContextUsage(inputBudget, inputBudget, true))
                closeCompactionProvider()
                return PrepareOutcome.Early(LlmCallResult(
                    currentState,
                    currentBaselineEstimate,
                    currentBaselineUsage,
                    compactionFailures,
                    overflowRecoveries,
                    0,
                    AgentAction.LlmError(detail, "model_context_too_small"),
                    snapshotRecoveryTried = snapshotRecoveryTriedState,
                    retriesConsumed = retriesAlreadyConsumed.coerceAtLeast(0)
                ))
            }

            val fastResend = knownPredictedInput in 1 until inputBudget
            val fixedOverhead = if (fastResend) 0 else withContext(Dispatchers.Default) {
                ContextTokenEstimator.estimate(effectiveSystemPrompt, emptyList(), tools)
            }
            if (fixedOverhead >= inputBudget) {
                // 固定开销（系统提示词+工具定义）本身超预算时压缩救不了本轮请求，
                // 但历史照样先压到最小：切回大窗口模型或关掉工具后不用再撞一次超限，
                // 错误也明确区分是固定开销超限，而不是历史太长。
                if (currentState.messages.size > 1) {
                    val compaction = runCompactor.recoverFromOverflow(
                        currentState.messages,
                        context,
                        compactionProvider(),
                        provider,
                        effectiveSystemPrompt,
                        tools,
                        fixedOverhead,
                        roomSessionId,
                        compactionEvent
                    )
                    if (compaction.compacted) {
                        currentState = currentState.copy(messages = compaction.messages)
                        compactedMessages = compaction.messages
                        currentBaselineUsage = 0
                        currentBaselineEstimate = 0
                    }
                }
                val detail = "fixed_overhead_exceeds_budget: fixedOverhead=$fixedOverhead, " +
                    "inputBudget=$inputBudget, contextTokens=$configuredContext"
                sendEvent(AgentEvent.ContextUsage(fixedOverhead, inputBudget, true))
                closeCompactionProvider()
                return PrepareOutcome.Early(LlmCallResult(
                    currentState,
                    currentBaselineEstimate,
                    currentBaselineUsage,
                    compactionFailures,
                    overflowRecoveries,
                    0,
                    AgentAction.LlmError(detail, "input_budget_exceeded"),
                    snapshotRecoveryTried = snapshotRecoveryTriedState,
                    retriesConsumed = retriesAlreadyConsumed.coerceAtLeast(0)
                ))
            }

            if (fastResend) {
                // 快速通道：预测量直接用锚点值，压缩判定上一请求已做过；
                // 插话增量已含在 knownPredictedInput 里，未超预算不重新判定。
                preCompactionEstimate = knownPredictedInput
                FileLogger.i(
                    TAG,
                    "插话重发快速通道: predictedInput=$knownPredictedInput, inputBudget=$inputBudget, " +
                        "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                )
            } else if (compactionFailures < MAX_COMPACTION_FAILURES) {
                val estimate = withContext(Dispatchers.Default) {
                    ContextTokenEstimator.estimate(effectiveSystemPrompt, currentState.messages, tools)
                }
                preCompactionEstimate = estimate
                val predictedInput = ContextTokenEstimator.calibrated(
                    estimate,
                    currentBaselineEstimate,
                    currentBaselineUsage
                )
                val compaction = runCompactor.compactBeforeRequest(
                    currentState.messages,
                    context,
                    compactionProvider(),
                    provider,
                    effectiveSystemPrompt,
                    tools,
                    predictedInput,
                    roomSessionId,
                    hook,
                    compactionEvent
                )
                compactedMessages = compaction.messages
                if (compaction.compacted) {
                    currentState = currentState.copy(messages = compaction.messages)
                    currentBaselineUsage = 0
                    currentBaselineEstimate = 0
                    preCompactionEstimate = null
                }
            }

            var requestEstimate = preCompactionEstimate ?: withContext(Dispatchers.Default) {
                ContextTokenEstimator.estimate(effectiveSystemPrompt, compactedMessages, tools)
            }
            var predictedInput = if (fastResend) {
                knownPredictedInput
            } else {
                ContextTokenEstimator.calibrated(
                    requestEstimate,
                    currentBaselineEstimate,
                    currentBaselineUsage
                )
            }
            // 预测已超预算（常见于切到小窗口模型）时不直接报错：先多轮强制压缩，
            // 每轮目标预算逐轮收紧（真实上限未知时按 0.7 递减），压到预算内再发请求。
            while (predictedInput >= inputBudget && overflowRecoveries < MAX_OVERFLOW_RECOVERIES) {
                overflowRecoveries++
                val hint = if (overflowRecoveries == 1 && learnedContextLimit == null) {
                    null
                } else {
                    GatewayTimeoutRecovery.overflowRecoveryHint(
                        learnedContextLimit, overflowRecoveries, predictedInput, configuredContext
                    )
                }
                val recovery = runCompactor.recoverFromOverflow(
                    compactedMessages,
                    context,
                    compactionProvider(),
                    provider,
                    effectiveSystemPrompt,
                    tools,
                    predictedInput,
                    roomSessionId,
                    compactionEvent,
                    contextLimitHint = hint
                )
                if (!recovery.compacted) break
                compactedMessages = recovery.messages
                currentState = currentState.copy(messages = recovery.messages)
                currentBaselineUsage = 0
                currentBaselineEstimate = 0
                requestEstimate = withContext(Dispatchers.Default) {
                    ContextTokenEstimator.estimate(effectiveSystemPrompt, compactedMessages, tools)
                }
                predictedInput = ContextTokenEstimator.calibrated(
                    requestEstimate,
                    currentBaselineEstimate,
                    currentBaselineUsage
                )
            }
            sendEvent(AgentEvent.ContextUsage(predictedInput, inputBudget, true))
            if (predictedInput >= inputBudget) {
                val detail = "estimatedInput=$predictedInput, inputBudget=$inputBudget, " +
                    "contextTokens=$configuredContext, fixedOverhead=$fixedOverhead"
                closeCompactionProvider()
                return PrepareOutcome.Early(LlmCallResult(
                    currentState,
                    currentBaselineEstimate,
                    currentBaselineUsage,
                    compactionFailures,
                    overflowRecoveries,
                    0,
                    AgentAction.LlmError(detail, "input_budget_exceeded"),
                    snapshotRecoveryTried = snapshotRecoveryTriedState,
                    retriesConsumed = retriesAlreadyConsumed.coerceAtLeast(0)
                ))
            }

            // 本轮原始预测体量（压缩前）：504 恢复锁定口径，压后/瘦身后跌破
            // 阈值也继续升级、不回落原样重发。
            val gatewayOriginalPredicted = predictedInput
            // 首发前强制压缩：预测 >=150k 且占比 >=85% 接近预算才压；
            // 大窗口下没满不压（1M 窗口 150k 仅约 15%），504 真发生后
            // 仍走瘦身恢复。目标 <=60k：压后复估验收，不达标换更紧
            // hint 复压，最多三轮；压缩结果落库，后续轮次不再重复撞。
            if (GatewayTimeoutRecovery.shouldPreCompact(predictedInput, inputBudget)) {
                for (hint in GatewayTimeoutRecovery.COMPACT_HINTS) {
                    if (predictedInput <= GatewayTimeoutRecovery.COMPACT_TARGET_TOKENS) break
                    val beforeCompact = predictedInput
                    val preRecovery = runCompactor.recoverFromOverflow(
                        compactedMessages,
                        context,
                        compactionProvider(),
                        provider,
                        effectiveSystemPrompt,
                        tools,
                        predictedInput,
                        roomSessionId,
                        compactionEvent,
                        contextLimitHint = hint
                            .coerceAtLeast(ModelContextPolicy.MIN_CONTEXT_TOKENS)
                    )
                    if (!preRecovery.compacted) {
                        FileLogger.w(
                            TAG,
                            "大上下文首发前强制压缩未生效: predictedInput=$beforeCompact, hint=$hint, " +
                                "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                        )
                        break
                    }
                    compactedMessages = preRecovery.messages
                    currentState = currentState.copy(messages = preRecovery.messages)
                    currentBaselineUsage = 0
                    currentBaselineEstimate = 0
                    requestEstimate = withContext(Dispatchers.Default) {
                        ContextTokenEstimator.estimate(effectiveSystemPrompt, compactedMessages, tools)
                    }
                    FileLogger.w(
                        TAG,
                        "大上下文首发前强制压缩落库: predictedInput=$beforeCompact -> estimate=$requestEstimate, " +
                            "target=${GatewayTimeoutRecovery.COMPACT_TARGET_TOKENS}, hint=$hint, " +
                            "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                    )
                    predictedInput = requestEstimate
                }
            }
            return PrepareOutcome.Ready(
                PreparedRequest(
                    roomSessionId = roomSessionId,
                    effectiveSystemPrompt = effectiveSystemPrompt,
                    effectiveReasoningEffort = effectiveReasoningEffort,
                    loopSettings = loopSettings,
                    learnedContextLimit = learnedContextLimit,
                    effectiveMetadata = effectiveMetadata,
                    loopGuardConfig = loopGuardConfig,
                    currentState = currentState,
                    currentBaselineEstimate = currentBaselineEstimate,
                    currentBaselineUsage = currentBaselineUsage,
                    compactionFailures = compactionFailures,
                    overflowRecoveries = overflowRecoveries,
                    snapshotRecoveryTriedState = snapshotRecoveryTriedState,
                    compactedMessages = compactedMessages,
                    inputBudget = inputBudget,
                    configuredContext = configuredContext,
                    fastResend = fastResend,
                    requestEstimate = requestEstimate,
                    predictedInput = predictedInput,
                    gatewayOriginalPredicted = gatewayOriginalPredicted,
                    fixedOverhead = fixedOverhead,
                    compactionProvider = { compactionProvider() },
                    closeCompactionProvider = { closeCompactionProvider() }
                )
            )
        } catch (error: Throwable) {
            withContext(NonCancellable) { closeCompactionProvider() }
            throw error
        }
    }


    /** 循环中断处理：自动重试续跑或终止本轮，状态经 [LoopInterruptOutcome] 返回。 */
    private suspend fun handleLoopInterrupt(
        interrupted: ReasoningLoopInterrupted,
        autoRetriesUsedIn: Int,
        attemptContextIn: AgentContext,
        systemPrompt: String,
        context: AgentContext,
        gatewayRecoveriesUsed: Int,
        gatewayOriginalPredicted: Int,
        inputBudget: Int,
        fixedOverhead: Int,
        messagesToSend: List<AgentMessage>,
        stream: StreamAccumulator,
        judgeProvider: AIProvider?,
        callStartElapsed: Long,
        effectiveSystemPrompt: String,
        compactedMessages: List<AgentMessage>,
        tools: List<AgentTool>,
        provider: AIProvider,
        hook: RunHookContext,
        responseMessageId: String,
        currentState: AgentSessionState,
        currentBaselineEstimate: Int,
        currentBaselineUsage: Int,
        compactionFailures: Int,
        overflowRecoveries: Int,
        snapshotRecoveryTriedState: Boolean,
        predictedInput: Int,
        retriesConsumed: Int,
        sendEvent: suspend (AgentEvent) -> Unit
    ): LoopInterruptOutcome {
        var autoRetriesUsed = autoRetriesUsedIn
        var attemptContext = attemptContextIn
        var retryPrefixText = ""
        var attemptPrompt = effectiveSystemPrompt
        var attemptEffort: String? = null
        var attemptMessages: List<AgentMessage> = messagesToSend
        var callDurationMillis: Int? = null
        var messageUsageForEvent: ContextTokenEstimator.TokenUsageResolution? = null
        var messageUsageStatus: String? = null
        var callError: String? = null

        val aborted = interrupted.abort
        if (LoopJudge.decide(null, autoRetriesUsed) == LoopJudgeAction.AUTO_RETRY) {
            autoRetriesUsed++
            // 截断复读部分，保留有效前缀（界面与累积器都不清空）。
            stream.trimTo(aborted.trimReasoningRaw, aborted.trimTextRaw)
            retryPrefixText = stream.text.toString()
            attemptContext = LoopRetryPolicy.retryContext(attemptContext)
            attemptPrompt = LoopRetryPolicy.effectiveSystemPrompt(systemPrompt, attemptContext.loopGuard)
            attemptEffort = LoopRetryPolicy.effectiveReasoningEffort(
                context.reasoningEffort, attemptContext.loopGuard
            ).let { effort ->
                // 大包/已瘦身时循环重试也不能把思考档抬回高档。
                if (gatewayRecoveriesUsed > 0 ||
                    GatewayTimeoutRecovery.isLargeGatewayContext(
                        gatewayOriginalPredicted, inputBudget, fixedOverhead
                    )
                ) {
                    GatewayTimeoutRecovery.lowerEffort(effort)
                } else {
                    effort
                }
            }
            attemptMessages = buildList {
                addAll(messagesToSend)
                if (retryPrefixText.isNotBlank()) {
                    add(AgentMessage.AssistantMessage(content = retryPrefixText))
                }
                add(
                    AgentMessage.UserMessage(
                        content = "上一轮输出检测到重复循环并已截断复读部分。" +
                            "请保留以上全部上下文与已完成的工作，从截断处继续，直接执行下一步或给出结论，" +
                            "不要重复已经说过的内容，不要从头重做。"
                    )
                )
            }
            FileLogger.w(
                LoopJudge.LOG_TAG,
                "确认循环自动重试: attempt=$autoRetriesUsed/${ReasoningLoopDefaults.MAX_AUTO_RETRIES_PER_TURN}, " +
                    "kind=${aborted.kind}, model=${provider.model}, preservedTextChars=${retryPrefixText.length}, " +
                    "historyMessages=${messagesToSend.size}, sessionId=${hook.sessionId}, runId=${hook.runId}"
            )
            return LoopInterruptOutcome.Retry(
                autoRetriesUsed, retryPrefixText, attemptContext,
                attemptPrompt, attemptEffort, attemptMessages
            )
        }
        FileLogger.w(
            LoopJudge.LOG_TAG,
            "循环自动重试已达上限停止: kind=${aborted.kind}, model=${provider.model}, " +
                "sessionId=${hook.sessionId}, runId=${hook.runId}"
        )
        runCatching { judgeProvider?.close() }
        callDurationMillis = (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
        // 用量按完整已消费内容估算（含复读部分），落库内容再截断到有效前缀。
        val fullText = stream.text.toString()
        val fullReasoning = stream.reasoning.toString()
        val fullUsage = resolveUsageForMessage(
            reported = stream.finalResponse,
            status = "error",
            content = fullText,
            reasoning = fullReasoning,
            toolCalls = emptyList(),
            systemPrompt = effectiveSystemPrompt,
            messages = compactedMessages,
            tools = tools,
            provider = provider
        )
        messageUsageForEvent = fullUsage
        messageUsageStatus = "error"
        aborted.trimReasoningRaw?.let { limit ->
            stream.reasoning.setLength(limit.coerceIn(0L, stream.reasoning.length.toLong()).toInt())
        }
        aborted.trimTextRaw?.let { limit ->
            stream.text.setLength(limit.coerceIn(0L, stream.text.length.toLong()).toInt())
        }
        val partial = stream.text.toString()
        val reasoning = stream.reasoning.toString()
        val attempt = LoopRetryPolicy.attemptNumber(context.loopGuard.triggerCount, 1)
        val canRetry = LoopRetryPolicy.canRetry(attempt)
        withContext(NonCancellable) {
            runCatching {
                withTimeoutOrNull(PARTIAL_EMIT_TIMEOUT_MS) {
                    sendEvent(
                        AgentEvent.ReasoningLoopDetected(
                            kind = aborted.kind,
                            excerpt = aborted.excerpt,
                            elapsedMs = aborted.elapsedMs,
                            reasoningTokens = aborted.reasoningTokens,
                            attempt = attempt,
                            canRetry = canRetry,
                            model = provider.model
                        )
                    )
                }
            }
        }
        FileLogger.w(
            TAG,
            "检测到模型输出循环并已打断: model=${provider.model}, kind=${aborted.kind}, " +
                "triggeredAt=${System.currentTimeMillis()}, elapsedMs=${aborted.elapsedMs}, " +
                "reasoningTokens=${aborted.reasoningTokens}, excerpt=${aborted.excerpt.take(160)}, " +
                "sessionId=${hook.sessionId}, runId=${hook.runId}"
        )
        if (partial.isNotBlank() || reasoning.isNotBlank()) {
            // 发送中被插话取消会再发同 id partial 覆盖：NonCancellable 有界。
            withContext(NonCancellable) {
                runCatching {
                    withTimeoutOrNull(PARTIAL_EMIT_TIMEOUT_MS) {
                        sendEvent(
                            AgentEvent.AssistantText(
                                content = partial,
                                toolCalls = emptyList(),
                                reasoning = reasoning,
                                inputTokens = fullUsage.inputTokens,
                                outputTokens = fullUsage.outputTokens,
                                messageId = responseMessageId,
                                ttfbMillis = stream.ttfbElapsed?.toInt()
                            )
                        )
                    }
                }
            }
        }
        callError = "reasoning_loop:${aborted.kind}"
        return LoopInterruptOutcome.Terminal(
            LlmCallResult(
                currentState,
                currentBaselineEstimate,
                currentBaselineUsage,
                compactionFailures,
                overflowRecoveries,
                0,
                nextAction = AgentAction.LlmError(
                    error = "检测到模型输出循环（${aborted.kind}），已中止本轮",
                    reasonCode = LoopKinds.REASONING_LOOP_ERROR_CODE
                ),
                snapshotRecoveryTried = snapshotRecoveryTriedState,
                predictedInputTokens = predictedInput,
                retriesConsumed = retriesConsumed
            ),
            callDurationMillis, messageUsageForEvent,
            messageUsageStatus, callError
        )
    }

    /**
     * 网关/参数错误恢复：纠正或瘦身后返回（调用方 continue 重发），
     * 不可恢复时原样抛出 [gatewayError]。可变状态经 [state] 进出。
     */
    /**
     * 恢复重发前复检：压缩/瘦身产出的新包此前不再做视觉剥离与字节
     * 守卫，非多模态模型会收到图片、或包仍超 16 MiB 被本地守卫
     * 直接拒绝且无恢复。重发前统一剥图（多模态已剥时按不支持处理）
     * 并按字节预算瘦身副本。
     */
    private fun refitRecoveryAttempt(
        state: GatewayRecoveryState,
        attemptPrompt: String,
        tools: List<AgentTool>,
        supportsVision: Boolean
    ) {
        val vision = supportsVision && !state.multimodalStripped
        val sanitized = sanitizeImagesForModel(state.attemptMessages, vision)
        state.attemptMessages = GatewayTimeoutRecovery.fitRequestBodyBytes(
            attemptPrompt, sanitized, tools
        ).first
    }

    private suspend fun recoverFromGatewayError(
        gatewayError: Exception,
        state: GatewayRecoveryState,
        stream: StreamAccumulator,
        provider: AIProvider,
        context: AgentContext,
        tools: List<AgentTool>,
        attemptPrompt: String,
        attemptPredicted: Int,
        gatewayOriginalPredicted: Int,
        inputBudget: Int,
        fixedOverhead: Int,
        userMaxRetries: Int,
        supportsVision: Boolean,
        roomSessionId: String?,
        compactionEvent: suspend (AgentEvent) -> Unit,
        compactionProvider: suspend () -> AIProvider,
        hook: RunHookContext
    ) {

        // 确定性参数错纠正重发（已吐字不重发）：多模态未启用 ->
        // 剥本次发送的全部图片；max_tokens 超上游上限 -> 按报错明示上限
        // 压输出上限（最多 3 次逐级压低）并跨轮学习；字段名被拒 ->
        // 换 max_tokens/max_completion_tokens 并跨轮学习；惩罚参数只许 0
        // （推理模型）-> 整组不下发
        // frequency/presence penalty 并跨轮学习。纠正重发与普通重试
        // 同口径计入用户重试次数：用户填 0 表示不自动重发，纠正也不
        // 例外（但惩罚参数仍先学习，用户手动重试整轮时首发即纠正）。
        // 原样自动/手动重试只会重复撞同一错误。
        if (gatewayError !is CancellationException &&
            stream.text.isEmpty() && stream.reasoning.isEmpty()
        ) {
            val multimodal = !state.multimodalStripped && gatewayError.isMultimodalNotEnabledError()
            // 网关可能逐级揭示更低上限：允许最多纠正 3 次、每次必须更低。
            val tokenLimit = if (state.maxTokensCorrections >= 3) null
                else gatewayError.maxOutputTokensLimitFromError()
            val unsupportedField = !state.maxTokensFieldSwitched &&
                gatewayError.isUnsupportedMaxTokensFieldError()
            // 先学习再判重试次数：填 0 不自动重发时，用户手动重试首发即纠正。
            MaxTokensLearning.observe(
                provider.providerId, provider.baseUrl, provider.model, gatewayError
            )
            val unsupportedPenalty = !state.disableRepetitionPenalty &&
                gatewayError.isUnsupportedPenaltyError()
            if (unsupportedPenalty) {
                PenaltyLearning.observe(
                    provider.providerId, provider.baseUrl, provider.model, gatewayError
                )
            }
            if ((multimodal || unsupportedPenalty || unsupportedField ||
                (tokenLimit != null && tokenLimit < state.outputLimit)) &&
                state.retriesConsumed < userMaxRetries
            ) {
                if (multimodal) {
                    state.multimodalStripped = true
                    state.messagesToSend = sanitizeImagesForModel(state.messagesToSend, false)
                    state.attemptMessages = sanitizeImagesForModel(state.attemptMessages, false)
                }
                if (tokenLimit != null && tokenLimit < state.outputLimit) {
                    state.maxTokensCorrections++
                    state.outputLimit = tokenLimit
                }
                if (unsupportedField) {
                    state.maxTokensFieldSwitched = true
                }
                if (unsupportedPenalty) {
                    state.disableRepetitionPenalty = true
                }
                state.retriesConsumed++
                FileLogger.w(
                    TAG,
                    "确定性参数错纠正重试: state.multimodalStripped=${state.multimodalStripped}, " +
                        "state.outputLimit=${state.outputLimit}, " +
                        "state.disableRepetitionPenalty=${state.disableRepetitionPenalty}, " +
                        "model=${provider.model}, " +
                        "sessionId=${hook.sessionId}, runId=${hook.runId}"
                )
                stream.onChunk(
                    AIStreamChunk.Retrying(
                        state.retriesConsumed, userMaxRetries,
                        RetryErrorInfo(RetryErrorKind.SERVER_ERROR, 400)
                    )
                )
                return
            }
        }
        // 本地请求体守卫（16 MiB，request_too_large）：发送前字节瘦身
        // 估算仍漏掉的体量在此兜底，逐级收紧字节预算（6/3/1 MiB）瘦身
        // 重发，不再把确定性本地错误直接抛给用户。已吐字/次数用完不重发，
        // 用户填 0 表示不自动重发、此处同样不例外。
        if (gatewayError is StreamApiException && gatewayError.code == "request_too_large") {
            if (stream.text.isNotEmpty() || stream.reasoning.isNotEmpty() ||
                state.retriesConsumed >= userMaxRetries ||
                state.requestTooLargeRecoveriesUsed >= 3
            ) {
                throw gatewayError
            }
            state.requestTooLargeRecoveriesUsed++
            val tierBytes = when (state.requestTooLargeRecoveriesUsed) {
                1 -> 6L * 1024 * 1024
                2 -> 3L * 1024 * 1024
                else -> 1L * 1024 * 1024
            }
            // 估算已在档位内却仍被守卫拒绝说明估算漏算：预算再按估算
            // 一半收紧，保证每级真瘦身、不原样重发同一包。
            val estimatedBytes = GatewayTimeoutRecovery.estimateRequestBytes(
                attemptPrompt, state.attemptMessages, tools
            )
            val budgetBytes = minOf(tierBytes, (estimatedBytes / 2).coerceAtLeast(256L * 1024))
            val fitted = GatewayTimeoutRecovery.fitRequestBodyBytes(
                attemptPrompt, state.attemptMessages, tools, budgetBytes
            )
            val afterBytes = GatewayTimeoutRecovery.estimateRequestBytes(
                attemptPrompt, fitted.first, tools
            )
            // 瘦身后仍超本地 16 MiB 守卫（系统提示+工具 schema 本身
            // 不可约时）：重发注定被本地拒绝，不再逐级消耗重试次数。
            if (afterBytes >= fitted.second ||
                afterBytes > 16L * 1024 * 1024
            ) throw gatewayError
            state.attemptMessages = fitted.first
            state.messagesToSend = GatewayTimeoutRecovery.fitRequestBodyBytes(
                attemptPrompt, state.messagesToSend, tools, budgetBytes
            ).first
            state.retriesConsumed++
            FileLogger.w(
                TAG,
                "请求体超限瘦身重试(${state.requestTooLargeRecoveriesUsed}/3): " +
                    "beforeBytes=${fitted.second}, afterBytes=$afterBytes, budgetBytes=$budgetBytes, " +
                    "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
            )
            stream.onChunk(
                AIStreamChunk.Retrying(
                    state.retriesConsumed, userMaxRetries,
                    RetryErrorInfo(RetryErrorKind.SERVER_ERROR, 400)
                )
            )
            return
        }
        // 上下文超窗 400（如「Your input exceeds the context window of
        // this model. Please adjust your input and try again.
        // (type=invalid_request_error)」）：此前只靠外层 catch 压缩恢复，
        // 压缩压不动（单条巨型工具输出/系统+工具本身吃满）时
        // recovery.compacted=false 就直接把 400 抛给用户，不自动处理。
        // 这里内层逐级瘦身兜底：裁工具输出 -> 激进裁剪 -> 临时压缩
        // （压不动再全量最小包），每级复估、瘦身不足跳下一级不原样
        // 重发。计入用户重试次数，填 0 不重发；已吐字不走内层重发
        // （外层部分落库续跑口径不变）。上限先学习：文案明示数字按
        // 数字学，没数字按本次预测 85% 推断，下一轮首发即封顶。
        if (gatewayError !is CancellationException && isContextOverflowError(gatewayError)) {
            val learnedLimit = ContextLimitLearning.observe(
                provider.providerId, provider.baseUrl, provider.model, gatewayError
            ) ?: ContextLimitLearning.observeInferred(
                provider.providerId, provider.baseUrl, provider.model,
                maxOf(attemptPredicted, state.predictedInput)
            )
            if (stream.text.isNotEmpty() || stream.reasoning.isNotEmpty() ||
                !sharedRetryBudgetAllows(state.retriesConsumed, userMaxRetries) ||
                state.overflowRecoveriesUsed >= MAX_OVERFLOW_RECOVERIES
            ) {
                // 已吐字不内层重发（外层部分落库续跑）、填 0/预算吃光
                // 不重发：抛回外层，外层同样受共享预算闸门约束。
                throw gatewayError
            }
            var beforeEstimate = attemptPredicted
            while (true) {
                state.overflowRecoveriesUsed++
                state.attemptEffort = GatewayTimeoutRecovery.lowerEffort(state.attemptEffort)
                when (state.overflowRecoveriesUsed) {
                    1 -> state.attemptMessages = GatewayTimeoutRecovery.trimOldToolOutputs(
                        state.attemptMessages, keepRecent = 3, maxChars = 1_000
                    ).first
                    2 -> state.attemptMessages =
                        GatewayTimeoutRecovery.aggressiveTrim(state.attemptMessages).first
                    else -> {
                        val recovery = runCompactor.recoverFromOverflow(
                            state.compactedMessages, context, compactionProvider(), provider,
                            attemptPrompt, tools, state.predictedInput, roomSessionId,
                            compactionEvent,
                            contextLimitHint = GatewayTimeoutRecovery.overflowRecoveryHint(
                                learnedLimit, state.overflowRecoveriesUsed,
                                maxOf(attemptPredicted, state.predictedInput),
                                maxOf(attemptPredicted, state.predictedInput)
                            ),
                            transient = true
                        )
                        state.attemptMessages = if (recovery.compacted) {
                            recovery.messages
                        } else {
                            GatewayTimeoutRecovery.aggressiveTrim(
                                state.attemptMessages, keepRecentMessages = 0
                            ).first
                        }
                    }
                }
                refitRecoveryAttempt(state, attemptPrompt, tools, supportsVision)
                val afterEstimate = ContextTokenEstimator.estimate(
                    attemptPrompt, state.attemptMessages, tools
                )
                FileLogger.w(
                    TAG,
                    "上下文超窗400瘦身重试(${state.overflowRecoveriesUsed}/" +
                        "$MAX_OVERFLOW_RECOVERIES): beforeEstimate=$beforeEstimate, " +
                        "afterEstimate=$afterEstimate, learnedLimit=$learnedLimit, " +
                        "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
                )
                // 瘦身不足两成且还有下一级：不发送本级包，跳下一级。
                if (state.overflowRecoveriesUsed >= MAX_OVERFLOW_RECOVERIES ||
                    afterEstimate < beforeEstimate * 0.8
                ) {
                    state.predictedInput = afterEstimate
                    break
                }
                beforeEstimate = afterEstimate
            }
            state.retriesConsumed++
            stream.onChunk(
                AIStreamChunk.Retrying(
                    state.retriesConsumed, userMaxRetries,
                    RetryErrorInfo(RetryErrorKind.SERVER_ERROR, 400)
                )
            )
            return
        }
        // 上游 400 invalid params（11133/400102 的 server_error 包装）：不原样
        // 重发，逐级降参再发（裁工具输出+关惩罚参数 -> 激进裁剪剥快照 ->
        // 临时压缩），不限体量；已吐字/次数用完不重发。
        val invalidParams = gatewayError !is CancellationException &&
            gatewayError.isRecoverableInvalidParamsError()
        if (invalidParams) {
            if (stream.text.isNotEmpty() || stream.reasoning.isNotEmpty() ||
                state.retriesConsumed >= userMaxRetries ||
                state.invalidParamsRecoveriesUsed >= GatewayTimeoutRecovery.MAX_RECOVERIES
            ) {
                throw gatewayError
            }
            state.invalidParamsRecoveriesUsed++
            state.disableRepetitionPenalty = true
            when (state.invalidParamsRecoveriesUsed) {
                1 -> {
                    state.attemptEffort = GatewayTimeoutRecovery.lowerEffort(state.attemptEffort)
                    state.attemptMessages = GatewayTimeoutRecovery.trimOldToolOutputs(
                        state.attemptMessages, keepRecent = 3, maxChars = 1_000
                    ).first
                }
                2 -> {
                    state.attemptEffort = GatewayTimeoutRecovery.lowerEffort(
                        state.attemptEffort, steps = 99, forceLowWhenUnknown = true
                    )
                    state.attemptMessages =
                        GatewayTimeoutRecovery.aggressiveTrim(state.attemptMessages).first
                }
                else -> {
                    state.attemptEffort = GatewayTimeoutRecovery.lowerEffort(
                        state.attemptEffort, steps = 99, forceLowWhenUnknown = true
                    )
                    // 压缩输入用未瘦身的 state.compactedMessages：state.attemptMessages
                    // 已被裁到头尾几百字，以它摘要再落库标记完整原文，
                    // 一次 504 就永久抹掉历史中段。
                    val recovery = runCompactor.recoverFromOverflow(
                        state.compactedMessages, context, compactionProvider(), provider,
                        attemptPrompt, tools, state.predictedInput, roomSessionId, compactionEvent,
                        // 压缩目标与网关恢复同口径 <=60k，不按比例给
                        // 仍吃紧的 hint。
                        contextLimitHint = GatewayTimeoutRecovery.COMPACT_TARGET_TOKENS
                            .coerceAtLeast(ModelContextPolicy.MIN_CONTEXT_TOKENS),
                        transient = true
                    )
                    state.attemptMessages = if (recovery.compacted) {
                        recovery.messages
                    } else {
                        // 压不动（小上下文）就全量剥思考快照/图片再发，只改副本不落库。
                        GatewayTimeoutRecovery.aggressiveTrim(
                            state.attemptMessages, keepRecentMessages = 0
                        ).first
                    }
                }
            }
            state.retriesConsumed++
            FileLogger.w(
                TAG,
                "上游400 invalid params降参重试(${state.invalidParamsRecoveriesUsed}/" +
                    "${GatewayTimeoutRecovery.MAX_RECOVERIES}): effort=${state.attemptEffort}, " +
                    "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
            )
            refitRecoveryAttempt(state, attemptPrompt, tools, supportsVision)
            stream.onChunk(
                AIStreamChunk.Retrying(
                    state.retriesConsumed, userMaxRetries,
                    RetryErrorInfo(RetryErrorKind.SERVER_ERROR, 400)
                )
            )
            return
        }
        // 大上下文网关错误（502/504）：首阶段原样重试仍连续失败后，
        // 逐级换更小的包——
        // 裁工具输出 -> 激进裁剪（含最近工具/数组入参）-> 强制压缩
        // 落库（目标 <=60k）-> 深压缩复压 -> 全量最小包；思考档每级
        // 强制 low 落到请求。已吐字同样瘦身重发：Retrying 事件清空
        // 累积器与已展示内容，不重复正文，工具本轮未执行不重复执行。
        // 瘦身重发不计入用户重试次数、压缩级数始终预留（默认 6 次
        // 不再被吃光）；用户填 0 表示不自动重发，瘦身也不例外，填
        // 1000 则五级用完后以最小包继续原样重试。锁定口径取原始
        // 体量：瘦身跌破阈值也继续升级，不回落原样重发。
        if (gatewayError is CancellationException || !isGatewayTimeoutError(gatewayError) ||
            userMaxRetries <= 0 ||
            !GatewayTimeoutRecovery.shouldRecover(
                maxOf(gatewayOriginalPredicted, state.predictedInput, attemptPredicted),
                state.gatewayRecoveriesUsed,
                gatewayOriginalPredicted,
                inputBudget,
                fixedOverhead
            )
        ) {
            throw gatewayError
        }
        // 每级发送前复估：仍 >60k 且削减不足两成就不发送、跳下一级，
        // 不拿一次注定再撞的请求换一级。压缩级压后同样验收复估，
        // 不达标由下一级更紧 hint 复压。
        var beforeSlimEstimate = attemptPredicted
        while (true) {
            state.gatewayRecoveriesUsed++
            state.attemptEffort = GatewayTimeoutRecovery.lowerEffort(state.attemptEffort)
            when (state.gatewayRecoveriesUsed) {
                1 -> {
                    state.outputLimit = minOf(state.outputLimit, 16_384)
                    state.attemptMessages = GatewayTimeoutRecovery.trimOldToolOutputs(
                        state.attemptMessages, keepRecent = 1, maxChars = 600
                    ).first
                }
                2 -> {
                    state.outputLimit = minOf(state.outputLimit, 8_192)
                    state.attemptMessages =
                        GatewayTimeoutRecovery.aggressiveTrim(state.attemptMessages).first
                }
                else -> {
                    // 压缩落库（transient=false）：此前只改副本不落库，
                    // 下一轮同一大历史再撞一遍。hint 按验收目标给，
                    // 不再按预测比例（295k 三成半约 103k 仍吃紧）。
                    val hint = GatewayTimeoutRecovery.COMPACT_HINTS
                        .getOrElse(state.gatewayRecoveriesUsed - 3) { 30_000 }
                    // 压缩输入用未瘦身的 state.compactedMessages：state.attemptMessages
                    // 已被裁到头尾几百字，以它摘要再落库标记完整原文，
                    // 一次 504 就永久抹掉历史中段。
                    val recovery = runCompactor.recoverFromOverflow(
                        state.compactedMessages,
                        context,
                        compactionProvider(),
                        provider,
                        attemptPrompt,
                        tools,
                        maxOf(state.predictedInput, attemptPredicted),
                        roomSessionId,
                        compactionEvent,
                        contextLimitHint = hint
                            .coerceAtLeast(ModelContextPolicy.MIN_CONTEXT_TOKENS),
                        transient = false
                    )
                    if (recovery.compacted) {
                        state.attemptMessages = recovery.messages
                        state.compactedMessages = recovery.messages
                        state.currentState = state.currentState.copy(messages = recovery.messages)
                        state.messagesToSend = sanitizeImagesForModel(
                            recovery.messages, supportsVision
                        )
                        state.currentBaselineUsage = 0
                        state.currentBaselineEstimate = 0
                    } else {
                        // 压不动不能放弃：全量激进裁剪兜底再发。
                        state.attemptMessages = GatewayTimeoutRecovery.aggressiveTrim(
                            state.attemptMessages, keepRecentMessages = 0
                        ).first
                    }
                    // 第 4 级起全量最小包：最近工具输出也裁、输出上限
                    // 压到 4k；第 5 级工具结果一条原文不留。
                    if (state.gatewayRecoveriesUsed >= 4) {
                        state.outputLimit = minOf(state.outputLimit, 4_096)
                        state.attemptMessages = GatewayTimeoutRecovery.trimOldToolOutputs(
                            GatewayTimeoutRecovery.aggressiveTrim(
                                state.attemptMessages, keepRecentMessages = 0
                            ).first,
                            keepRecent = if (state.gatewayRecoveriesUsed >= 5) 0 else 1,
                            maxChars = 400
                        ).first
                    }
                }
            }
            val afterSlimEstimate =
                ContextTokenEstimator.estimate(attemptPrompt, state.attemptMessages, tools)
            FileLogger.w(
                TAG,
                "大上下文网关瘦身重试(${state.gatewayRecoveriesUsed}/" +
                    "${GatewayTimeoutRecovery.MAX_RECOVERIES}): " +
                    "beforeEstimate=$beforeSlimEstimate, afterEstimate=$afterSlimEstimate, " +
                    "target=${GatewayTimeoutRecovery.COMPACT_TARGET_TOKENS}, " +
                    "effort=${state.attemptEffort}, state.retriesConsumed=${state.retriesConsumed}/$userMaxRetries, " +
                    "model=${provider.model}, sessionId=${hook.sessionId}, runId=${hook.runId}"
            )
            if (state.gatewayRecoveriesUsed >= GatewayTimeoutRecovery.MAX_RECOVERIES ||
                !GatewayTimeoutRecovery.needsEscalation(
                    beforeSlimEstimate, afterSlimEstimate
                )
            ) {
                state.predictedInput = afterSlimEstimate
                break
            }
            // 削减不足：不发送本级包，直接跳下一级（不计用户次数）。
            beforeSlimEstimate = afterSlimEstimate
        }
        refitRecoveryAttempt(state, attemptPrompt, tools, supportsVision)
        // 瘦身重发不计入用户总次数：展示序号把瘦身级数单列在总盘
        // 之外，避免 UI 显示已用满而实际压缩级数才刚开始。
        stream.onChunk(
            AIStreamChunk.Retrying(
                state.retriesConsumed + state.gatewayRecoveriesUsed,
                userMaxRetries + GatewayTimeoutRecovery.MAX_RECOVERIES,
                gatewayError.toRetryErrorInfo()
            )
        )
        return
    }

    private suspend fun judgeSuspectedLoop(
        judgeProvider: AIProvider?,
        abort: LoopAbort,
        chunk: AIStreamChunk,
        stream: StreamAccumulator,
        model: String,
        hook: RunHookContext
    ): Boolean {
        FileLogger.w(
            LoopJudge.LOG_TAG,
            "疑似重复思考: kind=${abort.kind}, channel=${abort.channel}, model=$model, " +
                "elapsedMs=${abort.elapsedMs}, reasoningTokens=${abort.reasoningTokens}, " +
                "excerpt=${abort.excerpt.take(200)}, sessionId=${hook.sessionId}, runId=${hook.runId}"
        )
        if (judgeProvider == null) return false
        if (abort.kind == LoopKinds.REASONING_TIMEOUT || abort.kind == LoopKinds.REASONING_BUDGET) {
            FileLogger.w(LoopJudge.LOG_TAG, "硬上限命中不送辅助判定, kind=${abort.kind}")
            return false
        }
        val chunkText = when (chunk) {
            is AIStreamChunk.ReasoningDelta -> chunk.text
            is AIStreamChunk.TextDelta -> chunk.text
            else -> ""
        }
        val tail = (if (abort.channel?.name == "TEXT") stream.text.toString() else stream.reasoning.toString()) +
            chunkText
        val prompt = LoopJudge.buildPrompt(abort.kind, abort.channel?.label ?: "reasoning", tail)
        FileLogger.i(
            LoopJudge.LOG_TAG,
            "发送辅助判定: judgeModel=${judgeProvider.model}, kind=${abort.kind}, " +
                "excerptChars=${tail.takeLast(LoopJudge.MAX_EXCERPT_CHARS).length}, " +
                "sessionId=${hook.sessionId}, runId=${hook.runId}"
        )
        val reply = try {
            withTimeoutOrNull(ReasoningLoopDefaults.JUDGE_TIMEOUT_MS) {
                judgeProvider.complete(
                    systemPrompt = LoopJudge.SYSTEM_PROMPT,
                    messages = listOf(AgentMessage.UserMessage(content = prompt)),
                    tools = emptyList()
                ).content
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(
                LoopJudge.LOG_TAG,
                "辅助判定调用失败按本地规则处理: judgeModel=${judgeProvider.model}, error=${e.message?.take(200)}"
            )
            return false
        }
        if (reply == null) {
            FileLogger.w(
                LoopJudge.LOG_TAG,
                "辅助判定超时按本地规则处理: judgeModel=${judgeProvider.model}, " +
                    "timeoutMs=${ReasoningLoopDefaults.JUDGE_TIMEOUT_MS}"
            )
            return false
        }
        val verdict = LoopJudge.parseVerdict(reply)
        FileLogger.i(
            LoopJudge.LOG_TAG,
            "辅助模型回复: judgeModel=${judgeProvider.model}, reply=${reply.take(500)}, " +
                "verdict=${verdict?.let { if (it.isLoop) "loop" else "normal" } ?: "unparsed"}, " +
                "reason=${verdict?.reason?.take(200)}, sessionId=${hook.sessionId}, runId=${hook.runId}"
        )
        if (verdict == null) return false
        FileLogger.i(
            LoopJudge.LOG_TAG,
            "判定结论: ${if (verdict.isLoop) "确认循环，自动重试" else "判定正常，继续原对话"}, " +
                "reason=${verdict.reason.take(200)}"
        )
        return !verdict.isLoop
    }

    private fun resolveUsageForMessage(
        reported: AIResponse?,
        status: String,
        content: String,
        reasoning: String,
        toolCalls: List<ToolCall>,
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        provider: AIProvider
    ): ContextTokenEstimator.TokenUsageResolution = ContextTokenEstimator.resolveUsage(
        reported = reported,
        status = status,
        hasOutputContent = content.isNotEmpty() || reasoning.isNotEmpty() || toolCalls.isNotEmpty(),
        estimateInput = {
            ContextTokenEstimator.estimateRequest(systemPrompt, messages, tools, provider.model)
        },
        estimateOutput = {
            ContextTokenEstimator.estimateAssistantOutput(content, reasoning, toolCalls, provider.model)
        }
    )

    private suspend fun recordRequestFinished(
        stream: StreamAccumulator,
        context: AgentContext,
        provider: AIProvider,
        callStartElapsed: Long,
        callStartWall: Long,
        callDurationMillis: Int?,
        callCompleted: Boolean,
        callError: String?,
        messageUsageForEvent: ContextTokenEstimator.TokenUsageResolution?,
        messageUsageStatus: String?,
        requestId: String,
        hook: RunHookContext,
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>
    ) {
        val durationMillis = callDurationMillis ?: (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
        val usage = stream.finalResponse
        val outputContent = usage?.content?.takeIf { it.isNotEmpty() } ?: stream.text.toString()
        val outputReasoning = usage?.reasoning?.takeIf { it.isNotEmpty() } ?: stream.reasoning.toString()
        val outputToolCalls = usage?.toolCalls.orEmpty()
        val status = when {
            callCompleted -> "success"
            // 插话打断是取消不是错误：与 catch 里已算好的 cancelled usage
            // 同口径复用，此前算成 error 导致 finally 对全部历史全量重估，
            // 长上下文插话瞬间内存/CPU 峰值叠加易 OOM 闪退。
            callError == "interjection_interrupt" -> "cancelled"
            callError != null -> "error"
            else -> "cancelled"
        }
        val resolvedUsage = messageUsageForEvent?.takeIf { messageUsageStatus == status }
            ?: resolveUsageForMessage(
                reported = usage,
                status = status,
                content = outputContent,
                reasoning = outputReasoning,
                toolCalls = outputToolCalls,
                systemPrompt = systemPrompt,
                messages = messages,
                tools = tools,
                provider = provider
            )
        pluginHookDispatcher.dispatchRequestFinished(
            sessionId = hook.sessionId,
            runId = hook.runId,
            requestId = requestId,
            mode = context.mode.name,
            scope = hook.scope,
            agentName = hook.agentName,
            status = status,
            inputTokens = usage?.inputTokens?.takeIf { it > 0 } ?: resolvedUsage.inputTokens,
            outputTokens = usage?.outputTokens?.takeIf { it > 0 } ?: resolvedUsage.outputTokens,
            toolCalls = usage?.toolCalls?.size ?: 0,
            durationMs = durationMillis,
            stopReason = usage?.stopReason,
            errorCode = callError
        )
        withContext(NonCancellable) {
            runCatching {
                val effectiveEffort = LoopRetryPolicy.effectiveReasoningEffort(
                    context.reasoningEffort,
                    context.loopGuard
                )
                val reasoningPlan = reasoningPlanFor(provider, effectiveEffort)
                callRecorder.record(
                    context,
                    LlmCallStats(
                        providerId = provider.providerId.ifBlank { null },
                        model = provider.model,
                        kind = "chat",
                        inputTokens = resolvedUsage.inputTokens,
                        outputTokens = resolvedUsage.outputTokens,
                        cachedInputTokens = usage?.cachedInputTokens ?: 0,
                        durationMillis = durationMillis,
                        status = status,
                        errorMessage = callError,
                        stopReason = usage?.stopReason,
                        createdAt = callStartWall,
                        cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                        reasoningEffort = effectiveEffort,
                        reasoningWire = reasoningPlan.wireSummary(),
                        reasoningClampedFrom = reasoningPlan.clampedFrom(effectiveEffort),
                        ttfbMillis = stream.ttfbElapsed?.toInt(),
                        retryCount = stream.retryAttempts,
                        tokensEstimated = resolvedUsage.estimated
                    )
                )
            }
        }
    }

    /**
     * 清掉 [fromMessageId] 及其后所有 assistant 消息的 thinking 快照。
     * 定位失败时清理全部（官方允许的变体）；thinking 文本本身保留，只去掉回传用的签名与快照。
     */
    private fun stripThinkingSnapshots(
        messages: List<AgentMessage>,
        fromMessageId: String?
    ): Pair<List<AgentMessage>, List<String>> {
        val start = fromMessageId
            ?.let { id -> messages.indexOfFirst { it.id == id } }
            ?.takeIf { it >= 0 }
            ?: 0
        val changedIds = mutableListOf<String>()
        val stripped = messages.mapIndexed { index, message ->
            if (
                index >= start &&
                message is AgentMessage.AssistantMessage &&
                (message.signature.isNotEmpty() || message.thinkingBlocksJson.isNotEmpty())
            ) {
                changedIds.add(message.id)
                // 快照存在时 reasoning 是同一段思考的明文副本：一并清掉，
                // 避免旧模型的 reasoning_content 继续回传给不认识该字段的模型再吃 400。
                message.copy(signature = "", thinkingBlocksJson = "", reasoning = "")
            } else {
                message
            }
        }
        return stripped to changedIds
    }

    /**
     * 发送前按模型视觉能力处理消息中的图片：
     * - 支持 vision：原样返回。
     * - 不支持：剥离所有图片（仅影响本次发送，不动持久化数据），历史/输入中的图片不会原样发给
     *   非多模态模型导致请求失败；切回多模态模型后图片上下文仍可正常使用。
     */
    private fun sanitizeImagesForModel(
        messages: List<AgentMessage>,
        supportsVision: Boolean
    ): List<AgentMessage> {
        if (supportsVision) return messages
        return messages.map { msg ->
            when (msg) {
                is AgentMessage.UserMessage ->
                    if (msg.images.isEmpty()) msg
                    else msg.copy(images = emptyList(), content = msg.content.ifBlank { "（图片已省略：当前模型不支持图片输入）" })
                is AgentMessage.ToolResultMessage ->
                    if (msg.images.isEmpty()) msg else msg.copy(images = emptyList())
                is AgentMessage.AssistantMessage ->
                    if (msg.images.isEmpty()) msg else msg.copy(images = emptyList())
            }
        }
    }

    /**
     * 把模型直出的图片（base64）落盘到 `~/.hulicode/generated-images/`，返回带容器路径的 images
     * 与一一对应的 UI 附件（附件只带路径不含 base64，落库不撑爆数据库行）。
     */
    private suspend fun persistModelImages(images: List<AgentImage>): Pair<List<AgentImage>, List<AgentAttachment>> =
        withContext(Dispatchers.IO) {
            val persisted = mutableListOf<AgentImage>()
            val attachments = mutableListOf<AgentAttachment>()
            images.forEach { image ->
                runCatching {
                    val estimatedBytes = image.base64Data.length.toLong() * 3 / 4
                    if (estimatedBytes > MAX_GENERATED_IMAGE_BYTES) return@runCatching
                    val bytes = Base64.decode(image.base64Data, Base64.DEFAULT)
                    if (bytes.isEmpty() || bytes.size > MAX_GENERATED_IMAGE_BYTES) return@runCatching
                    val unique = "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
                    val targetPath = "$GENERATED_IMAGE_DIR/gen_$unique.${extForMime(image.mimeType)}"
                    fileAccess.writeBytes(targetPath, bytes, overwrite = false)
                    val displayPath = fileAccess.toDisplayPath(targetPath)
                    val localFile = fileAccess.copyToLocal(targetPath)
                    persisted.add(image.copy(path = displayPath))
                    attachments.add(
                        AgentAttachment(
                            fileName = targetPath.substringAfterLast('/'),
                            containerPath = displayPath,
                            localPath = localFile.absolutePath,
                            mimeType = image.mimeType,
                            sizeBytes = bytes.size.toLong(),
                            isImage = true
                        )
                    )
                }
            }
            persisted to attachments
        }

    private fun extForMime(mime: String): String = when (mime.lowercase()) {
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        else -> "png"
    }
}

/** 流式检测命中循环/上限时抛出，用于立即取消 collect 与上游连接（不向外冒泡）。 */
private class ReasoningLoopInterrupted(val abort: LoopAbort) :
    RuntimeException("reasoning loop interrupted: ${abort.kind}")
