package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.data.provider.KeyFailureTracker
import com.hulicode.feature.agent.data.provider.classifyKeyFailure
import com.hulicode.feature.agent.data.provider.keyFailureExhaustedMessage
import com.hulicode.feature.agent.data.provider.summarizeKeyFailures
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.ReasoningCapability
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.KeyRotationStrategy
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.tool.AgentTool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * 多 Key 全部限流（HTTP 429）后的退避重试链路：
 * 装配方闭包（复刻 ProviderInstanceFactory 的切换/耗尽逻辑）→ [switchKeyOnFailure] → RetryPolicy。
 *
 * 关键语义：限流耗尽不再抛「N 个 Key 均失败」终错，而是退避（Retry-After 优先、指数退避兜底）后
 * 重开一轮轮换，重试轮数受 maxNetworkRetries 约束；余额/额度类耗尽同理退避重开轮换
 * （余额退避至少 5 秒翻倍封顶 60 秒）；普通 403 耗尽同理按指数退避重开轮换
 * （公益站/WAF/网关 403 常是瞬时拒绝）；401 鉴权类耗尽仍快速失败；
 * 会话拦截（isConversationBlocked）不重试；单 Key 失败上报/冷却语义不变。
 * 切 Key 重发前同样退避并计入总次数，下方等待断言均含切换退避。
 */
class KeyRateLimitRetryTest {

    // ---------- 构造辅助 ----------

    private fun httpError(code: Int): HttpException =
        HttpException(Response.error<Any>(code, "{}".toResponseBody(null)))

    /** HTTP 403 余额不足：响应体带 Insufficient account balance 与 INSUFFICIENT_BALANCE 码。 */
    private fun httpBalanceError(): HttpException = HttpException(
        Response.error<Any>(
            403,
            """{"error":{"message":"Insufficient account balance","code":"INSUFFICIENT_BALANCE"}}"""
                .toResponseBody(null)
        )
    )

    /** 带 `Retry-After` 头的 429，验证服务端指定等待优先于指数退避。 */
    private fun http429WithRetryAfter(seconds: String): HttpException {
        val raw = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://example.com/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
            .header("Retry-After", seconds)
            .build()
        return HttpException(Response.error<Any>("{}".toResponseBody(null), raw))
    }

    private fun multiKeyConfig(vararg keys: String, cooldownMinutes: Int = 5) = AIProviderConfig(
        id = "provider-1",
        name = "GLM",
        type = ProviderType.OPENAI,
        apiKey = "unused",
        baseUrl = "https://example.com",
        defaultModel = "glm-test",
        multiKeyEnabled = true,
        apiKeys = keys.map { ProviderKey(it) },
        keyRotationStrategy = KeyRotationStrategy.SEQUENTIAL,
        keyCooldownMinutes = cooldownMinutes
    )

    private fun newProvider(config: AIProviderConfig): FakeAIProvider = FakeAIProvider().apply {
        apiKey = config.firstUsableApiKey
        keyEntry = config.effectiveApiKeys.first()
    }

