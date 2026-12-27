package com.hulicode.feature.settings.data.remote

import com.hulicode.feature.agent.domain.provider.model.ProviderType
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelMetadataServiceTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun parse(raw: String): List<String> =
        ModelMetadataService.parseReasoningOptions(json.parseToJsonElement(raw))

    @Test
    fun effortType_extractsValues() {
        assertEquals(
            listOf("none", "low", "medium", "high", "xhigh", "max"),
            parse("""[{"type":"effort","values":["none","low","medium","high","xhigh","max"]}]""")
        )
    }

    @Test
    fun mixedToggleThenEffort_extractsEffort() {
        assertEquals(
            listOf("low", "medium", "high", "xhigh", "max"),
            parse("""[{"type":"toggle"},{"type":"effort","values":["low","medium","high","xhigh","max"]}]""")
        )
    }

    @Test
    fun toggleOnly_returnsEmpty() {
        assertEquals(emptyList<String>(), parse("""[{"type":"toggle"}]"""))
    }

    @Test
    fun budgetTokens_returnsEmpty() {
        assertEquals(emptyList<String>(), parse("""[{"type":"budget_tokens","min":1024}]"""))
    }

    @Test
    fun emptyArray_returnsEmpty() {
        assertEquals(emptyList<String>(), parse("""[]"""))
    }

    @Test
    fun nullJson_returnsEmpty() {
        assertEquals(emptyList<String>(), parse("""null"""))
    }

    // ---- 模型 id 匹配：原名精确 → 忽略大小写 → 兜底剥 vendor 前缀 ----

    private val catalog = ModelMetadataService.parseCatalog(
        json.parseToJsonElement(
            """
            {
              "openrouter": {
                "models": {
                  "z-ai/glm-5.3-flash": {"id": "z-ai/glm-5.3-flash"},
                  "glm-5.3": {"id": "glm-5.3"},
                  "priority-model": {"id": "priority-model"},
                  "priority-model-preview": {"id": "priority-model-preview"},
                  "relay-model": {"id": "relay-model"},
                  "deepseek-v4.1-flash-1214": {
                    "id": "deepseek-v4.1-flash-1214",
                    "limit": {"context": 1000000, "output": 393216}
                  }
                }
              },
              "zhipuai": {
                "models": {
                  "glm-5.3-flash": {"id": "glm-5.3-flash"},
                  "glm-5.3": {"id": "glm-5.3"},
                  "zai-org/GLM-5.3-Flash": {"id": "zai-org/GLM-5.3-Flash"},
                  "priority-model-high": {"id": "priority-model-high"},
                  "relay-model-channel": {"id": "relay-model-channel"},
                  "relay-model-preview-channel": {"id": "relay-model-preview-channel"}
                }
              },
              "some-relay": {
                "models": {
                  "myrelay/glm-5.3-flash": {"id": "myrelay/glm-5.3-flash"}
                }
              }
            }
            """.trimIndent()
        )
    )

    private fun matchedProvider(modelId: String, type: ProviderType = ProviderType.OPENAI): String? =
        ModelMetadataService.findMetadata(catalog, type, modelId)?.providerId

    @Test
    fun bareId_fallsBackToAnyProvider() {
        assertEquals("zhipuai", matchedProvider("glm-5.3-flash"))
    }

    @Test
    fun preferredProvider_winsOverCatalogOrder() {
        assertEquals("openrouter", matchedProvider("glm-5.3"))
    }

    @Test
    fun providerTypeMismatch_stillMatchesAnyProvider() {
        assertEquals("zhipuai", matchedProvider("glm-5.3-flash", ProviderType.ANTHROPIC))
    }

    @Test
    fun idCaseDiffersFromCatalog_stillMatches() {
        assertEquals("zhipuai", matchedProvider("GLM-5.3-Flash"))
    }

    @Test
    fun knownVendorPrefixedId_matchesExactEntry() {
        assertEquals("openrouter", matchedProvider("z-ai/glm-5.3-flash"))
        assertEquals("zhipuai", matchedProvider("zai-org/GLM-5.3-Flash"))
    }

    @Test
    fun knownVendorPrefixedId_ignoresCase() {
        assertEquals("openrouter", matchedProvider("Z-AI/GLM-5.3-Flash"))
        assertEquals("zhipuai", matchedProvider("zai-org/glm-5.3-flash"))
    }

    @Test
    fun unknownVendorPrefix_fallsBackToStrippedId() {
        assertEquals("zhipuai", matchedProvider("other-relay/glm-5.3-flash"))
    }

    @Test
    fun unknownVendorPrefix_stripsOneLayerAtATime() {
        assertEquals("zhipuai", matchedProvider("a/b/glm-5.3-flash"))
    }

    @Test
    fun matchedId_isNotReplacedByStrippedFallback() {
        assertEquals("some-relay", matchedProvider("myrelay/glm-5.3-flash"))
    }

    @Test
    fun modelsPrefix_isStrippedIgnoringCase() {
        assertEquals("zhipuai", matchedProvider("models/glm-5.3-flash"))
        assertEquals("zhipuai", matchedProvider("Models/GLM-5.3-Flash"))
    }

    @Test
    fun suffixStripping_ignoresCase() {
        assertEquals("zhipuai", matchedProvider("glm-5.3-flash-high"))
        assertEquals("zhipuai", matchedProvider("GLM-5.3-Flash-High"))
    }

    @Test
    fun fullNameExact_winsOverPreferredProviderSuffixMatch() {
        assertEquals("zhipuai", matchedProvider("priority-model-high"))
    }

    @Test
    fun fullNameIgnoringCase_winsOverExactSuffixMatch() {
        assertEquals("zhipuai", matchedProvider("priority-model-HIGH"))
    }

    @Test
    fun fullNameIgnoringCase_winsOverCaseInsensitiveSuffixMatch() {
        assertEquals("zhipuai", matchedProvider("PRIORITY-MODEL-HIGH"))
    }

    @Test
    fun unknownSuffix_stripsLastSegmentOnce() {
        assertEquals("openrouter", matchedProvider("glm-5.3-custom"))
        assertEquals("openrouter", matchedProvider("GLM-5.3-Custom"))
        assertEquals("openrouter", matchedProvider("other-relay/glm-5.3-custom"))
    }

    @Test
    fun unknownSuffix_doesNotRepeatedlyShortenName() {
        assertNull(matchedProvider("glm-5.3-custom-channel"))
    }

    @Test
    fun unknownSuffix_doesNotApplyKnownSuffixStrippingAfterFallback() {
        assertNull(matchedProvider("priority-model-thinking-channel"))
    }

    @Test
    fun vendorExactMatch_winsOverUnknownSuffixFallback() {
        assertEquals("zhipuai", matchedProvider("relay/relay-model-channel"))
    }

    @Test
    fun knownSuffixMatch_winsOverUnknownSuffixFallback() {
        assertEquals("zhipuai", matchedProvider("relay-model-channel-preview"))
    }

    @Test
    fun knownSuffixMatchAfterVendorStripping_winsOverUnknownSuffixFallback() {
        assertEquals("openrouter", matchedProvider("relay/priority-model-preview-high"))
    }

    @Test
    fun fallbackCandidateIgnoringCase_winsOverShorterKnownSuffixMatch() {
        assertEquals("zhipuai", matchedProvider("RELAY-MODEL-PREVIEW-CHANNEL-custom"))
    }

    @Test
    fun relayChannelPrefix_matchesKnownModelAndWindow() {
        val meta = ModelMetadataService.findMetadata(
            catalog,
            ProviderType.OPENAI,
            "bai-deepseek-v4.1-flash-1214"
        )
        assertEquals("deepseek-v4.1-flash-1214", meta?.id)
        assertEquals(1_000_000, meta?.contextTokens)
        assertEquals("openrouter", matchedProvider("bu-deepseek-v4.1-flash-1214"))
    }

    @Test
    fun relayChannelPrefix_thenSuffixStripping() {
        // 渠道前缀剥离后继续剥已知后缀：能力档、预览后缀都应命中基础模型
        assertEquals("zhipuai", matchedProvider("bai-glm-5.3-flash-high"))
        assertEquals("zhipuai", matchedProvider("BAI-GLM-5.3-Flash-High"))
        val meta = ModelMetadataService.findMetadata(
            catalog,
            ProviderType.OPENAI,
            "bai-deepseek-v4.1-flash-1214-preview"
        )
        assertEquals("deepseek-v4.1-flash-1214", meta?.id)
        assertEquals(1_000_000, meta?.contextTokens)
        // vendor 前缀 + 渠道前缀 + 后缀叠加同样命中
        assertEquals("zhipuai", matchedProvider("relay/bai-glm-5.3-flash-high"))
    }

    @Test
    fun unrelatedId_returnsNull() {
        assertNull(matchedProvider("glm5.3flash"))
    }

    @Test
    fun providerPrefixDateVersionAndColonSuffix_matchBaseModel() {
        val local = ModelMetadataService.parseCatalog(
            json.parseToJsonElement(
                """
                {
                  "anthropic": {
                    "models": {
                      "claude-3-5-sonnet-20241022": {
                        "id": "claude-3-5-sonnet-20241022",
                        "limit": {"context": 200000, "output": 64000}
                      }
                    }
                  }
                }
                """.trimIndent()
            )
        )
        assertEquals(
            "claude-3-5-sonnet-20241022",
            ModelMetadataService.findMetadata(local, ProviderType.ANTHROPIC, "us.anthropic.claude-3-5-sonnet-20241022-v2:0")?.id
        )
        assertEquals(
            "claude-3-5-sonnet-20241022",
            ModelMetadataService.findMetadata(local, ProviderType.ANTHROPIC, "openrouter:anthropic/claude-3-5-sonnet-20241022:free")?.id
        )
    }

    @Test
    fun modelWithoutInputLimit_fallsBackToContextWindow() {
        val local = ModelMetadataService.parseCatalog(
            json.parseToJsonElement(
                """
                {
                  "anthropic": {
                    "models": {
                      "claude-sonnet-test": {
                        "id": "claude-sonnet-test",
                        "limit": {"context": 200000, "output": 64000}
                      }
                    }
                  }
                }
                """.trimIndent()
            )
        )
        val meta = ModelMetadataService.findMetadata(local, ProviderType.ANTHROPIC, "claude-sonnet-test")
        assertEquals(200000, meta?.contextTokens)
        assertEquals(200000, meta?.inputTokens)
        assertEquals(64000, meta?.outputTokens)
    }
}
