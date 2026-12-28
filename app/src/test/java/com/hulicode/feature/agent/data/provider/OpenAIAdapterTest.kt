package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.openai.ChatCompletionRequest
import com.hulicode.feature.agent.data.remote.openai.ChatCompletionResponse
import com.hulicode.feature.agent.data.remote.openai.Choice
import com.hulicode.feature.agent.data.remote.openai.OpenAIApi
import com.hulicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.hulicode.feature.agent.data.remote.openai.OpenAIFunctionCall
import com.hulicode.feature.agent.data.remote.openai.OpenAIImagePart
import com.hulicode.feature.agent.data.remote.openai.OpenAIImageUrl
import com.hulicode.feature.agent.data.remote.openai.OpenAIToolCall
import com.hulicode.feature.agent.data.remote.openai.PromptTokensDetails
import com.hulicode.feature.agent.data.remote.openai.Usage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.AgentHttpRequestContext
import com.hulicode.feature.agent.domain.provider.MAX_STREAM_CHARS
import com.hulicode.feature.agent.domain.provider.PenaltyLearning
import com.hulicode.feature.agent.domain.provider.StreamApiException
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.HttpException
import retrofit2.Callback
import retrofit2.Response

/**
 * OpenAI 适配器（[OpenAIAdapter]）：Chat Completions 请求构造 / 响应映射、Responses API 载荷与
 * 解析、SSE 流式聚合。底层 payload/accumulator 纯函数由 ResponsesPayloadTest /
 * ResponsesStreamAccumulatorTest 覆盖，这里侧重 adapter 的组装与分发逻辑。
 */
class OpenAIAdapterTest {

    private fun api(): OpenAIApi = mockk()

    private fun adapter(api: OpenAIApi): OpenAIAdapter =
        OpenAIAdapter(api).apply {
            apiKey = "k"
            model = "gpt-4-turbo"
        }

    private fun response(
        content: Any? = "ok",
        toolCalls: List<OpenAIToolCall>? = null,
        finishReason: String? = "stop",
        reasoningContent: String? = null,
        images: List<OpenAIImagePart>? = null,
        usage: Usage = Usage(10, 5, 15, PromptTokensDetails(cached_tokens = 3))
    ): ChatCompletionResponse = ChatCompletionResponse(
        id = "id1",
        `object` = "chat.completion",
        created = 0L,
        model = "gpt-4-turbo",
        choices = listOf(
            Choice(
                index = 0,
                message = OpenAIChatMessage(
                    role = "assistant",
                    content = content,
                    tool_calls = toolCalls,
                    reasoning_content = reasoningContent,
                    images = images
                ),
                delta = null,
                finish_reason = finishReason
            )
        ),
        usage = usage
    )

    private fun toolCall(id: String, name: String, arguments: String): OpenAIToolCall =
        OpenAIToolCall(id = id, function = OpenAIFunctionCall(name = name, arguments = arguments))

    // ── Chat Completions 非流式：请求构造 ──────────────────────────────

    @Test
    fun complete_buildsRequestWithSystemPromptToolsAndDefaults() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        val tool = mockk<AgentTool>(relaxed = true)
        every { tool.name } returns "readFile"
        every { tool.description } returns "读取文件"
        every { tool.toJsonSchema() } returns mapOf("type" to "object", "properties" to emptyMap<String, Any>())

        val adapter = adapter(api)
        adapter.temperature = null
        val result = adapter.complete(
            "你是助手",
            listOf(AgentMessage.UserMessage(content = "你好")),
            tools = listOf(tool)
        )