    /**
     * 复刻 ProviderInstanceFactory 的 keySwitcher 装配（工厂本体依赖 DataStore 仓储，无法在
     * 纯 JVM 测试中构造）：失败上报切换、限流/余额耗尽抛 [KeysRateLimitedException]、
     * 其余耗尽抛 [AllKeysFailedException]。
     */
    private fun installFactoryWiring(
        provider: FakeAIProvider,
        rotator: ProviderKeyRotator,
        config: AIProviderConfig,
        scopeId: String?,
        maxRestarts: Int
    ) {
        val keys = config.effectiveApiKeys
        val failureTracker = KeyFailureTracker()
        provider.keySwitcher = { error, failedKeyId, triedKeyIds ->
            if (!error.isKeySwitchFailure(config.effectiveKeySwitchStatusCodes)) {
                null
            } else {
                val failures = failureTracker.record(
                    triedKeyIds,
                    failedKeyId,
                    classifyKeyFailure(error)
                )
                val switched = rotator.reportFailure(config.id, scopeId, failedKeyId, triedKeyIds)
                if (switched == null) {
                    val summary = summarizeKeyFailures(failures, keys.size)
                    if (summary.retryableExhausted) {
                        val restartEntry = rotator.beginRateLimitRetry(config.id, scopeId, maxRestarts)
                        throw KeysRateLimitedException(
                            keyFailureExhaustedMessage(config.name, summary),
                            error,
                            restart = restartEntry?.let { entry ->
                                KeySwitchOutcome(
                                    newEntry = entry,
                                    newBaseUrl = config.effectiveBaseUrl(entry),
                                    newIndex = keys.indexOfFirst { it.id == entry.id } + 1,
                                    total = keys.size
                                )
                            }
                        )
                    }
                    failureTracker.forget(triedKeyIds)
                    throw AllKeysFailedException(
                        "「${config.name}」的 Key 均失败" +
                            "（${summary.describe()}）：${error.message ?: error.javaClass.simpleName}",
                        error
                    )
                }
                KeySwitchOutcome(
                    newEntry = switched.newEntry,
                    newBaseUrl = config.effectiveBaseUrl(switched.newEntry),
                    newIndex = switched.newIndex,
                    total = switched.total
                )
            }
        }
    }

    // ---------- 多 Key 全部 429：退避重试而非终判失败 ----------

    @Test
    fun allKeys_rateLimited_backsOffRestartsRotation_andThrowsRaw429WhenBudgetExhausted() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")

        val triedKeys = mutableSetOf(provider.currentKeyId())
        val usedKeys = mutableListOf<String>()
        var requests = 0

        var thrown: Throwable? = null
        try {
            retryStaircase<Unit>(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
                jitterRandom = { 0.0 }
            ) {
                requests++
                usedKeys += provider.apiKey
                throw httpError(429)
            }
        } catch (e: Throwable) {
            thrown = e
        }

