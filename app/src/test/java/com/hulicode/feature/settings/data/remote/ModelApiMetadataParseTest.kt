package com.hulicode.feature.settings.data.remote

import com.hulicode.feature.agent.domain.provider.model.ProviderType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 添加模型自动填充：供应商 /models 配置解析（窗口/能力/档位/价格）。 */
class ModelApiMetadataParseTest {

    private fun parse(json: String, type: ProviderType = ProviderType.OPENAI) =
        parseApiModelMetadata(
            Json.parseToJsonElement(json).jsonObject["data"]!!.jsonArray,
            type
        )

    @Test
    fun `OpenRouter 格式解析窗口能力与价格`() {
        val meta = parse(
            """
            {"data":[{
              "id":"vendor/model-x","name":"Model X",
              "context_length":200000,
              "architecture":{"modality":"text+image->text",
                "input_modalities":["text","image"],"output_modalities":["text"]},
              "pricing":{"prompt":"0.000003","completion":"0.000015",
                "input_cache_read":"0.0000003"},
              "top_provider":{"context_length":180000,"max_completion_tokens":64000},
              "supported_parameters":["tools","reasoning","temperature"]
            }]}
            """.trimIndent()
        )["vendor/model-x"]!!
        assertEquals("Model X", meta.displayName)
        assertEquals(200000, meta.contextTokens)
        assertEquals(64000, meta.outputTokens)
        assertTrue(meta.supportsVision)
        assertTrue(meta.supportsTools)
        assertTrue(meta.supportsReasoning)
        assertTrue(meta.supportsCustomTemperature)
        assertEquals(3.0, meta.inputCostUsdPerM!!, 0.001)
        assertEquals(15.0, meta.outputCostUsdPerM!!, 0.001)
        assertEquals(0.3, meta.cacheReadCostUsdPerM!!, 0.001)
    }

    @Test
    fun `通用 capabilities 与思考档位解析`() {
        val meta = parse(
            """
            {"data":[{
              "id":"m1","context_window":128000,"max_input_tokens":100000,
              "max_output_tokens":16000,
              "capabilities":{"vision":true,"tool_calling":true,"reasoning":true},
              "reasoning":{"efforts":["low","medium","high"],"default_effort":"medium"}
            }]}
            """.trimIndent()
        )["m1"]!!
        assertEquals(128000, meta.contextTokens)
        assertEquals(100000, meta.inputTokens)
        assertEquals(16000, meta.outputTokens)
        assertTrue(meta.supportsVision && meta.supportsTools && meta.supportsReasoning)
        assertEquals(listOf("low", "medium", "high"), meta.reasoningLevels)
        assertEquals("medium", meta.reasoningDefaultLevel)
    }

    @Test
    fun `Gemini 格式解析输入输出上限`() {
        val meta = parse(
            """
            {"data":[{
              "name":"models/gemini-x","displayName":"Gemini X",
              "inputTokenLimit":1000000,"outputTokenLimit":65536
            }]}
            """.trimIndent(),
            ProviderType.GEMINI
        )["gemini-x"]!!
        assertEquals("Gemini X", meta.displayName)
        assertEquals(1065536, meta.contextTokens)
        assertEquals(1000000, meta.inputTokens)
        assertEquals(65536, meta.outputTokens)
    }

    @Test
    fun `无任何配置字段的条目不产生元数据`() {
        assertTrue(parse("""{"data":[{"id":"bare"}]}""").isEmpty())
    }
}
