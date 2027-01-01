package com.hulicode.feature.agent.data.provider

import com.hulicode.core.util.AILogger
import com.hulicode.core.util.BoundedLineReader
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.DisableFieldKind
import com.hulicode.feature.agent.domain.model.ReasoningWire
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.AgentHttpRequestContext
import com.hulicode.feature.agent.domain.provider.ReasoningLearning
import com.hulicode.feature.agent.domain.provider.MaxTokensLearning
import com.hulicode.feature.agent.domain.provider.maxOutputTokensLimitFromError
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.provider.currentKeyId
import com.hulicode.feature.agent.domain.provider.effectiveMaxRetries
import com.hulicode.feature.agent.domain.provider.enrichWithHttpErrorBody
import com.hulicode.feature.agent.domain.provider.errorCodeText
import com.hulicode.feature.agent.domain.provider.errorMessageText
import com.hulicode.feature.agent.domain.provider.errorTypeText
import com.hulicode.feature.agent.domain.provider.launchStreamIdleWatchdog
import com.hulicode.feature.agent.domain.provider.retryDelayMillis
import com.hulicode.feature.agent.domain.provider.isConversationBlocked
import com.hulicode.feature.agent.domain.provider.isRetriableConversationError
import com.hulicode.feature.agent.domain.provider.retryStaircase
import com.hulicode.feature.agent.domain.provider.streamWithStaircaseRetry
import com.hulicode.feature.agent.domain.provider.switchKeyOnFailure
import com.hulicode.feature.agent.domain.provider.toRetryErrorInfo
import com.hulicode.feature.agent.domain.provider.MAX_SSE_LINE_CHARS
import com.hulicode.feature.agent.domain.provider.nonStreamTimeoutMs
import com.hulicode.feature.agent.domain.provider.readSseLine
import com.hulicode.feature.agent.domain.provider.withFirstContentTimeout
import com.hulicode.feature.agent.domain.provider.withRequestTimeout
import com.google.gson.JsonParser
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Request

/**
 * Responses 请求体。system prompt 作为首个 message item 进 `input`（与顶层 `instructions` 等价，
 * 服务端同样按首条 system 消息处理），因此不再单独发 `instructions`。
 */