        // 最终抛最后一个原始 429，而不是「N 个 Key 均失败」终错
        assertTrue("期望原始 HttpException，实际 ${thrown?.javaClass}", thrown is HttpException)
        assertEquals(429, (thrown as HttpException).code())
        // key-a 失败切换（计入总次数、切换前退避）→ key-b 的限流退避重试受 maxRetries 约束
        assertEquals(listOf("key-a", "key-b", "key-b", "key-b"), usedKeys)
        // 切换退避 10ms + 2 次限流退避 20ms → 20ms（封顶），指数退避生效
        assertEquals(50L, testScheduler.currentTime)
        assertEquals("key-b", provider.apiKey)
        // 单 Key 失败上报/冷却语义不变：key-a 仍处冷却，新会话只能选 key-b；重开轮换也未冷却 key-b
        assertEquals("key-b", rotator.activeKey(config, "session-2")?.value)
        // 限流重开轮换把会话重新绑回可用 Key
        assertEquals("key-b", rotator.activeKey(config, "session-1")?.value)
    }

    @Test
    fun allKeys_rateLimited_retryAfterHeader_winsOverExponentialBackoff() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 2)
        rotator.activeKey(config, "session-1")

        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0

        var thrown: Throwable? = null
        try {
            retryStaircase<Unit>(
                maxRetries = 2,
                backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null }
            ) {
                requests++
                throw http429WithRetryAfter("7")
            }
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue(thrown is HttpException)
        // req1 key-a 切换（计入总次数、切换前按 Retry-After 等 7s）；
        // req2 key-b 耗尽退避再等 7s；req3 预算耗尽抛原始错误
        assertEquals(3, requests)
        assertEquals(14_000L, testScheduler.currentTime)
    }

    @Test
    fun allKeys_rateLimited_restartsAreCappedPerRequest() = runTest {
        val rotator = ProviderKeyRotator()
        // 冷却为 0 时切换不会被冷却拦住，重开预算是防止无限轮换的关键约束
        val config = multiKeyConfig("key-a", "key-b", cooldownMinutes = 0)
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 1)
        rotator.activeKey(config, "session-1")

        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0

        var thrown: Throwable? = null
        try {
            retryStaircase<Unit>(
                maxRetries = 2,
                backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 10L),
                onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null }
            ) {
                requests++
                throw httpError(429)
            }
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue(thrown is HttpException)
        // 重开预算 1 次 + 切换/退避计入 maxRetries：请求总数有界（切换、重开退避、耗尽抛错）
        assertEquals(3, requests)
    }

    // ---------- 快速失败类：不重试 ----------

    @Test
    fun allKeys_authExhaustion_failsFast_withoutBackoffRetry() = runTest {
        val code = 401
        run {
            val rotator = ProviderKeyRotator()
            val config = multiKeyConfig("key-a", "key-b")
            val provider = newProvider(config)
            installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
            rotator.activeKey(config, "session-1")
            val triedKeys = mutableSetOf(provider.currentKeyId())
            var requests = 0

            var thrown: Throwable? = null
            try {
                retryStaircase<Unit>(
                    maxRetries = 3,
                    backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                    onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
                    jitterRandom = { 0.0 }
                ) {
                    requests++
                    throw httpError(code)
                }
            } catch (e: Throwable) {
                thrown = e
            }

            // 鉴权类耗尽：保持「N 个 Key 均失败」快速失败
            // （切换退避只在切换成功重发前发生，耗尽抛终错不再等待；
            // 此处 maxRetries 内切换已计入，故等待仅切换前的一次退避）
            assertTrue("HTTP $code 期望 AllKeysFailedException，实际 ${thrown?.javaClass}", thrown is AllKeysFailedException)
            assertEquals(2, requests)
            assertEquals(10L, testScheduler.currentTime)
        }
    }

    /**
     * 全部 Key 普通 403（无余额证据）：先切 Key，耗尽后与 429 同口径指数退避
     * 重开轮换重试，受 maxRetries 约束；预算耗尽抛原始 403 而非终错。
     */
    @Test
    fun allKeys_plain403Exhaustion_backsOffRestartsRotation_untilBudgetExhausted() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")
        val triedKeys = mutableSetOf(provider.currentKeyId())
        val usedKeys = mutableListOf<String>()
        var requests = 0

        var thrown: Throwable? = null
        try {
            retryStaircase<Unit>(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
                jitterRandom = { 0.0 }
            ) {
                requests++
                usedKeys += provider.apiKey
                throw httpError(403)
            }
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue("期望原始 HttpException，实际 ${thrown?.javaClass}", thrown is HttpException)
        assertEquals(403, (thrown as HttpException).code())
        // key-a 403 切换到 key-b；key-b 耗尽后退避重开轮换（key-a 冷却中，仍用 key-b）
        assertEquals(listOf("key-a", "key-b", "key-b", "key-b"), usedKeys)
        assertEquals(4, requests)
        // 切换退避 10ms + 耗尽退避 20ms → 20ms（封顶）
        assertEquals(50L, testScheduler.currentTime)
    }

    /** 全部 Key 普通 403 后恢复：退避重开轮换后成功，不再快速失败。 */
    @Test
    fun allKeys_plain403Exhaustion_backsOffAndRetries_untilRecovery() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")
        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0

        val result = retryStaircase(
            maxRetries = 3,
            backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
            onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
            jitterRandom = { 0.0 }
        ) {
            requests++
            if (requests < 3) throw httpError(403)
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(3, requests)
        // 切换退避 10ms + 耗尽退避 20ms
        assertEquals(30L, testScheduler.currentTime)
    }

    /** 混合失败（一把 401 鉴权、一把普通 403）：有确定性失败，仍快速失败不重开轮换。 */
    @Test
    fun mixedAuthAndPlain403Failures_failFast() = runTest {
        for (authFirst in listOf(true, false)) {
            val rotator = ProviderKeyRotator()
            val config = multiKeyConfig("key-a", "key-b")
            val provider = newProvider(config)
            installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
            rotator.activeKey(config, "session-1")
            val triedKeys = mutableSetOf(provider.currentKeyId())
            var requests = 0
            var thrown: Throwable? = null
            try {
                retryStaircase<Unit>(
                    maxRetries = 3,
                    backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                    onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
                    jitterRandom = { 0.0 }
                ) {
                    requests++
                    val first = requests == 1
                    if (first == authFirst) throw httpError(401) else throw httpError(403)
                }
            } catch (e: Throwable) {
                thrown = e
            }
            assertTrue(
                "authFirst=$authFirst 期望 AllKeysFailedException，实际 ${thrown?.javaClass}",
                thrown is AllKeysFailedException
            )
            assertTrue(thrown?.message.orEmpty().contains("403 拒绝 1"))
            assertTrue(thrown?.message.orEmpty().contains("其他失败 1"))
            assertEquals(2, requests)
        }
    }

    /**
     * 全部 Key 余额不足（HTTP 403 insufficient_balance）：先切 Key，耗尽后
     * 退避重开轮换重试，受 maxRetries 约束；预算耗尽抛原始 403 而非终错。
     * 切换前余额退避等 5 秒，耗尽后依次等 10 秒、20 秒。
     */
    @Test
    fun allKeys_balanceExhaustion_backsOffRestartsRotation_untilBudgetExhausted() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")
        val triedKeys = mutableSetOf(provider.currentKeyId())
        val usedKeys = mutableListOf<String>()
        var requests = 0

        var thrown: Throwable? = null
        try {
            retryStaircase<Unit>(
                maxRetries = 3,
                onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
                jitterRandom = { 0.0 }
            ) {
                requests++
                usedKeys += provider.apiKey
                throw httpBalanceError()
            }
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue("期望原始 HttpException，实际 ${thrown?.javaClass}", thrown is HttpException)
        assertEquals(403, (thrown as HttpException).code())
        // key-a 余额不足切换到 key-b；key-b 耗尽后退避重开轮换（key-a 冷却中，仍用 key-b）
        assertEquals(listOf("key-a", "key-b", "key-b", "key-b"), usedKeys)
        assertEquals(4, requests)
        assertEquals(35_000L, testScheduler.currentTime)
    }

    /** 流内额度类耗尽同理：退避重开轮换，额度恢复后成功，不再快速失败。 */
    @Test
    fun allKeys_quotaExhaustion_backsOffAndRetries_untilRecovery() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")
        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0

        val result = retryStaircase(
            maxRetries = 3,
            onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
            jitterRandom = { 0.0 }
        ) {
            requests++
            if (requests < 3) throw StreamApiException("insufficient_quota", "quota exceeded")
            "ok"
        }

        assertEquals("ok", result)
        // key-a 切换前余额退避 5 秒 → key-b 耗尽退避 10 秒重开轮换 → 成功
        assertEquals(3, requests)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    /**
     * 流内 RESOURCE_EXHAUSTED（Gemini 429 别名）与 HTTP 429 同等对待：先切 Key，
     * 全部 Key 限流时退避重开轮换，而不是按额度/鉴权类快速失败。
     */
    @Test
    fun allKeys_resourceExhausted_backsOffAndRetries_insteadOfFailingFast() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")
        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0

        val result = retryStaircase(
            maxRetries = 3,
            backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
            onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
            jitterRandom = { 0.0 }
        ) {
            requests++
            if (requests < 3) throw StreamApiException("RESOURCE_EXHAUSTED", "quota")
            "ok"
        }

        assertEquals("ok", result)
        // key-a 限流切换前退避 10ms → key-b 限流耗尽退避 20ms 重开轮换 → 成功
        assertEquals(3, requests)
        assertEquals(30L, testScheduler.currentTime)
    }

    /**
     * 混合失败（一把鉴权、一把余额不足）不能误判「全部余额不足」退避重开：
     * 无论最后一把是什么类型，都快速失败并如实汇总类型。
     */
    @Test
    fun mixedAuthAndBalanceFailures_failFast_notAllBalance() = runTest {
        for (authFirst in listOf(true, false)) {
            val rotator = ProviderKeyRotator()
            val config = multiKeyConfig("key-a", "key-b")
            val provider = newProvider(config)
            installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
            rotator.activeKey(config, "session-1")
            val triedKeys = mutableSetOf(provider.currentKeyId())
            var requests = 0
            var thrown: Throwable? = null
            try {
                retryStaircase<Unit>(
                    maxRetries = 3,
                    backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                    onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
                    jitterRandom = { 0.0 }
                ) {
                    requests++
                    val first = requests == 1
                    if (first == authFirst) throw httpError(401) else throw httpBalanceError()
                }
            } catch (e: Throwable) {
                thrown = e
            }
            assertTrue(
                "authFirst=$authFirst 期望 AllKeysFailedException，实际 ${thrown?.javaClass}",
                thrown is AllKeysFailedException
            )
            assertTrue(thrown?.message.orEmpty().contains("余额不足 1"))
            assertTrue(thrown?.message.orEmpty().contains("其他失败 1"))
            assertEquals(2, requests)
            // 仅切换前的一次退避：401 先行等 10ms，余额先行等 5 秒（虚拟时间跨轮累计）；
            // 耗尽抛终错不再等待
            assertEquals(if (authFirst) 10L else 5_010L, testScheduler.currentTime)
        }
    }

    /** 余额 + 限流混合（无确定性失败）仍退避重开，但文案不说全部余额不足。 */
    @Test
    fun mixedBalanceAndRateLimit_backsOffAndRetries() = runTest {
        val rotator = ProviderKeyRotator()
        val config = multiKeyConfig("key-a", "key-b")
        val provider = newProvider(config)
        installFactoryWiring(provider, rotator, config, scopeId = "session-1", maxRestarts = 3)
        rotator.activeKey(config, "session-1")
        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0
        val result = retryStaircase(
            maxRetries = 3,
            backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
            onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null },
            jitterRandom = { 0.0 }
        ) {
            requests++
            when (requests) {
                1 -> throw httpBalanceError()
                2 -> throw httpError(429)
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(3, requests)
    }

    @Test
    fun conversationBlocked_shortCircuits_withoutKeySwitchOrRetry() = runTest {
        val provider = FakeAIProvider()
        var switcherCalled = false
        provider.keySwitcher = { _, _, _ ->
            switcherCalled = true
            null
        }
        val triedKeys = mutableSetOf(provider.currentKeyId())
        var requests = 0

        var thrown: Throwable? = null
        try {
            retryStaircase<Unit>(
                maxRetries = 3,
                onKeyFailure = { e, _ -> provider.switchKeyOnFailure(e, triedKeys) != null }
            ) {
                requests++
                throw ConversationBlockedException()
            }
        } catch (e: Throwable) {
            thrown = e
        }

        // 明确拦截：重试判定先短路，Key 切换不会被触发
        assertTrue(thrown is ConversationBlockedException)
        assertEquals(1, requests)
        assertFalse(switcherCalled)
        assertEquals(0L, testScheduler.currentTime)
    }

    // ---------- switchKeyOnFailure 的限流耗尽处理 ----------

    @Test
    fun switchKeyOnFailure_appliesRestartKey_andReturnsNullForRateLimitExhaustion() = runTest {
        val provider = FakeAIProvider().apply {
            apiKey = "key-a"
            keyEntry = ProviderKey("key-a")
        }
        val restartEntry = ProviderKey("key-b", baseUrl = "https://relay.example.com")
        provider.keySwitcher = { _, _, _ ->
            throw KeysRateLimitedException(
                "「GLM」的 2 个 Key 均限流",
                httpError(429),
                restart = KeySwitchOutcome(restartEntry, restartEntry.baseUrl, 2, 2)
            )
        }
        val triedKeys = mutableSetOf("key-a")

        val outcome = provider.switchKeyOnFailure(httpError(429), triedKeys)

        // 返回 null：不按「切换成功」处理，避免重试计数被清零
        assertEquals(null, outcome)
        assertEquals("key-b", provider.apiKey)
        assertEquals("https://relay.example.com", provider.baseUrl)
        assertEquals(restartEntry.id, provider.keyEntry?.id)
        // 已试集合保留（不清空）：耗尽后的切换去重继续生效
        assertEquals(setOf("key-a", restartEntry.id), triedKeys)
    }

    @Test
    fun switchKeyOnFailure_rateLimitExhaustionWithoutRestart_fallsBackToCurrentKey() = runTest {
        val provider = FakeAIProvider().apply {
            apiKey = "key-a"
            keyEntry = ProviderKey("key-a")
            baseUrl = "https://example.com"
        }
        provider.keySwitcher = { _, _, _ ->
            throw KeysRateLimitedException("「GLM」的 1 个 Key 均限流", httpError(429), restart = null)
        }
        val triedKeys = mutableSetOf("key-a")

        val outcome = provider.switchKeyOnFailure(httpError(429), triedKeys)

        assertEquals(null, outcome)
        // 无重启条目：凭据保持不变，交回重试预算后对当前 Key 退避重发；已试集合保留
        assertEquals("key-a", provider.apiKey)
        assertEquals(setOf("key-a"), triedKeys)
    }

    @Test
    fun switchKeyOnFailure_nonRateLimitExhaustion_propagatesAllKeysFailed() = runTest {
        val provider = FakeAIProvider().apply {
            apiKey = "key-a"
            keyEntry = ProviderKey("key-a")
        }
        val original = httpError(401)
        provider.keySwitcher = { _, _, _ ->
            throw AllKeysFailedException("「GLM」的 2 个 Key 均失败：HTTP 401", original)
        }

        var thrown: Throwable? = null
        try {
            provider.switchKeyOnFailure(original, mutableSetOf("key-a"))
            fail("期望 AllKeysFailedException 向上传播")
        } catch (e: Throwable) {
            thrown = e
        }

        assertTrue(thrown is AllKeysFailedException)
        // 凭据未被改写
        assertEquals("key-a", provider.apiKey)
    }

    @Test
    fun switchKeyOnFailure_switchSuccess_stillAppliesCredentialsAndReturnsOutcome() = runTest {
        val provider = FakeAIProvider().apply {
            apiKey = "key-a"
            keyEntry = ProviderKey("key-a")
        }
        val newEntry = ProviderKey("key-b")
        provider.keySwitcher = { _, _, _ ->
            KeySwitchOutcome(newEntry, "https://example.com", 2, 2)
        }
        val triedKeys = mutableSetOf("key-a")

        val outcome = provider.switchKeyOnFailure(httpError(429), triedKeys)

        // 常规切换路径不受限流耗尽改动影响
        assertEquals(newEntry, outcome?.newEntry)
        assertEquals("key-b", provider.apiKey)
        assertEquals(newEntry.id, provider.keyEntry?.id)
        assertEquals(setOf("key-a", newEntry.id), triedKeys)
    }
}

/** 最小 [AIProvider] 桩：只为驱动 [switchKeyOnFailure] 与 RetryPolicy 的回调链路。 */
private class FakeAIProvider : AIProvider {
    override var apiKey: String = ""
    override var baseUrl: String = ""
    override var useFullUrl: Boolean = false
    override var useResponseApi: Boolean = false
    override var model: String = ""
    override var providerId: String = ""
    override var providerType: ProviderType = ProviderType.OPENAI
    override var requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter? = null
    override var maxConcurrentRequests: Int = 1
    override var logSessionId: String? = null
    override var customHeaders: Map<String, String> = emptyMap()
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var maxOutputTokens: Int? = null
    override var reasoningCapability: ReasoningCapability? = null
    override var temperature: Float? = null
    override var firstByteTimeoutMs: Long = 0L
    override var streamIdleTimeoutMs: Long = 0L
    override var maxNetworkRetries: Int = 6
    override var retryBackoff: RetryBackoff = DEFAULT_RETRY_BACKOFF

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    ): AIResponse = throw NotImplementedError("本测试不触发")

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean,
        httpContext: AgentHttpRequestContext?
    ): Flow<AIStreamChunk> = emptyFlow()
}
