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
    fun parseSessionReadsBindHint() {
        val session = HuliGatewayClient.parseSession(
            """{"token":"tok","account":{"id":"g","provider":"github","github_bound":true,"email_bound":false},"bind_hint":{"type":"email_account_exists","email":"a@example.com","suggested_action":"bind","message":"未自动合并"}}"""
        )
        assertEquals("a@example.com", session.bindHintEmail)
        assertEquals("未自动合并", session.bindHintMessage)
        val plain = HuliGatewayClient.parseSession(
            """{"token":"tok","account":{"id":"g","provider":"github"}}"""
        )
        assertEquals("", plain.bindHintEmail)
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
        // 非 JSON 瞬时拦截页降速继续轮询，不终止登录。
        assertEquals(
            HuliGitHubPollResult.SlowDown,
            HuliGatewayClient.parseGitHubPollResult("<html>rate limited</html>")
        )
        assertTrue(HuliGatewayClient.isRetryableGitHubHttpStatus(502, "<html>"))
        assertTrue(HuliGatewayClient.isRetryableGitHubHttpStatus(403, "<html>"))
        assertFalse(
            HuliGatewayClient.isRetryableGitHubHttpStatus(
                403, """{"error":"slow_down"}"""
            )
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
        // 落库地址是自有域名入口时也要认出来（targets 含 custom URL）。
        val custom = provider(
            id = "1700000000001",
            baseUrl = "https://gateway.huliaiya.icu/v1"
        )
        assertEquals(
            custom,
            findHuliGatewayProvider(
                listOf(other, custom),
                gatewayUrl = "https://gateway.example.com",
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
        // 服务端返回空清单 = 模型全关：清空默认/选中，不留悬空引用。
        // （拉模型失败时调用方传入已有模型，不会走到空列表。）
        val config = buildHuliGatewayProvider(
            existing = existing,
            publicName = "Huli公益站",
            gatewayUrl = "https://gateway.example.com",
            token = "tok-new",
            modelIds = emptyList()
        )
        assertEquals("", config.defaultModel)
        assertEquals("", config.selectedModel)
        assertEquals(emptyList<String>(), config.models)
    }

    @Test
    fun buildHuliGatewayProviderKeepsSelectedWhenStillAllowed() {
        val existing = provider(id = HULI_GATEWAY_PROVIDER_ID, baseUrl = "https://gateway.example.com")
            .copy(defaultModel = "model-b", selectedModel = "model-b", models = listOf("model-a", "model-b"))
        val config = buildHuliGatewayProvider(
            existing = existing,
            publicName = "Huli公益站",
            gatewayUrl = "https://gateway.example.com",
            token = "tok-new",
            modelIds = listOf("model-a", "model-b")
        )
        assertEquals("model-b", config.defaultModel)
        assertEquals("model-b", config.selectedModel)
    }

    @Test
    fun parseSessionNewAccountAndBindSuggestion() {
        val session = HuliGatewayClient.parseSession(
            "{\"token\":\"tok\",\"expires_at\":\"2027-01-01T00:00:00Z\"," +
                "\"account\":{\"id\":\"a\",\"provider\":\"email\"}," +
                "\"is_new_account\":true," +
                "\"bind_suggestion\":{\"kind\":\"github\",\"message\":\"x\"}}"
        )
        assertTrue(session.isNewAccount)
        assertEquals("github", session.bindSuggestion)
        val old = HuliGatewayClient.parseSession(
            "{\"token\":\"tok\",\"account\":{\"id\":\"a\",\"provider\":\"github\"}}"
        )
        assertFalse(old.isNewAccount)
        assertEquals("", old.bindSuggestion)
        // 两边都绑时网关返回 bind_suggestion:null，解析不得抛错。
        val bothBound = HuliGatewayClient.parseSession(
            "{\"token\":\"tok\",\"account\":{\"id\":\"a\",\"provider\":\"github\"}," +
                "\"is_new_account\":false,\"bind_suggestion\":null,\"bind_hint\":null}"
        )
        assertEquals("", bothBound.bindSuggestion)
    }

    @Test
    fun parsePublicConfigClosedSwitches() {
        val config = HuliGatewayClient.parsePublicConfig(
            "{\"registration_enabled\":false,\"models_enabled\":false," +
                "\"chat_enabled\":true,\"email_login_enabled\":true}"
        )
        assertFalse(config.registrationEnabled)
        assertFalse(config.modelsEnabled)
        assertTrue(config.chatEnabled)
        // 旧网关缺字段按开放处理。
        val legacy = HuliGatewayClient.parsePublicConfig("{}")
        assertTrue(legacy.registrationEnabled)
        assertTrue(legacy.modelsEnabled)
    }

    @Test
    fun gatewayIdentityMatchesUrlVariants() {
        // 备份剥离按主机判定：大小写/端口/http/尾点/路径/userinfo 变体都算公益站。
        for (url in listOf(
            "https://HULI-GATEWAY.huli-1ec.workers.dev",
            "https://huli-gateway.huli-1ec.workers.dev:443/v1",
            "http://huli-gateway.huli-1ec.workers.dev/v1/chat/completions",
            "https://huli-gateway.huli-1ec.workers.dev./",
            "https://user@aiapi.huliaiya.icu/v1",
            "aiapi.huliaiya.icu"
        )) {
            assertTrue(url, isHuliGatewayProviderIdentity("other", url))
        }
        assertTrue(isHuliGatewayProviderIdentity(" HULI-GATEWAY ", "https://api.openai.com"))
        assertFalse(isHuliGatewayProviderIdentity("other", "https://aiapi.huliaiya.icu.evil.com"))
        assertFalse(isHuliGatewayProviderIdentity("other", "https://api.openai.com"))
    }

    @Test
    fun parseAccountGithubBound() {
        val bound = HuliGatewayClient.parseMe(
            "{\"account\":{\"id\":\"a\",\"provider\":\"email\",\"github_bound\":true}}"
        )
        assertTrue(bound.account.githubBound)
        val unbound = HuliGatewayClient.parseMe(
            "{\"account\":{\"id\":\"a\",\"provider\":\"email\"}}"
        )
        assertFalse(unbound.account.githubBound)
        val legacy = HuliGatewayClient.parseMe(
            "{\"account\":{\"id\":\"a\",\"provider\":\"github\"}}"
        )
        assertTrue(legacy.account.githubBound)
    }

    @Test
    fun parseBindPreviewReadsGatewayShapeUsageAndKeepOptions() {
        val preview = HuliGatewayClient.parseBindPreview(
            HuliBindKind.GITHUB,
            """
            {
              "ok": true,
              "status": "pending_confirmation",
              "bind_id": "bind-1",
              "kind": "github",
              "expires_at": "2026-12-27T20:00:00Z",
              "merged": false,
              "already_bound": false,
              "account": {"id": "a", "email": "a@example.com", "provider": "email"},
              "preview": {
                "kind": "github",
                "initiator": {
                  "account": {"id": "a", "email": "a@example.com", "provider": "email", "email_bound": true},
                  "usage_today": {"count": 3, "tokens": 100}
                },
                "other": {
                  "account": {"id": "b", "email": "b@example.com", "provider": "github", "github_bound": true},
                  "usage_today": {"count": 4, "tokens": 900}
                },
                "target": {"github_id": 42, "verified_email": "b@example.com"},
                "email_conflict": true,
                "requires_keep_choice": true,
                "merged_usage_today": {"count": 7, "tokens": 1000, "daily_limit": 500, "capped": false},
                "keep_options": [
                  {"account_id": "a", "role": "initiator", "resulting_email": "a@example.com", "new_token_issued": false},
                  {"account_id": "b", "role": "other", "resulting_email": "b@example.com", "new_token_issued": true}
                ]
              }
            }
            """.trimIndent()
        )
        assertEquals("bind-1", preview.bindId)
        assertTrue(preview.willMerge)
        assertTrue(preview.hasEmailConflict)
        assertTrue(preview.requiresKeepChoice)
        assertEquals("a@example.com", preview.currentEmail)
        assertEquals("b@example.com", preview.otherEmail)
        assertEquals(3L, preview.currentUsage?.todayRequests)
        assertEquals(100L, preview.currentUsage?.todayTokens)
        assertEquals(4L, preview.otherUsage?.todayRequests)
        assertEquals(900L, preview.otherUsage?.todayTokens)
        assertEquals(7L, preview.mergedUsage?.todayRequests)
        assertEquals(1000L, preview.mergedUsage?.todayTokens)
        assertEquals(2, preview.keepOptions.size)
        assertTrue(preview.keepOptions[0].isCurrentAccount)
        assertFalse(preview.keepOptions[0].newTokenIssued)
        assertFalse(preview.keepOptions[1].isCurrentAccount)
        assertTrue(preview.keepOptions[1].newTokenIssued)
        assertNull(preview.completedResult)
    }

    @Test
    fun parseBindPreviewNoOtherAccountNeedsNoKeepChoice() {
        val preview = HuliGatewayClient.parseBindPreview(
            HuliBindKind.EMAIL,
            """{"ok":true,"bind_id":"bind-2","account":{"id":"g","provider":"github"},"preview":{"kind":"email","initiator":{"account":{"id":"g","provider":"github","email_bound":false},"usage_today":{"count":1,"tokens":10}},"other":null,"target":{"email":"a@example.com"},"email_conflict":false,"requires_keep_choice":false,"merged_usage_today":{"count":1,"tokens":10},"keep_options":[{"account_id":"g","role":"initiator","resulting_email":"a@example.com","new_token_issued":false}]}}"""
        )
        assertEquals("bind-2", preview.bindId)
        assertFalse(preview.currentAccount!!.emailBound)
        assertNull(preview.otherAccount)
        assertEquals("a@example.com", preview.otherEmail)
        assertFalse(preview.willMerge)
        assertFalse(preview.requiresKeepChoice)
        assertFalse(preview.hasEmailConflict)
    }

    @Test
    fun parseBindPreviewRecognizesAlreadyBoundAndLegacyCompleted() {
        val already = HuliGatewayClient.parseBindPreview(
            HuliBindKind.GITHUB,
            """{"ok":true,"status":"already_bound","merged":false,"already_bound":true,"account":{"id":"a","provider":"email","github_bound":true}}"""
        )
        assertTrue(already.alreadyBound)
        assertEquals("a", already.completedResult?.account?.id)
        assertTrue(already.completedResult!!.account.githubBound)
        assertNull(already.completedResult!!.token)
        // 旧网关一步绑定响应同样按已完成处理，不再要求确认。
        val legacy = HuliGatewayClient.parseBindPreview(
            HuliBindKind.GITHUB,
            """{"ok":true,"merged":true,"already_bound":false,"account":{"id":"a","provider":"email","github_bound":true}}"""
        )
        assertTrue(legacy.completedResult!!.merged)
    }

    @Test
    fun parseBindResultKeepsCurrentTokenWhenNoNewToken() {
        // 保留当前账号：确认响应无 token，保留当前令牌不覆盖。
        val result = HuliGatewayClient.parseBindResult(
            """{"ok":true,"status":"confirmed","merged":true,"already_bound":false,"keep_account_id":"a","account":{"id":"a","provider":"email","github_bound":true,"email_bound":true}}"""
        )
        assertTrue(result.merged)
        assertNull(result.token)
        assertEquals("current-token", HuliGatewayClient.effectiveBindToken(result, "current-token"))
        // 保留对方账号：响应带新 token，必须替换保存。
        val withToken = HuliGatewayClient.parseBindResult(
            """{"ok":true,"status":"confirmed","merged":true,"already_bound":false,"token":"new-token","account":{"id":"b"}}"""
        )
        assertEquals("new-token", HuliGatewayClient.effectiveBindToken(withToken, "current-token"))
    }

    @Test
    fun buildBindConfirmBodyCarriesBindIdAndKeepAccount() {
        val body = HuliGatewayClient.buildBindConfirmBody("bind-1", "b")
        assertEquals("bind-1", body.get("bind_id").asString)
        assertEquals("b", body.get("keep_account_id").asString)
        val noOther = HuliGatewayClient.buildBindConfirmBody("bind-2", null)
        assertEquals("bind-2", noOther.get("bind_id").asString)
        assertFalse(noOther.has("keep_account_id"))
    }

    @Test
    fun emailBoundParsing() {
        val githubNoEmail = HuliGatewayClient.parseMe(
            """{"account":{"id":"g","provider":"github","email_bound":false}}"""
        )
        assertFalse(githubNoEmail.account.emailBound)
        val legacyEmail = HuliGatewayClient.parseMe(
            """{"account":{"id":"e","provider":"email","email":"e@example.com"}}"""
        )
        assertTrue(legacyEmail.account.emailBound)
    }

    @Test
    fun buildGatewayProviderClearsApiKeys() {
        val existing = provider(id = HULI_GATEWAY_PROVIDER_ID, baseUrl = "https://gateway.example.com")
            .copy(apiKeys = listOf(com.hulicode.feature.agent.domain.provider.model.ProviderKey("old-token")))
        val config = buildHuliGatewayProvider(
            existing = existing,
            publicName = "Huli公益站",
            gatewayUrl = "https://gateway.example.com",
            token = "tok-new",
            modelIds = listOf("model-a")
        )
        assertEquals(emptyList<Any>(), config.apiKeys)
    }

    @Test
    fun parseMeReadsTokenQuotaAndLocalizesResetAt() {
        val me = HuliGatewayClient.parseMe(
            """
            {"account":{"id":"a","provider":"email"},
             "quota":{"daily_limit":500,"used_today":3,"remaining":497,
                      "daily_token_limit":5000000,"tokens_used_today":12345,
                      "tokens_remaining":4987655,
                      "reset_at":"2026-12-28T16:00:00.000Z"}}
            """.trimIndent()
        )
        assertEquals(5000000L, me.quota?.dailyTokenLimit)
        assertEquals(12345L, me.quota?.tokensUsedToday)
        assertEquals(4987655L, me.quota?.tokensRemaining)
        // UTC 16:00 = 北京时间次日 00:00，展示转本机时区而非裸 UTC 文本。
        assertEquals(
            "2026-12-29 00:00",
            me.quota?.localizedResetAt(
                java.util.TimeZone.getTimeZone("Asia/Shanghai"),
                java.util.Locale.US
            )
        )
        assertEquals(
            "2026-12-28 16:00",
            HuliGatewayClient.formatResetAtLocal(
                "2026-12-28T16:00:00Z",
                java.util.TimeZone.getTimeZone("UTC"),
                java.util.Locale.US
            )
        )
    }

    @Test
    fun avatarUrlWhitelistRejectsSsrfTargets() {
        assertTrue(
            HuliGatewayClient.isTrustedAvatarUrl(
                "https://avatars.githubusercontent.com/u/1?v=4"
            )
        )
        assertFalse(HuliGatewayClient.isTrustedAvatarUrl("http://avatars.githubusercontent.com/u/1"))
        assertFalse(HuliGatewayClient.isTrustedAvatarUrl("https://127.0.0.1/admin"))
        assertFalse(HuliGatewayClient.isTrustedAvatarUrl("https://localhost/x.png"))
        assertFalse(
            HuliGatewayClient.isTrustedAvatarUrl(
                "https://avatars.githubusercontent.com.evil.com/u/1"
            )
        )
        assertFalse(
            HuliGatewayClient.isTrustedAvatarUrl(
                "https://user@avatars.githubusercontent.com/u/1"
            )
        )
        // 污染头像在解析层即清空，UI 不会下载。
        val me = HuliGatewayClient.parseMe(
            """{"account":{"id":"a","avatar_url":"https://169.254.169.254/latest"}}"""
        )
        assertEquals("", me.account.avatarUrl)
    }

    @Test
    fun parseBindPreviewRejectsNonCompletedWithoutPreview() {
        // pending_confirmation 无 preview（版本错位）不得假成功。
        for (body in listOf(
            """{"ok":true,"status":"pending_confirmation","bind_id":"b1","account":{"id":"a"}}""",
            """{"ok":true,"account":{"id":"a"}}""",
            """{"ok":true,"status":"cancelled","account":{"id":"a"}}""",
            """{"ok":true,"merged":false,"already_bound":false,"account":{"id":"a"}}"""
        )) {
            try {
                HuliGatewayClient.parseBindPreview(HuliBindKind.GITHUB, body)
                fail("非完成态无 preview 应抛异常: $body")
            } catch (e: HuliGatewayException) {
                assertEquals("gateway_invalid_response", e.message)
            }
        }
        val confirmed = HuliGatewayClient.parseBindPreview(
            HuliBindKind.EMAIL,
            """{"ok":true,"status":"confirmed","merged":false,"account":{"id":"a"}}"""
        )
        assertEquals("a", confirmed.completedResult?.account?.id)
    }

    @Test
    fun transientNetworkError_connectionResetIsRetryable() {
        assertEquals(
            true,
            HuliGatewayClient.isTransientNetworkError(
                java.net.SocketException("Connection reset")
            )
        )
        assertEquals(
            true,
            HuliGatewayClient.isTransientNetworkError(
                java.io.IOException("stream was reset: INTERNAL_ERROR")
            )
        )
        assertEquals(
            false,
            HuliGatewayClient.isTransientNetworkError(
                com.hulicode.core.net.LocalPolicyException("blocked")
            )
        )
    }

    @Test
    fun loginRetryPolicy_delaysAndCooldown() {
        assertEquals(
            listOf(
                "https://gateway.huliaiya.icu",
                "https://huli-gateway.huli-1ec.workers.dev"
            ),
            HuliGatewayClient.gatewayBaseUrls("https://gateway.huliaiya.icu/")
        )
        assertEquals(400L, HuliGatewayClient.retryDelayMs(1))
        assertEquals(3_500L, HuliGatewayClient.retryDelayMs(4))
        assertEquals(3_500L, HuliGatewayClient.retryDelayMs(9))
        // 发码冷却秒数解析：服务端 cooldown_seconds 为准，缺失回退 60。
        assertEquals(60, HuliGatewayClient.parseCooldownSeconds("{\"cooldown_seconds\":60}"))
        assertEquals(42, HuliGatewayClient.parseCooldownSeconds("{\"cooldown_seconds\":42}"))
        assertEquals(60, HuliGatewayClient.parseCooldownSeconds("{}"))
        // Retry-After 透传到异常，按钮倒计时用。
        assertEquals(
            37,
            HuliGatewayClient.parseGatewayError(
                "{\"error\":{\"message\":\"x\",\"code\":\"email_code_cooldown\"}}",
                429,
                retryAfterSeconds = 37
            ).retryAfterSeconds
        )
        // 只认同邮箱 60 秒冷却专属 code；全局/IP/小时限流未发码，不算已发送。
        assertTrue(
            HuliGatewayClient.isEmailCodeCooldown(
                HuliGatewayException("已发送", code = "email_code_cooldown", httpStatus = 429)
            )
        )
        assertFalse(
            HuliGatewayClient.isEmailCodeCooldown(
                HuliGatewayException("频繁", code = "email_rate_limited", httpStatus = 429)
            )
        )
        assertFalse(
            HuliGatewayClient.isEmailCodeCooldown(
                HuliGatewayException("失败", code = "mail_send_failed", httpStatus = 502)
            )
        )
        assertTrue(
            HuliGatewayClient.isRetryableGatewayStatus(
                HuliGatewayException("bad gateway", httpStatus = 502)
            )
        )
        assertFalse(
            HuliGatewayClient.isRetryableGatewayStatus(
                HuliGatewayException("mail", code = "mail_send_failed", httpStatus = 502)
            )
        )
        assertFalse(
            HuliGatewayClient.isRetryableGatewayStatus(
                HuliGatewayException("unauthorized", httpStatus = 401)
            )
        )
        // 服务端维护类 503 不换线/不整轮重试，直接展示维护提示，
        // 不拖成「网络连接不稳定」。
        assertFalse(
            HuliGatewayClient.isRetryableGatewayStatus(
                HuliGatewayException(
                    "服务维护中，请稍后重试",
                    code = "migration_required",
                    httpStatus = 503
                )
            )
        )
        assertFalse(
            HuliGatewayClient.isRetryableGitHubExchangeError(
                HuliGatewayException(
                    "服务维护中，请稍后重试",
                    code = "migration_required",
                    httpStatus = 503
                )
            )
        )
        assertTrue(
            HuliGatewayClient.isRetryableGitHubExchangeError(
                HuliGatewayException(
                    "无法连接 GitHub 验证服务，请稍后重试",
                    code = "github_unavailable",
                    httpStatus = 502
                )
            )
        )
    }

    @Test
    fun nonIdempotentRetryOnlyWhenDefinitelyNotSent() {
        // 确定未发出：DNS / 连接被拒 / 连接超时 / TLS 握手失败，可换线重试。
        assertTrue(
            HuliGatewayClient.isDefinitelyNotSentError(
                java.net.UnknownHostException("gateway.example.com")
            )
        )
        assertTrue(
            HuliGatewayClient.isDefinitelyNotSentError(
                java.net.ConnectException("Connection refused")
            )
        )
        assertTrue(
            HuliGatewayClient.isDefinitelyNotSentError(
                java.net.SocketTimeoutException("connect timed out")
            )
        )
        assertTrue(
            HuliGatewayClient.isDefinitelyNotSentError(
                javax.net.ssl.SSLHandshakeException("handshake failure")
            )
        )
        // 可能已发出并被处理：重置 / 读超时 / EOF，一律不重试非幂等请求。
        assertFalse(
            HuliGatewayClient.isDefinitelyNotSentError(
                java.net.SocketException("Connection reset")
            )
        )
        assertFalse(
            HuliGatewayClient.isDefinitelyNotSentError(
                java.net.SocketTimeoutException("Read timed out")
            )
        )
        assertFalse(
            HuliGatewayClient.isDefinitelyNotSentError(
                java.io.EOFException("unexpected end of stream")
            )
        )
        assertFalse(
            HuliGatewayClient.isDefinitelyNotSentError(
                com.hulicode.core.net.LocalPolicyException("blocked")
            )
        )
    }

    @Test
    fun customGatewayUrlDoesNotAppendOfficialEntries() {
        // 自定义入口只用它自己：凭证不跨源发给官方入口。
        assertEquals(
            listOf("https://gateway.example.com"),
            HuliGatewayClient.gatewayBaseUrls("https://gateway.example.com/")
        )
        // 官方入口仍双入口兜底。
        assertEquals(
            listOf(
                "https://gateway.huliaiya.icu",
                "https://huli-gateway.huli-1ec.workers.dev"
            ),
            HuliGatewayClient.gatewayBaseUrls("https://huli-gateway.huli-1ec.workers.dev")
        )
    }

    @Test
    fun proxyConfiguredRoutesNeverFallBackToDirect() {
        assertEquals(
            listOf(
                HuliGatewayClient.Route.CONFIGURED,
                HuliGatewayClient.Route.CONFIGURED_IPV4
            ),
            HuliGatewayClient.routesFor(proxyConfigured = true)
        )
        assertEquals(
            listOf(
                HuliGatewayClient.Route.CONFIGURED,
                HuliGatewayClient.Route.CONFIGURED_IPV4,
                HuliGatewayClient.Route.DIRECT_IPV4,
                HuliGatewayClient.Route.DIRECT
            ),
            HuliGatewayClient.routesFor(proxyConfigured = false)
        )
    }

    @Test
    fun githubPollSingleRequestDeviceCodeLimitedRetry() {
        // 轮询单次只发一个请求（外层按 interval 轮询），申请可有限重试。
        assertEquals(1, HuliGatewayClient.GITHUB_POLL_MAX_ATTEMPTS)
        assertEquals(4, HuliGatewayClient.GITHUB_DEVICE_CODE_MAX_ATTEMPTS)
    }

    @Test
    fun githubExchangeRetryableErrors() {
        assertTrue(
            HuliGatewayClient.isRetryableGitHubExchangeError(
                HuliGatewayException(
                    HuliGatewayClient.NETWORK_ERROR_CODE,
                    code = HuliGatewayClient.NETWORK_ERROR_CODE
                )
            )
        )
        assertTrue(
            HuliGatewayClient.isRetryableGitHubExchangeError(
                HuliGatewayException("busy", code = "github_unavailable", httpStatus = 502)
            )
        )
        assertFalse(
            HuliGatewayClient.isRetryableGitHubExchangeError(
                HuliGatewayException("invalid", code = "invalid_github_token", httpStatus = 401)
            )
        )
    }

    @Test
    fun stableRequestIdsReuseSameIdWithinTtl() {
        val ids = StableRequestIds(ttlMs = 600_000)
        val first = ids.idFor("verify-email|a@example.com|123456", nowMs = 1_000)
        // 同邮箱+验证码重试/连点复用同一 request_id，网关认同一请求。
        assertEquals(first, ids.idFor("verify-email|a@example.com|123456", nowMs = 2_000))
        // 不同验证码是不同逻辑请求。
        assertTrue(first != ids.idFor("verify-email|a@example.com|654321", nowMs = 2_000))
        // 绑邮箱与验码不共用。
        assertTrue(first != ids.idFor("bind-email|token|a@example.com|123456", nowMs = 2_000))
        // TTL 过后换新 id（旧码已过期，新请求不冒充旧请求）。
        assertTrue(first != ids.idFor("verify-email|a@example.com|123456", nowMs = 700_000))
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
