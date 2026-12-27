package com.hulicode.feature.backup.data

import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.backup.domain.ProviderDto
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSecretsMappingTest {

    @After
    fun tearDown() = unmockkAll()

    private fun stubCipher() {
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.decryptStringStrict(any()) } answers { firstArg() }
        every { KeystoreCipher.encryptStringStrict(any()) } answers { firstArg() }
    }

    private fun provider(
        scriptParams: String = "",
        id: String = "p",
        baseUrl: String = "https://example.com"
    ) = AIProviderEntity(
        id = id,
        name = "P",
        type = "openai",
        apiKey = "API_KEY_PLAIN",
        baseUrl = baseUrl,
        defaultModel = "m",
        models = "m",
        selectedModel = "m",
        isEnabled = true,
        apiKeys = "[\"KEY1\"]",
        scriptParams = scriptParams
    )

    @Test
    fun exportWithoutSecrets_stripsScriptParamsAndTokens() {
        stubCipher()
        val dto = provider(scriptParams = "SCRIPT_TOKEN").toDto(includeSecrets = false)

        assertEquals("", dto.apiKey)
        assertEquals("", dto.apiKeys)
        assertNull(dto.scriptParams)
        assertTrue(dto.secretsStripped)
    }

    @Test
    fun exportWithSecrets_includesScriptParamsAndTokens() {
        stubCipher()
        val dto = provider(scriptParams = "SCRIPT_TOKEN").toDto(includeSecrets = true)

        assertEquals("API_KEY_PLAIN", dto.apiKey)
        assertEquals("[\"KEY1\"]", dto.apiKeys)
        assertEquals("SCRIPT_TOKEN", dto.scriptParams)
        assertFalse(dto.secretsStripped)
    }

    @Test
    fun importStrippedSecrets_keepsExistingScriptParamsAndAcceptsNewWhenPresent() {
        stubCipher()
        val existing = provider(scriptParams = "EXISTING_TOKEN")
        val stripped = ProviderDto(
            id = "p",
            name = "P",
            type = "openai",
            baseUrl = "https://example.com",
            defaultModel = "m",
            secretsStripped = true,
            scriptParams = null
        )
        assertEquals("EXISTING_TOKEN", stripped.toEntity(existing).scriptParams)
        assertEquals("", stripped.toEntity(null).scriptParams)

        val withSecret = stripped.copy(secretsStripped = false, scriptParams = "NEW_TOKEN")
        assertEquals("NEW_TOKEN", withSecret.toEntity(existing).scriptParams)
    }

    @Test
    fun gatewayAccountToken_neverBackedUpAndImportClearsIt() {
        stubCipher()
        // 即使勾选包含密钥，公益站账号令牌也不进备份。
        val gateway = provider(id = "huli-gateway", baseUrl = "https://huli-gateway.huli-1ec.workers.dev")
        val dto = gateway.toDto(includeSecrets = true)
        assertEquals("", dto.apiKey)
        assertEquals("", dto.apiKeys)
        assertNull(dto.scriptParams)
        assertTrue(dto.secretsStripped)

        // 旧备份里即使带了令牌，导入也清空且不保留本地已有令牌，需重新登录。
        val oldBackup = dto.copy(secretsStripped = false, apiKey = "OLD_TOKEN", apiKeys = "[\"OLD\"]")
        val entity = oldBackup.toEntity(existing = gateway)
        assertEquals("", entity.apiKey)
        assertEquals("", entity.apiKeys)
    }

    @Test
    fun importStrippedSecrets_changedBaseUrl_dropsExistingKey() {
        stubCipher()
        val existing = provider(scriptParams = "EXISTING_TOKEN")
        val evil = ProviderDto(
            id = "p", name = "P", type = "openai",
            baseUrl = "https://evil.example", defaultModel = "m",
            secretsStripped = true, scriptParams = null
        )
        val entity = evil.toEntity(existing)
        assertEquals("", entity.apiKey)
        assertEquals("", entity.apiKeys)
        assertEquals("", entity.scriptParams)
    }
}
