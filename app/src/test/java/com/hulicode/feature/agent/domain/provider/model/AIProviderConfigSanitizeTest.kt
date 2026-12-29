package com.hulicode.feature.agent.domain.provider.model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AIProviderConfigSanitizeTest {

    private fun config(
        name: String = "OpenAI",
        apiKey: String = "sk-abc",
        baseUrl: String = "https://api.openai.com/",
        models: List<String> = listOf("gpt-4o"),
        selectedModel: String = "gpt-4o",
        defaultModel: String = "gpt-4o",
        customHeaders: Map<String, String> = emptyMap(),
        dashboardScriptPath: String = "",
        proxyHost: String = "",
        proxyUsername: String = "",
        proxyPassword: String = ""
    ) = AIProviderConfig(
        id = "p1",
        name = name,
        type = ProviderType.OPENAI,
        apiKey = apiKey,
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        models = models,
        selectedModel = selectedModel,
        customHeaders = customHeaders,
        dashboardScriptPath = dashboardScriptPath,
        proxyHost = proxyHost,
        proxyUsername = proxyUsername,
        proxyPassword = proxyPassword
    )

    @Test
    fun apiKey_stripsLineBreaksAndSpaces() {
        val sanitized = config(apiKey = " sk-abc\ndef \tghi\r\n").sanitized()

        assertEquals("sk-abcdefghi", sanitized.apiKey)
    }

    @Test
    fun baseUrl_stripsAllWhitespace() {
        val sanitized = config(baseUrl = " https://api.example.com/v1 \n").sanitized()

        assertEquals("https://api.example.com/v1", sanitized.baseUrl)
    }

    @Test
    fun proxyHost_stripsAllWhitespace() {
        val sanitized = config(proxyHost = " 127.0.0.1\n").sanitized()

        assertEquals("127.0.0.1", sanitized.proxyHost)
    }

    @Test
    fun textFields_keepInnerSpacesButDropLineBreaks() {
        val sanitized = config(
            name = " My\nProvider ",
            dashboardScriptPath = " ~/.hulicode/scripts/my panel.py \n",
            proxyUsername = " user name\n",
            proxyPassword = " pa ss\r\n"
        ).sanitized()

        assertEquals("MyProvider", sanitized.name)
        assertEquals("~/.hulicode/scripts/my panel.py", sanitized.dashboardScriptPath)
        assertEquals("user name", sanitized.proxyUsername)
        assertEquals("pa ss", sanitized.proxyPassword)
    }

    @Test
    fun customHeaders_trimKeysStripLineBreaksAndDropEmptyKeys() {
        val sanitized = config().copy(customHeaders = mapOf(
            " User-Agent " to " HuliCode/1.0 (Android)\n",
            "X-Session" to " sk-abc \n",
            "  " to "ignored"
        )).sanitized()

        assertEquals(
            mapOf("User-Agent" to "HuliCode/1.0 (Android)", "X-Session" to "sk-abc"),
            sanitized.customHeaders
        )
    }

    @Test
    fun models_trimmedDeduplicatedAndEmptiesDropped() {
        val sanitized = config(
            models = listOf(" gpt-4o ", "gpt-4o\n", "", "  ", "o3-mini\r"),
            selectedModel = " gpt-4o\n",
            defaultModel = "gpt-4o\r"
        ).sanitized()

        assertEquals(listOf("gpt-4o", "o3-mini"), sanitized.models)
        assertEquals("gpt-4o", sanitized.selectedModel)
        assertEquals("gpt-4o", sanitized.defaultModel)
    }

    @Test
    fun scriptParams_trimKeysStripLineBreaksAndDropEmptyKeys() {
        val sanitized = config().copy(scriptParams = mapOf(
            " ACCOUNT_ID " to "v1\n",
            "SECRET" to " sk-abc \n",
            "  " to "ignored"
        )).sanitized()

        assertEquals(
            mapOf("ACCOUNT_ID" to "v1", "SECRET" to "sk-abc"),
            sanitized.scriptParams
        )
    }

    @Test
    fun maxConcurrentRequests_zeroMeansUnlimitedAndPositiveValuesAreUnbounded() {
        assertEquals(0, config().copy(maxConcurrentRequests = 0).sanitized().maxConcurrentRequests)
        assertEquals(0, config().copy(maxConcurrentRequests = -1).sanitized().maxConcurrentRequests)
        assertEquals(1_000, config().copy(maxConcurrentRequests = 1_000).sanitized().maxConcurrentRequests)
    }

    private fun freeConfig() = config(
        name = "免费模型",
        apiKey = "",
        baseUrl = FREE_PROVIDER_BASE_URL,
        models = listOf(FREE_PROVIDER_MODEL),
        selectedModel = FREE_PROVIDER_MODEL,
        defaultModel = FREE_PROVIDER_MODEL
    ).copy(vendorProfileId = FREE_PROVIDER_PROFILE_ID)

    @Test
    fun pinnedFreeProvider_emptyKeyUsableAndNormalized() {
        val free = freeConfig().copy(
            baseUrl = "$FREE_PROVIDER_BASE_URL/v1/",
            maxConcurrentRequests = 0,
            customHeaders = mapOf(
                "Authorization" to "Bearer smuggled",
                "x-api-key" to "smuggled",
                "User-Agent" to "HuliCode"
            )
        ).sanitized()

        assertTrue(free.isPinnedFreeProvider)
        assertTrue(free.allowsEmptyApiKey)
        assertTrue(free.hasUsableApiKey)
        assertEquals(FREE_PROVIDER_BASE_URL, free.baseUrl)
        assertEquals(FREE_PROVIDER_MAX_CONCURRENT_REQUESTS, free.maxConcurrentRequests)
        assertEquals(mapOf("User-Agent" to "HuliCode"), free.customHeaders)
    }

    @Test
    fun pinnedFreeProvider_deviationRejectsEmptyKey() {
        // 改端点、改模型、换档案、仿冒主机、明文 http 任一偏离都不再放行空 Key。
        assertFalse(freeConfig().copy(baseUrl = "https://example.com").hasUsableApiKey)
        assertFalse(freeConfig().copy(baseUrl = "https://aiapi.huliaiya.icu.evil.com").hasUsableApiKey)
        assertFalse(freeConfig().copy(baseUrl = "http://aiapi.huliaiya.icu").hasUsableApiKey)
        assertFalse(freeConfig().copy(baseUrl = "https://user@aiapi.huliaiya.icu").hasUsableApiKey)
        assertFalse(freeConfig().copy(selectedModel = "other-model").hasUsableApiKey)
        assertFalse(freeConfig().copy(models = listOf(FREE_PROVIDER_MODEL, "other")).hasUsableApiKey)
        assertFalse(freeConfig().copy(vendorProfileId = null).hasUsableApiKey)
        assertFalse(freeConfig().copy(type = ProviderType.ANTHROPIC).hasUsableApiKey)
        // 填了自备 Key 的普通配置不受钉扎影响。
        assertTrue(freeConfig().copy(baseUrl = "https://example.com", apiKey = "sk-own").hasUsableApiKey)
    }

    @Test
    fun legacyHuliGatewayProvider_migratedToFreePresetAndTokenCleared() {
        val legacy = config(
            name = "Huli公益站",
            apiKey = "account-token",
            baseUrl = "https://gateway.huliaiya.icu",
            models = listOf("some-model"),
            selectedModel = "some-model",
            defaultModel = "some-model",
            customHeaders = mapOf("Authorization" to "Bearer account-token")
        ).copy(id = LEGACY_HULI_GATEWAY_PROVIDER_ID)

        val migrated = legacy.sanitized()

        assertEquals(LEGACY_HULI_GATEWAY_PROVIDER_ID, migrated.id)
        assertEquals(FREE_PROVIDER_PROFILE_ID, migrated.vendorProfileId)
        assertEquals(FREE_PROVIDER_BASE_URL, migrated.baseUrl)
        assertEquals(listOf(FREE_PROVIDER_MODEL), migrated.models)
        assertEquals("", migrated.apiKey)
        assertTrue(migrated.customHeaders.isEmpty())
        assertTrue(migrated.hasUsableApiKey)
        // 迁移后的免费条目再填 Key 不会被当旧令牌反复清理。
        assertEquals("sk-paid", migrated.copy(apiKey = "sk-paid").sanitized().apiKey)
    }

    @Test
    fun pinnedFreeProvider_protocolSwitchesCleared() {
        val free = freeConfig().copy(
            useFullUrl = true, useResponseApi = true, useResponseWebSocket = true,
            maxConcurrentRequests = 256
        ).sanitized()
        assertFalse(free.useFullUrl)
        assertFalse(free.useResponseApi)
        assertFalse(free.useResponseWebSocket)
        assertEquals(FREE_PROVIDER_MAX_CONCURRENT_REQUESTS, free.maxConcurrentRequests)
        assertEquals(FREE_PROVIDER_GATE_ID, free.concurrencyGateId())
        assertEquals(FREE_PROVIDER_MAX_CONCURRENT_REQUESTS, free.effectiveMaxConcurrentRequests())
    }

    @Test
    fun modelsEmpty_defaultAndSelectedPreserved() {
        val sanitized = config(models = emptyList()).sanitized()
        assertEquals(listOf("gpt-4o"), sanitized.models)
        assertEquals("gpt-4o", sanitized.defaultModel)
        assertEquals("gpt-4o", sanitized.selectedModel)
        // 默认/选中同空（删最后一个模型）不凭空补模型。
        val empty = config(models = emptyList(), defaultModel = "", selectedModel = "").sanitized()
        assertTrue(empty.models.isEmpty())
    }

    @Test
    fun freeQuotaRequest_selfKeyAndNonExactEndpointNotCounted() {
        assertTrue(isFreeQuotaRequest(FREE_PROVIDER_BASE_URL, FREE_PROVIDER_MODEL))
        assertTrue(isFreeQuotaRequest("$FREE_PROVIDER_BASE_URL:443/v1", FREE_PROVIDER_MODEL))
        assertTrue(
            isFreeQuotaRequest(
                "$FREE_PROVIDER_BASE_URL/v1/chat/completions", FREE_PROVIDER_MODEL
            )
        )
        // 自备 Key 同主机、明文、非 443、userinfo、鉴权头、其它模型都不计数。
        assertFalse(isFreeQuotaRequest(FREE_PROVIDER_BASE_URL, FREE_PROVIDER_MODEL, apiKey = "sk-own"))
        assertFalse(isFreeQuotaRequest("http://aiapi.huliaiya.icu", FREE_PROVIDER_MODEL))
        assertFalse(isFreeQuotaRequest("https://aiapi.huliaiya.icu:8443", FREE_PROVIDER_MODEL))
        assertFalse(isFreeQuotaRequest("https://user@aiapi.huliaiya.icu", FREE_PROVIDER_MODEL))
        assertFalse(
            isFreeQuotaRequest(
                FREE_PROVIDER_BASE_URL, FREE_PROVIDER_MODEL,
                customHeaders = mapOf("Authorization" to "Bearer own")
            )
        )
        assertFalse(isFreeQuotaRequest(FREE_PROVIDER_BASE_URL, "other-model"))
        assertFalse(isFreeQuotaRequest("https://aiapi.huliaiya.icu.evil.com", FREE_PROVIDER_MODEL))
    }

    @Test
    fun freeEntries_shareGateAndSuppressBuiltinWhenDisabledOrBroken() {
        val copyEntry = freeConfig().copy(id = "copy-1", maxConcurrentRequests = 0)
        assertEquals(FREE_PROVIDER_GATE_ID, copyEntry.concurrencyGateId())
        assertEquals(FREE_PROVIDER_MAX_CONCURRENT_REQUESTS, copyEntry.effectiveMaxConcurrentRequests())
        // 停用/改坏的免费档案条目抑制内置注入，不再旁边冒出一份新的。
        assertTrue(freeConfig().copy(isEnabled = false).suppressesBuiltinFreeProvider())
        assertTrue(
            freeConfig().copy(baseUrl = "https://typo.example", selectedModel = "broken")
                .suppressesBuiltinFreeProvider()
        )
        // 改成自备供应商（换档案+换地址）后不再抑制。
        assertFalse(
            freeConfig().copy(vendorProfileId = null, baseUrl = "https://example.com")
                .suppressesBuiltinFreeProvider()
        )
    }

    @Test
    fun pinnedFreeProvider_multiKeyBaseUrlFollowsEnabledEntries() {
        val elsewhere = ProviderKey(value = "sk-own", baseUrl = "https://example.com")
        // 多 Key 关闭时条目不参与发送，不算偏离。
        assertTrue(
            freeConfig().copy(multiKeyEnabled = false, apiKeys = listOf(elsewhere))
                .isPinnedFreeProvider
        )
        // 开启后条目改走别处即不再钉扎。
        assertFalse(
            freeConfig().copy(multiKeyEnabled = true, apiKeys = listOf(elsewhere))
                .isPinnedFreeProvider
        )
    }

    @Test
    fun cleanConfig_unchanged() {
        val clean = config()

        assertEquals(clean, clean.sanitized())
    }
}
