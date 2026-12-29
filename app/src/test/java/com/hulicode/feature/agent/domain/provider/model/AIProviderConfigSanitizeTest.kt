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
        // 旧 id 不豁免：迁移后的免费条目再填 Key 也会被清掉（免费通道无 Key，
        // 无法区分旧令牌与新填 Key，安全优先；自备 Key 请新建普通供应商）。
        assertEquals("", migrated.copy(apiKey = "sk-paid").sanitized().apiKey)
    }

    @Test
    fun aiapiWithPaidKey_paidChannelKeepsKeyAndModels() {
        // aiapi 填 SVIP 等付费 Key：走付费通道多模型，不清 Key、不警告、
        // 不占免费并发 gate、不抑制内置免费条目。
        val paid = freeConfig().copy(
            name = "小狐狸API",
            apiKey = "sk-paid",
            models = listOf(FREE_PROVIDER_MODEL, "other-model"),
            selectedModel = "other-model",
            defaultModel = "other-model",
            maxConcurrentRequests = 0
        ).sanitized()
        assertEquals("sk-paid", paid.apiKey)
        assertEquals(listOf(FREE_PROVIDER_MODEL, "other-model"), paid.models)
        assertEquals(null, paid.vendorProfileId)
        assertFalse(paid.isPinnedFreeProvider)
        assertFalse(paid.isFreeQuotaChannel())
        assertEquals(paid.id, paid.concurrencyGateId())
        assertEquals(0, paid.effectiveMaxConcurrentRequests())
        assertFalse(paid.suppressesBuiltinFreeProvider())
        assertFalse(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = paid.vendorProfileId,
                baseUrl = paid.baseUrl,
                multiKeyEnabled = false,
                apiKey = paid.apiKey,
                apiKeys = emptyList()
            )
        )
        // 自定义档案直填 aiapi + Key 同样保留。
        val custom = paid.copy(vendorProfileId = null).sanitized()
        assertEquals("sk-paid", custom.apiKey)
        assertEquals("other-model", custom.selectedModel)
    }

    @Test
    fun aiapiEmptyKey_stillFreeChannel() {
        val free = freeConfig().sanitized()
        assertTrue(free.isPinnedFreeProvider)
        assertEquals("", free.apiKey)
        assertEquals(FREE_PROVIDER_GATE_ID, free.concurrencyGateId())
        assertTrue(free.suppressesBuiltinFreeProvider())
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

    @Test
    fun legacyTokenInMultiKeyOverrideUrl_migrated() {
        // 主地址已改成普通地址，但多 Key 覆盖地址仍指旧网关：旧令牌仍会外发。
        val legacy = config(apiKey = "", baseUrl = "https://example.com").copy(
            multiKeyEnabled = true,
            apiKeys = listOf(
                ProviderKey("account-token", 1, "https://gateway.huliaiya.icu"),
                ProviderKey("sk-other", 1, "https://example.com")
            )
        )
        val migrated = legacy.sanitized()
        assertEquals(FREE_PROVIDER_BASE_URL, migrated.baseUrl)
        assertEquals("", migrated.apiKey)
        assertTrue(migrated.apiKeys.isEmpty())
        assertFalse(migrated.multiKeyEnabled)
    }

    @Test
    fun legacyTokenOnlyInUrlUserinfoOrQuery_migrated() {
        // apiKey 列为空，令牌只藏在 URL userinfo / 查询参数里。
        val userinfo = config(
            apiKey = "",
            baseUrl = "https://user:account-token@gateway.huliaiya.icu"
        ).sanitized()
        assertEquals(FREE_PROVIDER_BASE_URL, userinfo.baseUrl)
        val query = config(
            apiKey = "",
            baseUrl = "https://huli-gateway.huli-1ec.workers.dev/v1?access_token=account-token"
        ).sanitized()
        assertEquals(FREE_PROVIDER_BASE_URL, query.baseUrl)
        // 普通查询参数不算令牌，不误伤。
        assertFalse(urlHasEmbeddedCredential("https://example.com/v1?version=2"))
        assertTrue(urlHasEmbeddedCredential("https://example.com/v1?api_key=sk-x"))
        assertTrue(urlHasEmbeddedCredential("https://user:pass@example.com"))
    }

    @Test
    fun legacyIdWithFreeProfileAndFreeUrl_tokenStillCleared() {
        // 部分迁移形态：旧 id + hulicode 档案 + 免费地址 + 旧令牌，不得豁免。
        val partial = freeConfig().copy(
            id = LEGACY_HULI_GATEWAY_PROVIDER_ID,
            apiKey = "account-token",
            dashboardScriptPath = "/tmp/panel.py",
            scriptParams = mapOf("token" to "account-token"),
            proxyEnabled = true,
            proxyHost = "proxy.example.com",
            proxyPort = 8080,
            proxyUsername = "account",
            proxyPassword = "account-token"
        ).sanitized()
        assertEquals("", partial.apiKey)
        assertEquals("", partial.dashboardScriptPath)
        assertTrue(partial.scriptParams.isEmpty())
        assertFalse(partial.proxyEnabled)
        assertEquals("", partial.proxyHost)
        assertEquals("", partial.proxyUsername)
        assertEquals("", partial.proxyPassword)
    }

    @Test
    fun authHeaderVariantsAndApiKeyPlaceholder_stripped_nonAuthKept() {
        val free = freeConfig().copy(
            apiKey = "account-token",
            customHeaders = mapOf(
                "X-Auth-Token" to "account-token",
                "auth-token" to "account-token",
                "Private-Token" to "account-token",
                "X-Custom" to "Bearer {{API_KEY}}",
                "X-Other" to "{{PROVIDER_API_KEY}}",
                "X-Token-Count" to "3",
                "User-Agent" to "HuliCode"
            ),
            scriptParams = mapOf("k" to "v"),
            dashboardScriptPath = "/tmp/panel.py"
        ).sanitized()
        assertEquals(
            mapOf("X-Token-Count" to "3", "User-Agent" to "HuliCode"),
            free.customHeaders
        )
        // 免费条目 Key/脚本参数/面板脚本一并清。
        assertEquals("", free.apiKey)
        assertTrue(free.scriptParams.isEmpty())
        assertEquals("", free.dashboardScriptPath)
    }

    @Test
    fun freeUrlWithQueryToken_normalizedAndCleared() {
        val free = freeConfig().copy(
            baseUrl = "https://aiapi.huliaiya.icu/v1?token=account-token",
            apiKey = "account-token"
        ).sanitized()
        assertEquals(FREE_PROVIDER_BASE_URL, free.baseUrl)
        assertEquals("", free.apiKey)
        assertTrue(free.hasUsableApiKey)
    }

    @Test
    fun providerKeyBaseUrlsFromStorage_parsesOverrides() {
        assertEquals(
            listOf("https://gateway.huliaiya.icu", "https://example.com"),
            providerKeyBaseUrlsFromStorage(
                "k1|1|https://gateway.huliaiya.icu\nk2|2\nk3|1|https://example.com"
            )
        )
    }
}
