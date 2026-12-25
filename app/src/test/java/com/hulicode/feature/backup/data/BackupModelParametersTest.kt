package com.hulicode.feature.backup.data

import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.backup.domain.ModelParameterDto
import com.hulicode.feature.backup.domain.ProviderDto
import com.hulicode.feature.backup.domain.toParameterDto
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupModelParametersTest {

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun modelParameters_roundTrip_preservesAllFields() {
        val metadata = ModelMetadata(
            id = "gpt-5.1",
            providerId = "openai",
            displayName = "GPT-5.1",
            contextTokens = 400_000,
            inputTokens = 272_000,
            outputTokens = 128_000,
            supportsTools = true,
            supportsVision = true,
            supportsReasoning = true,
            supportsCustomTemperature = true,
            supportsImageOutput = true,
            reasoningLevels = listOf("low", "medium", "high"),
            reasoningCanDisable = true,
            reasoningBudgetMin = 1024,
            reasoningBudgetMax = 32768,
            reasoningDefaultLevel = "high",
            inputCostUsdPerM = 1.25,
            outputCostUsdPerM = 10.0,
            cacheReadCostUsdPerM = 0.13,
            cacheWriteCostUsdPerM = 1.25,
            modelType = ModelMetadata.ModelType.RESPONSES,
            source = ModelMetadata.Source.CUSTOM
        )
        val dto = metadata.toParameterDto("openai:gpt-5.1")
        val restored = dto.toModelMetadata()

        assertEquals("openai:gpt-5.1", dto.key)
        assertEquals(metadata, restored)
    }

    @Test
    fun modelParameters_unknownEnum_fallsBackToDefaults() {
        val dto = ModelParameterDto(
            key = "p:m",
            id = "m",
            modelType = "NOT_A_TYPE",
            source = "NOT_A_SOURCE"
        )
        val restored = dto.toModelMetadata()

        assertEquals(ModelMetadata.ModelType.CHAT, restored.modelType)
        assertEquals(ModelMetadata.Source.INFERRED, restored.source)
    }

    @Test
    fun providerDto_strippedSecrets_keepsExistingKey() {
        mockkStatic("com.hulicode.core.security.KeystoreCipher")
        every { com.hulicode.core.security.KeystoreCipher.encryptString(any()) } answers { it.getArgument<String>(0) }

        val existing = AIProviderEntity(
            id = "p", name = "P", type = "openai", apiKey = "OLD-KEY", baseUrl = "",
            defaultModel = "", models = "", selectedModel = "", isEnabled = true
        )
        val dto = ProviderDto(
            id = "p", name = "P", type = "openai", apiKey = "", baseUrl = "",
            defaultModel = "", secretsStripped = true
        )
        val entity = dto.toEntity(existing)

        assertEquals("OLD-KEY", entity.apiKey)
    }

    @Test
    fun providerDto_includesSecrets_writesNewKey() {
        mockkStatic("com.hulicode.core.security.KeystoreCipher")
        every { com.hulicode.core.security.KeystoreCipher.encryptString(any()) } answers { it.getArgument<String>(0) }

        val dto = ProviderDto(
            id = "p", name = "P", type = "openai", apiKey = "NEW-KEY", baseUrl = "",
            defaultModel = "", secretsStripped = false
        )
        val entity = dto.toEntity()

        assertEquals("NEW-KEY", entity.apiKey)
        assertTrue(entity.apiKey.isNotBlank())
    }
}
