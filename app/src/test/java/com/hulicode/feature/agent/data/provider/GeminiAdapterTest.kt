package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.gemini.GeminiApi
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.provider.AIStreamChunk
import com.hulicode.feature.agent.domain.provider.AgentHttpRequestContext
import com.hulicode.feature.agent.domain.provider.StreamApiException
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject as KxJsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class GeminiAdapterTest {

    /** 捕获上送的请求体，并返回可配置的响应 JSON。 */
    private class FakeApi(var responseJson: String) : GeminiApi {
        var lastRequest: Map<*, *>? = null
        var lastUrl: String? = null
        var streamLines: List<String> = emptyList()
        var streamAttempts: Int = 0

        override suspend fun generateContent(
            url: String,
            apiKey: String?,
            extraHeaders: Map<String, String>,
            request: Any
        ): JsonObject {
            lastUrl = url
            lastRequest = request as Map<*, *>
            return JsonParser.parseString(responseJson).asJsonObject
        }

        override fun streamGenerateContent(
            url: String,
            apiKey: String?,
            extraHeaders: Map<String, String>,
            request: Any,
            httpContext: AgentHttpRequestContext?
        ): Call<ResponseBody> {
            lastUrl = url
            lastRequest = request as Map<*, *>
            streamAttempts++
            return sseCall(streamLines)
        }

        private fun sseCall(lines: List<String>): Call<ResponseBody> {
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

        override suspend fun createInteraction(
            url: String,
            apiKey: String?,
            extraHeaders: Map<String, String>,
            request: Any
        ): JsonObject {
            lastUrl = url
            lastRequest = request as Map<*, *>
            return JsonParser.parseString(responseJson).asJsonObject
        }

        override fun streamInteraction(
            url: String,
            apiKey: String?,
            extraHeaders: Map<String, String>,
            request: Any,
            httpContext: AgentHttpRequestContext?
        ): Call<ResponseBody> = throw UnsupportedOperationException("本测试只覆盖非流式路径")
    }

    private fun textResponse(
        finishReason: String = "STOP",
        candidateTokens: Int = 5,
        thoughtTokens: Int = 0
    ) = """
        {
          "candidates": [{
            "finishReason": "$finishReason",
            "content": {"role": "model", "parts": [{"text": "ok"}]}
          }],
          "usageMetadata": {
            "promptTokenCount": 10,
            "candidatesTokenCount": $candidateTokens,
            "thoughtsTokenCount": $thoughtTokens
          }
        }
    """.trimIndent()

    private fun adapter(api: FakeApi, maxOutput: Int? = null): GeminiAdapter =
        GeminiAdapter(api).apply {
            apiKey = "k"
            maxOutputTokens = maxOutput
        }

    private fun user(text: String) = AgentMessage.UserMessage(content = text)

    @Suppress("UNCHECKED_CAST")
    private fun contents(request: Map<*, *>?): List<Map<*, *>> =
        request?.get("contents") as? List<Map<*, *>> ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun generationConfig(request: Map<*, *>?): Map<*, *> =
        request?.get("generationConfig") as? Map<*, *> ?: emptyMap<Any, Any>()

    @Test
    fun max_output_tokens_and_thinking_config_coexist_in_generation_config() = runTest {
        val api = FakeApi(textResponse())
        // 两者曾各自覆盖式写 generationConfig，只会剩下后写的那个。
        adapter(api, maxOutput = 64000)
            .apply { model = "gemini-3-flash-preview" }
            .complete("sys", listOf(user("hi")), reasoningEffort = "high")

        val config = generationConfig(api.lastRequest)
        assertEquals(64000, config["maxOutputTokens"])
        assertEquals(mapOf("thinkingLevel" to "high", "includeThoughts" to true), config["thinkingConfig"])
    }

    @Test
    fun budgetZero_omits_includeThoughts() = runTest {
        val api = FakeApi(textResponse())
        // Gemini 拒绝 thinkingBudget=0 与 includeThoughts=true 同发（invalid argument），
        // 关闭思考的 2.5 系模型必须只发预算。
        adapter(api)
            .apply { model = "gemini-2.5-flash" }
            .complete("sys", listOf(user("hi")), reasoningEffort = "none")

        val config = generationConfig(api.lastRequest)
        assertEquals(mapOf("thinkingBudget" to 0), config["thinkingConfig"])
    }

    @Test
    fun max_output_tokens_absent_when_metadata_missing() = runTest {
        val api = FakeApi(textResponse())
        adapter(api, maxOutput = null).complete("sys", listOf(user("hi")))

        assertFalse(generationConfig(api.lastRequest).containsKey("maxOutputTokens"))
    }

    @Test
    fun output_tokens_include_thought_tokens() = runTest {
        val api = FakeApi(textResponse(candidateTokens = 20, thoughtTokens = 30))
        val result = adapter(api).complete("sys", listOf(user("hi")))

        // 思考按输出价计费，只取 candidatesTokenCount 会少算。
        assertEquals(50, result.outputTokens)
        assertEquals(10, result.inputTokens)
    }

    @Test
    fun max_tokens_finish_reason_marks_response_truncated() = runTest {
        val api = FakeApi(textResponse(finishReason = "MAX_TOKENS"))
        val result = adapter(api).complete("sys", listOf(user("hi")))

        assertTrue(result.isTruncated)
        assertFalse(result.isAborted)
    }

    @Test
    fun safety_finish_reason_marks_response_aborted() = runTest {
        val api = FakeApi(textResponse(finishReason = "SAFETY"))
        val result = adapter(api).complete("sys", listOf(user("hi")))

        assertTrue(result.isAborted)
    }

    @Test
    fun function_call_id_is_used_as_tool_call_id() = runTest {
        val api = FakeApi(
            """
            {
              "candidates": [{
                "finishReason": "STOP",
                "content": {"role": "model", "parts": [
                  {"functionCall": {"id": "call-1", "name": "readFile", "args": {"path": "a.txt"}}},
                  {"functionCall": {"id": "call-2", "name": "readFile", "args": {"path": "b.txt"}}}
                ]}
              }]
            }
            """.trimIndent()
        )
        val result = adapter(api).complete("sys", listOf(user("hi")))

        // 都用函数名当 id 时，同名工具的并行调用会互相覆盖结果。
        assertEquals(listOf("call-1", "call-2"), result.toolCalls.map { it.id })
        assertEquals(listOf("readFile", "readFile"), result.toolCalls.map { it.name })
    }

    @Test
    fun function_call_without_id_gets_unique_local_ids_for_same_name_parallel_calls() = runTest {
        val api = FakeApi(
            """
            {
              "candidates": [{
                "finishReason": "STOP",
                "content": {"role": "model", "parts": [
                  {"functionCall": {"name": "readFile", "args": {"path": "a.txt"}}},
                  {"functionCall": {"name": "readFile", "args": {"path": "b.txt"}}}
                ]}
              }]
            }
            """.trimIndent()
        )
        val result = adapter(api).complete("sys", listOf(user("hi")))

        // 无 id 时不能拿工具名当 id：同名并行调用会撞 id、结果互相覆盖。
        val ids = result.toolCalls.map { it.id }
        assertEquals(2, ids.toSet().size)
        assertTrue(ids.all { it.isGeminiLocalToolCallId() })
        assertTrue(ids.none { it == "readFile" })
    }

    @Test
    fun parts_with_signature_are_snapshotted_and_plain_text_is_not() = runTest {
        val withSignature = FakeApi(
            """
            {
              "candidates": [{
                "finishReason": "STOP",
                "content": {"role": "model", "parts": [
                  {"text": "答案", "thoughtSignature": "sig-a"}
                ]}
              }]
            }
            """.trimIndent()
        )
        val signed = adapter(withSignature).complete("sys", listOf(user("hi")))
        assertTrue(signed.thinkingBlocksJson!!.contains("sig-a"))

        val plain = FakeApi(textResponse())
        val unsigned = adapter(plain).complete("sys", listOf(user("hi")))
        // 纯文本轮不需要原样回传，存快照只会让历史正文双写。
        assertNull(unsigned.thinkingBlocksJson)
    }

    @Test
    fun assistant_history_replays_parts_snapshot_verbatim() = runTest {
        val api = FakeApi(textResponse())
        val snapshot = """[{"text":"上轮答案","thoughtSignature":"sig-a"},""" +
            """{"functionCall":{"id":"call-1","name":"readFile","args":{"path":"a.txt"}}}]"""
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "上轮答案",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap()))),
                    thinkingBlocksJson = snapshot
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "body")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        val parts = model["parts"] as com.google.gson.JsonArray
        assertEquals("sig-a", parts[0].asJsonObject.get("thoughtSignature").asString)
        assertEquals("call-1", parts[1].asJsonObject.getAsJsonObject("functionCall").get("id").asString)
    }

    @Test
    fun assistant_history_rebuilds_parts_without_snapshot() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(content = "上轮答案")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val parts = model["parts"] as List<Map<*, *>>
        assertEquals("上轮答案", parts.single()["text"])
    }

    @Test
    fun cross_protocol_snapshot_is_ignored_and_rebuilt() = runTest {
        val api = FakeApi(textResponse())
        val anthropicSnapshot = """[{"type":"thinking","thinking":"上轮思考","signature":"sig-a"}]"""
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(content = "上轮答案", thinkingBlocksJson = anthropicSnapshot)
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val parts = model["parts"] as List<Map<*, *>>
        assertEquals(1, parts.size)
        assertEquals("上轮答案", parts.single()["text"])
    }

    @Test
    fun snapshot_is_abandoned_when_snapshot_call_is_not_in_paired_results() = runTest {
        val api = FakeApi(textResponse())
        val snapshot = """[{"text":"上轮答案","thoughtSignature":"sig-a"},""" +
            """{"functionCall":{"id":"c1","name":"readFile","args":{"path":"a.txt"}}},""" +
            """{"functionCall":{"id":"c2","name":"readFile","args":{"path":"b.txt"}}}]"""
        val args = Json.parseToJsonElement("""{"path":"a.txt"}""").jsonObject
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                // 历史配对已把未获结果的 c2 裁掉，快照内却仍含 c2：不能原样回放失效快照。
                AgentMessage.AssistantMessage(
                    content = "上轮答案",
                    toolCalls = listOf(ToolCall(id = "c1", name = "readFile", arguments = args)),
                    thinkingBlocksJson = snapshot
                ),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "body")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val parts = model["parts"] as List<Map<*, *>>
        assertEquals(2, parts.size)
        assertEquals("上轮答案", parts[0]["text"])
        val functionCall = parts[1]["functionCall"] as Map<*, *>
        assertEquals("c1", functionCall["id"])
        val rebuiltArgs = functionCall["args"] as JsonObject
        assertEquals("a.txt", rebuiltArgs.get("path").asString)
        assertFalse(rebuiltArgs.has("body"))
    }

    @Test
    fun rebuilt_function_call_writes_call_id_and_gson_json_args() = runTest {
        val api = FakeApi(textResponse())
        val args = Json.parseToJsonElement(
            """{"path":"a.txt","lines":[1,2],"options":{"deep":true}}"""
        ).jsonObject
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = args))
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "body")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val parts = model["parts"] as List<Map<*, *>>
        val functionCall = parts.single()["functionCall"] as Map<*, *>
        assertEquals("call-1", functionCall["id"])
        val rebuiltArgs = functionCall["args"] as JsonObject
        assertEquals("a.txt", rebuiltArgs.get("path").asString)
        assertEquals(2, rebuiltArgs.getAsJsonArray("lines").size())
        assertEquals(1, rebuiltArgs.getAsJsonArray("lines").get(0).asInt)
        assertTrue(rebuiltArgs.getAsJsonObject("options").get("deep").asBoolean)
        assertFalse(rebuiltArgs.has("body"))

        val toolTurn = contents(api.lastRequest).last()
        @Suppress("UNCHECKED_CAST")
        val responseParts = toolTurn["parts"] as List<Map<*, *>>
        val functionResponse = responseParts.single()["functionResponse"] as Map<*, *>
        assertEquals("call-1", functionResponse["id"])
    }

    @Test
    fun legacy_rebuild_omits_id_when_fallback_equals_name() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "readFile", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "readFile", toolName = "readFile", result = "body")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val parts = model["parts"] as List<Map<*, *>>
        val functionCall = parts.single()["functionCall"] as Map<*, *>
        assertFalse(functionCall.containsKey("id"))
    }

    @Test
    fun function_response_carries_name_and_call_id() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "body")
            )
        )

        val toolTurn = contents(api.lastRequest).last()
        @Suppress("UNCHECKED_CAST")
        val parts = toolTurn["parts"] as List<Map<*, *>>
        val functionResponse = parts.single()["functionResponse"] as Map<*, *>
        assertEquals("readFile", functionResponse["name"])
        assertEquals("call-1", functionResponse["id"])
    }

    @Test
    fun legacy_function_response_omits_id_when_it_equals_name() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "readFile", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                // 旧数据里 tool 结果的 id 就是函数名，此时不该再发 id。
                AgentMessage.ToolResultMessage(id = "readFile", toolName = "readFile", result = "body")
            )
        )

        val toolTurn = contents(api.lastRequest).last()
        @Suppress("UNCHECKED_CAST")
        val parts = toolTurn["parts"] as List<Map<*, *>>
        val functionResponse = parts.single()["functionResponse"] as Map<*, *>
        assertFalse(functionResponse.containsKey("id"))
    }

    @Test
    fun local_tool_call_ids_are_not_sent_back_in_call_or_response() = runTest {
        val api = FakeApi(textResponse())
        val localId1 = GEMINI_LOCAL_TOOL_CALL_ID_PREFIX + "1"
        val localId2 = GEMINI_LOCAL_TOOL_CALL_ID_PREFIX + "2"
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(
                        ToolCall(id = localId1, name = "readFile", arguments = KxJsonObject(emptyMap())),
                        ToolCall(id = localId2, name = "readFile", arguments = KxJsonObject(emptyMap()))
                    )
                ),
                AgentMessage.ToolResultMessage(id = localId1, toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = localId2, toolName = "readFile", result = "b")
            )
        )

        // 本地伪 id 只用于客户端配对，回传时 functionCall / functionResponse 都不发 id。
        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val modelParts = model["parts"] as List<Map<*, *>>
        assertEquals(2, modelParts.size)
        modelParts.forEach { part ->
            val functionCall = part["functionCall"] as Map<*, *>
            assertEquals("readFile", functionCall["name"])
            assertFalse(functionCall.containsKey("id"))
        }
        val toolTurn = contents(api.lastRequest).last()
        @Suppress("UNCHECKED_CAST")
        val responseParts = toolTurn["parts"] as List<Map<*, *>>
        assertEquals(2, responseParts.size)
        responseParts.forEach { part ->
            val functionResponse = part["functionResponse"] as Map<*, *>
            assertEquals("readFile", functionResponse["name"])
            assertFalse(functionResponse.containsKey("id"))
        }
    }

    @Test
    fun snapshot_without_call_ids_replays_for_local_id_parallel_calls() = runTest {
        val api = FakeApi(textResponse())
        val localId1 = GEMINI_LOCAL_TOOL_CALL_ID_PREFIX + "1"
        val localId2 = GEMINI_LOCAL_TOOL_CALL_ID_PREFIX + "2"
        val snapshot = """[{"text":"上轮答案","thoughtSignature":"sig-a"},""" +
            """{"functionCall":{"name":"readFile","args":{"path":"a.txt"}}},""" +
            """{"functionCall":{"name":"readFile","args":{"path":"b.txt"}}}]"""
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "上轮答案",
                    toolCalls = listOf(
                        ToolCall(id = localId1, name = "readFile", arguments = KxJsonObject(emptyMap())),
                        ToolCall(id = localId2, name = "readFile", arguments = KxJsonObject(emptyMap()))
                    ),
                    thinkingBlocksJson = snapshot
                ),
                AgentMessage.ToolResultMessage(id = localId1, toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = localId2, toolName = "readFile", result = "b")
            )
        )

        // 快照里没有 id、本地配对用伪 id：仍应原样回放快照保住 thoughtSignature，
        // 且回放内容里不出现伪 id。
        val model = contents(api.lastRequest).first { it["role"] == "model" }
        val parts = model["parts"] as com.google.gson.JsonArray
        assertEquals("sig-a", parts[0].asJsonObject.get("thoughtSignature").asString)
        assertFalse(parts[1].asJsonObject.getAsJsonObject("functionCall").has("id"))
        assertFalse(parts[2].asJsonObject.getAsJsonObject("functionCall").has("id"))
        assertFalse(parts.toString().contains(GEMINI_LOCAL_TOOL_CALL_ID_PREFIX))
    }

    @Test
    fun parallel_tool_results_share_one_user_turn() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(
                        ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap())),
                        ToolCall(id = "call-2", name = "readFile", arguments = KxJsonObject(emptyMap()))
                    )
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = "call-2", toolName = "readFile", result = "b")
            )
        )

        // 两个 functionResponse 拆成两轮会被网关判成 tool 结果缺失（HTTP 400）。
        val toolTurns = contents(api.lastRequest).filter { it["role"] == "user" }.drop(1)
        assertEquals(1, toolTurns.size)
        @Suppress("UNCHECKED_CAST")
        val parts = toolTurns.single()["parts"] as List<Map<*, *>>
        assertEquals(
            listOf("call-1", "call-2"),
            parts.map { (it["functionResponse"] as Map<*, *>)["id"] }
        )
    }

    @Test
    fun user_text_after_tool_results_starts_new_turn() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "a"),
                user("继续"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-2", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "call-2", toolName = "readFile", result = "b")
            )
        )

        val userTurns = contents(api.lastRequest).filter { it["role"] == "user" }
        assertEquals(4, userTurns.size)
        @Suppress("UNCHECKED_CAST")
        val lastParts = userTurns.last()["parts"] as List<Map<*, *>>
        assertEquals("call-2", (lastParts.single()["functionResponse"] as Map<*, *>)["id"])
    }

    // ── generateContent 流式 ─────────────────────────────────────────────

    @Test
    fun stream_top_level_error_throws_stream_api_exception_with_mapped_code() = runTest {
        val api = FakeApi(textResponse()).apply {
            streamLines = listOf(
                """data: {"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED"}}"""
            )
        }
        val chunks = mutableListOf<AIStreamChunk>()
        try {
            adapter(api).apply { maxNetworkRetries = 0 }
                .completeStream("sys", listOf(user("hi"))).toList(chunks)
            fail("Expected StreamApiException")
        } catch (e: StreamApiException) {
            // 数字 code 无法被重试/换 Key 分类，必须映射 status；也不能误判断流。
            assertEquals("rate_limit_exceeded", e.code)
            assertTrue(e.message!!.contains("Quota exceeded"))
            assertTrue(chunks.none { it is AIStreamChunk.Final })
        }
        assertEquals(1, api.streamAttempts)
    }

    @Test
    fun stream_prompt_feedback_block_reason_finishes_as_aborted_without_retry() = runTest {
        val api = FakeApi(textResponse()).apply {
            streamLines = listOf(
                """data: {"promptFeedback":{"blockReason":"SAFETY"}}""",
                """data: {"usageMetadata":{"promptTokenCount":7}}"""
            )
        }

        val chunks = adapter(api).apply { maxNetworkRetries = 3 }
            .completeStream("sys", listOf(user("hi"))).toList()

        // 安全拦截是明确终态：正常 Final + isAborted，不能当断流重试。
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("SAFETY", final.response.stopReason)
        assertTrue(final.response.isAborted)
        assertEquals(7, final.response.inputTokens)
        assertTrue(chunks.none { it is AIStreamChunk.Retrying })
        assertEquals(1, api.streamAttempts)
    }

    @Test
    fun stream_usage_after_finish_chunk_is_not_lost() = runTest {
        val api = FakeApi(textResponse()).apply {
            streamLines = listOf(
                """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":1,"candidatesTokenCount":1}}""",
                """data: {"usageMetadata":{"promptTokenCount":11,"candidatesTokenCount":5,"thoughtsTokenCount":3,"cachedContentTokenCount":2}}"""
            )
        }

        val chunks = adapter(api).apply { maxNetworkRetries = 0 }
            .completeStream("sys", listOf(user("hi"))).toList()

        // usage 在 finish 之后的单独 chunk 里，finish 时立刻 break 会把它丢掉。
        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("ok", final.response.content)
        assertEquals("STOP", final.response.stopReason)
        assertEquals(11, final.response.inputTokens)
        assertEquals(8, final.response.outputTokens)
        assertEquals(2, final.response.cachedInputTokens)
    }

    @Test
    fun stream_same_name_tool_calls_without_ids_get_unique_local_ids() = runTest {
        val api = FakeApi(textResponse()).apply {
            streamLines = listOf(
                """data: {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"readFile","args":{"path":"a.txt"}}},{"functionCall":{"name":"readFile","args":{"path":"b.txt"}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3}}"""
            )
        }

        val chunks = adapter(api).apply { maxNetworkRetries = 0 }
            .completeStream("sys", listOf(user("hi"))).toList()

        val final = chunks.filterIsInstance<AIStreamChunk.Final>().single()
        val ids = final.response.toolCalls.map { it.id }
        assertEquals(2, ids.toSet().size)
        assertTrue(ids.all { it.isGeminiLocalToolCallId() })
        // 快照保持服务端原样，不写伪 id。
        assertFalse(final.response.thinkingBlocksJson!!.contains(GEMINI_LOCAL_TOOL_CALL_ID_PREFIX))
    }

    // ── Interactions API（useResponseApi = true）─────────────────────────────

    private fun interactionsAdapter(api: FakeApi, maxOutput: Int? = null): GeminiAdapter =
        adapter(api, maxOutput).apply {
            useResponseApi = true
            baseUrl = "https://generativelanguage.googleapis.com/"
        }

    private fun interactionResponse(status: String = "completed") = """
        {
          "id": "int_1",
          "status": "$status",
          "steps": [{"type": "model_output", "content": [{"type": "text", "text": "ok"}]}],
          "usage": {
            "total_input_tokens": 10,
            "total_output_tokens": 20,
            "total_thought_tokens": 30,
            "total_cached_tokens": 4
          }
        }
    """.trimIndent()

    @Test
    fun interactions_posts_to_the_shared_endpoint_with_model_in_body() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api).complete("sys", listOf(user("hi")))

        // 模型名在请求体里，端点不再带 `models/{model}:generateContent`
        assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions", api.lastUrl)
        assertEquals("gemini-1.5-flash", api.lastRequest?.get("model"))
    }

    @Test
    fun interactions_is_stateless_with_string_system_instruction() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api).complete("你是助手", listOf(user("hi")))

        // 本地 messages 才是唯一事实源，服务端状态会与上下文压缩/重新生成冲突
        assertEquals(false, api.lastRequest?.get("store"))
        assertFalse(api.lastRequest!!.containsKey("previous_interaction_id"))
        // system_instruction 是顶层字符串，不再是 {role, parts} 对象
        assertEquals("你是助手", api.lastRequest?.get("system_instruction"))
    }

    @Test
    fun interactions_generation_config_uses_thinking_level_not_budget() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api, maxOutput = 64000)
            .apply { model = "gemini-3-flash-preview" }
            .complete("sys", listOf(user("hi")), reasoningEffort = "max")

        @Suppress("UNCHECKED_CAST")
        val config = api.lastRequest?.get("generation_config") as Map<*, *>
        assertEquals(64000, config["max_output_tokens"])
        // thinkingBudget 在 Interactions 里不存在；该模型最高只到 high，max 向下取最近档
        assertEquals("high", config["thinking_level"])
        assertFalse(config.containsKey("thinkingConfig"))
        // 不显式要摘要就拿不到可展示的思考文本
        assertEquals("auto", config["thinking_summaries"])
        // Interactions 的 GenerationConfig 里没有 temperature 字段
        assertFalse(config.containsKey("temperature"))
    }

    @Test
    fun interactions_omits_thinking_fields_for_non_thinking_models() = runTest {
        val api = FakeApi(interactionResponse())
        // 不思考的模型（gemma / 图像 / 音乐）上层不会给思考强度，这两个字段一并不发
        interactionsAdapter(api, maxOutput = 8192).complete("sys", listOf(user("hi")))

        @Suppress("UNCHECKED_CAST")
        val config = api.lastRequest?.get("generation_config") as Map<*, *>
        assertFalse(config.containsKey("thinking_level"))
        assertFalse(config.containsKey("thinking_summaries"))
        assertEquals(8192, config["max_output_tokens"])
    }

    @Test
    fun interactions_output_tokens_include_thought_tokens() = runTest {
        val api = FakeApi(interactionResponse())
        val result = interactionsAdapter(api).complete("sys", listOf(user("hi")))

        assertEquals(10, result.inputTokens)
        // total_output_tokens 不含思考，两者相加才是真实输出量
        assertEquals(50, result.outputTokens)
        assertEquals(4, result.cachedInputTokens)
        assertEquals("ok", result.content)
    }

    @Test
    fun interactions_incomplete_status_triggers_continuation() = runTest {
        val api = FakeApi(interactionResponse(status = "incomplete"))
        val result = interactionsAdapter(api).complete("sys", listOf(user("hi")))

        // 撞输出上限的语义从 finishReason=MAX_TOKENS 变成 status=incomplete
        assertTrue(result.isTruncated)
    }

    @Test
    fun interactions_full_url_is_used_verbatim() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api).apply {
            useFullUrl = true
            baseUrl = "https://gw.example.com/gemini/interactions"
        }.complete("sys", listOf(user("hi")))

        assertEquals("https://gw.example.com/gemini/interactions", api.lastUrl)
    }
}
