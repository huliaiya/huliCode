package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicMessage
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicThinkingConfig
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicOutputConfig
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicToolDefinition
import com.hulicode.core.util.AILogger
import com.hulicode.core.util.BoundedLineReader
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.ReasoningCapability
import com.hulicode.feature.agent.domain.model.ReasoningWire
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolSchemaCache
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.tool.modelToolResultText
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.AgentHttpRequestContext
import com.hulicode.feature.agent.domain.provider.DEFAULT_RETRY_BACKOFF
import com.hulicode.feature.agent.domain.provider.FIRST_BYTE_TIMEOUT_MS
import com.hulicode.feature.agent.domain.provider.KeySwitchOutcome
import com.hulicode.feature.agent.domain.provider.MAX_NETWORK_RETRIES
import com.hulicode.feature.agent.domain.provider.RetryBackoff
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.ReasoningLearning
import com.hulicode.feature.agent.domain.provider.MaxTokensLearning
import com.hulicode.feature.agent.domain.provider.maxOutputTokensLimitFromError
import com.hulicode.feature.agent.domain.provider.ReasoningProtocol
import com.hulicode.feature.agent.domain.provider.ReasoningResolver
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.provider.StreamBudget
import com.hulicode.feature.agent.domain.provider.asThinkingSignatureInvalid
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
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.defaultProviderApiPath
import com.google.gson.JsonParser
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