private fun OpenAIAdapter.buildResponsesRequest(
    systemPrompt: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool>,
    reasoningEffort: String?,
    stream: Boolean,
    fastMode: Boolean = false
): Map<String, Any?> {
    val isDeepSeek = model.contains("deepseek", ignoreCase = true)
    val request = mutableMapOf<String, Any?>(
        "model" to model,
        // 官方默认 store=true，会把整份代码上下文留在服务端 ≥30 天；本地 messages 表才是唯一事实源。
        "store" to false,
        "input" to buildResponsesInput(
            systemPrompt = systemPrompt,
            systemRole = systemRoleForModel(),
            messages = messages,
            // DeepSeek 思考模式：带 tools 的请求必须把历史每轮的思考内容回传（同 Chat
            // Completions 那边的 reasoning_content）；不带 tools 时无需回传思考。
            // 官方/通用路径在存有合法密文快照时回传 encrypted reasoning item。
            includeReasoningItems = isDeepSeek && tools.isNotEmpty()
        )
    )
    buildResponsesTools(tools)?.let {
        request["tools"] = it
        request["tool_choice"] = "auto"
    }
    if (stream) request["stream"] = true
    if (fastMode) request["service_tier"] = "fast"
    // 与 Chat 路径对齐：温度与输出上限此前在 Responses 路径被静默丢弃，
    // 元数据给的输出上限和上下文 clamp 在这条端点上完全不生效。
    temperature?.let { request["temperature"] = it }
    effectiveMaxOutputTokens()?.takeIf { it > 0 }?.let { request["max_output_tokens"] = it }
    // Responses 端点的思考字段：effort 走 reasoning.effort；厂商私有开关走 thinking / enable_thinking。
    val reasoningPlan = responsesReasoningPlan(reasoningEffort)
    when (val wire = reasoningPlan.wire) {
        is ReasoningWire.Effort -> {
            if (isDeepSeek) {
                request["reasoning"] = mapOf("effort" to wire.value)
            } else {
                // OpenAI 官方/通用 Responses 规范：显式开启思考总结（summary: "auto"），
                // 并索取 encrypted_content 密文，供无状态多轮对话连续推理。
                request["reasoning"] = mapOf("effort" to wire.value, "summary" to "auto")
                request["include"] = listOf("reasoning.encrypted_content")
            }
        }
        // OpenAI 官方关闭思考的唯一可靠写法（chat/completions 上 none 常被降成 low）。
        ReasoningWire.DisableEffortNone -> request["reasoning"] = mapOf("effort" to "none")
        is ReasoningWire.DisableToggle -> when (wire.field) {
            DisableFieldKind.THINKING_TYPE -> {
                request["thinking"] = mapOf("type" to "disabled")
                // 少数厂商关闭时仍需带档位（Anthropic 系），OpenAI 兼容侧一般为空。
                effectiveReasoningCapability()?.effortWhileDisabled?.let {
                    request["reasoning"] = mapOf("effort" to it.apiValue)
                }                }
            DisableFieldKind.ENABLE_THINKING -> request["enable_thinking"] = false
        }
        ReasoningWire.BetweenTools -> request["thinking"] = mapOf("type" to "between_tools")
        // 预算型与「不发」在这条端点上没有对应字段，交给服务端默认。
        is ReasoningWire.Budget, ReasoningWire.Omit -> Unit
    }
    if (!reasoningPlan.isDisableRequested && reasoningPlan.wire != ReasoningWire.BetweenTools) {
        profileThinkingBody()?.let { injection ->
            injection.thinking?.let { request["thinking"] = it }
            injection.enableThinking?.let { request["enable_thinking"] = it }
        }
    }
    // OpenAI 官方 Responses 原生支持 prompt_cache_key（同会话路由到同一缓存 shard）；
    // 自动管理缓存的服务（如 DeepSeek）会静默忽略该字段，不会报错。
    logSessionId?.let { request["prompt_cache_key"] = it }
    return request
}

/**
 * Responses API 的非流式请求。与 Chat Completions 的差异集中在三处：工具定义字段扁平、
 * 历史是 input item 序列（见 [buildResponsesInput]）、结果从 `output` 的顶层 item 解析
 * （工具调用是独立的 function_call item，不在 assistant 消息的 content 里）。
 */
internal suspend fun OpenAIAdapter.completeViaResponses(
    systemPrompt: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool>,
    reasoningEffort: String?,
    fastMode: Boolean,
    maxTokensCorrectionTried: Boolean = false,
    usedRetries: Int = alreadyUsedRetries
): AIResponse {
    val request = buildResponsesRequest(systemPrompt, messages, tools, reasoningEffort, stream = false, fastMode = fastMode)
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
            withRequestTimeout(nonStreamTimeoutMs(firstByteTimeoutMs)) {
                recordFreeSend()
                api.createResponses(url = resolveApiUrl(), authorization = requestAuthorization(), extraHeaders = extraHeaders(), request = request)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val enriched = e.enrichWithHttpErrorBody()
        AILogger.logError(logSessionId, "OpenAI", enriched, seq)
        // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
        ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
        MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
        // 非流式 max_output_tokens 超限纠正：学到上限后重建请求再发一次，
        // 计入用户重试次数，填 0 不重发（已学习，下次首发即压住）。
        if (!maxTokensCorrectionTried && enriched.maxOutputTokensLimitFromError() != null &&
            usedRetries < maxNetworkRetries.coerceAtLeast(0)
        ) {
            return completeViaResponses(
                systemPrompt, messages, tools, reasoningEffort, fastMode,
                maxTokensCorrectionTried = true,
                usedRetries = usedRetries + 1
            )
        }
        throw enriched
    }
    AILogger.logResponse(logSessionId, "OpenAI", response, seq)

    val parsed = parseResponsesOutput(response.get("output")?.takeIf { it.isJsonArray }?.asJsonArray)
    val usage = parseResponsesUsage(response.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject)
    val status = response.get("status")?.takeIf { it.isJsonPrimitive }?.asString
    val incompleteReason = response.get("incomplete_details")?.takeIf { it.isJsonObject }?.asJsonObject
        ?.get("reason")?.takeIf { it.isJsonPrimitive }?.asString
    return AIResponse(
        content = parsed.text,
        toolCalls = parsed.toolCalls,
        stopReason = responsesStopReason(status, incompleteReason, parsed.toolCalls.isNotEmpty()),
        reasoning = parsed.reasoning.takeIf { it.isNotEmpty() },
        thinkingBlocksJson = parsed.thinkingBlocksJson,
        inputTokens = usage.inputTokens,
        outputTokens = usage.outputTokens,
        cachedInputTokens = usage.cachedInputTokens,
        cacheCreationTokens = usage.cacheCreationTokens,
        images = parsed.images,
        responseId = response.get("id")?.takeIf { it.isJsonPrimitive }?.asString
    )
}

