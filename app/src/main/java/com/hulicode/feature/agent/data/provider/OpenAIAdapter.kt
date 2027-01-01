package com.hulicode.feature.agent.data.provider

import com.hulicode.core.util.AILogger
import com.hulicode.core.util.BoundedLineReader
import com.hulicode.feature.agent.data.remote.openai.OpenAIApi
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.AgentHttpRequestContext
import com.hulicode.feature.agent.domain.provider.DEFAULT_RETRY_BACKOFF
import com.hulicode.feature.agent.domain.provider.FIRST_BYTE_TIMEOUT_MS
import com.hulicode.feature.agent.domain.provider.KeySwitchOutcome
import com.hulicode.feature.agent.domain.provider.MAX_NETWORK_RETRIES
import com.hulicode.feature.agent.domain.provider.RetryBackoff
import com.hulicode.feature.agent.domain.provider.PluginProviderIds
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.PenaltyLearning
import com.hulicode.feature.agent.domain.provider.ReasoningLearning
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty
import com.hulicode.feature.agent.domain.provider.isUnsupportedPenaltyError
import com.hulicode.feature.agent.domain.provider.isRateLimitError
import com.hulicode.feature.agent.domain.provider.MaxTokensLearning
import com.hulicode.feature.agent.domain.provider.isUnsupportedMaxTokensFieldError
import com.hulicode.feature.agent.domain.provider.maxOutputTokensLimitFromError
import com.hulicode.feature.agent.domain.provider.ReasoningProtocol
import com.hulicode.feature.agent.domain.provider.ReasoningResolver
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.provider.StreamBudget
import com.hulicode.feature.agent.domain.provider.currentKeyId
import com.hulicode.feature.agent.domain.provider.enrichWithHttpErrorBody
import com.hulicode.feature.agent.domain.provider.errorCodeText
import com.hulicode.feature.agent.domain.provider.errorMessageText
import com.hulicode.feature.agent.domain.provider.errorTypeText
import com.hulicode.feature.agent.domain.provider.joinUrl
import com.hulicode.feature.agent.domain.provider.launchStreamIdleWatchdog
import com.hulicode.feature.agent.domain.provider.resolveCustomHeaders
import com.hulicode.feature.agent.domain.provider.retryStaircase
import com.hulicode.feature.agent.domain.provider.streamWithStaircaseRetry
import com.hulicode.feature.agent.domain.provider.switchKeyOnFailure
import com.hulicode.feature.agent.domain.provider.MAX_SSE_LINE_CHARS
import com.hulicode.feature.agent.domain.provider.nonStreamTimeoutMs
import com.hulicode.feature.agent.domain.provider.readSseLine
import com.hulicode.feature.agent.domain.provider.withFirstContentTimeout
import com.hulicode.feature.agent.domain.provider.withRequestTimeout
import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderProfiles
import com.hulicode.feature.agent.domain.provider.model.ProviderThinkingStyle
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.bearerAuthorization
import com.hulicode.feature.agent.domain.provider.model.defaultProviderApiPath
import java.io.IOException
import com.hulicode.feature.agent.data.remote.openai.ChatCompletionRequest
import com.hulicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.DisableFieldKind
import com.hulicode.feature.agent.domain.model.ReasoningCapability
import com.hulicode.feature.agent.domain.model.ReasoningPlan
import com.hulicode.feature.agent.domain.model.ReasoningWire
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolSchemaCache
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.google.gson.JsonParser
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import okhttp3.OkHttpClient
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import com.hulicode.feature.agent.data.remote.openai.OpenAIToolDefinition
import com.hulicode.feature.agent.data.remote.openai.OpenAIFunctionDefinition
import com.hulicode.feature.agent.data.remote.openai.StreamOptions
import com.hulicode.core.net.addCleartextPolicy