class AnthropicAdapter @Inject constructor(
    private val api: AnthropicApi
) : AIProvider {

    override var apiKey = ""
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var baseUrl = "https://api.anthropic.com/"
    override var useFullUrl = false
    override var useResponseApi = false
    override var model = "claude-3-5-sonnet-20241022"
    override var providerId = ""
    override var providerType: ProviderType = ProviderType.ANTHROPIC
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

    /** 是否启用显式缓存断点（cache_control）。默认开启；第三方兼容网关严格校验未知字段时由设置项关闭。 */
    var cacheBreakpointsEnabled: Boolean = true

    /** 自定义请求头：占位符替换后写出，完全覆盖同名默认头。 */
    override var customHeaders: Map<String, String> = emptyMap()

    override var maxOutputTokens: Int? = null

    private val outputClamp = OutputTokenClamp()

    /** 部分 Messages 端点会在生成前校验输入与 max_tokens 的总和。 */
    override fun clampOutputTokensForInput(predictedInputTokens: Int, contextTokens: Int, fallbackOutputTokens: Int) {
        maxOutputTokens = outputClamp.clamp(maxOutputTokens, predictedInputTokens, contextTokens, fallbackOutputTokens)
    }

    override fun restoreOutputTokens() {
        if (outputClamp.isClamped) maxOutputTokens = outputClamp.restore()
    }

    /** 当前模型的思考能力，由工作流按元数据注入；null 时由 [ReasoningResolver] 按模型名兜底。 */
    override var reasoningCapability: ReasoningCapability? = null

    /** Anthropic Messages 不支持重复惩罚参数，该字段仅为接口完整性保留，不发送到请求体。 */
    override var repetitionPenalty: com.hulicode.feature.agent.domain.provider.RepetitionPenalty? =
        com.hulicode.feature.agent.domain.provider.RepetitionPenalty.DEFAULT

    /** 服务端 400 学到的档位优先于元数据：它反映的是该渠道真实接受的白名单。 */
    private fun effectiveReasoningCapability(): ReasoningCapability? =
        ReasoningLearning.recall(providerId, model) ?: reasoningCapability

    // null 时请求体不带 temperature（Gson 跳过 null 字段），交由服务端默认；开启 thinking 时官方要求必须不带。
    override var temperature: Float? = null

    private fun extraHeaders(): Map<String, String> =
        resolveCustomHeaders(customHeaders, logSessionId, apiKey)

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    ): AIResponse = withRequestPermit {
        completeRequest(systemPrompt, messages, tools, reasoningEffort, fastMode)
    }

    private suspend fun completeRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean,
        maxTokensCorrectionTried: Boolean = false,
        usedRetries: Int = alreadyUsedRetries
    ): AIResponse {
        val converted = convertToAnthropicMessages(messages, cacheBreakpointsEnabled)
        val anthropicMessages = converted.messages

        val request = buildMessageRequest(anthropicMessages, systemPrompt, tools, reasoningEffort, stream = false)
        val seq = AILogger.logRequest(logSessionId, "Anthropic", model, "POST", resolveUrl(), request)

        val triedKeys = mutableSetOf(currentKeyId())
        val response = try {
            retryStaircase(
                maxRetries = maxNetworkRetries,
                backoff = retryBackoff,
                gatewayStageRetries = gatewayStageRetries,
                alreadyUsedRetries = usedRetries,
                onKeyFailure = { e, _ -> switchKeyOnFailure(e, triedKeys) != null }
            ) {
                withRequestTimeout(nonStreamTimeoutMs(firstByteTimeoutMs)) {
                    api.createMessage(url = resolveUrl(), apiKey = apiKey.ifBlank { null }, extraHeaders = extraHeaders(), request = request)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Anthropic", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            // 非流式 max_tokens 超限纠正：学到上限后重建请求再发一次，
            // 计入用户重试次数，填 0 不重发（已学习，下次首发即压住）。
            if (!maxTokensCorrectionTried && enriched.maxOutputTokensLimitFromError() != null &&
                usedRetries < maxNetworkRetries.coerceAtLeast(0)
            ) {
                return completeRequest(
                    systemPrompt, messages, tools, reasoningEffort, fastMode,
                    maxTokensCorrectionTried = true,
                    usedRetries = usedRetries + 1
                )
            }
            throw enriched
        }
        AILogger.logResponse(logSessionId, "Anthropic", response, seq)

        var contentText = ""
        var thinkingText = ""
        var signature: String? = null
        val budget = StreamBudget()
        val toolCalls = mutableListOf<ToolCall>()
        // thinking / redacted_thinking 块按返回原序原样留存，回传时不得修改也不得重排。
        val thinkingBlocks = mutableListOf<AnthropicContentBlock>()

        for (block in response.content.orEmpty()) {
            when (block.type) {
                "text" -> { budget.add(block.text ?: ""); contentText += block.text ?: "" }
                "thinking" -> {
                    budget.add(block.thinking ?: "")
                    budget.addSignature(block.signature)
                    thinkingText += block.thinking ?: ""
                    signature = block.signature ?: signature
                    thinkingBlocks.add(block)
                }
                "redacted_thinking" -> {
                    budget.addSignature(block.data)
                    thinkingBlocks.add(block)
                }
                "tool_use" -> {
                    val arguments = block.input?.let { mapToJson(it) } ?: JsonObject(emptyMap())
                    budget.add(arguments.toString())
                    toolCalls.add(
                        ToolCall(
                            id = block.id ?: "",
                            name = block.name ?: "",
                            arguments = arguments
                        )
                    )
                }
            }
        }

        return AIResponse(content = contentText, toolCalls = sanitizeToolCalls(toolCalls), stopReason = response.stop_reason, stopDetail = response.stop_details?.explanation, reasoning = thinkingText.ifEmpty { null }, signature = signature, thinkingBlocksJson = encodeThinkingBlocks(thinkingBlocks), inputTokens = totalInputTokens(response.usage?.input_tokens ?: 0, response.usage?.cache_read_input_tokens, response.usage?.cache_creation_input_tokens), outputTokens = response.usage?.output_tokens ?: 0, cachedInputTokens = response.usage?.cache_read_input_tokens ?: 0, cacheCreationTokens = response.usage?.cache_creation_input_tokens ?: 0)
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
        withRequestPermit(
            onQueued = { emit(AIStreamChunk.RequestQueued(it)) },
            onAdmitted = { emit(AIStreamChunk.RequestStarted) }
        ) {
            emitAll(completeStreamRequest(systemPrompt, messages, tools, reasoningEffort, fastMode, httpContext))
        }
    }

    private fun completeStreamRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean,
        httpContext: AgentHttpRequestContext?
    ): Flow<AIStreamChunk> = channelFlow {
        val converted = convertToAnthropicMessages(messages, cacheBreakpointsEnabled)
        val anthropicMessages = converted.messages
        val request = buildMessageRequest(anthropicMessages, systemPrompt, tools, reasoningEffort, stream = true)
        val seq = AILogger.logRequest(logSessionId, "Anthropic", model, "POST", resolveUrl(), request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "Anthropic", seq)

        // 流式请求整体可重试；重试前上层会收到 Retrying 事件并清空已展示文本。
        val triedKeys = mutableSetOf(currentKeyId())
        try {
            streamWithStaircaseRetry(
                maxRetries = maxNetworkRetries,
                backoff = retryBackoff,
                gatewayStageRetries = gatewayStageRetries,
                alreadyUsedRetries = alreadyUsedRetries,
                alreadyUsedPostContentResends = alreadyUsedPostContentResends,
                onPostContentResend = { alreadyUsedPostContentResends++ },
                onKeyFailure = { e, canRetry ->
                    // 签名校验失败与 Key 无关：换 Key 只会把同一份历史发到另一套上游，直接交给上层清理后重试。
                    if (canRetry) e.asThinkingSignatureInvalid(converted.sourceIds)?.let { throw it }
                    val outcome = switchKeyOnFailure(e, triedKeys)
                    if (outcome != null && canRetry) {
                        send(AIStreamChunk.KeySwitched(outcome.newIndex, outcome.total))
                        true
                    } else false
                },
                attemptOnce = { onContent ->
                    withFirstContentTimeout(firstByteTimeoutMs) { firstContent ->
            val textBuilder = StringBuilder()
            val budget = StreamBudget()
            // content block index -> 累积中的 tool_use（仅 tool_use 块建条目，保序）。
            val toolBlocks = LinkedHashMap<Int, ToolBlockAcc>()
            var stopReason: String? = null
            var stopDetail: String? = null
            var streamInputTokens = 0
            var streamOutputTokens = 0
            var streamCachedInputTokens = 0
            var streamCacheCreationTokens = 0
            // thinking block 的加密签名（signature_delta 事件携带），随 Final 上抛供工具循环回传。
            var signature: String? = null
            // content block index -> thinking / redacted_thinking 累积；按 index 分槽，避免一轮多个思考块被合并。
            val thinkingBlocks = LinkedHashMap<Int, ThinkingBlockAcc>()

            val body = firstContent.awaitBody(api.streamMessage(url = resolveUrl(), apiKey = apiKey.ifBlank { null }, extraHeaders = extraHeaders(), request = request, httpContext = httpContext))

            body.use { rb ->
                firstContent.attach { rb.close() }
                val idleWatchdog = launchStreamIdleWatchdog(streamIdleTimeoutMs) { firstContent.closeBody() }
                val closeHandle = coroutineContext[Job]?.invokeOnCompletion {
                    runCatching { rb.close() }
                }
                try {
                    val reader = BoundedLineReader(rb.charStream(), MAX_SSE_LINE_CHARS)
                    // 收到服务端 message_stop 事件即 break 正常结束；readLine() 返回 null 则视为
                    // 流被异常截断（网络中断/TCP 重置/readTimeout），必须抛异常让重试/日志接管——
                    // 否则原本会用截断数据「正常完成」，表现为 AI 突然中断且无任何错误日志。
                    // （收到 message_stop 即 break，故走到 readLine()==null 时必然未收到过结束标记。）
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = reader.readSseLine()
                            ?: throw IOException("SSE 流被中断：未收到 message_stop 结束标记（疑似网络断开）")
                        idleWatchdog.touch()
                        if (!line.startsWith("data:")) { firstContent.keepalive(); continue }
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) { firstContent.keepalive(); continue }
                        sseLog.append(line)
                        val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                        // 单行 SSE 解析：不同上游/模型的字段类型偶有出入，Gson 的 getAsJsonObject/getAsJsonArray
                        // 在类型不符时会直接抛 ClassCastException，asString/asInt 对非原始值抛 UnsupportedOperationException。
                        // 单行异常不应中断整条流——宽松解析，出错仅跳过该行；必须放行 CancellationException。
                        try {
                            when (obj.get("type")?.asString) {
                                "ping" -> firstContent.keepalive()
                                "error" -> {
                                    val errObj = obj.getAsJsonObject("error")
                                    val code = errObj?.errorTypeText() ?: errObj?.errorCodeText()
                                    val msg = errObj?.errorMessageText() ?: "未知错误"
                                    throw StreamApiException(code, msg)
                                }
                                "message_start" -> {
                                    val usage = obj.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                                    streamInputTokens = usage?.get("input_tokens").primitiveIntOrNull() ?: 0
                                    // 缓存命中/写入数在 message_start 的 usage 里返回；部分上游会在 message_delta 补全，见该分支的覆盖逻辑。
                                    streamCachedInputTokens = usage?.get("cache_read_input_tokens").primitiveIntOrNull() ?: 0
                                    streamCacheCreationTokens = usage?.get("cache_creation_input_tokens").primitiveIntOrNull() ?: 0
                                }
                                "content_block_start" -> {
                                    val index = obj.get("index")?.asInt ?: continue
                                    val block = obj.getAsJsonObject("content_block")
                                    when (block?.get("type")?.asString) {
                                        "text" -> {
                                            val initial = block.get("text").primitiveTextOrNull().orEmpty()
                                            if (initial.isNotEmpty()) {
                                                budget.add(initial)
                                                textBuilder.append(initial)
                                                firstContent.receivedContent()
                                                onContent()
                                                send(AIStreamChunk.TextDelta(initial))
                                            }
                                        }
                                        "tool_use" -> {
                                            firstContent.receivedContent()
                                            onContent()
                                            val name = block.get("name").primitiveTextOrNull() ?: ""
                                            toolBlocks[index] = ToolBlockAcc(
                                                id = block.get("id").primitiveTextOrNull() ?: "",
                                                name = name
                                            ).also { acc ->
                                                // 部分网关在 start 里直接给完整 input 且不发 delta。
                                                block.get("input")?.takeIf { it.isJsonObject }
                                                    ?.toString()?.takeIf { it != "{}" }?.let { complete ->
                                                        budget.add(complete)
                                                        acc.args.append(complete)
                                                    }
                                            }
                                            // 工具名先于参数到达：立刻告诉 UI「模型准备调什么」，
                                            // 免得参数流式期间一直停在「正在思考」
                                            if (name.isNotEmpty()) send(AIStreamChunk.ToolCallDeclared(name))
                                        }
                                        "thinking" -> thinkingBlocks[index] = ThinkingBlockAcc(type = "thinking").also { acc ->
                                            val initial = block.get("thinking")?.takeIf { !it.isJsonNull }?.asString ?: ""
                                            budget.add(initial)
                                            acc.thinking.append(initial)
                                            if (initial.isNotEmpty()) {
                                                firstContent.receivedContent()
                                                onContent()
                                            }
                                            acc.signature = block.get("signature")?.takeIf { !it.isJsonNull }?.asString
                                            budget.addSignatureGrowth(0, acc.signature?.length ?: 0)
                                            acc.countedSignatureLength = acc.signature?.length ?: 0
                                        }
                                        // redacted_thinking 的 data 在 start 事件一次性给全，没有对应 delta。
                                        "redacted_thinking" -> thinkingBlocks[index] = ThinkingBlockAcc(type = "redacted_thinking").also { acc ->
                                            acc.data = block.get("data")?.takeIf { !it.isJsonNull }?.asString
                                            budget.addSignatureGrowth(0, acc.data?.length ?: 0)
                                            acc.countedSignatureLength = acc.data?.length ?: 0
                                            if (!acc.data.isNullOrEmpty()) {
                                                firstContent.receivedContent()
                                                onContent()
                                            }
                                        }
                                    }
                                }
                                "content_block_delta" -> {
                                    val delta = obj.getAsJsonObject("delta") ?: continue
                                    when (delta.get("type")?.asString) {
                                        "text_delta" -> {
                                            val t = delta.get("text")?.asString ?: ""
                                            if (t.isNotEmpty()) {
                                                budget.add(t)
                                                textBuilder.append(t)
                                                firstContent.receivedContent()
                                                onContent()
                                                send(AIStreamChunk.TextDelta(t))
                                            }
                                        }
                                        "thinking_delta" -> {
                                            val t = delta.get("thinking")?.asString ?: ""
                                            if (t.isNotEmpty()) {
                                                budget.add(t)
                                                obj.get("index")?.asInt?.let { idx ->
                                                    thinkingBlocks.getOrPut(idx) { ThinkingBlockAcc(type = "thinking") }
                                                        .thinking.append(t)
                                                }
                                                // 思考内容不落库、可重试重流出，但收到即说明连接已活，取消首字节超时。
                                                firstContent.receivedContent()
                                                onContent()
                                                send(AIStreamChunk.ReasoningDelta(t))
                                            }
                                        }
                                        "signature_delta" -> {
                                            val sig = delta.get("signature").primitiveTextOrNull() ?: ""
                                            if (sig.isNotEmpty()) {
                                                signature = mergeOpenAIToolCallFragment(signature.orEmpty(), sig)
                                                firstContent.receivedContent()
                                                onContent()
                                                val acc = obj.get("index")?.asInt?.let { idx ->
                                                    thinkingBlocks.getOrPut(idx) { ThinkingBlockAcc(type = "thinking") }
                                                }
                                                if (acc != null) {
                                                    val merged = mergeOpenAIToolCallFragment(acc.signature.orEmpty(), sig)
                                                    budget.addSignatureGrowth(acc.countedSignatureLength, merged.length)
                                                    acc.countedSignatureLength =
                                                        maxOf(acc.countedSignatureLength, merged.length)
                                                    acc.signature = merged
                                                } else {
                                                    budget.addSignature(sig)
                                                }
                                            }
                                        }
                                        "input_json_delta" -> {
                                            val index = obj.get("index")?.asInt
                                            val partial = delta.get("partial_json")?.asString ?: ""
                                            budget.add(partial)
                                            if (partial.isNotEmpty()) {
                                                // 已收到工具参数即已产生计费内容：
                                                // 断流后不得自动重发（重复计费）。
                                                firstContent.receivedContent()
                                                onContent()
                                            }
                                            if (index != null) toolBlocks[index]?.args?.append(partial)
                                        }
                                    }
                                }
                                "message_stop" -> break
                                "message_delta" -> {
                                    val delta = obj.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject
                                    delta?.get("stop_reason")?.takeIf { !it.isJsonNull }?.asString?.let {
                                        stopReason = it
                                    }
                                    delta?.get("stop_details")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("explanation")?.takeIf { !it.isJsonNull }?.asString?.let {
                                            stopDetail = it
                                        }
                                    val usage = obj.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                                    // 官方协议 message_delta 的 usage 只有 output_tokens，但部分上游（如 New API 中转）
                                    // 会在此携带完整 usage，且这里的 input_tokens 才是终态值、与 message_start 可能不同，
                                    // 故存在即覆盖，避免总输入少算未缓存的那部分。
                                    usage?.get("input_tokens").primitiveIntOrNull()?.let {
                                        streamInputTokens = it
                                    }
                                    usage?.get("output_tokens").primitiveIntOrNull()?.let {
                                        streamOutputTokens = it
                                    }
                                    usage?.get("cache_read_input_tokens").primitiveIntOrNull()?.let {
                                        streamCachedInputTokens = it
                                    }
                                    usage?.get("cache_creation_input_tokens").primitiveIntOrNull()?.let {
                                        streamCacheCreationTokens = it
                                    }
                                }
                            }
                        } catch (e: StreamApiException) {
                            // error 事件要中止整条流并交给重试分类器，不能当解析噪音跳过。
                            throw e
                        } catch (e: CancellationException) {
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

            val toolCalls = sanitizeToolCalls(toolBlocks.values.map { acc ->
                ToolCall(id = acc.id, name = acc.name, arguments = parseArgs(acc.args.toString()))
            })
            val streamReasoning = thinkingBlocks.values.joinToString("") { it.thinking.toString() }
            send(AIStreamChunk.Final(AIResponse(content = textBuilder.toString(), toolCalls = toolCalls, stopReason = stopReason, stopDetail = stopDetail, reasoning = streamReasoning.takeIf { it.isNotEmpty() }, signature = signature, thinkingBlocksJson = encodeThinkingBlocks(thinkingBlocks.values.map { it.toBlock() }), inputTokens = totalInputTokens(streamInputTokens, streamCachedInputTokens, streamCacheCreationTokens), outputTokens = streamOutputTokens, cachedInputTokens = streamCachedInputTokens, cacheCreationTokens = streamCacheCreationTokens)))
                    }
                },
                onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Anthropic", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            throw enriched
        } finally {
            // 无论成功/失败/取消，把已收到的原始 SSE 落盘（重试时会从上次中断处续写）。
            runCatching { sseLog.finish() }
        }
    }.flowOn(Dispatchers.IO)

    /** 流式过程中按 content block index 累积的 tool_use 状态。 */
    private class ToolBlockAcc(val id: String, val name: String) {
        val args = StringBuilder()
    }

    /** 流式过程中按 content block index 累积的 thinking / redacted_thinking 状态。 */
    private class ThinkingBlockAcc(val type: String) {
        val thinking = StringBuilder()
        var signature: String? = null
        var data: String? = null
        /** 已计入预算的签名长度：start 与 signature_delta 重复给完整签名时只计增量。 */
        var countedSignatureLength = 0

        fun toBlock(): AnthropicContentBlock = AnthropicContentBlock(
            type = type,
            thinking = if (type == "thinking") thinking.toString() else null,
            signature = signature,
            data = data
        )
    }

    // 请求体构造单一入口（非流式与流式共用）。
    private fun buildMessageRequest(
        anthropicMessages: List<AnthropicMessage>,
        systemPrompt: String,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        stream: Boolean
    ): AnthropicMessageRequest {
        val toolDefs = tools.takeIf { it.isNotEmpty() }?.mapIndexed { index, tool ->
            AnthropicToolDefinition(
                name = tool.name,
                description = tool.description,
                input_schema = ToolSchemaCache.schema(tool),
                // 断点预算有限（每请求最多 4 个），tools 只打最后一个。
                cache_control = if (cacheBreakpointsEnabled && index == tools.lastIndex) CACHE_BREAKPOINT else null
            )
        }
        val (rawThinking, outputConfig) = buildThinkingConfig(reasoningEffort)
        val maxTokens = resolveMaxTokens(rawThinking)
        // clamp 收紧后 max_tokens 可能小于思考预算：预算必须严格小于 max_tokens，
        // 否则服务端 400；装不下时压预算、再装不下就关思考保正文。
        val thinking = adjustThinkingBudget(rawThinking, maxTokens)
        return AnthropicMessageRequest(
            model = model,
            messages = anthropicMessages,
            system = buildSystemPayload(systemPrompt),
            max_tokens = maxTokens,
            temperature = if (thinking != null && thinking.type != "disabled") null else temperature,
            thinking = thinking,
            output_config = outputConfig,
            tools = toolDefs,
            stream = stream
        )
    }

    private fun adjustThinkingBudget(
        thinking: AnthropicThinkingConfig?,
        maxTokens: Int
    ): AnthropicThinkingConfig? {
        val budget = thinking?.budget_tokens ?: return thinking
        if (budget < maxTokens) return thinking
        val adjusted = maxTokens - MIN_CONTENT_TOKENS / 4
        return if (adjusted >= 1024) thinking.copy(budget_tokens = adjusted)
        else AnthropicThinkingConfig(type = "disabled")
    }

    /**
     * 请求地址按当前 [baseUrl] 现算：多 Key 模式下每条 Key 可带自己的 Base URL，
     * 切 Key 后地址会变，故不能在发起前只算一次。
     */
    private fun resolveUrl(): String =
        if (useFullUrl) baseUrl else joinUrl(baseUrl, defaultProviderApiPath(ProviderType.ANTHROPIC))

    /**
     * 最大输出 token：优先用模型元数据的输出上限，缺失时回退 [DEFAULT_MAX_TOKENS]，
     * 并压到跨轮学到的部署实际上限以内。
     */
    private fun resolveMaxTokens(thinking: AnthropicThinkingConfig?): Int {
        // 上限取元数据与已学部署上限的较小者，绝不为思考预算把 max_tokens
        // 抬过上限——抬过必撞 400「max_tokens: X > Y maximum allowed」；
        // 预算装不下时由 adjustThinkingBudget 压预算/关思考保正文。
        val requested = maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS
        return MaxTokensLearning.cap(providerId, baseUrl, model, requested) ?: requested
    }

    /** thinking / redacted_thinking 块原样序列化为快照；无块时 null。 */
    private fun encodeThinkingBlocks(blocks: List<AnthropicContentBlock>): String? =
        blocks.takeIf { it.isNotEmpty() }?.let { gson.toJson(it) }

    /**
     * 反序列化 [encodeThinkingBlocks] 的快照；损坏、为空或含非 thinking / redacted_thinking 形状时
     * 返回空列表，由调用方回退旧逻辑（跨协议快照也在此被挡下）。
     */
    private fun decodeThinkingBlocks(json: String): List<AnthropicContentBlock> {
        if (json.isBlank()) return emptyList()
        val array = runCatching { JsonParser.parseString(json).asJsonArray }.getOrNull() ?: return emptyList()
        if (array.size() == 0) return emptyList()
        val blocks = ArrayList<AnthropicContentBlock>(array.size())
        for (element in array) {
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList()
            val type = obj.get("type")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?: return emptyList()
            when (type) {
                "thinking" -> {
                    val thinking = obj.get("thinking")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        ?: return emptyList()
                    val signature = obj.get("signature")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        ?.takeIf { it.isNotBlank() } ?: return emptyList()
                    blocks.add(
                        AnthropicContentBlock(
                            type = "thinking",
                            thinking = thinking,
                            signature = signature
                        )
                    )
                }
                "redacted_thinking" -> {
                    val data = obj.get("data")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        ?.takeIf { it.isNotBlank() } ?: return emptyList()
                    blocks.add(AnthropicContentBlock(type = "redacted_thinking", data = data))
                }
                else -> return emptyList()
            }
        }
        return blocks
    }

    /**
     * 思考强度 → Anthropic thinking 配置，档位与关闭语义由 [ReasoningResolver] 判定：
     * - 4.6+/5 系（adaptive）：档位直传 `output_config.effort`，thinking 用 adaptive+summarized；
     * - ≤4.5（仅 budget_tokens）：档位换算成思考预算（见 [ReasoningResolver] 的 ANTHROPIC_BUDGETS）；
     * - 关闭思考：`thinking.type=disabled`；模型思考恒开时不发关闭（而是已由 resolver 降为最低档），
     *   Sonnet 5.5 的关闭语义是 `between_tools`。
     */
    private fun buildThinkingConfig(reasoningEffort: String?): Pair<AnthropicThinkingConfig?, AnthropicOutputConfig?> {
        val plan = ReasoningResolver.plan(ReasoningProtocol.ANTHROPIC, model, reasoningEffort, effectiveReasoningCapability())
        return when (val wire = plan.wire) {
            is ReasoningWire.Effort -> AnthropicThinkingConfig(
                type = "adaptive",
                display = "summarized"
            ) to AnthropicOutputConfig(effort = wire.value)

            is ReasoningWire.Budget -> AnthropicThinkingConfig(
                type = "enabled",
                budget_tokens = wire.tokens
            ) to null

            is ReasoningWire.DisableToggle,
            ReasoningWire.DisableEffortNone -> AnthropicThinkingConfig(type = "disabled") to
                plan.extraEffort?.let { AnthropicOutputConfig(effort = it) }

            ReasoningWire.BetweenTools -> AnthropicThinkingConfig(type = "between_tools") to
                plan.extraEffort?.let { AnthropicOutputConfig(effort = it) }

            ReasoningWire.Omit -> null to null
        }
    }

    /** 把累积的工具入参 JSON 字符串解析为 JsonObject；为空或非法时回退为空对象。 */
    private fun parseArgs(raw: String): JsonObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching { Json.parseToJsonElement(trimmed).jsonObject }.getOrElse { JsonObject(emptyMap()) }
    }

    private fun convertToAnthropicMessages(messages: List<AgentMessage>, addMessageBreakpoint: Boolean): ConvertedMessages {
        val result = mutableListOf<AnthropicMessage>()
        // 与 result 一一对应的源消息 id：签名校验失败时按报错位置定位要清理的历史消息。
        val sourceIds = mutableListOf<String>()

        // 连续同角色合并：官方端会合并，但部分兼容网关按严格交替校验直接 400。
        fun addMessage(role: String, content: Any, sourceId: String) {
            val previous = result.lastOrNull()
            if (previous == null || previous.role != role) {
                result.add(AnthropicMessage(role = role, content = content))
                sourceIds.add(sourceId)
                return
            }
            val merged: Any = when {
                previous.content is String && content is String ->
                    listOf(previous.content, content).filter { it.isNotBlank() }.joinToString("\n\n")
                else -> blocksOfContent(previous.content) + blocksOfContent(content)
            }
            result[result.lastIndex] = previous.copy(content = merged)
        }

        // 配对吸附：tool_result 必须紧跟声明它的 assistant 且 id 一一对应。
        // 此前只看「上一条 assistant 有没有 tool_use」的布尔值：结果 id 对不上、
        // 重复结果、无结果的 tool_use 都会原样发出，服务端整请求 400。
        val consumed = BooleanArray(messages.size)
        for (i in messages.indices) {
            if (consumed[i]) continue
            when (val message = messages[i]) {
                is AgentMessage.UserMessage -> {
                    if (message.content.isBlank() && message.images.isEmpty()) continue
                    addMessage("user", message.toAnthropicUserContent(), message.id)
                }
                is AgentMessage.AssistantMessage -> {
                    val paired = message.toolCalls.distinctBy { it.id }.mapNotNull { call ->
                        val resultIndex = (i + 1 until messages.size).firstOrNull { j ->
                            !consumed[j] && (messages[j] as? AgentMessage.ToolResultMessage)?.id == call.id
                        } ?: return@mapNotNull null
                        consumed[resultIndex] = true
                        call to (messages[resultIndex] as AgentMessage.ToolResultMessage)
                    }
                    val contentBlocks = mutableListOf<AnthropicContentBlock>()
                    // 工具循环/多轮时须把上轮 thinking / redacted_thinking 块原样、原序回传，否则 400。
                    // 优先用原生快照（唯一能满足「不得修改」的形式）；旧数据/备份恢复只有 signature 时退回单块。
                    val snapshot = decodeThinkingBlocks(message.thinkingBlocksJson)
                    if (snapshot.isNotEmpty()) {
                        contentBlocks.addAll(snapshot)
                    } else if (message.signature.isNotEmpty()) {
                        contentBlocks.add(
                            AnthropicContentBlock(
                                type = "thinking",
                                thinking = message.reasoning,
                                signature = message.signature
                            )
                        )
                    }
                    val unpairedNote = unpairedToolCallNote(
                        message.toolCalls.distinctBy { it.id }
                            .filter { call -> paired.none { it.first.id == call.id } }
                    )
                    val bodyText = listOf(message.content, unpairedNote.orEmpty())
                        .filter { it.isNotEmpty() }.joinToString("\n")
                    if (bodyText.isNotEmpty()) {
                        contentBlocks.add(AnthropicContentBlock(type = "text", text = bodyText))
                    }
                    message.images.forEach { contentBlocks.add(it.toAnthropicImageBlock()) }
                    for ((call, _) in paired) {
                        @Suppress("UNCHECKED_CAST")
                        val inputMap = jsonElementToMap(JsonObject(call.arguments)) as Map<String, Any>
                        contentBlocks.add(
                            AnthropicContentBlock(
                                type = "tool_use",
                                id = call.id,
                                name = call.name,
                                input = inputMap
                            )
                        )
                    }
                    // 只有 thinking、没有正文与已配对调用的轮次不发：孤立 thinking 块会被拒。
                    val hasBody = bodyText.isNotEmpty() || paired.isNotEmpty() || message.images.isNotEmpty()
                    if (contentBlocks.isNotEmpty() && hasBody) {
                        addMessage("assistant", contentBlocks, message.id)
                    }
                    if (paired.isNotEmpty()) {
                        val resultBlocks = paired.map { (call, resultMessage) ->
                            val modelText = resultMessage.modelResult
                                ?: modelToolResultText(resultMessage.toolName, resultMessage.result)
                                ?: resultMessage.result
                            val content: Any = if (resultMessage.images.isNotEmpty()) {
                                val contentList = mutableListOf<AnthropicContentBlock>()
                                if (modelText.isNotBlank()) {
                                    contentList.add(AnthropicContentBlock(type = "text", text = modelText))
                                }
                                resultMessage.images.forEach { img ->
                                    contentList.add(img.toAnthropicImageBlock())
                                }
                                contentList
                            } else {
                                modelText
                            }
                            AnthropicContentBlock(
                                type = "tool_result",
                                tool_use_id = call.id,
                                content = content
                            )
                        }
                        addMessage("user", resultBlocks, paired.first().second.id)
                    }
                }
                // 未被任何 assistant 吸附的孤立结果转用户文本保留，不静默丢弃。
                is AgentMessage.ToolResultMessage -> {
                    consumed[i] = true
                    val modelText = message.modelResult
                        ?: modelToolResultText(message.toolName, message.result)
                        ?: message.result
                    addMessage(
                        "user",
                        orphanToolResultText(message.toolName, modelText),
                        message.id
                    )
                }
            }
        }

        if (addMessageBreakpoint) {
            applyCacheBreakpoints(result)
        }
        return ConvertedMessages(result, sourceIds)
    }

    private fun blocksOfContent(content: Any): List<AnthropicContentBlock> = when (content) {
        is String -> if (content.isBlank()) emptyList()
            else listOf(AnthropicContentBlock(type = "text", text = content))
        is List<*> -> content.filterIsInstance<AnthropicContentBlock>()
        else -> emptyList()
    }

    // messages 断点：主断点跟随最后一条 user 消息（含工具结果生成的那条），
    // 只认真正的 UserMessage 会让断点在工具循环期间停在早期消息，历史增量一直进不了缓存。
    // 长历史再补一个靠前的断点（断点总数上限 4：system + tools + 这里两个）：
    // 缓存回望窗口有限，上一轮断点离本轮太远时前缀会整段失效重写。
    private fun applyCacheBreakpoints(result: MutableList<AnthropicMessage>) {
        val lastUserIndex = result.indexOfLast { it.role == "user" }
        if (lastUserIndex < 0) return
        markBreakpoint(result, lastUserIndex, fromEnd = 0)
        val lastBlocks = blocksOfContent(result[lastUserIndex].content)
        if (lastBlocks.size > 8) {
            // 单条 user 消息块很多（并行工具结果合并）时在消息内部补一个。
            markBreakpoint(result, lastUserIndex, fromEnd = 8)
            return
        }
        val earlierUserIndex = (lastUserIndex - 1 downTo 0).firstOrNull { idx ->
            result[idx].role == "user" && lastUserIndex - idx >= 8
        } ?: return
        markBreakpoint(result, earlierUserIndex, fromEnd = 0)
    }

    private fun markBreakpoint(result: MutableList<AnthropicMessage>, index: Int, fromEnd: Int) {
        val msg = result[index]
        val newContent = when (val c = msg.content) {
            is String -> listOf(
                AnthropicContentBlock(type = "text", text = c, cache_control = CACHE_BREAKPOINT)
            )
            is List<*> -> {
                val blocks = c.map { it as AnthropicContentBlock }
                val limit = (blocks.size - fromEnd).coerceIn(0, blocks.size)
                if (limit == 0) return
                // 优先 text；纯 tool_result 消息退到最后一个可缓存块（thinking 不支持 cache_control）。
                val target = (limit - 1 downTo 0).firstOrNull { blocks[it].type == "text" }
                    ?: (limit - 1 downTo 0).firstOrNull { blocks[it].type in CACHEABLE_BLOCK_TYPES }
                    ?: return
                if (blocks[target].cache_control != null) return
                blocks.mapIndexed { i, b ->
                    if (i == target) b.copy(cache_control = CACHE_BREAKPOINT) else b
                }
            }
            else -> c
        }
        result[index] = msg.copy(content = newContent)
    }

    /** 转换结果：请求体里的 messages，以及与它们一一对应的源消息 id。 */
    private class ConvertedMessages(
        val messages: MutableList<AnthropicMessage>,
        val sourceIds: List<String>
    )

    /** 显式缓存断点值：Anthropic ephemeral prompt caching。 */
    private fun buildSystemPayload(systemPrompt: String): Any? {
        if (systemPrompt.isBlank()) return null
        if (!cacheBreakpointsEnabled) return systemPrompt
        return listOf(
            mapOf(
                "type" to "text",
                "text" to systemPrompt,
                "cache_control" to CACHE_BREAKPOINT
            )
        )
    }

    /** Convert a Map<String, Any> (from Gson) to a JsonObject，保留对象 / 数组 / 数字 / 布尔 / null 类型。 */
    private fun mapToJson(map: Map<String, Any>): JsonObject =
        valueToJsonElement(map) as JsonObject

    private fun valueToJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> {
            val obj = LinkedHashMap<String, JsonElement>()
            for ((k, v) in value) obj[k.toString()] = valueToJsonElement(v)
            JsonObject(obj)
        }
        is Iterable<*> -> JsonArray(value.map { valueToJsonElement(it) })
        is Array<*> -> JsonArray(value.map { valueToJsonElement(it) })
        else -> JsonPrimitive(value.toString())
    }

    /** Convert a JsonObject back to Map<String, Any> for Anthropic API，保持原始 JSON 类型不字符串化。 */
    private fun jsonElementToMap(element: JsonElement): Any? = when (element) {
        is JsonObject -> element.mapValues { (_, v) -> jsonElementToMap(v) }
        is JsonArray -> element.map { jsonElementToMap(it) }
        is JsonPrimitive -> {
            val raw = element.contentOrNull
            when {
                raw == null -> null
                element.isString -> raw
                raw == "true" -> true
                raw == "false" -> false
                else -> raw.toLongOrNull() ?: raw.toBigDecimalOrNull() ?: raw
            }
        }
    }

    private fun AgentMessage.UserMessage.toAnthropicUserContent(): Any {
        if (images.isEmpty()) return content

        val blocks = mutableListOf<AnthropicContentBlock>()
        if (content.isNotBlank()) {
            blocks.add(AnthropicContentBlock(type = "text", text = content))
        }
        images.forEach { image ->
            blocks.add(image.toAnthropicImageBlock())
        }
        return blocks
    }

    private fun AgentImage.toAnthropicImageBlock(): AnthropicContentBlock {
        val image = normalizedForRequest()
        return AnthropicContentBlock(
            type = "image",
            source = mapOf(
                "type" to "base64",
                "media_type" to image.mimeType,
                "data" to image.base64Data
            )
        )
    }

    private companion object {
        /** 显式缓存断点：Anthropic ephemeral prompt caching。 */
        val CACHE_BREAKPOINT = mapOf("type" to "ephemeral")

        /** 可承载 cache_control 的块类型；thinking / redacted_thinking 不支持。 */
        val CACHEABLE_BLOCK_TYPES = setOf("text", "tool_result", "tool_use", "image")

        /**
         * Anthropic 的 `input_tokens` 只算未命中缓存的部分，总输入还要加上 cache_read / cache_creation——
         * 与 OpenAI（`prompt_tokens` 含 `cached_tokens`）、Gemini（`promptTokenCount`）口径对齐。
         * 上下文占用、压缩触发、费用与缓存命中率都按总输入算。
         */
        fun totalInputTokens(input: Int, cacheRead: Int?, cacheCreation: Int?): Int =
            input + (cacheRead ?: 0) + (cacheCreation ?: 0)

        /** 模型元数据缺输出上限时的兜底最大输出 token。 */
        const val DEFAULT_MAX_TOKENS = 16384

        /** 开启 thinking 时为正文预留的最小 token 数（max_tokens 必须大于思考预算）。 */
        const val MIN_CONTENT_TOKENS = 4096

        val gson = com.google.gson.Gson()
    }
}