/**
 * Responses API 的流式请求。与 Chat Completions 的 delta 帧不同，这里是语义事件流（见
 * [ResponsesStreamAccumulator]），且**官方不发 `[DONE]`**：结束只能按 response.completed /
 * incomplete / failed 判定。沿用旧的“没收到 [DONE] 就报断流”会把正常结束当成错误，
 * 故这里以 [ResponsesStreamAccumulator.terminated] 作为退出条件，读到流尾仍未终止才算被截断。
 */
internal suspend fun ProducerScope<AIStreamChunk>.streamViaResponses(
    adapter: OpenAIAdapter,
    systemPrompt: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool>,
    reasoningEffort: String?,
    fastMode: Boolean,
    httpContext: AgentHttpRequestContext?
) = with(adapter) {
    val request = buildResponsesRequest(systemPrompt, messages, tools, reasoningEffort, stream = true, fastMode = fastMode)
    val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", resolveApiUrl(), request)
    // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
    val sseLog = AILogger.beginRawSse(logSessionId, "OpenAI", seq)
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
                val acc = ResponsesStreamAccumulator()

                recordFreeSend()
                val body = firstContent.awaitBody(api.streamResponses(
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
                        while (!acc.terminated) {
                            coroutineContext.ensureActive()
                            val line = reader.readSseLine()
                                ?: throw IOException("SSE 流被中断：未收到 response.completed 结束事件（疑似网络断开）")
                            idleWatchdog.touch()
                            if (!line.startsWith("data:")) { firstContent.keepalive(); continue }
                            val data = line.removePrefix("data:").trim()
                            if (data.isEmpty()) { firstContent.keepalive(); continue }
                            sseLog.append(line)
                            // 官方 Responses 不发 [DONE]，但部分兼容服务会补发，收到即视为流结束。
                            if (data == "[DONE]") break
                            val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                            obj.get("error")?.takeIf { it.isJsonObject }?.asJsonObject?.let { errObj ->
                                val code = errObj.errorCodeText() ?: errObj.errorTypeText()
                                val msg = errObj.errorMessageText() ?: "未知错误"
                                throw StreamApiException(code, msg)
                            }
                            // 单个事件的字段类型异常不应废掉整条流，只跳过该事件；
                            // 但 StreamApiException（response.failed）与取消信号必须放行。
                            val delta = try {
                                acc.accept(obj).also {
                                    if (acc.receivedContent) {
                                        firstContent.receivedContent()
                                        onContent()
                                    }
                                }
                            } catch (e: StreamApiException) {
                                if (acc.receivedContent) onContent()
                                throw e
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                coroutineContext.ensureActive()
                                null
                            }
                            when (delta) {
                                is ResponsesDelta.Text -> {
                                    firstContent.receivedContent()
                                    onContent()
                                    send(AIStreamChunk.TextDelta(delta.text))
                                }
                                // 思考增量仅用于 UI 展示，不计入正文；收到即说明连接已活，取消首字节超时。
                                is ResponsesDelta.Reasoning -> {
                                    firstContent.receivedContent()
                                    onContent()
                                    send(AIStreamChunk.ReasoningDelta(delta.text))
                                }
                                // 工具名先于参数到达：通知 UI 提前把状态换成具体场景
                                is ResponsesDelta.ToolCallDeclared -> {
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
        AILogger.logError(logSessionId, "OpenAI", enriched, seq)
        // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
        ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
        MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
        throw enriched
    } finally {
        runCatching { sseLog.finish() }
    }
}

private data class ResponsesRequestState(
    val fullInput: List<Map<String, Any?>>,
    val request: MutableMap<String, Any?>,
    val sentMessages: List<AgentMessage>,
    val previousResponseId: String?
)

private fun OpenAIAdapter.prepareResponsesSocketRequest(
    systemPrompt: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool>,
    reasoningEffort: String?,
    fastMode: Boolean
): ResponsesRequestState {
    val fullInput = buildResponsesInput(
        systemPrompt = systemPrompt,
        systemRole = systemRoleForModel(),
        messages = messages,
        includeReasoningItems = model.contains("deepseek", ignoreCase = true) && tools.isNotEmpty()
    )
    val continuation = prepareResponsesContinuationInput(
        fullInput = fullInput,
        messages = messages,
        submittedMessages = submittedMessages,
        previousResponseId = previousResponseId
    )
    val request = buildResponsesRequest(
        "",
        if (continuation.canContinue) emptyList() else messages,
        tools,
        reasoningEffort,
        stream = false,
        fastMode = fastMode
    ).toMutableMap()
    if (continuation.canContinue && systemPrompt.isNotBlank()) request["instructions"] = systemPrompt
    request["type"] = "response.create"
    request.remove("stream")
    request["input"] = continuation.input
    continuation.previousResponseId?.let { request["previous_response_id"] = it }
    return ResponsesRequestState(fullInput, request, messages.toList(), continuation.previousResponseId)
}

private fun OpenAIAdapter.responsesWebSocketUrl(): String {
    val httpUrl = resolveApiUrl()
    val wsUrl = when {
        httpUrl.startsWith("https://", ignoreCase = true) -> "wss://${httpUrl.substring(8)}"
        httpUrl.startsWith("http://", ignoreCase = true) -> "ws://${httpUrl.substring(7)}"
        else -> throw IllegalArgumentException("Responses WebSocket requires an http(s) API URL")
    }
    return wsUrl
}

private fun OpenAIAdapter.webSocketRequest(): Request {
    val headers = linkedMapOf<String, String>()
    requestAuthorization()?.let { headers["Authorization"] = it }
    extraHeaders().forEach { (name, value) ->
        headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(headers::remove)
        headers[name] = value
    }
    val betaKey = headers.keys.firstOrNull { it.equals("OpenAI-Beta", ignoreCase = true) }
    val betaValue = betaKey?.let(headers::remove).orEmpty()
    headers["OpenAI-Beta"] = listOf(betaValue, "responses_websockets=2026-02-06")
        .filter { it.isNotBlank() }
        .joinToString(", ")
    return Request.Builder().url(responsesWebSocketUrl()).apply {
        headers.forEach { (name, value) -> header(name, value) }
    }.build()
}

/**
 * WS 路径共享重试预算：建连重试、断流重连、连接上限重连与 Key 切换
 * 共用同一计数，总次数不超过用户设置（此前内外两层各拿一份预算，
 * 实际尝试数是两层乘积）。
 */
private class WsRetryBudget {
    var used: Int = 0
}

private suspend fun ProducerScope<AIStreamChunk>.openResponsesSocket(
    adapter: OpenAIAdapter,
    triedKeys: MutableSet<String>,
    budget: WsRetryBudget
): ResponsesWebSocketConnection {
    while (true) {
        val connection = ResponsesWebSocketConnection(
            client = adapter.webSocketClient,
            request = adapter.webSocketRequest(),
            connectTimeoutMs = adapter.firstByteTimeoutMs
        )
        try {
            connection.awaitOpen()
            return connection
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            connection.cancel()
            if (!isRetriableConversationError(e)) throw e
            val effectiveMax = effectiveMaxRetries(
                e, adapter.maxNetworkRetries, adapter.gatewayStageRetries, adapter.alreadyUsedRetries
            )
            if (e is WebSocketHandshakeException) {
                val switched = adapter.switchKeyOnFailure(e, triedKeys)
                if (switched != null) {
                    // Key 切换重连计入共享总次数。
                    if (budget.used >= effectiveMax) throw e
                    budget.used++
                    send(AIStreamChunk.KeySwitched(switched.newIndex, switched.total))
                    continue
                }
            }
            if (budget.used >= effectiveMax) throw e
            send(
                AIStreamChunk.Retrying(
                    adapter.alreadyUsedRetries.coerceAtLeast(0) + budget.used + 1,
                    adapter.maxNetworkRetries.coerceAtLeast(0),
                    e.toRetryErrorInfo()
                )
            )
            delay(
                retryDelayMillis(
                    adapter.alreadyUsedRetries.coerceAtLeast(0) + budget.used, e, adapter.retryBackoff
                )
            )
            budget.used++
        }
    }
}

internal suspend fun ProducerScope<AIStreamChunk>.streamViaResponsesWebSocket(
    adapter: OpenAIAdapter,
    systemPrompt: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool>,
    reasoningEffort: String?,
    fastMode: Boolean
) = with(adapter) {
    val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "WS", responsesWebSocketUrl(), messages)
    val triedKeys = mutableSetOf(currentKeyId())
    val wsBudget = WsRetryBudget()
    var contentReceived = false
    val watchdog = launchStreamIdleWatchdog(streamIdleTimeoutMs) { responsesSocket?.cancel() }
    try {
        val socketKey = responsesWebSocketUrl() + "|" + model + "|" + currentKeyId()
        if (responsesSocket != null && responsesSocketKey != socketKey) {
            responsesSocket?.close()
            responsesSocket = null
            previousResponseId = null
            submittedMessages = emptyList()
        }
        var socket = responsesSocket?.takeIf { it.isOpen }
            ?: openResponsesSocket(adapter, triedKeys, wsBudget).also { responsesSocket = it; responsesSocketKey = socketKey }
        var state = prepareResponsesSocketRequest(systemPrompt, messages, tools, reasoningEffort, fastMode)
        recordFreeSend()
        socket.send(state.request)
        var accumulator = ResponsesStreamAccumulator()
        var requestStartedAt = System.nanoTime()
        var keepaliveExtensions = 0
        // WS 重连与建连/Key 切换共用 wsBudget 同一计数与退避，
        // 上限尊重用户 maxNetworkRetries 设置，总次数不被两层乘法放大。
        watchdog.touch()
        while (!accumulator.terminated) {
            coroutineContext.ensureActive()
            val event = try {
                if (!contentReceived && firstByteTimeoutMs > 0) {
                    val elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStartedAt)
                    val remaining = firstByteTimeoutMs - elapsed
                    if (remaining <= 0) throw java.net.SocketTimeoutException("Responses WebSocket first-content timeout")
                    socket.nextEvent(remaining)
                } else {
                    socket.nextEvent(0L)
                }
            } catch (e: IOException) {
                // 服务端正常关闭(1000)/连接被关且尚未收到内容：按重试设置
                // 计数退避后重连重发（全量 input，不带 previous_response_id）。
                val closedEarly = e.message?.contains("Responses WebSocket closed") == true ||
                    e.message?.contains("event channel is closed") == true
                if (!closedEarly || contentReceived || accumulator.terminated) throw e
                val effectiveMax = effectiveMaxRetries(
                    e, maxNetworkRetries, gatewayStageRetries, alreadyUsedRetries
                )
                if (wsBudget.used >= effectiveMax) throw e
                wsBudget.used++
                send(
                    AIStreamChunk.Retrying(
                        alreadyUsedRetries.coerceAtLeast(0) + wsBudget.used,
                        maxNetworkRetries.coerceAtLeast(0),
                        e.toRetryErrorInfo()
                    )
                )
                delay(
                    retryDelayMillis(
                        alreadyUsedRetries.coerceAtLeast(0) + wsBudget.used - 1, e, retryBackoff
                    )
                )
                responsesSocket?.cancel()
                val replacement = openResponsesSocket(adapter, triedKeys, wsBudget).also { responsesSocket = it; responsesSocketKey = responsesWebSocketUrl() + "|" + model + "|" + currentKeyId() }
                previousResponseId = null
                submittedMessages = emptyList()
                state = state.copy(
                    request = state.request.toMutableMap().apply {
                        remove("previous_response_id")
                        remove("instructions")
                        put("input", state.fullInput)
                    },
                    previousResponseId = null
                )
                accumulator = ResponsesStreamAccumulator()
                requestStartedAt = System.nanoTime()
                keepaliveExtensions = 0
                recordFreeSend()
                replacement.send(state.request)
                socket = replacement
                continue
            }
            watchdog.touch()
            // 服务端事件（含 created/in_progress 等非内容事件）证明连接活着：
            // 顺延首内容截止，封顶 3 次，避免长思考被首字节超时误杀、也防只发事件不吐字无限挂。
            if (!contentReceived && keepaliveExtensions < 3) {
                keepaliveExtensions++
                requestStartedAt = System.nanoTime()
            }
            val delta = try {
                accumulator.accept(event)
            } catch (e: StreamApiException) {
                // 已声明工具/收到内容后抛错：先同步已吐内容标记，下面的重发判定
                // 必须看见它，不能只靠循环尾部的同步（抛错时走不到那里）。
                if (accumulator.receivedContent) contentReceived = true
                if (isConversationBlocked(e)) throw e
                if (e.code == "websocket_connection_limit_reached" && !contentReceived) {
                    val effectiveMax = effectiveMaxRetries(
                        e, maxNetworkRetries, gatewayStageRetries, alreadyUsedRetries
                    )
                    if (wsBudget.used >= effectiveMax) throw e
                    wsBudget.used++
                    send(
                        AIStreamChunk.Retrying(
                            alreadyUsedRetries.coerceAtLeast(0) + wsBudget.used,
                            maxNetworkRetries.coerceAtLeast(0),
                            e.toRetryErrorInfo()
                        )
                    )
                    delay(
                        retryDelayMillis(
                            alreadyUsedRetries.coerceAtLeast(0) + wsBudget.used - 1, e, retryBackoff
                        )
                    )
                    responsesSocket?.close()
                    val replacement = openResponsesSocket(adapter, triedKeys, wsBudget).also { responsesSocket = it; responsesSocketKey = responsesWebSocketUrl() + "|" + model + "|" + currentKeyId() }
                    previousResponseId = null
                    submittedMessages = emptyList()
                    state = state.copy(
                        request = state.request.toMutableMap().apply {
                            remove("previous_response_id")
                            remove("instructions")
                            put("input", buildResponsesInput(
                                systemPrompt = systemPrompt,
                                systemRole = systemRoleForModel(),
                                messages = messages,
                                includeReasoningItems = model.contains("deepseek", ignoreCase = true)
                            ))
                        },
                        previousResponseId = null
                    )
                    accumulator = ResponsesStreamAccumulator()
                    requestStartedAt = System.nanoTime()
                    recordFreeSend()
                replacement.send(state.request)
                    socket = replacement
                    continue
                }
                val switched = if (!contentReceived) switchKeyOnFailure(e, triedKeys) else null
                if (switched != null) {
                    val keyEffectiveMax = effectiveMaxRetries(
                        e, maxNetworkRetries, gatewayStageRetries, alreadyUsedRetries
                    )
                    if (wsBudget.used >= keyEffectiveMax) throw e
                    wsBudget.used++
                    send(AIStreamChunk.KeySwitched(switched.newIndex, switched.total))
                    // 切 Key 后退避再重发，与 HTTP 路径同口径，不立即连打限流窗口。
                    delay(retryDelayMillis(
                        alreadyUsedRetries.coerceAtLeast(0) + wsBudget.used - 1, e, retryBackoff
                    ))
                    responsesSocket?.close()
                    val replacement = openResponsesSocket(adapter, triedKeys, wsBudget).also { responsesSocket = it; responsesSocketKey = responsesWebSocketUrl() + "|" + model + "|" + currentKeyId() }
                    previousResponseId = null
                    submittedMessages = emptyList()
                    state = state.copy(
                        request = state.request.toMutableMap().apply {
                            remove("previous_response_id")
                            remove("instructions")
                            put("input", state.fullInput)
                        },
                        previousResponseId = null
                    )
                    accumulator = ResponsesStreamAccumulator()
                    requestStartedAt = System.nanoTime()
                    recordFreeSend()
                replacement.send(state.request)
                    socket = replacement
                    continue
                }
                if (e.code == "previous_response_not_found" && state.previousResponseId != null && !contentReceived) {
                    val resendEffectiveMax = effectiveMaxRetries(
                        e, maxNetworkRetries, gatewayStageRetries, alreadyUsedRetries
                    )
                    if (wsBudget.used >= resendEffectiveMax) throw e
                    wsBudget.used++
                    delay(retryDelayMillis(
                        alreadyUsedRetries.coerceAtLeast(0) + wsBudget.used - 1, e, retryBackoff
                    ))
                    previousResponseId = null
                    submittedMessages = emptyList()
                    val fullRequest = state.request.toMutableMap().apply {
                        remove("previous_response_id")
                        remove("instructions")
                        put("input", state.fullInput)
                    }
                    state = state.copy(
                        fullInput = buildResponsesInput(
                            systemPrompt = systemPrompt,
                            systemRole = systemRoleForModel(),
                            messages = messages,
                            includeReasoningItems = model.contains("deepseek", ignoreCase = true)
                        ),
                        request = fullRequest,
                        previousResponseId = null
                    )
                    fullRequest["input"] = state.fullInput
                    accumulator = ResponsesStreamAccumulator()
                    requestStartedAt = System.nanoTime()
                    recordFreeSend()
                    socket.send(fullRequest)
                    continue
                }
                throw e
            }
            if (accumulator.receivedContent && !contentReceived) contentReceived = true
            when (delta) {
                is ResponsesDelta.Text -> send(AIStreamChunk.TextDelta(delta.text))
                is ResponsesDelta.Reasoning -> send(AIStreamChunk.ReasoningDelta(delta.text))
                is ResponsesDelta.ToolCallDeclared -> send(AIStreamChunk.ToolCallDeclared(delta.name))
                null -> Unit
            }
        }
        val response = accumulator.toResponse()
        previousResponseId = response.responseId
        submittedMessages = state.sentMessages
        AILogger.logResponse(logSessionId, "OpenAI WebSocket", response, seq)
        send(AIStreamChunk.Final(response))
    } catch (e: CancellationException) {
        responsesSocket?.cancel()
        responsesSocket = null
        responsesSocketKey = null
        previousResponseId = null
        submittedMessages = emptyList()
        throw e
    } catch (e: Exception) {
        responsesSocket?.cancel()
        responsesSocket = null
        responsesSocketKey = null
        previousResponseId = null
        submittedMessages = emptyList()
        val enriched = e.enrichWithHttpErrorBody()
        AILogger.logError(logSessionId, "OpenAI", enriched, seq)
        ReasoningLearning.observe(providerId, model, enriched, effectiveReasoningCapability())
        MaxTokensLearning.observe(providerId, baseUrl, model, enriched)
        throw enriched
    } finally {
        watchdog.cancel()
    }
}
