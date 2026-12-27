package com.hulicode.feature.settings.domain.service

import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HuliGatewayClientTest {

    @Test
    fun normalizeGatewayUrlStripsSlashAndV1Suffix() {
        assertEquals("", HuliGatewayClient.normalizeGatewayUrl(""))
        assertEquals("", HuliGatewayClient.normalizeGatewayUrl("  "))
        assertEquals(
            "https://gateway.example.com",
            HuliGatewayClient.normalizeGatewayUrl(" https://gateway.example.com/ ")
        )
        assertEquals(
            "https://gateway.example.com",
            HuliGatewayClient.normalizeGatewayUrl("https://gateway.example.com/v1")
        )
        assertEquals(
            "https://gateway.example.com",
            HuliGatewayClient.normalizeGatewayUrl("https://gateway.example.com/v1/")
        )
        assertEquals(
            "https://gateway.example.com/api",
            HuliGatewayClient.normalizeGatewayUrl("https://gateway.example.com/api/")
        )
    }

    @Test
    fun isValidGatewayUrlRequiresHttpSchemeAndHost() {
        assertFalse(HuliGatewayClient.isValidGatewayUrl(""))
        assertFalse(HuliGatewayClient.isValidGatewayUrl("gateway.example.com"))
        assertFalse(HuliGatewayClient.isValidGatewayUrl("ftp://gateway.example.com"))
        assertFalse(HuliGatewayClient.isValidGatewayUrl("https://user@gateway.example.com"))
        assertTrue(HuliGatewayClient.isValidGatewayUrl("https://gateway.example.com"))
        assertTrue(HuliGatewayClient.isValidGatewayUrl("http://localhost:8787"))
    }

    @Test
    fun unconfiguredClientReportsNotConfigured() {
        assertFalse(HuliGatewayClient("").isConfigured)
        assertTrue(HuliGatewayClient("https://gateway.example.com/").isConfigured)
        assertEquals(
            "https://gateway.example.com",
            HuliGatewayClient("https://gateway.example.com/v1").gatewayUrl
        )
    }

    @Test
    fun parseSessionReadsTokenAndAccount() {
        val session = HuliGatewayClient.parseSession(
            """
            {
              "token": "tok-123",
              "expires_at": "2027-01-01T00:00:00Z",
              "account": {
                "id": "acc-1",
                "display_name": "huli",
                "email": "huli@example.com",
                "avatar_url": "https://example.com/a.png",
                "provider": "github"
              }
            }
            """.trimIndent()
        )
        assertEquals("tok-123", session.token)
        assertEquals("2027-01-01T00:00:00Z", session.expiresAt)
        assertEquals("acc-1", session.account.id)
        assertEquals("huli", session.account.displayName)
        assertEquals("huli@example.com", session.account.email)
        assertEquals("github", session.account.provider)
    }

    @Test
    fun parseSessionRejectsMissingToken() {
        try {
            HuliGatewayClient.parseSession("""{"account":{"id":"acc-1"}}""")
            fail("缺 token 应抛异常")
        } catch (e: HuliGatewayException) {
            assertEquals("gateway_login_no_token", e.message)
        }
    }

    @Test
    fun parseMeReadsAccountAndQuota() {
        val me = HuliGatewayClient.parseMe(
            """
            {
              "account": {"id": "acc-1", "display_name": "huli", "provider": "email"},
              "quota": {
                "daily_limit": 100,
                "used_today": 7,
                "remaining": 93,
                "reset_at": "2026-12-28T00:00:00+08:00"
              }
            }
            """.trimIndent()
        )
        assertEquals("huli", me.account.displayName)
        assertEquals("", me.account.email)
        assertEquals(100, me.quota?.dailyLimit)
        assertEquals(7, me.quota?.usedToday)
        assertEquals(93, me.quota?.remaining)
        assertEquals("2026-12-28T00:00:00+08:00", me.quota?.resetAt)
    }

    @Test
    fun parseMeToleratesMissingQuota() {
        val me = HuliGatewayClient.parseMe("""{"account":{"id":"acc-1"}}""")
        assertEquals("acc-1", me.account.id)
        assertNull(me.quota)
    }

    @Test
    fun parseModelIdsReadsOpenAiStyleData() {
        val ids = HuliGatewayClient.parseModelIds(
            """{"data":[{"id":"model-a"},{"id":" model-b "},{"id":"model-a"},{"id":""},{}]}"""
        )
        assertEquals(listOf("model-a", "model-b"), ids)
        assertEquals(emptyList<String>(), HuliGatewayClient.parseModelIds("""{}"""))
    }

    @Test
    fun parseGatewayErrorUsesServerMessageAndCode() {
        val error = HuliGatewayClient.parseGatewayError(
            """{"error":{"message":"邮件服务未配置","type":"not_configured","code":"email_not_configured"}}""",
            httpStatus = 501
        )
        assertEquals("邮件服务未配置", error.message)
        assertEquals("email_not_configured", error.code)
        assertEquals("not_configured", error.type)
        assertEquals(501, error.httpStatus)
    }

    @Test
    fun parseGatewayErrorFallsBackToHttpStatus() {
        val error = HuliGatewayClient.parseGatewayError("not json", httpStatus = 502)
        assertEquals("gateway_http_502", error.message)
        assertEquals(502, error.httpStatus)
        assertNull(HuliGatewayClient.parseGatewayErrorOrNull("""{"ok":true}""", 200))
    }

    @Test
    fun parseGitHubDeviceCodeValidatesVerificationUri() {
        val device = HuliGatewayClient.parseGitHubDeviceCode(
            """
            {
              "device_code": "dev-1",
              "user_code": "ABCD-1234",
              "verification_uri": "https://github.com/login/device",
              "expires_in": 900,
              "interval": 5
            }
            """.trimIndent()
        )
        assertEquals("ABCD-1234", device.userCode)
        assertEquals(900, device.expiresInSeconds)
        assertEquals(5, device.intervalSeconds)

        try {
            HuliGatewayClient.parseGitHubDeviceCode(
                """{"device_code":"d","user_code":"u","verification_uri":"https://evil.example.com/login/device"}"""
            )
            fail("不可信 verification_uri 应抛异常")
        } catch (e: HuliGatewayException) {
            assertEquals("untrusted_verification_uri", e.message)
        }
    }

    @Test
    fun trustedVerificationUriOnlyAllowsGithubHttps() {
        assertTrue(HuliGatewayClient.isTrustedGitHubVerificationUri("https://github.com/login/device"))
        assertFalse(HuliGatewayClient.isTrustedGitHubVerificationUri("http://github.com/login/device"))
        assertFalse(HuliGatewayClient.isTrustedGitHubVerificationUri("https://github.com.evil.com/login/device"))
        assertFalse(HuliGatewayClient.isTrustedGitHubVerificationUri("https://user@github.com/login/device"))
        assertFalse(HuliGatewayClient.isTrustedGitHubVerificationUri("not a uri"))
    }

    @Test
    fun parseGitHubPollResultMapsStates() {
        assertEquals(
            HuliGitHubPollResult.Success("gho_token"),
            HuliGatewayClient.parseGitHubPollResult("""{"access_token":"gho_token"}""")
        )
        assertEquals(
            HuliGitHubPollResult.Pending,
            HuliGatewayClient.parseGitHubPollResult("""{"error":"authorization_pending"}""")
        )
        assertEquals(
            HuliGitHubPollResult.SlowDown,
            HuliGatewayClient.parseGitHubPollResult("""{"error":"slow_down"}""")
        )
        assertEquals(
            HuliGitHubPollResult.Expired,
            HuliGatewayClient.parseGitHubPollResult("""{"error":"expired_token"}""")
        )
        assertEquals(
            HuliGitHubPollResult.Denied,
            HuliGatewayClient.parseGitHubPollResult("""{"error":"access_denied"}""")
        )
        assertEquals(
            HuliGitHubPollResult.Error("incorrect_client_credentials"),
            HuliGatewayClient.parseGitHubPollResult("""{"error":"incorrect_client_credentials"}""")
        )
    }

    @Test
    fun findHuliGatewayProviderPrefersFixedIdThenLegacyUrl() {
        val legacy = provider(id = "1700000000000", baseUrl = "https://aiapi.huliaiya.icu/")
        val fixed = provider(id = HULI_GATEWAY_PROVIDER_ID, baseUrl = "https://gateway.example.com")
        val other = provider(id = "other", baseUrl = "https://api.openai.com")
        assertEquals(
            fixed,
            findHuliGatewayProvider(
                listOf(legacy, fixed, other),
                gatewayUrl = "https://gateway.example.com",
                legacyPublicBaseUrl = "https://aiapi.huliaiya.icu"
            )
        )
        assertEquals(
            legacy,
            findHuliGatewayProvider(
                listOf(other, legacy),
                gatewayUrl = "https://gateway.example.com",
                legacyPublicBaseUrl = "https://aiapi.huliaiya.icu"
            )
        )
        assertNull(
            findHuliGatewayProvider(
                listOf(other),
                gatewayUrl = "",
                legacyPublicBaseUrl = "https://aiapi.huliaiya.icu"
            )
        )
    }

    @Test
    fun buildHuliGatewayProviderCreatesFixedIdConfig() {
        val config = buildHuliGatewayProvider(
            existing = null,
            publicName = "Huli公益站",
            gatewayUrl = "https://gateway.example.com/v1/",
            token = "tok-123",
            modelIds = listOf("model-a", "model-b")
        )
        assertEquals(HULI_GATEWAY_PROVIDER_ID, config.id)
        assertEquals("Huli公益站", config.name)
        assertEquals(ProviderType.OPENAI, config.type)
        assertEquals("tok-123", config.apiKey)
        assertEquals("https://gateway.example.com", config.baseUrl)
        assertEquals(listOf("model-a", "model-b"), config.models)
        assertEquals("model-a", config.defaultModel)
        assertEquals("model-a", config.selectedModel)
        assertTrue(config.isEnabled)
    }

    @Test
    fun buildHuliGatewayProviderUpdatesExistingKeepingSettings() {
        val existing = provider(id = "1700000000000", baseUrl = "https://aiapi.huliaiya.icu")
            .copy(
                name = "我的公益站",
                multiKeyEnabled = true,
                proxyEnabled = true,
                proxyHost = "127.0.0.1",
                defaultModel = "old-model",
                selectedModel = "old-model",
                models = listOf("old-model")
            )
        val config = buildHuliGatewayProvider(
            existing = existing,
            publicName = "Huli公益站",
            gatewayUrl = "https://gateway.example.com",
            token = "tok-new",
            modelIds = listOf("model-x")
        )
        assertEquals("1700000000000", config.id)
        assertEquals("我的公益站", config.name)
        assertEquals("tok-new", config.apiKey)
        assertFalse(config.multiKeyEnabled)
        assertEquals("https://gateway.example.com", config.baseUrl)
        assertEquals(listOf("model-x"), config.models)
        assertEquals("model-x", config.defaultModel)
        assertEquals("model-x", config.selectedModel)
        assertTrue(config.proxyEnabled)
        assertEquals("127.0.0.1", config.proxyHost)
    }

    @Test
    fun buildHuliGatewayProviderKeepsModelsWhenGatewayReturnsNone() {
        val existing = provider(id = HULI_GATEWAY_PROVIDER_ID, baseUrl = "https://gateway.example.com")
            .copy(defaultModel = "model-a", selectedModel = "model-a", models = listOf("model-a"))
        // 拉模型失败时调用方传入已有模型；这里验证空列表不清空默认/选中模型字段。
        val config = buildHuliGatewayProvider(
            existing = existing,
            publicName = "Huli公益站",
            gatewayUrl = "https://gateway.example.com",
            token = "tok-new",
            modelIds = emptyList()
        )
        assertEquals("model-a", config.defaultModel)
        assertEquals("model-a", config.selectedModel)
    }

    private fun provider(id: String, baseUrl: String): AIProviderConfig = AIProviderConfig(
        id = id,
        name = "provider-$id",
        type = ProviderType.OPENAI,
        apiKey = "old-key",
        baseUrl = baseUrl,
        defaultModel = "",
        models = emptyList(),
        selectedModel = ""
    )
}
