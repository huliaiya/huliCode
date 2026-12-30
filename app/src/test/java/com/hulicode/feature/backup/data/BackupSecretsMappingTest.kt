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
        every { KeystoreCipher.decryptString(any()) } answers { firstArg() }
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
    fun legacyHuliGateway_exportAndImport_neverCarryToken() {
        stubCipher()
        val legacy = provider(
            id = "huli-gateway",
            baseUrl = "https://gateway.huliaiya.icu"
        )
        // 即使勾选包含密钥，旧账号令牌也不导出，条目改写为免费预设。
        val dto = legacy.toDto(includeSecrets = true)
        assertEquals("", dto.apiKey)
        assertEquals("", dto.apiKeys)
        assertEquals("https://aiapi.huliaiya.icu", dto.baseUrl)
        assertEquals("huli-free", dto.defaultModel)
        assertEquals("hulicode", dto.vendorProfileId)

        // 旧备份还原同样不复活令牌，也不保留本地已有 Key。
        val oldBackup = ProviderDto(
            id = "huli-gateway", name = "Huli公益站", type = "OPENAI",
            apiKey = "account-token",
            baseUrl = "https://huli-gateway.huli-1ec.workers.dev",
            defaultModel = "some-model", secretsStripped = false
        )
        val entity = oldBackup.toEntity(legacy)
        assertEquals("", entity.apiKey)
        assertEquals("", entity.apiKeys)
        assertEquals("https://aiapi.huliaiya.icu", entity.baseUrl)
        assertEquals("hulicode", entity.vendorProfileId)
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

    @Test
    fun freeProviderRestore_rawConcurrencyAndProtocolSwitchesCleaned() {
        stubCipher()
        val dto = ProviderDto(
            id = "copy-1", name = "免费模型", type = "OPENAI",
            baseUrl = "https://aiapi.huliaiya.icu", defaultModel = "huli-free",
            models = "[\"huli-free\"]", selectedModel = "huli-free",
            useFullUrl = true, useResponseApi = true, useResponseWebSocket = true,
            maxConcurrentRequests = 256, vendorProfileId = "hulicode",
            secretsStripped = false
        )
        val entity = dto.toEntity(null)
        assertEquals(2, entity.maxConcurrentRequests)
        assertFalse(entity.useFullUrl)
        assertFalse(entity.useResponseApi)
        assertFalse(entity.useResponseWebSocket)

        // 无档案的免费副本（精确同源+免费模型+空 Key）同样清洗，0 不放行不限。
        val copy = dto.copy(id = "copy-2", vendorProfileId = null, maxConcurrentRequests = 0)
        assertEquals(2, copy.toEntity(null).maxConcurrentRequests)

        // 自备 Key 打同一主机、其它模型：普通条目原始并发保留。
        val own = dto.copy(
            id = "own", vendorProfileId = null, apiKey = "sk-own",
            defaultModel = "other", models = "[\"other\"]", selectedModel = "other"
        )
        assertEquals(256, own.toEntity(null).maxConcurrentRequests)
    }

    @Test
    fun freeEntry_exportWithSecrets_neverCarriesKeyOrScriptParams() {
        stubCipher()
        val free = provider(scriptParams = "SCRIPT_TOKEN").copy(
            baseUrl = "https://aiapi.huliaiya.icu/v1?token=account-token",
            defaultModel = "huli-free",
            selectedModel = "huli-free",
            vendorProfileId = "hulicode",
            dashboardScriptPath = "/tmp/panel.py",
            customHeaders = "{\"X-Auth-Token\":\"account-token\",\"User-Agent\":\"HuliCode\"}"
        )
        val dto = free.toDto(includeSecrets = true)
        assertEquals("", dto.apiKey)
        assertEquals("", dto.apiKeys)
        assertNull(dto.scriptParams)
        assertEquals("", dto.dashboardScriptPath)
        assertEquals("https://aiapi.huliaiya.icu", dto.baseUrl)
        assertFalse(dto.customHeaders.orEmpty().contains("account-token"))
        assertTrue(dto.customHeaders.orEmpty().contains("User-Agent"))
    }

    @Test
    fun freeChannelCopy_modelsOnly_exportImportClearsScriptParams() {
        stubCipher()
        // freeChannel=true 而 freeEndpoint=false 的副本：无档案、默认/选中
        // 为空、仅 models 锁定 huli-free、空 Key。导出/恢复同样清脚本参数
        // 与面板脚本，不得借副本形态带出旧令牌。
        val copy = provider(scriptParams = "SCRIPT_TOKEN").copy(
            apiKey = "",
            apiKeys = "",
            baseUrl = "https://aiapi.huliaiya.icu",
            defaultModel = "",
            models = "[\"huli-free\"]",
            selectedModel = "",
            vendorProfileId = null,
            dashboardScriptPath = "/tmp/panel.py"
        )
        val dto = copy.toDto(includeSecrets = true)
        assertNull(dto.scriptParams)
        assertEquals("", dto.dashboardScriptPath)

        val entity = dto.copy(
            scriptParams = "SCRIPT_TOKEN",
            dashboardScriptPath = "/tmp/panel.py",
            secretsStripped = false
        ).toEntity(null)
        assertEquals("", entity.scriptParams)
        assertEquals("", entity.dashboardScriptPath)
    }

    @Test
    fun legacyOverrideUrlAndOldIdFreeProfile_exportImportCleared() {
        stubCipher()
        // 主地址普通、多 Key 覆盖指旧网关。
        val override = provider().copy(
            apiKeys = "account-token|1|https://gateway.huliaiya.icu"
        )
        val dto = override.toDto(includeSecrets = true)
        assertEquals("", dto.apiKey)
        assertEquals("https://aiapi.huliaiya.icu", dto.baseUrl)
        // 旧 id + hulicode 档案 + 免费地址 + 旧令牌：不豁免。
        val partial = ProviderDto(
            id = "huli-gateway", name = "免费模型", type = "OPENAI",
            apiKey = "account-token",
            baseUrl = "https://aiapi.huliaiya.icu",
            defaultModel = "huli-free", selectedModel = "huli-free",
            vendorProfileId = "hulicode", secretsStripped = false,
            scriptParams = "SCRIPT_TOKEN",
            dashboardScriptPath = "/tmp/panel.py",
            proxyEnabled = true, proxyHost = "proxy.example.com",
            proxyPort = 8080, proxyUsername = "account",
            proxyPassword = "account-token"
        )
        val entity = partial.toEntity(null)
        assertEquals("", entity.apiKey)
        assertEquals("", entity.scriptParams)
        assertEquals("", entity.dashboardScriptPath)
        assertFalse(entity.proxyEnabled)
        assertEquals("", entity.proxyUsername)
        assertEquals("", entity.proxyPassword)
    }

    @Test
    fun freeEntry_import_clearsExistingKeyAndScriptParams() {
        stubCipher()
        val existing = provider(scriptParams = "EXISTING_TOKEN").copy(
            baseUrl = "https://aiapi.huliaiya.icu",
            defaultModel = "huli-free", selectedModel = "huli-free",
            vendorProfileId = "hulicode"
        )
        val dto = ProviderDto(
            id = "p", name = "免费模型", type = "OPENAI",
            apiKey = "account-token",
            baseUrl = "https://aiapi.huliaiya.icu",
            defaultModel = "huli-free", selectedModel = "huli-free",
            vendorProfileId = "hulicode", secretsStripped = false,
            scriptParams = "SCRIPT_TOKEN",
            dashboardScriptPath = "/tmp/panel.py"
        )
        val entity = dto.toEntity(existing)
        assertEquals("", entity.apiKey)
        assertEquals("", entity.apiKeys)
        assertEquals("", entity.scriptParams)
        assertEquals("", entity.dashboardScriptPath)
    }

    @Test
    fun legacyIdOnlyNonAuthHeader_notRewritten() {
        stubCipher()
        // 只有非鉴权头、无令牌的旧 id 条目不误伤改写。
        val clean = provider().copy(
            id = "huli-gateway",
            apiKey = "",
            apiKeys = "",
            customHeaders = "{\"User-Agent\":\"HuliCode\"}"
        )
        val dto = clean.toDto(includeSecrets = true)
        assertEquals("https://example.com", dto.baseUrl)
    }
}
