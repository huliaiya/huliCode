package com.hulicode.feature.agent.data.provider

import com.hulicode.core.util.AILogger
import com.hulicode.core.util.BoundedLineReader
import com.hulicode.feature.agent.data.remote.gemini.GeminiApi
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
import com.hulicode.feature.agent.domain.provider.PenaltyLearning
import com.hulicode.feature.agent.domain.provider.MaxTokensLearning
import com.hulicode.feature.agent.domain.provider.maxOutputTokensLimitFromError
import com.hulicode.feature.agent.domain.provider.ReasoningLearning
import com.hulicode.feature.agent.domain.provider.isUnsupportedPenaltyError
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
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.google.gson.JsonParser
import com.google.gson.JsonObject
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.IOException

class GeminiAdapter @Inject constructor(
    private val api: GeminiApi
) : AIProvider {

    override var apiKey = ""
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var baseUrl = "https://generativelanguage.googleapis.com/"
    override var useFullUrl = false
    override var useResponseApi = false
    override var model = "gemini-1.5-flash"
    override var providerId = ""
    override var providerType: ProviderType = ProviderType.GEMINI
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

    /** 自定义请求头：占位符替换后写出，完全覆盖同名默认头。 */
    override var customHeaders: Map<String, String> = emptyMap()

    // Gemini 发 generationConfig.maxOutputTokens（模型元数据的输出上限）；为 null 时不发该参数，用服务端默认。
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

    /** Gemini generateContent 重复惩罚；仅对支持该参数的模型发送，null 跳过。 */
    override var repetitionPenalty: com.hulicode.feature.agent.domain.provider.RepetitionPenalty? =
        com.hulicode.feature.agent.domain.provider.RepetitionPenalty.DEFAULT

    /** 服务端 400 学到的档位优先于元数据：它反映的是该渠道真实接受的白名单。 */
    private fun effectiveReasoningCapability(): ReasoningCapability? =
        ReasoningLearning.recall(providerId, model) ?: reasoningCapability

    // 原生 generateContent 不发 generationConfig.temperature：Gemini 2.0 起服务端默认就是 1.0，与推荐值一致。
    override var temperature: Float? = null

    private fun extraHeaders(): Map<String, String> =
        resolveCustomHeaders(customHeaders, logSessionId, apiKey)

    /**
     * Interactions API 的目标端点。与 generateContent 的两点不同：
     * 模型名在请求体里（故没有「baseUrl 末尾是模型名」那种特例），流式与非流式**同一个端点**，
     * 靠 `?alt=sse` + 请求体 `stream: true` 切换。useFullUrl 时直接用用户填的完整 baseUrl。
     */
    private fun resolveInteractionsUrl(stream: Boolean): String {
        if (useFullUrl) return baseUrl
        val url = joinUrl(baseUrl, "v1beta/interactions")
        return if (stream) "$url?alt=sse" else url
    }

    /**
     * 原生 generateContent 端点。用户可能把 baseUrl 直接填到模型名（如 `.../models/gemini-2.5-pro`），
     * 此时只追加操作名，不再拼 `v1beta/models/{model}`。
     * 按当前 [baseUrl] 现算：多 Key 模式下每条 Key 可带自己的地址，切 Key 后地址会变。
     */
    private fun resolveGenerateContentUrl(stream: Boolean): String {
        if (useFullUrl) return baseUrl
        val operation = if (stream) ":streamGenerateContent?alt=sse" else ":generateContent"
        val modelId = model.trim().removePrefix("models/")
        return if (baseUrl.trimEnd('/').endsWith(modelId)) {
            baseUrl.trimEnd('/') + operation
        } else {
            joinUrl(baseUrl, "v1beta/models/${encodePathSegment(modelId)}$operation")
        }
    }

    // 模型名进 URL 路径段：空格/中文等必须百分号编码，斜杠保留（命名空间式模型名）。
    private fun encodePathSegment(raw: String): String = buildString {
        for (byte in raw.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val c = value.toChar()
            if (value < 128 && (c.isLetterOrDigit() || c in "-._~/")) append(c)
            else append('%').append("%02X".format(value))
        }
    }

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
        penaltyCorrectionTried: Boolean = false,
        // 本次调用已用重试次数（纠正重发 +1 后经参数传递）：不改写共享的
        // alreadyUsedRetries 字段，避免并发请求读到被纠正抬高的值、或恢复
        // 写回覆盖并发请求的计数。
        usedRetries: Int = alreadyUsedRetries
    ): AIResponse {
        if (useResponseApi) {
            return completeViaInteractions(
                systemPrompt, messages, tools, reasoningEffort,
                maxTokensCorrectionTried = penaltyCorrectionTried,
                usedRetries = usedRetries
            )
        }

        val request = buildRequestBody(systemPrompt, messages, tools, reasoningEffort)

        val url = resolveGenerateContentUrl(stream = false)
        val seq = AILogger.logRequest(logSessionId, "Gemini", model, "POST", url, request)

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
                    api.generateContent(url = resolveGenerateContentUrl(stream = false), apiKey = apiKey.ifBlank { null }, extraHeaders = extraHeaders(), request = request)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Gemini", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            PenaltyLearning.observe(providerId, baseUrl, model, enriched)
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            // 非流式参数纠正：惩罚参数整组不下发、maxOutputTokens 压到学到
            // 的上限，重建请求再发一次；计入用户重试次数、填 0 不重发
            // （已学习），与流式管线同口径。
            if (!penaltyCorrectionTried && (enriched.isUnsupportedPenaltyError() ||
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
        AILogger.logResponse(logSessionId, "Gemini", response, seq)

        var contentText = ""
        var thinkingText = ""
        val toolCalls = mutableListOf<ToolCall>()
        val images = mutableListOf<AgentImage>()
        var finishReason: String? = null
        var partsSnapshot: String? = null
        var signatureChars = 0

        // 非流式响应的字段类型偶有出入（内容安全拦截时 candidates 缺失或为空、finishReason/text 可能为
        // JSON null），Gson 的 getAsJsonArray/getAsJsonObject/asString 对这些情况会直接抛异常。
        // 与流式路径（:208-218）对齐：每个字段用 takeIf { !it.isJsonNull } 守卫，整段 runCatching 兜底，
        // 坏响应返回带 stopReason 的明确结果交由上层处理，而非把解析异常抛给用户。
        val parseFailure = runCatching {
            val candidates = response.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
            candidates?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.let { candidate ->
                finishReason = candidate.get("finishReason")?.takeIf { !it.isJsonNull }?.asString
                val content = candidate.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
                val parts = content?.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
                parts?.forEach { partEl ->
                    val part = partEl.asJsonObject
                    val isThought = part.get("thought")?.takeIf { !it.isJsonNull }?.asBoolean == true
                    if (part.has("text")) {
                        val text = part.get("text")?.takeIf { !it.isJsonNull }?.asString ?: ""
                        if (isThought) thinkingText += text else contentText += text
                    }
                    part.inlineImagePart()?.let { images.add(it) }
                    signatureChars += part.get("thoughtSignature")
                        ?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.length ?: 0
                    if (part.has("functionCall")) {
                        val fnCall = part.get("functionCall")?.takeIf { it.isJsonObject }?.asJsonObject
                        val name = fnCall?.get("name")?.takeIf { !it.isJsonNull }?.asString ?: ""
                        // 并行调用时服务端会给 id；缺失时生成本地唯一 id，
                        // 不能退回函数名，否则同名并行调用会撞 id。回传时剥离本地 id。
                        val callId = fnCall?.get("id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                            ?: newGeminiLocalToolCallId()
                        val argsStr = fnCall?.get("args")?.takeIf { it.isJsonObject }?.asJsonObject?.toString() ?: "{}"
                        val argsJson = parseArgs(argsStr)
                        toolCalls.add(ToolCall(id = callId, name = name, arguments = argsJson))
                    }
                }
                partsSnapshot = snapshotOf(parts)
            }

            // 内容安全拦截：candidates 为空但 promptFeedback 给出 blockReason（SAFETY / PROHIBITED_CONTENT
            // 等），把它作为 stopReason 上抛，上层据此按「中止」展示原因，而不是静默返回空白正文。
            if (finishReason == null && (candidates == null || candidates.size() == 0)) {
                response.get("promptFeedback")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("blockReason")?.takeIf { !it.isJsonNull }?.asString
                    ?.let { finishReason = it }
            }
        }.exceptionOrNull()

        val usageMetadata = response.get("usageMetadata")?.takeIf { it.isJsonObject }?.asJsonObject
        val inputTokens = (usageMetadata?.get("promptTokenCount").primitiveIntOrNull() ?: 0) +
            (usageMetadata?.get("toolUsePromptTokenCount").primitiveIntOrNull() ?: 0)
        // candidatesTokenCount 不含思考 token，而思考按输出价计费，故两者相加才是真实输出量。
        val outputTokens = (usageMetadata?.get("candidatesTokenCount").primitiveIntOrNull() ?: 0) +
            (usageMetadata?.get("thoughtsTokenCount").primitiveIntOrNull() ?: 0)
        val cachedInputTokens = usageMetadata?.get("cachedContentTokenCount").primitiveIntOrNull() ?: 0

        // 响应结构损坏（解析过程抛异常）且没有可展示的正文/原因：返回明确的中止结果而非崩溃，
        // stopReason=failed 命中 isAborted，上层会展示错误文案。
        // 非流式整包已在内存，但签名快照/正文仍须封顶，防落库与回传无界。
        StreamBudget().also { b ->
            b.add(contentText); b.add(thinkingText)
            toolCalls.forEach { b.add(it.arguments.toString()) }
            // 只计签名本身：快照含图片/正文，已在各自预算内。
            b.addSignature(signatureChars)
            images.forEach { b.addImage(it.base64Data.length) }
        }
        val aborted = parseFailure != null && finishReason == null
        return AIResponse(
            content = contentText,
            toolCalls = sanitizeToolCalls(toolCalls),
            stopReason = if (aborted) "failed" else finishReason,
            stopDetail = if (aborted) parseFailure?.message ?: "Gemini 响应解析失败" else null,
            reasoning = thinkingText.ifEmpty { null },
            thinkingBlocksJson = partsSnapshot,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens,
            images = images
        )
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
        if (useResponseApi) {
            streamViaInteractions(systemPrompt, messages, tools, reasoningEffort, httpContext)
            return@channelFlow
        }

        val request = buildRequestBody(systemPrompt, messages, tools, reasoningEffort)

        val url = resolveGenerateContentUrl(stream = true)
        
        val seq = AILogger.logRequest(logSessionId, "Gemini", model, "POST", url, request)
        val sseLog = AILogger.beginRawSse(logSessionId, "Gemini", seq)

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
                val toolCalls = mutableListOf<ToolCall>()
                val images = mutableListOf<AgentImage>()
                // model 轮的 parts 原样快照：文本分片按段合并，functionCall 与 thoughtSignature 原样保留。
                val snapshotParts = mutableListOf<JsonObject>()
                var lastCountedSignature: String? = null
                var currentFinishReason: String? = null
                var streamInputTokens = 0
                var streamOutputTokens = 0
                var streamCachedInputTokens = 0

                val body = firstContent.awaitBody(api.streamGenerateContent(url = resolveGenerateContentUrl(stream = true), apiKey = apiKey.ifBlank { null }, extraHeaders = extraHeaders(), request = request, httpContext = httpContext))

                body.use { rb ->
                    firstContent.attach { rb.close() }
                    val idleWatchdog = launchStreamIdleWatchdog(streamIdleTimeoutMs) { firstContent.closeBody() }
                    // 终态后只为等尾随 usage chunk 短暂 drain；服务端保活不关流时
                    // 超时关体收尾，避免为等 usage 把已完成正文挂住。
                    val terminalDrainWatchdog = launchStreamIdleWatchdog(3_000L) { firstContent.closeBody() }
                    var terminalDrainStarted = false
                    fun startTerminalDrain() {
                        if (!terminalDrainStarted) {
                            terminalDrainStarted = true
                            terminalDrainWatchdog.touch()
                        }
                    }
                    val closeHandle = coroutineContext[Job]?.invokeOnCompletion {
                        runCatching { rb.close() }
                    }
                    try {
                        val reader = BoundedLineReader(rb.charStream(), MAX_SSE_LINE_CHARS)
                        while (true) {
                            coroutineContext.ensureActive()
                            val lineOrNull = try {
                                reader.readSseLine()
                            } catch (e: IOException) {
                                coroutineContext.ensureActive()
                                // 终态后 drain 超时/关体导致的读失败按正常收尾处理。
                                if (currentFinishReason != null) break
                                throw e
                            }
                            if (lineOrNull == null) {
                                // 已收到 finishReason / blockReason 后 EOF 是正常收尾；
                                // 未到终态就 EOF 才算断流，交给重试。
                                if (currentFinishReason != null) break
                                throw IOException("SSE 流被中断（疑似网络断开）")
                            }
                            val line = lineOrNull
                            idleWatchdog.touch()
                            if (!line.startsWith("data:")) { firstContent.keepalive(); continue }
                            val data = line.removePrefix("data:").trim()
                            if (data.isEmpty()) { firstContent.keepalive(); continue }
                            sseLog.append(line)
                            val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue

                            try {
                                // 顶层 error 是服务端明确报错，不能当普通 chunk 忽略后
                                // 在 EOF 时误判成断流：抛 StreamApiException 交给重试/换 Key 分类。
                                val streamError = geminiStreamError(obj)
                                if (streamError != null) {
                                    // 终态之后尾随的 error 不再推翻已完成正文，避免重复重试整轮。
                                    if (currentFinishReason != null) break
                                    throw streamError
                                }
                                val usageMetadata = obj.get("usageMetadata")
                                    ?.takeIf { it.isJsonObject }?.asJsonObject
                                usageMetadata?.let { um ->
                                    val promptTokens = um.get("promptTokenCount").primitiveIntOrNull()
                                    if (promptTokens != null) {
                                        streamInputTokens = promptTokens +
                                            (um.get("toolUsePromptTokenCount").primitiveIntOrNull() ?: 0)
                                    }
                                    // 思考 token 不在 candidatesTokenCount 里，但按输出价计费，两者相加才是真实输出量。
                                    val candidateTokens = um.get("candidatesTokenCount").primitiveIntOrNull()
                                    val thoughtTokens = um.get("thoughtsTokenCount").primitiveIntOrNull()
                                    if (candidateTokens != null || thoughtTokens != null) {
                                        streamOutputTokens = (candidateTokens ?: 0) + (thoughtTokens ?: 0)
                                    }
                                    streamCachedInputTokens = um.get("cachedContentTokenCount").primitiveIntOrNull() ?: streamCachedInputTokens
                                }
                                if (currentFinishReason != null) {
                                    // finish/block 之后可能还有单独的 usageMetadata chunk：
                                    // 只吸收 usage，收到即收尾；没收到就继续读到 usage、
                                    // EOF 或 drain 超时，不能在 finish chunk 立刻 break。
                                    if (usageMetadata != null) break
                                    startTerminalDrain()
                                    continue
                                }
                                val chunkCandidates = obj.getAsJsonArray("candidates")
                                chunkCandidates?.firstOrNull()?.asJsonObject?.let { candidate ->
                                    val reason = candidate.get("finishReason")?.takeIf { !it.isJsonNull }?.asString
                                    if (reason != null && reason != "null") currentFinishReason = reason

                                    val content = candidate.getAsJsonObject("content")
                                    content?.getAsJsonArray("parts")?.forEach { partEl ->
                                        val part = partEl.asJsonObject
                                        val isThought = part.get("thought")?.asBoolean == true
                                        if (part.has("functionCall")) {
                                            firstContent.receivedContent()
                                            onContent()
                                            budget.add(part.toString())
                                        }
                                        // 同一 thoughtSignature 可能在多个 part 重复出现，只计一次。
                                        part.get("thoughtSignature")?.takeIf { !it.isJsonNull }?.asString
                                            ?.takeIf { it != lastCountedSignature }
                                            ?.let {
                                                budget.addSignature(it)
                                                lastCountedSignature = it
                                            }
                                        accumulateSnapshotPart(snapshotParts, part, isThought)
                                        if (part.has("text")) {
                                            val text = part.get("text")?.asString ?: ""
                                            if (text.isNotEmpty()) {
                                                budget.add(text)
                                                if (isThought) {
                                                    reasoningBuilder.append(text)
                                                    firstContent.receivedContent()
                                                    onContent()
                                                    send(AIStreamChunk.ReasoningDelta(text))
                                                } else {
                                                    textBuilder.append(text)
                                                    firstContent.receivedContent()
                                                    onContent()
                                                    send(AIStreamChunk.TextDelta(text))
                                                }
                                            }
                                        }
                                        part.inlineImagePart()?.let { img ->
                                            budget.addImage(img.base64Data.length)
                                            images.add(img)
                                            firstContent.receivedContent()
                                            onContent()
                                        }
                                        if (part.has("functionCall")) {
                                            val fnCall = part.getAsJsonObject("functionCall")
                                            val name = fnCall.get("name")?.asString ?: ""
                                            // 工具名一出现就通知 UI，把「正在思考」换成具体场景
                                            if (name.isNotEmpty()) send(AIStreamChunk.ToolCallDeclared(name))
                                            // 缺 id 时生成本地唯一 id，避免同名并行调用撞 id；回传时剥离。
                                            val callId = fnCall.get("id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                                                ?: newGeminiLocalToolCallId()
                                            val argsStr = fnCall.getAsJsonObject("args")?.toString() ?: "{}"
                                            val argsJson = parseArgs(argsStr)
                                            toolCalls.add(ToolCall(id = callId, name = name, arguments = argsJson))
                                        }
                                    }
                                }
                                // 内容安全拦截时通常没有 candidates/finishReason，只有
                                // promptFeedback.blockReason。它是明确终态：作为 stopReason
                                // 正常收尾（命中 isAborted），不能忽略后在 EOF 误判断流重试。
                                if (currentFinishReason == null) {
                                    obj.get("promptFeedback")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("blockReason")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }
                                        ?.asString
                                        ?.takeIf { it.isNotBlank() && it != "null" && it != "BLOCK_REASON_UNSPECIFIED" }
                                        ?.let { blockReason ->
                                            currentFinishReason = blockReason
                                            firstContent.receivedContent()
                                            onContent()
                                        }
                                }
                                // 即使终态 chunk 自带 usage，也继续 drain 到尾随 usage
                                // chunk、EOF 或短超时：部分网关会在 finish 后再发
                                // 一份终态 usage，立刻 break 会丢掉它。
                                if (currentFinishReason != null) startTerminalDrain()
                            } catch (e: StreamApiException) {
                                throw e
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                coroutineContext.ensureActive()
                                if (currentFinishReason != null) startTerminalDrain()
                                // 单个 chunk 字段异常只跳过该 chunk，不废掉整条流。
                            }
                        }
                    } finally {
                        idleWatchdog.cancel()
                        terminalDrainWatchdog.cancel()
                        closeHandle?.dispose()
                    }
                }

                send(AIStreamChunk.Final(AIResponse(content = textBuilder.toString(), toolCalls = sanitizeToolCalls(toolCalls), stopReason = currentFinishReason, reasoning = reasoningBuilder.toString().takeIf { it.isNotEmpty() }, thinkingBlocksJson = snapshotOf(snapshotParts), inputTokens = streamInputTokens, outputTokens = streamOutputTokens, cachedInputTokens = streamCachedInputTokens, images = images)))
                    }
                },
                onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Gemini", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            PenaltyLearning.observe(providerId, baseUrl, model, enriched)
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            throw enriched
        } finally {
            runCatching { sseLog.finish() }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Interactions 请求体。与 generateContent 的差异集中在四处：
     * - `system_instruction` 是**顶层字符串**，不再是 `{role, parts}` 对象；
     * - 历史是扁平的 step 序列（见 [buildInteractionsInput]），模型名进请求体；
     * - 工具声明扁平，不再套 `functionDeclarations`；
     * - 思考只有 `thinking_level`（2.5 系那套 `thinkingBudget` 在这里不存在）。
     *
     * 固定发 `store=false` 走无状态：本地 messages 列表才是唯一事实源，上下文压缩、重新生成、
     * 失败重试都依赖客户端持有全部历史，服务端状态会与这些直接冲突。
     * 不发 `temperature`——Interactions 的 GenerationConfig 里没有这个字段。
     */
    private fun buildInteractionsRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        stream: Boolean
    ): Map<String, Any?> {
        val request = mutableMapOf<String, Any?>(
            "model" to model,
            "input" to buildInteractionsInput(messages),
            "store" to false
        )
        if (systemPrompt.isNotBlank()) request["system_instruction"] = systemPrompt
        buildInteractionsTools(tools)?.let { request["tools"] = it }
        if (stream) request["stream"] = true

        val generationConfig = mutableMapOf<String, Any>()
        effectiveMaxOutputTokens()?.takeIf { it > 0 }?.let { generationConfig["max_output_tokens"] = it }
        interactionsThinkingLevel(reasoningEffort)?.let {
            generationConfig["thinking_level"] = it
            // 不显式要摘要就只能拿到思考签名、拿不到可展示的思考文本，UI 的思考区会一直空着。
            // 与 thinking_level 绑在一起发：不思考的模型（gemma / 图像 / 音乐）不该收到这两个字段。
            generationConfig["thinking_summaries"] = "auto"
        }
        if (generationConfig.isNotEmpty()) request["generation_config"] = generationConfig
        return request
    }

    /**
     * 思考强度 → Interactions 的 `thinking_level`。档位集合与降级规则见 [ReasoningResolver]；
     * Interactions 只认档位、没有预算字段，因此预算型模型（2.5 系）在这里不发思考配置。
     */
    private fun interactionsThinkingLevel(reasoningEffort: String?): String? {
        val plan = ReasoningResolver.plan(ReasoningProtocol.GEMINI, model, reasoningEffort, effectiveReasoningCapability())
        return (plan.wire as? ReasoningWire.Effort)?.value
    }

    /**
     * Interactions 的非流式请求。结果从 `steps` 时间线解析（见 [parseInteractionSteps]），
     * 结束原因不再是 `finishReason` 而是 interaction 的 `status`：`incomplete` 表示撞了输出上限、
     * `requires_action` 表示有工具待执行，取值归一见 [interactionStopReason]。
     */
    private suspend fun completeViaInteractions(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        maxTokensCorrectionTried: Boolean = false,
        usedRetries: Int = alreadyUsedRetries
    ): AIResponse {
        val request = buildInteractionsRequest(systemPrompt, messages, tools, reasoningEffort, stream = false)
        val seq = AILogger.logRequest(logSessionId, "Gemini", model, "POST", resolveInteractionsUrl(stream = false), request)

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
                    api.createInteraction(url = resolveInteractionsUrl(stream = false), apiKey = apiKey.ifBlank { null }, extraHeaders = extraHeaders(), request = request)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Gemini", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            PenaltyLearning.observe(providerId, baseUrl, model, enriched)
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            if (!maxTokensCorrectionTried && enriched.maxOutputTokensLimitFromError() != null &&
                usedRetries < maxNetworkRetries.coerceAtLeast(0)
            ) {
                return completeViaInteractions(
                    systemPrompt, messages, tools, reasoningEffort,
                    maxTokensCorrectionTried = true,
                    usedRetries = usedRetries + 1
                )
            }
            throw enriched
        }
        AILogger.logResponse(logSessionId, "Gemini", response, seq)

        val parsed = parseInteractionSteps(response.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray)
        val usage = parseInteractionsUsage(response.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject)
        val status = response.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        // status=failed 时正文通常为空，理由只在 errors 里，取出来交给上层展示。
        val errorDetail = response.get("errors")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("message")?.takeIf { it.isJsonPrimitive }?.asString

        return AIResponse(
            content = parsed.text,
            toolCalls = parsed.toolCalls,
            stopReason = interactionStopReason(status),
            stopDetail = errorDetail,
            reasoning = parsed.reasoning.takeIf { it.isNotEmpty() },
            thinkingBlocksJson = parsed.stepsSnapshotJson,
            inputTokens = usage.inputTokens,
            outputTokens = usage.outputTokens,
            cachedInputTokens = usage.cachedInputTokens,
            images = parsed.images
        )
    }

    /**
     * Interactions 的流式请求。与 generateContent 的 candidates 分片不同，这里是语义事件流
     * （见 [GeminiInteractionsStreamAccumulator]），且没有 `[DONE]`：结束按 interaction 的
     * status 到终态判定，读到流尾仍未终止才算被截断。
     */
    private suspend fun ProducerScope<AIStreamChunk>.streamViaInteractions(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        httpContext: AgentHttpRequestContext?
    ) {
        val request = buildInteractionsRequest(systemPrompt, messages, tools, reasoningEffort, stream = true)
        val seq = AILogger.logRequest(logSessionId, "Gemini", model, "POST", resolveInteractionsUrl(stream = true), request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "Gemini", seq)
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
                    val acc = GeminiInteractionsStreamAccumulator()

                    val body = firstContent.awaitBody(api.streamInteraction(
                        url = resolveInteractionsUrl(stream = true),
                        apiKey = apiKey.ifBlank { null },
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
                            while (!acc.terminated) {
                                coroutineContext.ensureActive()
                                val line = reader.readSseLine()
                                    ?: throw IOException("SSE 流被中断：interaction 未到终态（疑似网络断开）")
                                idleWatchdog.touch()
                                if (!line.startsWith("data:")) { firstContent.keepalive(); continue }
                                val data = line.removePrefix("data:").trim()
                                if (data.isEmpty()) { firstContent.keepalive(); continue }
                                sseLog.append(line)
                                if (data == "[DONE]") break
                                val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                                // 单个事件的字段类型异常不应废掉整条流，只跳过该事件；
                                // 但 StreamApiException（error 事件）与取消信号必须放行。
                                val delta = try {
                                    acc.accept(obj).also {
                                        if (acc.receivedContent) {
                                            firstContent.receivedContent()
                                            onContent()
                                        }
                                    }
                                } catch (e: StreamApiException) {
                                    // 同一事件内已声明工具/收到内容后才抛错时也要标记已吐内容，
                                    // 否则重试层会整轮重发、重复展示与计费。
                                    if (acc.receivedContent) onContent()
                                    throw e
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    coroutineContext.ensureActive()
                                    null
                                }
                                when (delta) {
                                    is InteractionsDelta.Text -> {
                                        firstContent.receivedContent()
                                        onContent()
                                        send(AIStreamChunk.TextDelta(delta.text))
                                    }
                                    // 思考增量仅用于 UI 展示，不计入正文；收到即说明连接已活。
                                    is InteractionsDelta.Reasoning -> {
                                        firstContent.receivedContent()
                                        onContent()
                                        send(AIStreamChunk.ReasoningDelta(delta.text))
                                    }
                                    // 工具名先于参数到达：通知 UI 提前把状态换成具体场景
                                    is InteractionsDelta.ToolCallDeclared -> {
                                        firstContent.receivedContent()
                                        onContent()
                                        send(AIStreamChunk.ToolCallDeclared(delta.name))
                                    }
                                    null -> {}
                                }
                            }
                        } finally {
                            idleWatchdog.cancel()
                            closeHandle?.dispose()
                        }
                    }

                    send(AIStreamChunk.Final(acc.toResponse()))
                    }
                },
                onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Gemini", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
            PenaltyLearning.observe(providerId, baseUrl, model, enriched)
            MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
            throw enriched
        } finally {
            runCatching { sseLog.finish() }
        }
    }

    /** 已学上限封顶后的输出上限。 */
    private fun effectiveMaxOutputTokens(): Int? =
        MaxTokensLearning.cap(providerId, baseUrl, model, maxOutputTokens)

    /**
     * generateContent / streamGenerateContent 共用的请求体。
     * `generationConfig` 里 thinkingConfig 与 maxOutputTokens 必须合并写（分两次赋值会互相覆盖）。
     */
    private fun buildRequestBody(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?
    ): MutableMap<String, Any> {
        val request = mutableMapOf<String, Any>(
            "contents" to convertToGeminiContents(messages)
        )
        if (systemPrompt.isNotBlank()) {
            request["systemInstruction"] = mapOf(
                "role" to "system",
                "parts" to listOf(mapOf("text" to systemPrompt))
            )
        }
        tools.takeIf { it.isNotEmpty() }?.map { tool ->
            mapOf(
                "name" to tool.name,
                "description" to tool.description,
                "parameters" to sanitizeGeminiToolSchema(ToolSchemaCache.schema(tool))
            )
        }?.let { request["tools"] = listOf(mapOf("functionDeclarations" to it)) }

        val generationConfig = mutableMapOf<String, Any>()
        val limit = effectiveMaxOutputTokens()?.takeIf { it > 0 }
        var thinkingConfig = buildThinkingConfig(reasoningEffort)
        // maxOutputTokens 含思考 token 且绝不能抬过上限（抬过必撞 400）：
        // 预算装不下时压预算给正文留量，压到无可用预算就去掉 thinkingConfig。
        val thinkingBudget = (thinkingConfig?.get("thinkingBudget") as? Int) ?: 0
        if (limit != null && thinkingBudget > 0 && thinkingBudget + 4096 > limit) {
            val adjusted = limit - 4096
            thinkingConfig = if (adjusted > 0) {
                thinkingConfig?.toMutableMap()?.apply { put("thinkingBudget", adjusted) }
            } else {
                null
            }
        }
        thinkingConfig?.let { generationConfig["thinkingConfig"] = it }
        generationConfig["candidateCount"] = 1
        temperature?.let { generationConfig["temperature"] = it }
        limit?.let { generationConfig["maxOutputTokens"] = it }
        if (supportsGeminiRepetitionPenalty(model) &&
            !PenaltyLearning.shouldDisable(providerId, baseUrl, model)
        ) {
            repetitionPenalty?.frequencyPenalty?.let { generationConfig["frequencyPenalty"] = it }
            repetitionPenalty?.presencePenalty?.let { generationConfig["presencePenalty"] = it }
        }
        if (generationConfig.isNotEmpty()) request["generationConfig"] = generationConfig
        return request
    }

    /**
     * model 轮 parts 的原样快照；仅当存在需要原样回传的内容（thoughtSignature 或 functionCall）时才生成，
     * 纯文本轮返回 null，让历史走常规重建（避开正文双写）。
     */
    private fun snapshotOf(parts: com.google.gson.JsonArray?): String? {
        if (parts == null || parts.size() == 0) return null
        val needsSnapshot = parts.any { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@any false
            o.has("functionCall") || o.has("thoughtSignature") || o.has("inlineData")
        }
        return if (needsSnapshot) parts.toString() else null
    }

    private fun snapshotOf(parts: List<JsonObject>): String? {
        if (parts.isEmpty()) return null
        val array = com.google.gson.JsonArray().apply { parts.forEach { add(it) } }
        return snapshotOf(array)
    }

    /**
     * 把一个流式 part 并入快照：functionCall 单独成段原样保留；文本分片按“是否 thought”分段合并，
     * 分片上的 thoughtSignature 写回所属段（签名是 part 级元数据，只会随某一片到达）。
     */
    /** 图片 part（camelCase 的 inlineData / snake_case 的 inline_data）→ [AgentImage]；图像模型直出的图整块到达。 */
    private fun JsonObject.inlineImagePart(): AgentImage? =
        (get("inlineData") ?: get("inline_data"))?.takeIf { it.isJsonObject }?.asJsonObject?.let { inline ->
            val data = inline.get("data")?.takeIf { !it.isJsonNull }?.asString
            if (data.isNullOrBlank()) null
            else AgentImage(
                mimeType = inline.get("mimeType")?.takeIf { !it.isJsonNull }?.asString
                    ?: inline.get("mime_type")?.takeIf { !it.isJsonNull }?.asString
                    ?: "image/png",
                base64Data = data
            )
        }

    private fun accumulateSnapshotPart(snapshot: MutableList<JsonObject>, part: JsonObject, isThought: Boolean) {
        if (part.has("functionCall")) {
            snapshot.add(part.deepCopy())
            return
        }
        if (!part.has("text")) {
            // 图片整块到达、无文本分片可合并，原样进快照供下一轮编辑时回传（含 SynthID 等元数据）。
            if (part.has("thoughtSignature") || part.has("inlineData")) snapshot.add(part.deepCopy())
            return
        }
        val last = snapshot.lastOrNull()?.takeIf { prev ->
            !prev.has("functionCall") &&
                prev.has("text") &&
                (prev.get("thought")?.asBoolean == true) == isThought
        }
        if (last != null) {
            last.addProperty("text", last.get("text").asString + (part.get("text")?.asString ?: ""))
            part.get("thoughtSignature")?.takeIf { !it.isJsonNull }?.let { last.add("thoughtSignature", it) }
        } else {
            snapshot.add(part.deepCopy())
        }
    }

    /**
     * 把快照还原成 parts 数组；仅接受合法 Gemini part 形状，且快照内调用必须全部属于最终配对结果。
     *
     * 服务端未给 ID 的调用在本地用唯一伪 ID 配对、快照里没有 ID：这类快照调用按
     * 「同名 + 个数」与配对结果核对，不能再拿工具名当 ID 比对（同名并行会误判）。
     * 快照里若混入本地伪 ID（旧快照/跨协议数据），回放前剥掉，绝不发给服务端。
     */
    private fun decodeSnapshotParts(json: String, pairedCalls: List<ToolCall>): com.google.gson.JsonArray? {
        if (json.isBlank()) return null
        val array = runCatching { JsonParser.parseString(json).asJsonArray }.getOrNull() ?: return null
        if (array.size() == 0) return null

        val pairedIds = pairedCalls.map { it.id }.toMutableList()
        // 可与「快照无 ID 调用」对应的配对调用：本地伪 ID，或旧数据里 ID 回退为工具名。
        val idLessPairedNames = pairedCalls
            .filter { it.id.isGeminiLocalToolCallId() || it.id == it.name }
            .map { it.name }
            .toMutableList()

        var snapshotCallCount = 0
        for (element in array) {
            val part = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            if (!part.isValidSnapshotPart()) return null
            val call = part.get("functionCall")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            snapshotCallCount++
            val snapshotId = part.snapshotFunctionCallId()
            when {
                snapshotId == null -> {
                    val name = call.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (!idLessPairedNames.remove(name)) return null
                }
                snapshotId.isGeminiLocalToolCallId() -> {
                    // 伪 ID 不回传：剥掉后按无 ID 调用核对。
                    call.remove("id")
                    val name = call.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (!idLessPairedNames.remove(name)) return null
                    pairedIds.remove(snapshotId)
                }
                else -> if (!pairedIds.remove(snapshotId)) return null
            }
        }
        // 快照调用个数与配对结果不一致时原样回放会留下孤立 functionResponse，降级重建。
        if (snapshotCallCount != pairedCalls.size) return null
        return array
    }

    /** 合法 Gemini part 形状：至少包含 text / functionCall / inlineData / thoughtSignature 之一。 */
    private fun com.google.gson.JsonObject.isValidSnapshotPart(): Boolean {
        var recognized = false
        if (has("text")) {
            val text = get("text")
            if (!text.isJsonPrimitive || !text.asJsonPrimitive.isString) return false
            recognized = true
        }
        if (has("thought")) {
            val thought = get("thought")
            if (!thought.isJsonPrimitive || !thought.asJsonPrimitive.isBoolean) return false
        }
        if (has("thoughtSignature")) {
            val signature = get("thoughtSignature")
            if (!signature.isJsonPrimitive || !signature.asJsonPrimitive.isString || signature.asString.isBlank()) {
                return false
            }
            recognized = true
        }
        if (has("functionCall")) {
            val callEl = get("functionCall")
            if (!callEl.isJsonObject) return false
            val call = callEl.asJsonObject
            val name = call.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (name.isNullOrBlank()) return false
            val args = call.get("args")
            if (args != null && !args.isJsonNull && !args.isJsonObject) return false
            val id = call.get("id")
            if (id != null && !id.isJsonNull && (!id.isJsonPrimitive || !id.asJsonPrimitive.isString)) return false
            recognized = true
        }
        val inlineData = get("inlineData") ?: get("inline_data")
        if (inlineData != null) {
            if (!inlineData.isJsonObject) return false
            val data = inlineData.asJsonObject.get("data")
            if (data == null || !data.isJsonPrimitive || !data.asJsonPrimitive.isString) return false
            recognized = true
        }
        return recognized
    }

    /** 快照 functionCall 的显式调用 ID；缺失时返回 null（本地伪 ID 不写进快照）。 */
    private fun com.google.gson.JsonObject.snapshotFunctionCallId(): String? {
        val call = get("functionCall")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return call.get("id")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * 思考强度 → Gemini thinkingConfig。协议面与档位由 [ReasoningResolver] 决定：
     * - Gemini 3 / 4：`thinkingLevel`（档位集合按模型不同，Pro 无 minimal、3.7/3.8 Flash 无 minimal）；
     * - Gemini 2.5：`thinkingBudget`（Pro 不能关闭，Flash/Flash-Lite 关闭即预算 0）。
     * 显式带上 `includeThoughts` 以返回思考内容；预算 0 除外——Gemini 拒绝
     * `thinkingBudget=0` 与 `includeThoughts=true` 同时出现（invalid argument，请求硬失败）。
     */
    private fun buildThinkingConfig(reasoningEffort: String?): Map<String, Any>? {
        val plan = ReasoningResolver.plan(ReasoningProtocol.GEMINI, model, reasoningEffort, effectiveReasoningCapability())
        return when (val wire = plan.wire) {
            is ReasoningWire.Effort -> mapOf("thinkingLevel" to wire.value, "includeThoughts" to true)
            is ReasoningWire.Budget ->
                if (wire.tokens == 0) mapOf("thinkingBudget" to 0)
                else mapOf("thinkingBudget" to wire.tokens, "includeThoughts" to true)
            // 关闭/不支持在这个协议面上没有「关闭」字段：不思考的模型本就不该收到这两项。
            ReasoningWire.DisableEffortNone, ReasoningWire.BetweenTools,
            is ReasoningWire.DisableToggle, ReasoningWire.Omit -> null
        }
    }

    /**
     * generateContent 流式 chunk 的顶层 `error` → [StreamApiException]；无 error 时返回 null。
     *
     * Gemini 的 error 形如 `{"code":429,"message":"...","status":"RESOURCE_EXHAUSTED"}`：
     * 数字 code 本身无法被重试/换 Key 分类器识别，必须优先看 status 并映射到统一错误码
     * （限流、鉴权、参数错误、服务端错误），否则会被当断流盲目重试同一 Key。
     * 部分网关把 error 写成字符串，也一并认。
     */
    private fun geminiStreamError(obj: JsonObject): StreamApiException? {
        val error = obj.get("error")?.takeIf { !it.isJsonNull } ?: return null
        if (error.isJsonPrimitive) {
            val message = error.asString.takeIf { it.isNotBlank() } ?: "Gemini 流返回 error 事件"
            return StreamApiException(code = null, message = message)
        }
        if (!error.isJsonObject) return StreamApiException(code = null, message = "Gemini 流返回 error 事件")
        val errorObj = error.asJsonObject
        val status = errorObj.get("status")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }
            ?.asString?.takeIf { it.isNotBlank() }
        val code = when (status?.uppercase()) {
            "RESOURCE_EXHAUSTED" -> "rate_limit_exceeded"
            "UNAUTHENTICATED" -> "authentication_error"
            "PERMISSION_DENIED" -> "permission_denied"
            "INVALID_ARGUMENT" -> "invalid_argument"
            "FAILED_PRECONDITION", "NOT_FOUND", "ALREADY_EXISTS", "OUT_OF_RANGE" -> "invalid_request"
            "INTERNAL" -> "internal_error"
            "UNAVAILABLE", "DEADLINE_EXCEEDED", "ABORTED", "DATA_LOSS", "UNKNOWN" -> "server_error"
            else -> status ?: errorObj.errorTypeText() ?: errorObj.errorCodeText()
        }
        val detail = errorObj.errorMessageText() ?: "Gemini 流返回 error 事件"
        val message = if (status != null && !detail.contains(status)) "$detail ($status)" else detail
        return StreamApiException(code = code, message = message)
    }

    private fun parseArgs(raw: String): kotlinx.serialization.json.JsonObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return kotlinx.serialization.json.JsonObject(emptyMap())
        return runCatching { Json.parseToJsonElement(trimmed).jsonObject }.getOrElse { kotlinx.serialization.json.JsonObject(emptyMap()) }
    }

    private fun convertToGeminiContents(messages: List<AgentMessage>): List<Map<String, Any>> {
        val result = mutableListOf<Map<String, Any>>()
        // 工具结果缺 toolName 时按调用 ID 反查函数名；本地伪 ID 绝不能被当成函数名发出。
        val toolCallNamesById = messages.asSequence()
            .filterIsInstance<AgentMessage.AssistantMessage>()
            .flatMap { it.toolCalls.asSequence() }
            .associate { it.id to it.name }

        // 连续同角色合并 parts：Gemini 要求 user/model 交替，网关对此更严格。
        fun addContent(role: String, parts: List<Any>) {
            if (parts.isEmpty()) return
            val previous = result.lastOrNull()
            if (previous != null && previous["role"] == role) {
                val previousParts: List<Any> = when (val prev = previous["parts"]) {
                    is List<*> -> prev.filterNotNull()
                    is com.google.gson.JsonArray -> prev.map { it as Any }
                    else -> emptyList()
                }
                result[result.lastIndex] = mapOf("role" to role, "parts" to (previousParts + parts))
            } else {
                result.add(mapOf("role" to role, "parts" to parts))
            }
        }

        // 配对吸附：functionCall 必须有对应 functionResponse、结果 id 必须对得上。
        // 此前只看布尔标记：无结果的调用照样发出、错 id 的结果照样跟上，整请求 400。
        val consumed = BooleanArray(messages.size)
        for (i in messages.indices) {
            if (consumed[i]) continue
            when (val message = messages[i]) {
                is AgentMessage.UserMessage -> {
                    val parts = mutableListOf<Map<String, Any>>()
                    if (message.content.isNotBlank()) {
                        parts.add(mapOf("text" to message.content))
                    }
                    message.images.forEach { image ->
                        parts.add(image.toGeminiInlineDataPart())
                    }
                    addContent("user", parts)
                }
                is AgentMessage.AssistantMessage -> {
                    val paired = message.toolCalls.distinctBy { it.id }.mapNotNull { call ->
                        val resultIndex = (i + 1 until messages.size).firstOrNull { j ->
                            !consumed[j] && (messages[j] as? AgentMessage.ToolResultMessage)?.id == call.id
                        } ?: return@mapNotNull null
                        consumed[resultIndex] = true
                        call to (messages[resultIndex] as AgentMessage.ToolResultMessage)
                    }
                    val pairedCalls = paired.map { it.first }
                    // 上轮 model 输出存有原样快照时直接原样回传：thoughtSignature 是 part 级元数据，
                    // 重建 parts 会丢失签名，Gemini 3 系就接不上上一轮的推理上下文。
                    // 快照内若有调用已被历史配对裁掉，回放会发出无结果的 functionCall，必须降级重建。
                    val snapshot = decodeSnapshotParts(message.thinkingBlocksJson, pairedCalls)
                    if (snapshot != null) {
                        // 未与上一轮合并时保持 JsonArray 原形；合并时才展开成列表拼接。
                        if (result.lastOrNull()?.get("role") == "model") {
                            addContent("model", snapshot.map { it as Any })
                        } else {
                            result.add(mapOf("role" to "model", "parts" to snapshot))
                        }
                    } else {
                        val parts = mutableListOf<Map<String, Any>>()
                        if (message.content.isNotEmpty()) {
                            parts.add(mapOf("text" to message.content))
                        }
                        message.images.forEach { parts.add(it.toGeminiInlineDataPart()) }
                        for (toolCall in pairedCalls) {
                            val functionCall = mutableMapOf<String, Any>(
                                "name" to toolCall.name,
                                "args" to toolCall.argumentsAsGsonJson()
                            )
                            // 只发服务端真实调用 ID；本地生成的伪 ID 与旧数据回退的工具名都不发，
                            // 服务端按函数名/顺序配对 functionResponse。
                            if (toolCall.id.isNotBlank() && toolCall.id != toolCall.name &&
                                !toolCall.id.isGeminiLocalToolCallId()
                            ) {
                                functionCall["id"] = toolCall.id
                            }
                            parts.add(mapOf("functionCall" to functionCall))
                        }
                        addContent("model", parts)
                    }
                    unpairedToolCallNote(
                        message.toolCalls.distinctBy { it.id }
                            .filter { call -> paired.none { it.first.id == call.id } }
                    )?.let { note -> addContent("model", listOf(mapOf("text" to note))) }
                    if (paired.isNotEmpty()) {
                        // 同一 model 轮次的多个工具结果必须并进同一个 user content。
                        val parts = mutableListOf<Map<String, Any>>()
                        for ((call, resultMessage) in paired) {
                            val modelText = resultMessage.modelResult
                                ?: modelToolResultText(resultMessage.toolName, resultMessage.result)
                                ?: resultMessage.result
                            val functionName = resultMessage.toolName.ifBlank {
                                toolCallNamesById[resultMessage.id] ?: call.name
                            }
                            val functionResponse = mutableMapOf<String, Any>(
                                "name" to functionName,
                                "response" to mapOf("result" to modelText)
                            )
                            if (resultMessage.id.isNotBlank() && resultMessage.id != functionName &&
                                !resultMessage.id.isGeminiLocalToolCallId()
                            ) {
                                functionResponse["id"] = resultMessage.id
                            }
                            parts.add(mapOf("functionResponse" to functionResponse))
                            resultMessage.images.forEach { image ->
                                parts.add(image.toGeminiInlineDataPart())
                            }
                        }
                        addContent("user", parts)
                    }
                }
                is AgentMessage.ToolResultMessage -> {
                    consumed[i] = true
                    val modelText = message.modelResult
                        ?: modelToolResultText(message.toolName, message.result)
                        ?: message.result
                    addContent(
                        "user",
                        listOf(mapOf("text" to orphanToolResultText(message.toolName, modelText)))
                    )
                }
            }
        }
        return result
    }

    private fun AgentImage.toGeminiInlineDataPart(): Map<String, Any> {
        val image = normalizedForRequest()
        return mapOf(
            "inline_data" to mapOf(
                "mime_type" to image.mimeType,
                "data" to image.base64Data
            )
        )
    }

    /** kotlinx JsonObject 直接交给 Gson 会反射出内部字段，先转文本再解析成 Gson JSON 树。 */
    private fun ToolCall.argumentsAsGsonJson(): JsonObject =
        runCatching {
            JsonParser.parseString(kotlinx.serialization.json.JsonObject(arguments).toString()).asJsonObject
        }.getOrElse { JsonObject() }
}

/**
 * Gemini generateContent 的 frequencyPenalty / presencePenalty 能力门控：
 * Gemini 3.6 Flash 及更新版本（含 3.7 / 3.8、4.x）、TTS / 图像模型对该字段会直接 400，不能发送。
 */
internal fun supportsGeminiRepetitionPenalty(model: String): Boolean {
    val id = model.trim().lowercase().substringAfterLast('/')
    // 锚定版本段：gemini-foo-3.6 / xgemini-2.5 这类名字不能靠子串命中版本，
    // tts/image/audio 也按连字符段判定，不误伤含这些字母的普通段。
    val segments = id.split('-', ':', '.')
    if (segments.any { it in setOf("tts", "image", "audio") } || id.contains("nano-banana")) return false
    val match = Regex("""^gemini-(\d+)(?:\.(\d+))?(?=[-.:]|$)""").find(id) ?: return false
    val major = match.groupValues[1].toIntOrNull() ?: return false
    val minor = match.groupValues[2].toIntOrNull() ?: 0
    return when {
        major <= 2 -> true
        major == 3 -> minor < 6
        else -> false
    }
}