        val req = reqSlot.captured
        assertEquals("gpt-4-turbo", req.model)
        assertNull(req.temperature) // null 不带 temperature
        assertEquals(2, req.messages.size)
        assertEquals("system", req.messages[0].role)
        assertEquals("你是助手", req.messages[0].content)
        assertEquals("user", req.messages[1].role)
        assertEquals(1, req.tools?.size)
        assertEquals("readFile", req.tools?.get(0)?.function?.name)
        assertEquals("auto", req.tool_choice)
        assertEquals(false, req.stream)
        assertNull(req.prompt_cache_key) // 默认关闭
        assertNull(req.service_tier)
        assertEquals("ok", result.content)
        assertEquals("stop", result.stopReason)
        assertEquals(10, result.inputTokens)
        assertEquals(5, result.outputTokens)
        assertEquals(3, result.cachedInputTokens)
    }

    @Test
    fun complete_systemRole_usesDeveloperForReasoningModels() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply { model = "o3-mini" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("developer", reqSlot.captured.messages[0].role)

        adapter(api).apply { model = "gpt-5.2" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("developer", reqSlot.captured.messages[0].role)

        adapter(api).apply { model = "gpt-4-turbo" }
            .complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))
        assertEquals("system", reqSlot.captured.messages[0].role)
    }

    @Test
    fun complete_reasoningEffort_notClampedForHighTierModels() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        // gpt-5.6 的档位集合里真有 xhigh/max：必须如实透传，不能再压成 high。
        adapter(api).apply { model = "gpt-5.6-sol" }.complete("", emptyList(), reasoningEffort = "max")
        assertEquals("max", reqSlot.captured.reasoning_effort)

        adapter(api).apply { model = "gpt-5.6-sol" }.complete("", emptyList(), reasoningEffort = "xhigh")
        assertEquals("xhigh", reqSlot.captured.reasoning_effort)

        // gpt-5 支持 minimal，不能再被丢成「不发字段」（那等于服务端默认 medium）。
        adapter(api).apply { model = "gpt-5" }.complete("", emptyList(), reasoningEffort = "minimal")
        assertEquals("minimal", reqSlot.captured.reasoning_effort)

        // 模型最高只到 high 时向下取最近档。
        adapter(api).apply { model = "o3" }.complete("", emptyList(), reasoningEffort = "xhigh")
        assertEquals("high", reqSlot.captured.reasoning_effort)

        adapter(api).apply { model = "gpt-4-turbo" }.complete("", emptyList(), reasoningEffort = "medium")
        assertEquals("medium", reqSlot.captured.reasoning_effort)
    }

    @Test
    fun complete_reasoningDisable_usesVendorSpecificFields() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        // DeepSeek / Kimi / GLM：只有 thinking.type=disabled 能真关，effort="none" 无效。
        adapter(api).apply { model = "deepseek-v4-pro" }.complete("", emptyList(), reasoningEffort = "none")
        assertEquals(mapOf("type" to "disabled"), reqSlot.captured.thinking)
        assertNull(reqSlot.captured.reasoning_effort)

        // Qwen：只认 enable_thinking。
        adapter(api).apply { model = "qwen/qwen3.8-max" }.complete("", emptyList(), reasoningEffort = "none")
        assertEquals(false, reqSlot.captured.enable_thinking)
        assertNull(reqSlot.captured.thinking)

        // OpenAI 官方：chat/completions 上只能发 none（是否真关闭取决于服务端）。
        adapter(api).apply { model = "gpt-5.6-sol" }.complete("", emptyList(), reasoningEffort = "none")
        assertEquals("none", reqSlot.captured.reasoning_effort)
        assertNull(reqSlot.captured.thinking)

        // 思考恒开的模型（gpt-6-astra）：降为最低档而不是发关闭。
        adapter(api).apply { model = "gpt-6-astra" }.complete("", emptyList(), reasoningEffort = "none")
        assertEquals("low", reqSlot.captured.reasoning_effort)
    }

    @Test
    fun complete_temperature_passedThroughWhenSet() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply { temperature = 0.7f }.complete("", emptyList())
        assertEquals(0.7f, reqSlot.captured.temperature!!, 0.001f)
    }

    @Test
    fun complete_chatCacheKey_sentWhenEnabled() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply {
            chatCacheKeyEnabled = true
            logSessionId = "session-42"
        }.complete("", emptyList())
        assertEquals("session-42", reqSlot.captured.prompt_cache_key)

        adapter(api).apply {
            chatCacheKeyEnabled = false
            logSessionId = "session-42"
        }.complete("", emptyList())
        assertNull(reqSlot.captured.prompt_cache_key)
    }

    @Test
    fun complete_useFullUrl_usesBaseUrlDirectly() = runTest {
        val api = api()
        val urlSlot = slot<String>()
        coEvery { api.createChatCompletion(capture(urlSlot), any(), any(), any()) } returns response()

        adapter(api).apply {
            baseUrl = "https://custom.example/v1/chat/completions"
            useFullUrl = true
        }.complete("", emptyList())
        assertEquals("https://custom.example/v1/chat/completions", urlSlot.captured)
    }

    // ── Chat Completions：响应映射 ─────────────────────────────────────

    @Test
    fun complete_mapsToolCallsAndReasoning() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = null,
            toolCalls = listOf(toolCall("call_1", "readFile", "{\"path\":\"a.txt\"}")),
            finishReason = "tool_calls",
            reasoningContent = "think step"
        )

        val result = adapter(api).complete("", emptyList())

        assertEquals(1, result.toolCalls.size)
        assertEquals("call_1", result.toolCalls[0].id)
        assertEquals("readFile", result.toolCalls[0].name)
        assertEquals(JsonPrimitive("a.txt"), result.toolCalls[0].arguments["path"])
        assertEquals("tool_calls", result.stopReason)
        assertEquals("think step", result.reasoning)
    }

    @Test
    fun complete_invalidToolArguments_fallsBackToEmptyObject() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = null,
            toolCalls = listOf(toolCall("call_1", "writeFile", "not-json")),
            finishReason = "tool_calls"
        )

        val result = adapter(api).complete("", emptyList())

        assertEquals(JsonObject(emptyMap()), result.toolCalls[0].arguments)
    }

    @Test
    fun complete_listContent_extractsTextAndOmitsInlineBase64() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = listOf(
                mapOf("type" to "text", "text" to "正文"),
                mapOf("type" to "image_url", "image_url" to "data:image/png;base64,iVBORw0KGgoAAA")
            )
        )

        val result = adapter(api).complete("", emptyList())

        assertTrue(result.content.contains("正文"))
        assertTrue(result.content.contains("图片已省略"))
        assertTrue(!result.content.contains("iVBORw0KGgo"))
    }

    @Test
    fun complete_mapsImagesFromMessage() = runTest {
        val api = api()
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } returns response(
            content = null,
            images = listOf(
                OpenAIImagePart(
                    type = "image_url",
                    image_url = OpenAIImageUrl(url = "data:image/jpeg;base64,QUJD")
                )
            )
        )

        val result = adapter(api).complete("", emptyList())

        assertEquals(1, result.images.size)
        assertEquals("image/jpeg", result.images.single().mimeType)
        assertEquals("QUJD", result.images.single().base64Data)
    }

    // ── Chat Completions：历史消息清洗 ─────────────────────────────────

    @Test
    fun complete_replaysAssistantToolCallsWithReasoning() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).apply { model = "deepseek-chat" }.complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "准备调用",
                    toolCalls = listOf(ToolCall("call_1", "readFile", JsonObject(emptyMap()))),
                    reasoning = "上一轮思考"
                ),
                AgentMessage.ToolResultMessage(id = "call_1", toolName = "readFile", result = "内容")
            )
        )

        val msgs = reqSlot.captured.messages
        val assistant = msgs.first { it.role == "assistant" }
        assertEquals("准备调用", assistant.content)
        assertEquals("上一轮思考", assistant.reasoning_content) // DeepSeek 必须回传
        assertEquals(1, assistant.tool_calls?.size)
        val toolMsg = msgs.first { it.role == "tool" }
        assertEquals("call_1", toolMsg.tool_call_id)
        assertEquals("内容", toolMsg.content)
    }

    @Test
    fun officialModelMatchUsesLastModelSegment() = runTest {
        // 能力表按 / 后段判定官方模型；带命名空间的 openai/gpt-*、openrouter/openai/o* 也必须命中。
        assertTrue(isOpenAIOfficialModel("openai/gpt-5.2"))
        assertTrue(isOpenAIOfficialModel("openrouter/openai/o3-mini"))
        assertFalse(isOpenAIOfficialModel("deepseek/deepseek-chat"))

        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()
        val history = listOf(
            AgentMessage.UserMessage(content = "hi"),
            AgentMessage.AssistantMessage(content = "答", reasoning = "旧思考")
        )

        adapter(api).apply { model = "openai/gpt-5.2" }.complete("", history)
        assertNull(reqSlot.captured.messages.first { it.role == "assistant" }.reasoning_content)

        adapter(api).apply { model = "openrouter/openai/o3-mini" }.complete("", history)
        assertNull(reqSlot.captured.messages.first { it.role == "assistant" }.reasoning_content)
    }

    @Test
    fun maxCompletionTokensChosenByEndpointNotModelName() {
        // 第三方端点即使模型名像 gpt 也用 max_tokens；官方主机才用 max_completion_tokens。
        assertFalse(usesMaxCompletionTokens("https://relay.example/v1", "gpt-5.2"))
        assertFalse(usesMaxCompletionTokens("https://openrouter.ai/api/v1", "openai/gpt-5.2"))
        assertTrue(usesMaxCompletionTokens("https://api.openai.com/v1", "gpt-5.2"))
        assertTrue(usesMaxCompletionTokens("https://api.openai.com/v1", "ft:gpt-4o-mini:org::x"))
        assertFalse(usesMaxCompletionTokens("not a url", "gpt-5.2"))
    }

    @Test
    fun unpairedCallsAndOrphanResultsArePreservedAsText() {
        val msgs = convertToOpenAIMessages(
            "gpt-5.2",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "准备调用",
                    toolCalls = listOf(ToolCall("call_1", "readFile", JsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "orphan", toolName = "bash", result = "已执行输出")
            )
        )
        // 未配对调用不发 tool_calls，但正文留注记；孤立结果转用户文本保留。
        val assistant = msgs.first { it.role == "assistant" }
        assertEquals(null, assistant.tool_calls)
        assertTrue((assistant.content as String).contains("readFile"))
        val orphan = msgs.first { it.role == "user" }
        assertTrue((orphan.content as String).contains("已执行输出"))
        assertTrue(msgs.none { it.role == "tool" })
    }

    @Test
    fun deepSeekReasoningContentIsStrictOnlyWhenToolsArePresent() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        // 带 tools：空思考也必须保留 reasoning_content 字段（即使是空串），否则 DeepSeek 400
        adapter(api).apply { model = "deepseek/deepseek-chat" }.complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "准备调用",
                    toolCalls = listOf(ToolCall("call_1", "readFile", JsonObject(emptyMap()))),
                    reasoning = ""
                ),
                AgentMessage.ToolResultMessage(id = "call_1", toolName = "readFile", result = "内容")
            )
        )
        val withTools = reqSlot.captured.messages.first { it.role == "assistant" }
        assertEquals("", withTools.reasoning_content)

        // 不带 tools：空思考不再强塞空字段，非空思考照常回传
        adapter(api).apply { model = "deepseek/deepseek-chat" }.complete(
            "",
            listOf(AgentMessage.AssistantMessage(content = "答", reasoning = ""))
        )
        assertNull(reqSlot.captured.messages.first { it.role == "assistant" }.reasoning_content)

        adapter(api).apply { model = "deepseek/deepseek-chat" }.complete(
            "",
            listOf(AgentMessage.AssistantMessage(content = "答", reasoning = "旧思考"))
        )
        assertEquals("旧思考", reqSlot.captured.messages.first { it.role == "assistant" }.reasoning_content)
    }

    @Test
    fun complete_orphanToolMessage_preservedAsUserText() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete(
            "",
            listOf(
                AgentMessage.UserMessage(content = "你好"),
                AgentMessage.ToolResultMessage(id = "orphan", toolName = "readFile", result = "无前驱")
            )
        )

        // 孤立 tool 结果不发 role=tool，但转用户文本保留，不静默丢弃
        assertTrue(reqSlot.captured.messages.none { it.role == "tool" })
        assertTrue(
            reqSlot.captured.messages.any {
                it.role == "user" && (it.content as? String)?.contains("无前驱") == true
            }
        )
    }

    @Test
    fun complete_unresolvedToolCall_droppedWithItsResponse() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(
                        ToolCall("c1", "readFile", JsonObject(emptyMap())),
                        ToolCall("c2", "writeFile", JsonObject(emptyMap()))
                    )
                ),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "r1")
            )
        )

        val assistant = reqSlot.captured.messages.first { it.role == "assistant" }
        // 未执行的 c2 被裁剪，c1 保留
        assertEquals(listOf("c1"), assistant.tool_calls?.map { it.id })
        assertEquals(1, reqSlot.captured.messages.count { it.role == "tool" })
    }

    @Test
    fun complete_outOfOrderToolResult_reattachedToCaller() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete(
            "",
            listOf(
                AgentMessage.AssistantMessage(
                    content = "调用",
                    toolCalls = listOf(ToolCall("c1", "list", JsonObject(emptyMap())))
                ),
                AgentMessage.UserMessage(content = "插队消息"),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "list", result = "结果")
            )
        )

        val msgs = reqSlot.captured.messages
        val assistantIdx = msgs.indexOfFirst { it.role == "assistant" }
        // 结果被吸附回 assistant 之后、插队消息之前
        assertEquals("tool", msgs[assistantIdx + 1].role)
        assertEquals("c1", msgs[assistantIdx + 1].tool_call_id)
    }

    @Test
    fun complete_fastModeAddsServiceTier() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        coEvery { api.createChatCompletion(any(), any(), any(), capture(reqSlot)) } returns response()

        adapter(api).complete("", emptyList(), fastMode = true)

        assertEquals("fast", reqSlot.captured.service_tier)
    }

    // ── Responses API ─────────────────────────────────────────────────

    @Test
    fun responsesComplete_buildsInputAndMapsOutput() = runTest {
        val api = api()
        val reqSlot = slot<Map<String, Any?>>()
        coEvery { api.createResponses(any(), any(), any(), capture(reqSlot)) } returns com.google.gson.JsonObject().apply {
            addProperty("status", "completed")
            add("output", com.google.gson.JsonArray().apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("type", "message")
                    add("content", com.google.gson.JsonArray().apply {
                        add(com.google.gson.JsonObject().apply {
                            addProperty("type", "output_text")
                            addProperty("text", "回复内容")
                        })
                    })
                })
                add(com.google.gson.JsonObject().apply {
                    addProperty("type", "function_call")
                    addProperty("call_id", "fc_1")
                    addProperty("name", "readFile")
                    addProperty("arguments", "{\"path\":\"/a\"}")
                })
            })
            add("usage", com.google.gson.JsonObject().apply {
                addProperty("input_tokens", 100)
                addProperty("output_tokens", 50)
                add("input_tokens_details", com.google.gson.JsonObject().apply {
                    addProperty("cached_tokens", 40)
                })
            })
        }

        val adapter = adapter(api).apply { useResponseApi = true }
        val result = adapter.complete(
            "系统提示",
            listOf(AgentMessage.UserMessage(content = "hi")),
            reasoningEffort = "high",
            fastMode = true
        )

        val req = reqSlot.captured
        assertEquals("gpt-4-turbo", req["model"])
        assertEquals("fast", req["service_tier"])
        assertTrue((req["input"] as List<*>).isNotEmpty())
        assertEquals(listOf("reasoning.encrypted_content"), req["include"])
        val reasoning = req["reasoning"] as Map<*, *>
        assertEquals("high", reasoning["effort"])
        assertEquals("auto", reasoning["summary"])

        assertEquals("回复内容", result.content)
        assertEquals(1, result.toolCalls.size)
        assertEquals("fc_1", result.toolCalls[0].id)
        assertEquals("readFile", result.toolCalls[0].name)
        assertEquals(JsonPrimitive("/a"), result.toolCalls[0].arguments["path"])
        assertEquals("tool_calls", result.stopReason) // 响应含 function_call，优先按工具调用结束
        assertEquals(100, result.inputTokens)
        assertEquals(50, result.outputTokens)
        assertEquals(40, result.cachedInputTokens)
    }

    @Test
    fun responsesStream_fastModeAddsServiceTier() = runTest {
        val api = api()
        val reqSlot = slot<Any>()
        every { api.streamResponses(any(), any(), any(), capture(reqSlot), any()) } returns sseCall(
            "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"output\":[]}}"
        )

        adapter(api).apply { useResponseApi = true }
            .completeStream("", emptyList(), fastMode = true).toList()

        assertEquals("fast", (reqSlot.captured as Map<*, *>)["service_tier"])
    }

    @Test
    fun responsesStream_finalReasoningIsBackfilledForPersistence() = runTest {
        val api = api()
        // 上游只把思考放在终止事件的 output 里、没发 reasoning 增量时，
        // 落库链路依赖 ReasoningDelta，必须由终止事件兜底补发。
        every { api.streamResponses(any(), any(), any(), any(), any()) } returns sseCall(
            """data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[{"type":"reasoning","content":null,"summary":[{"type":"summary_text","text":"最终思考"}]},{"type":"message","content":[{"type":"output_text","text":"回答"}]}]}}"""
        )

        val chunks = adapter(api).apply { useResponseApi = true }
            .completeStream("", emptyList()).toList()

        val streamedReasoning = chunks.filterIsInstance<AIStreamChunk.ReasoningDelta>()
            .joinToString("") { it.text }
        assertEquals("最终思考", streamedReasoning)
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("最终思考", final.response.reasoning)
        assertEquals("回答", final.response.content)
    }

    @Test
    fun responsesComplete_truncated_mapsToLength() = runTest {
        val api = api()
        val reqSlot = slot<Map<String, Any?>>()
        coEvery { api.createResponses(any(), any(), any(), capture(reqSlot)) } returns com.google.gson.JsonObject().apply {
            addProperty("status", "incomplete")
            add("incomplete_details", com.google.gson.JsonObject().apply {
                addProperty("reason", "max_output_tokens")
            })
            add("output", com.google.gson.JsonArray())
        }

        val result = adapter(api).apply { useResponseApi = true }.complete("", emptyList())

        assertEquals("length", result.stopReason)
        assertTrue(!reqSlot.captured.containsKey("service_tier"))
    }

    // ── Chat Completions 流式 ─────────────────────────────────────────

    private fun sseCall(vararg lines: String): Call<ResponseBody> {
        val body = (lines.joinToString("\n") + "\n").toResponseBody(null)
        val call = mockk<Call<ResponseBody>>()
        var canceled = false
        every { call.enqueue(any()) } answers {
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { call.cancel() } answers { canceled = true }
        every { call.isCanceled } answers { canceled }
        return call
    }

    @Test
    fun streamChat_retryKeepsSameHttpContext() = runTest {
        val api = api()
        val contexts = mutableListOf<AgentHttpRequestContext?>()
        var attempts = 0
        every {
            api.streamChatCompletion(any(), any(), any(), any(), captureNullable(contexts))
        } answers {
            attempts += 1
            if (attempts == 1) throw java.io.IOException("boom")
            sseCall(
                "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}",
                "data: [DONE]"
            )
        }
        val context = AgentHttpRequestContext(
            runId = "run-1",
            sessionId = "session-1",
            scope = "main",
            agentName = null,
            mode = "BUILD",
            requestId = "request-1"
        )

        adapter(api).apply { maxNetworkRetries = 1 }
            .completeStream("", emptyList(), httpContext = context).toList()

        assertEquals(2, attempts)
        assertEquals(2, contexts.size)
        assertSame(context, contexts[0])
        assertSame(context, contexts[1])
    }

    @Test
    fun streamChat_fastModeAddsServiceTier() = runTest {
        val api = api()
        val reqSlot = slot<ChatCompletionRequest>()
        every { api.streamChatCompletion(any(), any(), any(), capture(reqSlot), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}",
            "data: [DONE]"
        )

        adapter(api).completeStream("", emptyList(), fastMode = true).toList()

        assertEquals("fast", reqSlot.captured.service_tier)
    }

    @Test
    fun streamChat_collectsTextAndFinal() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"你\"},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"好\"},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}",
            "data: {\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":6,\"prompt_tokens_details\":{\"cached_tokens\":4}}}",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val text = chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("你好", text)
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("你好", final.response.content)
        assertEquals("stop", final.response.stopReason)
        assertEquals(12, final.response.inputTokens)
        assertEquals(6, final.response.outputTokens)
        assertEquals(4, final.response.cachedInputTokens)
    }

    @Test
    fun streamChat_assemblesStreamedToolCallFragments() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"readFile\",\"arguments\":\"{\\\"pat\"}}]},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"h\\\":\\\"/a\\\"}\"}}]},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals(1, final.response.toolCalls.size)
        assertEquals("call_1", final.response.toolCalls[0].id)
        assertEquals("readFile", final.response.toolCalls[0].name)
        val args = final.response.toolCalls[0].arguments
        assertTrue(args.containsKey("path"))
        assertEquals(JsonPrimitive("/a"), args["path"])
        assertEquals("tool_calls", final.response.stopReason)
    }

    @Test
    fun streamChat_accumulatesImagesFromDelta() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"images\":[{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,iVBORw0KGgo=\"},\"index\":0}],\"role\":\"assistant\"},\"finish_reason\":null}]}",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals(1, final.response.images.size)
        assertEquals("image/png", final.response.images.single().mimeType)
        assertEquals("iVBORw0KGgo=", final.response.images.single().base64Data)
    }

    @Test
    fun streamChat_budgetExceeded_abortsWithoutFinal() = runTest {
        val api = api()
        val content = "x".repeat(MAX_STREAM_CHARS / 2 + 1)
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"$content\"}}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"$content\"}}]}",
            "data: [DONE]"
        )
        val chunks = mutableListOf<AIStreamChunk>()
        try {
            adapter(api).apply { maxNetworkRetries = 0 }
                .completeStream("", emptyList()).toList(chunks)
            org.junit.Assert.fail("Expected response_too_large")
        } catch (e: StreamApiException) {
            assertEquals("response_too_large", e.code)
            assertTrue(chunks.none { it is AIStreamChunk.Final })
        }
    }

    @Test
    fun streamChat_midStreamError_doesNotAbortWholeStream() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"前\"},\"finish_reason\":null}]}",
            "data: {\"bogus\": true}", // 无 choices → 跳过
            "data: {\"choices\":[{\"delta\":{\"content\":\"后\"},\"finish_reason\":\"stop\"}]}",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val text = chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("前后", text)
    }

    @Test
    fun complete_penaltyUnsupported_correctsOnceAndLearnsAcrossCalls() = runTest {
        PenaltyLearning.clear()
        try {
            val api = api()
            val requests = mutableListOf<ChatCompletionRequest>()
            coEvery { api.createChatCompletion(any(), any(), any(), capture(requests)) } answers {
                if (requests.size == 1) {
                    throw HttpException(
                        Response.error<Any>(
                            400,
                            """{"error":{"message":"invalid presence_penalty: only 0 is allowed","type":"invalid_request_error","param":"presence_penalty"}}"""
                                .toResponseBody(null)
                        )
                    )
                }
                response()
            }
            val adapter = adapter(api).apply {
                providerId = "penalty-provider"
                model = "reasoning-model-x"
            }
            // 非流式纠正：首发带惩罚参数撞 400，整组不下发重发一次成功。
            val result = adapter.complete("", emptyList())
            assertEquals("ok", result.content)
            assertEquals(2, requests.size)
            assertTrue(requests[0].presence_penalty != null)
            assertNull(requests[1].presence_penalty)
            assertNull(requests[1].frequency_penalty)
            // 跨轮学习：下一次调用首发就不再带惩罚参数，不再撞 400。
            adapter.complete("", emptyList())
            assertEquals(3, requests.size)
            assertNull(requests[2].presence_penalty)
        } finally {
            PenaltyLearning.clear()
        }
    }

    @Test
    fun complete_penaltyUnsupported_retriesZeroDoesNotResendButLearns() = runTest {
        PenaltyLearning.clear()
        try {
            val api = api()
            var calls = 0
            coEvery { api.createChatCompletion(any(), any(), any(), any()) } answers {
                calls++
                throw HttpException(
                    Response.error<Any>(
                        400,
                        """{"error":{"message":"invalid presence_penalty: only 0 is allowed","type":"invalid_request_error","param":"presence_penalty"}}"""
                            .toResponseBody(null)
                    )
                )
            }
            val adapter = adapter(api).apply {
                providerId = "penalty-provider-zero"
                model = "reasoning-model-y"
                maxNetworkRetries = 0
            }
            try {
                adapter.complete("", emptyList())
                org.junit.Assert.fail("Expected penalty error")
            } catch (_: Exception) {
                // 重试 0 语义统一：纠正也不自动重发，但已学习供下次首发。
                assertEquals(1, calls)
                assertTrue(
                    PenaltyLearning.shouldDisable(
                        "penalty-provider-zero", adapter.baseUrl, "reasoning-model-y"
                    )
                )
            }
        } finally {
            PenaltyLearning.clear()
        }
    }

    @Test
    fun systemRole_onlyOSeriesAndGpt5UseDeveloper() {
        val api = api()
        // o 系列 / gpt-5（含带命名空间）→ developer
        for (model in listOf("o1", "o3-mini", "o4-mini", "openai/o3", "openrouter/openai/o4-mini",
            "gpt-5", "gpt-5.2", "openai/gpt-5-mini", "O3-Mini")) {
            assertEquals(model, "developer", adapter(api).apply { this.model = model }.systemRoleForModel())
        }
        // 以 o 开头但非 o 系列、带命名空间的非推理模型 → system，不能误判
        for (model in listOf("gpt-4-turbo", "gpt-4o", "openai/gpt-4o", "ollama/llama3",
            "openrouter/deepseek/deepseek-chat", "omni-moderation-latest", "o", "deepseek-chat")) {
            assertEquals(model, "system", adapter(api).apply { this.model = model }.systemRoleForModel())
        }
    }

    @Test
    fun streamChat_finishReasonWithoutDelta_keepsTruncationReason() = runTest {
        val api = api()
        // 终止 chunk 只有 finish_reason、没有 delta（或 delta 为 null）：截断原因不能丢。
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            """data: {"choices":[{"delta":{"content":"半截"},"finish_reason":null}]}""",
            """data: {"choices":[{"finish_reason":"length"}],"usage":{"prompt_tokens":7,"completion_tokens":3}}""",
            "data: [DONE]"
        )

        val final = adapter(api).completeStream("", emptyList()).toList()
            .filterIsInstance<AIStreamChunk.Final>().single()

        assertEquals("半截", final.response.content)
        assertEquals("length", final.response.stopReason)
        assertEquals(7, final.response.inputTokens)
        assertEquals(3, final.response.outputTokens)
    }

    @Test
    fun streamChat_finishReasonWithNullDelta_keepsTruncationReason() = runTest {
        val api = api()
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            """data: {"choices":[{"delta":{"content":"x"},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":null,"finish_reason":"content_filter"}]}""",
            "data: [DONE]"
        )

        val final = adapter(api).completeStream("", emptyList()).toList()
            .filterIsInstance<AIStreamChunk.Final>().single()

        assertEquals("content_filter", final.response.stopReason)
    }

    @Test
    fun streamChat_arrayContentAndObjectArguments_keepsToolCall() = runTest {
        val api = api()
        // content 是 parts 数组、arguments 是对象：整行不能被跳过，tool_calls 必须保留；
        // 同一 arguments 对象快照重复发一次也不能拼成非法 JSON。
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            """data: {"choices":[{"delta":{"content":[{"type":"text","text":"调用"},{"type":"output_text","text":"中"},{"type":"image_url","image_url":{"url":"data:image/png;base64,iVBORw0KGgo="}}],"reasoning_content":[{"type":"thinking","thinking":"想一下"}],"tool_calls":[{"index":0,"id":"call_1","function":{"name":"readFile","arguments":{"path":"/a","count":2}}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":{"path":"/a","count":2}}}]},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val text = chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("调用中", text)
        assertTrue(!text.contains("iVBORw0KGgo"))
        val reasoning = chunks.filterIsInstance<AIStreamChunk.ReasoningDelta>().joinToString("") { it.text }
        assertEquals("想一下", reasoning)
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("调用中", final.response.content)
        assertEquals(1, final.response.toolCalls.size)
        assertEquals("call_1", final.response.toolCalls[0].id)
        assertEquals("readFile", final.response.toolCalls[0].name)
        assertEquals(JsonPrimitive("/a"), final.response.toolCalls[0].arguments["path"])
        assertEquals(JsonPrimitive(2), final.response.toolCalls[0].arguments["count"])
        assertEquals("tool_calls", final.response.stopReason)
    }

    @Test
    fun streamChat_toolNameAndIdFragments_areConcatenated() = runTest {
        val api = api()
        // id/name 切成片段逐 chunk 发：必须拼接，不能被后一片段覆盖。
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_","function":{"name":"read","arguments":"{\"pat"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"42","function":{"name":"File","arguments":"h\":\"/a\"}"}}]},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]"
        )

        val chunks = adapter(api).completeStream("", emptyList()).toList()

        val declared = chunks.filterIsInstance<AIStreamChunk.ToolCallDeclared>().map { it.name }
        assertEquals("readFile", declared.last())
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals(1, final.response.toolCalls.size)
        assertEquals("call_42", final.response.toolCalls[0].id)
        assertEquals("readFile", final.response.toolCalls[0].name)
        assertEquals(JsonPrimitive("/a"), final.response.toolCalls[0].arguments["path"])
    }

    @Test
    fun streamChat_repeatedFullToolNameAndId_notDuplicated() = runTest {
        val api = api()
        // 每 chunk 重复发完整 id/name（及空片段）：不能拼接成 call_1call_1 / readFilereadFile。
        every { api.streamChatCompletion(any(), any(), any(), any(), any()) } returns sseCall(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"readFile","arguments":"{\"path\":"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"readFile","arguments":"\"/a\"}"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"name":"","arguments":""}}]},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]"
        )

        val final = adapter(api).completeStream("", emptyList()).toList()
            .filterIsInstance<AIStreamChunk.Final>().single()

        assertEquals(1, final.response.toolCalls.size)
        assertEquals("call_1", final.response.toolCalls[0].id)
        assertEquals("readFile", final.response.toolCalls[0].name)
        assertEquals(JsonPrimitive("/a"), final.response.toolCalls[0].arguments["path"])
    }

    @Test
    fun mergeToolCallFragment_handlesCumulativeAndEmptyFragments() {
        assertEquals("call_1", mergeOpenAIToolCallFragment("", "call_1"))
        assertEquals("call_42", mergeOpenAIToolCallFragment("call_", "42"))
        assertEquals("readFile", mergeOpenAIToolCallFragment("read", "readFile")) // 累计值
        assertEquals("readFile", mergeOpenAIToolCallFragment("readFile", "readFile")) // 重复完整值
        assertEquals("readFile", mergeOpenAIToolCallFragment("readFile", ""))
        assertEquals("readFile", mergeOpenAIToolCallFragment("readFile", null))
    }
}