class OpenAIAdapter @Inject constructor(
    internal val api: OpenAIApi,
    private val okHttpClient: OkHttpClient,
    internal val webSocketClient: OkHttpClient
) : AIProvider {
    constructor(api: OpenAIApi) : this(
        api,
        OkHttpClient.Builder().addCleartextPolicy().build(),
        OkHttpClient.Builder().addCleartextPolicy().build()
    )
    constructor(api: OpenAIApi, client: OkHttpClient) : this(api, client, client)

    override var apiKey = ""
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var baseUrl = "https://api.openai.com/"
    override var useFullUrl = false
    override var useResponseApi = false
    var useResponseWebSocket = false
    override var model = "gpt-4-turbo"
    override var providerId = ""
    override var providerType: ProviderType = ProviderType.OPENAI
    override var requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter? = null
    override var maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
    override var concurrencyGateId: String = ""
    override var logSessionId: String? = null
    override var firstByteTimeoutMs: Long = FIRST_BYTE_TIMEOUT_MS
    override var streamIdleTimeoutMs: Long = 0L
    override var maxNetworkRetries: Int = MAX_NETWORK_RETRIES
    override var gatewayStageRetries: Int? = null
    override var alreadyUsedRetries: Int = 0
    override var alreadyUsedPostContentResends: Int = 0
    override var retryBackoff: RetryBackoff = DEFAULT_RETRY_BACKOFF

    /**
     * 是否在 Chat Completion 路径发送 `prompt_cache_key`（缓存 shard 路由）。
     * 默认关闭——OpenAI 官方 Chat Completion 不接受未知字段（400）；仅第三方兼容服务（DeepInfra/Cerebras 等）支持。
     * Responses API 路径官方原生支持，无条件发送，不受本开关影响。
     */
    var chatCacheKeyEnabled: Boolean = false

    /** 内置免费模型每日硬限制计数（工厂注入）；实际发送时计数，用满拦截不发送。 */
    var freeModelQuota: FreeModelDailyQuota? = null

    /**
     * 实际发送生成请求前计数：判定跟随本次实际取用的 baseUrl/apiKey
     * （多 Key 切换后已改写），内部重试/切 Key/纠正重发每次发送各计
     * 1 次；排队取消与发送前失败不计。今日用满 1000 次时抛硬限制异常拦截，本次请求不发出。
     */
    internal fun recordFreeSend() {
        freeModelQuota?.recordSend(baseUrl, model, apiKey, customHeaders)
    }

    /** 自定义请求头：占位符替换后写出，完全覆盖同名默认头。 */
    override var customHeaders: Map<String, String> = emptyMap()

    /** 厂商档案的思考开关方言；NONE 表示不额外注入思考字段。 */
    var thinkingStyle: ProviderThinkingStyle = ProviderThinkingStyle.NONE

    // 输出上限来自模型元数据：Chat 走 max_tokens / max_completion_tokens 二选一，
    // Responses 走 max_output_tokens；为 null 时不发、用服务端默认。
    override var maxOutputTokens: Int? = null

    private val outputClamp = OutputTokenClamp()

    override fun clampOutputTokensForInput(predictedInputTokens: Int, contextTokens: Int, fallbackOutputTokens: Int) {
        maxOutputTokens = outputClamp.clamp(maxOutputTokens, predictedInputTokens, contextTokens, fallbackOutputTokens)
    }

    override fun restoreOutputTokens() {
        if (outputClamp.isClamped) maxOutputTokens = outputClamp.restore()
    }

    /** 当前模型的思考能力，由工作流按元数据注入；null 时由 [ReasoningResolver] 按模型名兜底。 */
    override var reasoningCapability: ReasoningCapability? = null

    /** Chat Completions 重复惩罚；默认 0.3/0.2，null 跳过。Responses API 不发送该参数。 */
    override var repetitionPenalty: com.hulicode.feature.agent.domain.provider.RepetitionPenalty? =
        com.hulicode.feature.agent.domain.provider.RepetitionPenalty.DEFAULT

    /** 服务端 400 学到的档位优先于元数据：它反映的是该渠道真实接受的白名单。 */
    internal fun effectiveReasoningCapability(): ReasoningCapability? =
        ReasoningLearning.recall(providerId, model) ?: reasoningCapability

    // null 时请求体不带 temperature（Gson 跳过 null 字段），交由服务端默认。
    override var temperature: Float? = null

    internal var responsesSocket: ResponsesWebSocketConnection? = null
    // 已打开 socket 的身份（地址+模型+Key 条目）：配置变更后旧连接不可复用。
    internal var responsesSocketKey: String? = null
    internal var previousResponseId: String? = null
    internal var submittedMessages: List<AgentMessage> = emptyList()

    override suspend fun close() {
        responsesSocket?.close()
        responsesSocket = null
        responsesSocketKey = null
        previousResponseId = null
        submittedMessages = emptyList()
    }

    internal fun extraHeaders(): Map<String, String> =
        resolveCustomHeaders(customHeaders, logSessionId, apiKey)

    /** 空 Key（本地免鉴权）返回 null，Retrofit 会省略 Authorization 头。 */
    internal fun requestAuthorization(): String? = bearerAuthorization(apiKey)

    /** 厂商档案在开启思考时要求的请求体字段；规则只在 [ProviderProfiles] 实现。 */
    internal fun profileThinkingBody() = ProviderProfiles.thinkingBody(thinkingStyle, model)

    /**
     * 目标端点：Responses API 开启时用 `v1/responses`，否则用 chat/completions 路径（[defaultProviderApiPath]）。
     * useResponseApi 时请求体是 Responses 格式（`input`），若仍打到 chat/completions 会被服务端以
     * 「missing field `messages`」拒绝，故必须同步切端点。useFullUrl 时直接用用户填的完整 baseUrl。
     */
    internal fun resolveApiUrl(): String {
        if (useFullUrl) return baseUrl
        val path = if (useResponseApi) "v1/responses" else defaultProviderApiPath(ProviderType.OPENAI)
        return joinUrl(baseUrl, path)
    }

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    ): AIResponse {
        return try {
            withRequestPermit {
                completeRequest(systemPrompt, messages, tools, reasoningEffort, fastMode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw mapFreeRateLimit(e)
        }
    }

    private suspend fun completeRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean,
        penaltyCorrectionTried: Boolean = false,
        // 本次调用已用重试次数（纠正重发 +1 后经参数传递）：不改写共享的
        // alreadyUsedRetries 字段，避免并发请求读到被纠正抬高的值、或恢复
        // 写回覆盖并发请求的计数。
        usedRetries: Int = alreadyUsedRetries
    ): AIResponse {
        if (useResponseApi) return completeViaResponses(systemPrompt, messages, tools, reasoningEffort, fastMode)

        val openAIMessages = buildList {
            if (systemPrompt.isNotBlank()) {
                add(OpenAIChatMessage(role = systemRoleForModel(), content = systemPrompt))
            }
            addAll(convertToOpenAIMessages(model, messages))
        }

        val toolDefs = tools.takeIf { it.isNotEmpty() }?.map { tool ->
            OpenAIToolDefinition(
                function = OpenAIFunctionDefinition(
                    name = tool.name,
                    description = tool.description,
                    parameters = ToolSchemaCache.schema(tool)
                )
            )
        }

        val request = buildChatCompletionRequest(
            openAIMessages = openAIMessages,
            toolDefs = toolDefs,
            reasoningEffort = reasoningEffort,
            fastMode = fastMode,
            stream = false
        )
        val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", resolveApiUrl(), request)

        val triedKeys = mutableSetOf(currentKeyId())
        val response = try {
            retryStaircase(
                maxRetries = maxNetworkRetries,
                backoff = retryBackoff,
                gatewayStageRetries = gatewayStageRetries,
                alreadyUsedRetries = usedRetries,
                onKeyFailure = { e, _ -> switchKeyOnFailure(e, triedKeys) != null }
            ) {
                // 地址按当次取用的 Key 现算：切 Key 可能带出该 Key 自己的 Base URL 覆盖。
                withRequestTimeout(nonStreamTimeoutMs(firstByteTimeoutMs)) {
                    recordFreeSend()
                    api.createChatCompletion(url = resolveApiUrl(), authorization = requestAuthorization(), extraHeaders = extraHeaders(), request = request)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "OpenAI", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            PenaltyLearning.observe(providerId, baseUrl, model, enriched)
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            // 非流式参数纠正（压缩/判定等旁路不经工作流管线）：惩罚参数整组
            // 不下发、max_tokens 压到学到的上限或换字段名，重建请求再发一次。
            // 纠正计入用户重试次数，填 0 不重发（已学习，下次首发即纠正），
            // 与流式管线同口径。
            if (!penaltyCorrectionTried && (enriched.isUnsupportedPenaltyError() ||
                enriched.isUnsupportedMaxTokensFieldError() ||
                enriched.maxOutputTokensLimitFromError() != null) &&
                usedRetries < maxNetworkRetries.coerceAtLeast(0)
            ) {
                return completeRequest(
                    systemPrompt, messages, tools, reasoningEffort, fastMode,
                    penaltyCorrectionTried = true,
                    usedRetries = usedRetries + 1
                )
            }
            throw enriched
        }
        AILogger.logResponse(logSessionId, "OpenAI", response, seq)

        val message = response.choices.firstOrNull()?.message
        val finishReason = response.choices.firstOrNull()?.finish_reason
        val refusal = message?.refusal?.takeIf { it.isNotBlank() }
        val content = message?.content.asTextContent().ifEmpty { refusal.orEmpty() }
        val images = message?.images?.mapNotNull { it.toAgentImage() } ?: emptyList()
        val toolCalls = sanitizeToolCalls(message?.tool_calls?.map { convertToToolCall(it) } ?: emptyList())
        val reasoning = message?.reasoning_content?.takeIf { it.isNotEmpty() }
            ?: message?.reasoning?.takeIf { it.isNotEmpty() }
        val usage = response.usage
        // 非流式整包已在内存，但正文/思考/工具入参/图片仍须封顶，防落库与回传无界
        // （此前 OpenAI 非流式完全不走预算，是三家里的旁路）。
        StreamBudget().also { b ->
            b.add(content)
            reasoning?.let { b.add(it) }
            toolCalls.forEach { b.add(it.arguments.toString()) }
            images.forEach { b.addImage(it.base64Data.length) }
        }

        return AIResponse(content = content, toolCalls = toolCalls, stopReason = finishReason, stopDetail = refusal, reasoning = reasoning, inputTokens = usage?.prompt_tokens?.takeIf { it > 0 } ?: usage?.input_tokens ?: 0, outputTokens = usage?.completion_tokens?.takeIf { it > 0 } ?: usage?.output_tokens ?: 0, cachedInputTokens = usage?.prompt_tokens_details?.cached_tokens ?: usage?.prompt_cache_hit_tokens ?: usage?.cached_tokens ?: 0, cacheCreationTokens = usage?.prompt_tokens_details?.cache_write_tokens ?: 0, images = images, responseId = response.id.takeIf { it.isNotBlank() })
    }

    /**
     * o 系列推理模型不接受 system role，要求改用 developer。
     * 判定规则见 [openAISystemRole]：先取 / 后段，^o\d 或 gpt-5 才用 developer，
     * 避免 openai/gpt-4、ollama/… 等以 o 开头的模型被误判。
     */
    internal fun systemRoleForModel(): String = openAISystemRole(model)

    /**
     * 思考强度 → 请求字段。档位是否支持、能否关闭、该降级到哪一档全部交给 [ReasoningResolver]：
     * - 支持 max/xhigh 的模型（gpt-5.6、gpt-6、Grok 4.6+ 等）如实透传，不再被压成 high；
     * - 模型确实不支持的低档位向下取最近档，未知模型按保守集合发送；
     * - 关闭思考：厂商私有开关走 `thinking` / `enable_thinking`；
     *   OpenAI 官方在 chat/completions 上只能发 `reasoning_effort="none"`（实测部分服务会当 low 处理，
     *   真正归零需切到 Responses 端点）。
     */
    private fun chatReasoningPlan(effort: String?): ReasoningPlan =
        ReasoningResolver.plan(ReasoningProtocol.OPENAI_CHAT, model, effort, effectiveReasoningCapability())

    internal fun responsesReasoningPlan(effort: String?): ReasoningPlan =
        ReasoningResolver.plan(ReasoningProtocol.OPENAI_RESPONSES, model, effort, effectiveReasoningCapability())

    private data class ChatThinkingFields(
        val thinking: Map<String, String>? = null,
        val enableThinking: Boolean? = null
    )

    /** 跨轮学到惩罚参数只许 0 时整组不下发（见 PenaltyLearning），否则用配置值。 */
    private fun effectiveRepetitionPenalty(): RepetitionPenalty? =
        if (PenaltyLearning.shouldDisable(providerId, baseUrl, model)) {
            RepetitionPenalty.DISABLED
        } else {
            repetitionPenalty
        }

    /** 已学上限封顶后的输出上限：元数据标得比部署实际高时首发就压住。 */
    internal fun effectiveMaxOutputTokens(): Int? =
        MaxTokensLearning.cap(providerId, baseUrl, model, maxOutputTokens)

    /** 字段名先看跨轮学习（端点实测），未学到才按主机猜测。 */
    internal fun effectiveUsesMaxCompletionTokens(): Boolean =
        MaxTokensLearning.learnedUseCompletionTokens(providerId, baseUrl, model)
            ?: usesMaxCompletionTokens(baseUrl, model)

    /** Chat Completions 请求体构造的单一入口（非流式与流式共用）。 */
    private fun buildChatCompletionRequest(
        openAIMessages: List<OpenAIChatMessage>,
        toolDefs: List<OpenAIToolDefinition>?,
        reasoningEffort: String?,
        fastMode: Boolean,
        stream: Boolean
    ): ChatCompletionRequest {
        val reasoningPlan = chatReasoningPlan(reasoningEffort)
        val thinkingFields = chatThinkingFields(reasoningPlan)
        return ChatCompletionRequest(
            model = model,
            messages = openAIMessages,
            temperature = temperature,
            reasoning_effort = (reasoningPlan.wire as? ReasoningWire.Effort)?.value,
            frequency_penalty = effectiveRepetitionPenalty()?.frequencyPenalty,
            presence_penalty = effectiveRepetitionPenalty()?.presencePenalty,
            thinking = thinkingFields.thinking,
            enable_thinking = thinkingFields.enableThinking,
            tools = toolDefs,
            tool_choice = if (toolDefs != null) "auto" else null,
            stream = stream,
            stream_options = if (stream) StreamOptions(include_usage = true) else null,
            prompt_cache_key = if (chatCacheKeyEnabled) logSessionId else null,
            service_tier = "fast".takeIf { fastMode },
            // 字段先看学习结果、未学到按端点主机选（见 usesMaxCompletionTokens）。
            max_tokens = effectiveMaxOutputTokens()?.takeIf { it > 0 && !effectiveUsesMaxCompletionTokens() },
            max_completion_tokens = effectiveMaxOutputTokens()?.takeIf { it > 0 && effectiveUsesMaxCompletionTokens() }
        )
    }

    /** 思考字段单一入口：显式关闭优先，其次按厂商档案注入开启字段。 */
    private fun chatThinkingFields(plan: ReasoningPlan): ChatThinkingFields {
        val disableToggle = plan.wire as? ReasoningWire.DisableToggle
        if (disableToggle != null) {
            return ChatThinkingFields(
                thinking = if (disableToggle.field == DisableFieldKind.THINKING_TYPE) mapOf("type" to "disabled") else null,
                enableThinking = if (disableToggle.field == DisableFieldKind.ENABLE_THINKING) false else null
            )
        }
        if (plan.isDisableRequested) return ChatThinkingFields()
        val injection = profileThinkingBody() ?: return ChatThinkingFields()
        return ChatThinkingFields(thinking = injection.thinking, enableThinking = injection.enableThinking)
    }

    // 必须用 channelFlow + send（而非 flow + emit）：首字节超时靠取消 attempt 作用域实现，
    // 取消信号可能落在挂起的 emit 上；flow{} 里恢复后再次 emit（如 Retrying/KeySwitched）会触发
    // kotlinx.coroutines 的 Flow 异常透明性违规（IllegalStateException），channel 的 send 不受该检查约束。
    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean,
        httpContext: AgentHttpRequestContext?
    ): Flow<AIStreamChunk> = flow {
        try {
            withRequestPermit(
                onQueued = { emit(AIStreamChunk.RequestQueued(it)) },
                onAdmitted = { emit(AIStreamChunk.RequestStarted) }
            ) {
                emitAll(completeStreamRequest(systemPrompt, messages, tools, reasoningEffort, fastMode, httpContext))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw mapFreeRateLimit(e)
        }
    }

    /** 免费网关 429 换专属文案（保留 cause 与 HTTP 429 字样，退避分类不变）；其余错误原样。 */
    private fun mapFreeRateLimit(e: Throwable): Throwable =
        if (FreeModelDailyQuota.isFreeModel(baseUrl, model, apiKey, customHeaders) && isRateLimitError(e)) {
            FreeModelRateLimitedException(e)
        } else {
            e
        }

    private fun completeStreamRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean,
        httpContext: AgentHttpRequestContext?
    ): Flow<AIStreamChunk> = channelFlow {
        if (useResponseApi) {
            if (useResponseWebSocket) {
                streamViaResponsesWebSocket(this@OpenAIAdapter, systemPrompt, messages, tools, reasoningEffort, fastMode)
            } else {
                streamViaResponses(this@OpenAIAdapter, systemPrompt, messages, tools, reasoningEffort, fastMode, httpContext)
            }
            return@channelFlow
        }

        val openAIMessages = buildList {
            if (systemPrompt.isNotBlank()) {
                add(OpenAIChatMessage(role = systemRoleForModel(), content = systemPrompt))
            }
            addAll(convertToOpenAIMessages(model, messages))
        }
        val toolDefs = tools.takeIf { it.isNotEmpty() }?.map { tool ->
            OpenAIToolDefinition(
                function = OpenAIFunctionDefinition(
                    name = tool.name,
                    description = tool.description,
                    parameters = ToolSchemaCache.schema(tool)
                )
            )
        }

        val request = buildChatCompletionRequest(
            openAIMessages = openAIMessages,
            toolDefs = toolDefs,
            reasoningEffort = reasoningEffort,
            fastMode = fastMode,
            stream = true
        )
        val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", resolveApiUrl(), request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "OpenAI", seq)

        // 流式请求整体可重试；重试前上层会收到 Retrying 事件并清空已展示文本。
        try {
            val triedKeys = mutableSetOf(currentKeyId())
            streamWithStaircaseRetry(
                maxRetries = maxNetworkRetries,
                backoff = retryBackoff,
                gatewayStageRetries = gatewayStageRetries,
                alreadyUsedRetries = alreadyUsedRetries,
                alreadyUsedPostContentResends = alreadyUsedPostContentResends,
                onPostContentResend = { alreadyUsedPostContentResends++ },
                onKeyFailure = { e, canRetry ->
                    val outcome = switchKeyOnFailure(e, triedKeys)
                    if (outcome != null && canRetry) {
                        send(AIStreamChunk.KeySwitched(outcome.newIndex, outcome.total))
                        true
                    } else false
                },
                attemptOnce = { onContent ->
                    withFirstContentTimeout(firstByteTimeoutMs) { firstContent ->
            val textBuilder = StringBuilder()
            val reasoningBuilder = StringBuilder()
            val budget = StreamBudget()
            // tool_call index -> 累积中的工具调用（保序）。
            val toolAccs = LinkedHashMap<Int, OpenAIToolAcc>()
            // 生图扩展：部分兼容服务在 delta.images 里整块返回图片（image_url 的 data URL）。
            val streamedImages = mutableListOf<AgentImage>()
            var finishReason: String? = null
            var streamInputTokens = 0
            var streamOutputTokens = 0
            var streamCachedInputTokens = 0
            var streamCacheCreationTokens = 0

            recordFreeSend()
            val body = firstContent.awaitBody(api.streamChatCompletion(
                url = resolveApiUrl(),
                authorization = requestAuthorization(),
                extraHeaders = extraHeaders(),
                request = request,
                httpContext = httpContext
            ))

            body.use { rb ->
                firstContent.attach { rb.close() }
                val idleWatchdog = launchStreamIdleWatchdog(streamIdleTimeoutMs) { firstContent.closeBody() }
                val closeHandle = coroutineContext[Job]?.invokeOnCompletion {
                    runCatching { rb.close() }
                }
                try {
                    val reader = BoundedLineReader(rb.charStream(), MAX_SSE_LINE_CHARS)
                    // 收到服务端 [DONE] 标记即 break 正常结束；readLine() 返回 null 则视为
                    // 流被异常截断（网络中断/TCP 重置/readTimeout），必须抛异常让重试/日志接管——
                    // 否则原本会用截断数据「正常完成」，表现为 AI 突然中断且无任何错误日志。
                    // （收到 [DONE] 即 break，故走到 readLine()==null 时必然未收到过结束标记。）
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = reader.readSseLine()
                            ?: throw IOException("SSE 流被中断：未收到 [DONE] 结束标记（疑似网络断开）")
                        idleWatchdog.touch()
                        if (!line.startsWith("data:")) { firstContent.keepalive(); continue }
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) { firstContent.keepalive(); continue }
                        sseLog.append(line)
                        if (data == "[DONE]") break
                        val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                        obj.get("error")?.takeIf { it.isJsonObject }?.asJsonObject?.let { errObj ->
                            val code = errObj.errorCodeText() ?: errObj.errorTypeText()
                            val msg = errObj.errorMessageText() ?: "未知错误"
                            throw StreamApiException(code, msg)
                        }
                        // 单行 SSE 解析：不同上游/模型的字段类型偶有出入（如把对象写成数组、把字符串写成对象），
                        // Gson 的 getAsJsonObject/getAsJsonArray 在类型不符时会直接抛 ClassCastException，
                        // asString/asInt 对非原始值会抛 UnsupportedOperationException。
                        // 单行异常不应中断整条流——这里宽松解析，出错仅跳过该行；已累积的文本与后续行不受影响。
                        // 必须放行 CancellationException，否则会吞掉协程取消信号。
                        try {
                            obj.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject?.let { u ->
                                streamInputTokens = u.get("prompt_tokens").openAIPrimitiveInt()?.takeIf { it > 0 }
                                    ?: u.get("input_tokens").openAIPrimitiveInt() ?: streamInputTokens
                                streamOutputTokens = u.get("completion_tokens").openAIPrimitiveInt()?.takeIf { it > 0 }
                                    ?: u.get("output_tokens").openAIPrimitiveInt() ?: streamOutputTokens
                                val details = u.get("prompt_tokens_details")?.takeIf { it.isJsonObject }?.asJsonObject
                                streamCachedInputTokens = details?.get("cached_tokens").openAIPrimitiveInt()
                                    ?: u.get("prompt_cache_hit_tokens").openAIPrimitiveInt()
                                    ?: u.get("cached_tokens").openAIPrimitiveInt() ?: streamCachedInputTokens
                                streamCacheCreationTokens = details?.get("cache_write_tokens").openAIPrimitiveInt() ?: streamCacheCreationTokens
                            }
                            val choice = obj.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray
                                ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                            // finish_reason 必须在 delta 判定之前读：不少服务的终止 chunk 只有
                            // finish_reason（delta 缺失/null/非对象），先 continue 会把 "length"
                            // 等截断原因丢掉，上层便无法区分正常结束与被截断。
                            choice?.get("finish_reason").openAIPrimitiveText()
                                ?.takeIf { it.isNotEmpty() }?.let { finishReason = it }
                            val delta = choice?.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue

                            val remoteMessageId = delta.get("hulicode_message_id")
                                ?.takeIf {
                                    PluginProviderIds.isPluginId(providerId) &&
                                        it.isJsonPrimitive && it.asJsonPrimitive.isString
                                }?.asString
                            if (remoteMessageId != null) send(AIStreamChunk.TextDelta("", remoteMessageId))
                            // 文字增量：content 可能是 parts 数组/对象形态，走宽松提取，
                            // 否则 asString 抛异常会让整行被跳过、连同同 chunk 的 tool_calls 一起丢。
                            // 正文与拒答增量同走 TextDelta：拒答只在 delta.refusal 里，
                            // 不归入则整轮回复为空白、用户无从知道被拒原因。
                            val textDelta = delta.get("content").openAIStreamText()?.takeIf { it.isNotEmpty() }
                                ?: delta.get("refusal").openAIStreamText()?.takeIf { it.isNotEmpty() }
                            textDelta?.let { c ->
                                budget.add(c)
                                textBuilder.append(c)
                                firstContent.receivedContent()
                                onContent()
                                send(AIStreamChunk.TextDelta(c))
                            }
                            // 思考过程增量：标准 OpenAI 走 reasoning_content，部分第三方兼容服务
                            // （如 mimo）走顶层 reasoning 或 reasoning_details（reasoning.text 数组）。
                            // 仅 UI 实时展示，不计入正文（思考不落库，重试时重新流出即可，无重复文本风险），
                            // 但收到即说明连接已活，取消首字节超时。
                            val reasoningText = delta.get("reasoning_content").openAIStreamText()?.takeIf { it.isNotEmpty() }
                                ?: delta.get("reasoning").openAIStreamText()?.takeIf { it.isNotEmpty() }
                                ?: delta.get("reasoning_details")?.takeIf { it.isJsonArray }?.asJsonArray
                                    ?.joinToString("") { el -> el.openAIStreamText().orEmpty() }
                                    ?.takeIf { it.isNotEmpty() }
                            if (!reasoningText.isNullOrEmpty()) {
                                budget.add(reasoningText)
                                // 思考必须累积进 Final：DeepSeek 思考模式要求下一轮原样回传
                                // reasoning_content，此前流式只推 UI、Final 为 null，工具循环必 400。
                                reasoningBuilder.append(reasoningText)
                                firstContent.receivedContent()
                                onContent()
                                send(AIStreamChunk.ReasoningDelta(reasoningText))
                            }
                            // 工具调用增量：按 index 聚合 id/name/arguments 片段。
                            // 有些模型（如 DeepSeek）在后续增量 chunk 中只传 arguments 片段，
                            // id 和 name 为空字符串 ""，不应覆盖已收到的有效值——否则首次 chunk
                            // 收到的完整 id/name 会被后续空值清空，导致 ToolCall 丢失。
                            // 也有服务把 id/name 本身切成片段逐 chunk 发，必须拼接（见
                            // mergeOpenAIToolCallFragment，含重复发完整值/累计值的防重复）。
                            // tool_calls 偶尔是单个对象而非数组，同样容忍；元素非对象只跳过该元素。
                            val toolCallElements = when (val tc = delta.get("tool_calls")) {
                                null -> emptyList()
                                else -> when {
                                    tc.isJsonArray -> tc.asJsonArray.toList()
                                    tc.isJsonObject -> listOf(tc)
                                    else -> emptyList()
                                }
                            }
                            if (toolCallElements.isNotEmpty()) {
                                firstContent.receivedContent()
                                onContent()
                            }
                            toolCallElements.forEachIndexed { position, el ->
                                val tc = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
                                val idx = tc.get("index").openAIPrimitiveInt() ?: position
                                val acc = toolAccs.getOrPut(idx) { OpenAIToolAcc() }
                                acc.id = mergeOpenAIToolCallFragment(acc.id, tc.get("id").openAIPrimitiveText())
                                val fn = tc.get("function")?.takeIf { it.isJsonObject }?.asJsonObject
                                // 少数服务把 name/arguments 直接放在 tool_call 上（无 function 包装）。
                                val nameFragment = fn?.get("name").openAIPrimitiveText()?.takeIf { it.isNotEmpty() }
                                    ?: tc.get("name").openAIPrimitiveText()
                                val mergedName = mergeOpenAIToolCallFragment(acc.name, nameFragment)
                                if (mergedName != acc.name) {
                                    acc.name = mergedName
                                    // 工具名首次到达或分片补全时通知 UI「模型准备调什么」，
                                    // 免得长参数流式期间一直停在「正在思考」。
                                    send(AIStreamChunk.ToolCallDeclared(mergedName))
                                }
                                val argumentsElement = fn?.get("arguments") ?: tc.get("arguments")
                                argumentsElement.openAIToolArgumentsText()?.let { argsText ->
                                    if (argumentsElement != null &&
                                        (argumentsElement.isJsonObject || argumentsElement.isJsonArray)
                                    ) {
                                        // 对象/数组形态是完整入参快照而非片段：替换而非拼接，
                                        // 重复发同一快照时也不重复计数/拼成非法 JSON。
                                        if (acc.args.toString() != argsText) {
                                            // 累计快照逐次变长：只计新增部分，
                                            // 否则 N 次快照把同一参数计 N 遍误杀。
                                            budget.addGrowth(acc.countedArgsLength, argsText.length)
                                            acc.countedArgsLength =
                                                maxOf(acc.countedArgsLength, argsText.length)
                                            acc.args.setLength(0)
                                            acc.args.append(argsText)
                                        }
                                    } else {
                                        budget.add(argsText)
                                        acc.countedArgsLength += argsText.length
                                        acc.args.append(argsText)
                                    }
                                }
                            }
                            // 生图扩展：图片整块到达、无增量，累积待 Final 交工作流落盘。
                            val imageElements = when (val images = delta.get("images")) {
                                null -> emptyList()
                                else -> when {
                                    images.isJsonArray -> images.asJsonArray.toList()
                                    images.isJsonObject -> listOf(images)
                                    else -> emptyList()
                                }
                            }
                            imageElements.forEach { el ->
                                val img = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                                img.toOpenAIAgentImage()?.let { image ->
                                    budget.addImage(image.base64Data.length)
                                    streamedImages.add(image)
                                    firstContent.receivedContent()
                                    onContent()
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: StreamApiException) {
                            throw e
                        } catch (e: Exception) {
                            coroutineContext.ensureActive()
                            // 该行 SSE 解析失败，跳过；不影响已累积文本与后续行。
                        }
                    }
                } finally {
                    idleWatchdog.cancel()
                    closeHandle?.dispose()
                }
            }

            val toolCalls = sanitizeToolCalls(toolAccs.values
                .map { acc -> ToolCall(id = acc.id, name = acc.name, arguments = parseToolArguments(acc.args.toString())) })
            send(AIStreamChunk.Final(AIResponse(content = textBuilder.toString(), toolCalls = toolCalls, stopReason = finishReason, reasoning = reasoningBuilder.toString().takeIf { it.isNotEmpty() }, inputTokens = streamInputTokens, outputTokens = streamOutputTokens, cachedInputTokens = streamCachedInputTokens, cacheCreationTokens = streamCacheCreationTokens, images = streamedImages)))
                    }
            },
            onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "OpenAI", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            PenaltyLearning.observe(providerId, baseUrl, model, enriched)
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            throw enriched
        } finally {
            // 无论成功/失败/取消，把已收到的原始 SSE 落盘（重试时会从上次中断处续写）。
            runCatching { sseLog.finish() }
        }
    }.flowOn(Dispatchers.IO)

    /** 流式过程中按 index 累积的工具调用状态。 */
    private class OpenAIToolAcc {
        var id = ""
        var name = ""
        val args = StringBuilder()
        /** 已计入预算的参数长度：完整快照重复到达时只计增量。 */
        var countedArgsLength = 0
    }

}
