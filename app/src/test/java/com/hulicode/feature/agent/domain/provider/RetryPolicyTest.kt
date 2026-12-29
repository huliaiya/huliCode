package com.hulicode.feature.agent.domain.provider

import com.hulicode.core.net.NetworkStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 触发重试的异常 → 用户可见错误摘要（[Throwable.toRetryErrorInfo]）的分类逻辑。
 */
class RetryPolicyTest {

    @Test
    fun timeout_covers_waiting_for_headers() = runTest {
        var cancelled = false
        try {
            withFirstContentTimeout(100) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(true, cancelled)
        }
    }

    @Test
    fun timeout_closes_body_and_is_retriable() = runTest {
        var closed = false
        try {
            withFirstContentTimeout(100) { guard ->
                guard.attach { closed = true }
                awaitCancellation()
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(true, closed)
            assertEquals(true, isRetriableNetworkError(e))
        }
    }

    @Test
    fun first_content_allows_long_stream_and_preserves_flow_context() = runTest {
        val values = flow {
            withFirstContentTimeout(100) { guard ->
                delay(50)
                guard.receivedContent()
                emit(1)
                delay(1000)
                emit(2)
            }
        }.toList()
        assertEquals(listOf(1, 2), values)
    }

    @Test(timeout = 5000)
    fun timeout_unblocks_blocking_body_read() = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val released = java.util.concurrent.CountDownLatch(1)
        try {
            withFirstContentTimeout(50) { guard ->
                guard.attach { released.countDown() }
                released.await()
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(0L, released.count)
        }
    }

    @Test(timeout = 10000)
    fun real_http1_body_read_is_cancelled_on_timeout() = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val release = java.util.concurrent.CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                        flush()
                    }
                    release.await()
                }
            } catch (_: java.io.IOException) {
            }
        }.apply { isDaemon = true; start() }
        val client = okhttp3.OkHttpClient.Builder().readTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        val api = retrofit2.Retrofit.Builder()
            .baseUrl("http://127.0.0.1:${server.localPort}/")
            .client(client)
            .addConverterFactory(retrofit2.converter.gson.GsonConverterFactory.create())
            .build()
            .create(com.hulicode.feature.agent.data.remote.openai.OpenAIApi::class.java)
        val call = api.streamChatCompletion(
            "http://127.0.0.1:${server.localPort}/", "test", emptyMap(),
            com.hulicode.feature.agent.data.remote.openai.ChatCompletionRequest(model = "test", messages = emptyList(), stream = true)
        )
        try {
            withFirstContentTimeout(500) { guard ->
                val body = guard.awaitBody(call)
                body.use {
                    guard.attach { body.close() }
                    body.charStream().buffered().readLine()
                }
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(true, call.isCanceled)
        } finally {
            release.countDown()
            server.close()
            serverThread.join(1000)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun zero_timeout_does_not_limit_wait() = runTest {
        withFirstContentTimeout(0) { delay(1000) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun user_cancellation_closes_body_without_timeout_conversion() = runTest {
        var closed = false
        var cancellation = false
        val job = launch {
            try {
                withFirstContentTimeout(1000) { guard ->
                    guard.attach { closed = true }
                    awaitCancellation()
                }
            } catch (e: CancellationException) {
                cancellation = true
                throw e
            }
        }
        runCurrent()
        advanceTimeBy(50)
        job.cancel()
        job.join()
        assertEquals(true, closed)
        assertEquals(true, cancellation)
    }

    /**
     * 复刻 provider 的流式结构：重试循环跑在 channelFlow 里，attempt 由首字节超时兜底。
     *
     * buffer(0) 使 send 成为会合点：首个元素被消费端取走后，第二次 send 挂起等待下一个
     * 接收者，100ms 定时器恰在此期间触发——首字节超时的取消信号落在挂起的 send 上，
     * 这正是线上「Flow exception transparency is violated / LLM 调用失败」的触发路径。
     * 因此 provider 侧必须用 channelFlow + send（adapter 有注释说明），若退回 flow + emit，
     * 本测试会以 IllegalStateException（透明性违规）失败。
     */
    @Test
    fun firstContent_timeout_during_suspended_send_retries_cleanly() = runTest {
        val events = mutableListOf<String>()
        var attempt = 0
        val chunks = channelFlow {
            streamWithStaircaseRetry(
                maxRetries = 1,
                attemptOnce = { onContent ->
                    withFirstContentTimeout(100) { guard ->
                        if (attempt++ == 0) {
                            send("content-1")
                            // 会合点挂起（消费端 delay 中），超时取消信号落点
                            send("content-2")
                            org.junit.Assert.fail("首次尝试应在挂起的 send 上被首字节超时打断")
                        } else {
                            onContent()
                            guard.receivedContent()
                            send("recovered")
                        }
                    }
                },
                onRetry = { a, _, _ -> send("retry-$a") }
            )
        }.buffer(0)

        chunks.collect {
            delay(1_000)
            events.add(it)
        }
        assertEquals(listOf("content-1", "retry-1", "recovered"), events)
    }

    @Test
    fun partialContentDisconnect_retriesAndRecovers() = runTest {
        var requests = 0
        val retries = mutableListOf<Int>()
        streamWithStaircaseRetry(
            maxRetries = 2,
            backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
            attemptOnce = { onContent ->
                requests++
                onContent()
                // 退后台链路被收回：已吐字后断流，重发后成功（上层 Retrying 清空半截正文）。
                if (requests == 1) throw IOException("Connection reset")
            },
            onRetry = { attempt, _, _ -> retries.add(attempt) },
            jitterRandom = { 0.0 }
        )
        assertEquals(2, requests)
        assertEquals(listOf(1), retries)
    }

    @Test
    fun partialContentDisconnect_exhaustsConfiguredRetries() = runTest {
        var requests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 2,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                attemptOnce = { onContent ->
                    requests++
                    onContent()
                    throw IOException("Connection reset")
                },
                jitterRandom = { 0.0 }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            // 已吐字断流重发仍受用户重试次数约束：首次 + 2 次重试。
            assertEquals(3, requests)
        }
    }

    @Test
    fun partialContentDisconnect_separateLimitCapsResendsBelowUserRetries() = runTest {
        // 用户次数填 6（甚至 1000）也不封顶未吐字重试；但已吐字整请求重发
        // 单独限 POST_CONTENT_RESEND_LIMIT 次，与用户次数取小，防重复计费。
        var requests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 6,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                attemptOnce = { onContent ->
                    requests++
                    onContent()
                    throw IOException("Connection reset")
                },
                jitterRandom = { 0.0 }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1 + POST_CONTENT_RESEND_LIMIT, requests)
        }
    }

    @Test
    fun partialContentResendLimit_isWholeRoundAcrossStages() = runTest {
        // 第一阶段已吐字重发用满限次后成功；管线纠正进入第二阶段时计数
        // 续起不清零，第二阶段再已吐字断流不再重发（整轮限次）。
        var usedPostContentResends = 0
        var firstStageRequests = 0
        streamWithStaircaseRetry(
            maxRetries = 1000,
            backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
            alreadyUsedPostContentResends = usedPostContentResends,
            onPostContentResend = { usedPostContentResends++ },
            attemptOnce = { onContent ->
                firstStageRequests++
                onContent()
                if (firstStageRequests <= POST_CONTENT_RESEND_LIMIT) {
                    throw IOException("Connection reset")
                }
            },
            jitterRandom = { 0.0 }
        )
        assertEquals(POST_CONTENT_RESEND_LIMIT, usedPostContentResends)

        var secondStageRequests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 1000,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                alreadyUsedRetries = usedPostContentResends,
                alreadyUsedPostContentResends = usedPostContentResends,
                onPostContentResend = { usedPostContentResends++ },
                attemptOnce = { onContent ->
                    secondStageRequests++
                    onContent()
                    throw IOException("Connection reset")
                },
                jitterRandom = { 0.0 }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, secondStageRequests)
        }
    }

    @Test
    fun eofSubstringDoesNotCountAsDisconnect_butWholeWordDoes() {
        assertFalse(isPostContentResendable(IOException("thereof"), recentlyBackgrounded = false))
        assertTrue(isPostContentResendable(IOException("unexpected EOF"), recentlyBackgrounded = false))
        assertEquals(RetryErrorKind.NETWORK, IOException("thereof").toRetryErrorInfo().kind)
        assertEquals(
            RetryErrorKind.CONNECTION_RESET,
            IOException("unexpected eof").toRetryErrorInfo().kind
        )
    }

    @Test
    fun plain402WithRateLimitText_isDeterministicNotRateLimit() {
        val error = IllegalStateException("rate limit", httpError(402))
        assertFalse(isRateLimitError(error))
        assertTrue(isDeterministicClientError(error))
    }

    @Test
    fun networkStatusColdStart_countsAsBackgroundUntilForegroundSignal() {
        NetworkStatus.resetToColdStartForTest()
        try {
            assertTrue(NetworkStatus.isInBackground)
            assertTrue(NetworkStatus.wasRecentlyBackgrounded())
            NetworkStatus.updateBackground(false)
            assertFalse(NetworkStatus.isInBackground)
            assertFalse(NetworkStatus.wasRecentlyBackgrounded())
        } finally {
            NetworkStatus.clearBackgroundHistory()
        }
    }

    @Test
    fun partialContentGenericIo_foregroundDoesNotResend_backgroundRecovers() = runTest {
        // 前台收紧：泛化 IOException（无重置文案）不算真传输层断流，不重发。
        NetworkStatus.clearBackgroundHistory()
        var foregroundRequests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 6,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                attemptOnce = { onContent ->
                    foregroundRequests++
                    onContent()
                    throw IOException("unexpected parse failure")
                },
                jitterRandom = { 0.0 }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, foregroundRequests)
        }
        assertFalse(isPostContentResendable(IOException("boom"), recentlyBackgrounded = false))
        assertTrue(isPostContentResendable(IOException("boom"), recentlyBackgrounded = true))
        // 连接建立类失败吐字后出现不算断流，后台也不放行。
        assertFalse(isPostContentResendable(ConnectException("refused"), recentlyBackgrounded = true))
        assertFalse(isPostContentResendable(UnknownHostException("dns"), recentlyBackgrounded = true))

        // 退后台放宽：系统收回链路的泛化 IOException 仍能重发恢复。
        NetworkStatus.updateBackground(true)
        try {
            var backgroundRequests = 0
            streamWithStaircaseRetry(
                maxRetries = 6,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                attemptOnce = { onContent ->
                    backgroundRequests++
                    onContent()
                    if (backgroundRequests == 1) throw IOException("socket operation failed")
                },
                jitterRandom = { 0.0 }
            )
            assertEquals(2, backgroundRequests)
        } finally {
            NetworkStatus.clearBackgroundHistory()
        }
    }

    @Test
    fun partialContentStreamApiError_doesNotResend() = runTest {
        var requests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 2,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                attemptOnce = { onContent ->
                    requests++
                    onContent()
                    // 结构化服务端错误已吐字不重发，避免重复计费/同样失败。
                    throw StreamApiException("server_error", "boom")
                },
                jitterRandom = { 0.0 }
            )
            org.junit.Assert.fail("Expected StreamApiException")
        } catch (_: StreamApiException) {
            assertEquals(1, requests)
        }
    }

    @Test
    fun http2StreamReset_beforeContent_retriesWithBackoff() = runTest {
        var requests = 0
        val retryKinds = mutableListOf<RetryErrorKind>()
        streamWithStaircaseRetry(
            maxRetries = 2,
            backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
            attemptOnce = { onContent ->
                requests++
                if (requests == 1) throw IOException("stream was reset: INTERNAL_ERROR")
                onContent()
            },
            onRetry = { _, _, error -> retryKinds.add(error.kind) },
            jitterRandom = { 0.0 }
        )
        // 未吐字：退避后重发成功，UI 收到连接中断类别而非泛化网络错误。
        assertEquals(2, requests)
        assertEquals(listOf(RetryErrorKind.CONNECTION_RESET), retryKinds)
    }

    @Test
    fun http2StreamReset_afterContent_retries() = runTest {
        var requests = 0
        val retryKinds = mutableListOf<RetryErrorKind>()
        streamWithStaircaseRetry(
            maxRetries = 2,
            backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
            attemptOnce = { onContent ->
                requests++
                onContent()
                if (requests == 1) throw IOException("stream was reset: INTERNAL_ERROR")
            },
            onRetry = { _, _, error -> retryKinds.add(error.kind) },
            jitterRandom = { 0.0 }
        )
        // 已吐字后 HTTP/2 流重置属传输层断流：退避重发，UI 收到连接中断类别。
        assertEquals(2, requests)
        assertEquals(listOf(RetryErrorKind.CONNECTION_RESET), retryKinds)
    }

    @Test
    fun partialContentDisconnect_withRetriesDisabled_doesNotRetry() = runTest {
        var requests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 0,
                attemptOnce = { onContent ->
                    requests++
                    onContent()
                    throw IOException("Connection reset")
                }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, requests)
        }
    }

    @Test
    fun offlineWait_longerThanThirtySeconds_doesNotBurnRetry() = runTest {
        var requests = 0
        NetworkStatus.update(false)
        try {
            // 退后台网络被收回约 1 分钟才恢复：等待期间不发请求、不烧重试次数。
            backgroundScope.launch {
                delay(60_000)
                NetworkStatus.update(true)
            }
            streamWithStaircaseRetry(
                maxRetries = 1,
                backoff = RetryBackoff(baseDelayMs = 1, maxDelayMs = 1),
                attemptOnce = { onContent ->
                    requests++
                    if (requests == 1) throw IOException("Connection reset")
                    onContent()
                },
                jitterRandom = { 0.0 }
            )
            assertEquals(2, requests)
        } finally {
            NetworkStatus.update(true)
        }
    }

    private fun httpError(code: Int): HttpException =
        HttpException(Response.error<Any>(code, "{}".toResponseBody(null)))

    private fun rawHttpError(code: Int): HttpException {
        val raw = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://example.com/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(code)
            .message("Unexpected")
            .build()
        return HttpException(Response.error<Any>("{}".toResponseBody(null), raw))
    }

    /** 带 `Retry-After` 头的错误（默认 429），用于验证服务端指定的等待优先于指数退避。 */
    /** HTTP 403 余额不足：响应体带 Insufficient account balance 与 INSUFFICIENT_BALANCE 码。 */
    private fun httpBalanceError(retryAfter: String? = null): HttpException {
        val body = """{"error":{"message":"Insufficient account balance","code":"INSUFFICIENT_BALANCE"}}"""
        if (retryAfter == null) {
            return HttpException(Response.error<Any>(403, body.toResponseBody(null)))
        }
        val raw = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://example.com/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(403)
            .message("Forbidden")
            .header("Retry-After", retryAfter)
            .build()
        return HttpException(Response.error<Any>(body.toResponseBody(null), raw))
    }

    private fun httpErrorWithRetryAfter(retryAfter: String, code: Int = 429): HttpException {
        val raw = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://example.com/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(code)
            .message("Error")
            .header("Retry-After", retryAfter)
            .build()
        return HttpException(Response.error<Any>("{}".toResponseBody(null), raw))
    }

    @Test
    fun default_backoff_doubles_then_caps() {
        assertEquals(
            listOf(1000L, 2000L, 4000L, 8000L, 10000L, 10000L, 10000L),
            (0..6).map { exponentialDelayMillis(it, jitterRandom = { 0.0 }) }
        )
    }

    @Test
    fun custom_backoff_controls_base_and_cap() {
        val backoff = RetryBackoff(baseDelayMs = 60_000L, maxDelayMs = 300_000L)
        assertEquals(
            listOf(60_000L, 120_000L, 240_000L, 300_000L, 300_000L),
            (0..4).map { exponentialDelayMillis(it, backoff, jitterRandom = { 0.0 }) }
        )
    }

    @Test
    fun retryStaircase_waits_configured_backoff() = runTest {
        var attempts = 0
        val retryTimes = mutableListOf<Long>()
        try {
            retryStaircase<Unit>(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 2_000L, maxDelayMs = 5_000L),
                onRetry = { _, _, _ -> retryTimes += testScheduler.currentTime },
                jitterRandom = { 0.0 }
            ) {
                attempts++
                throw IOException("boom")
            }
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(4, attempts)
        }
        // 重试回调发生在每段等待之前：2s → +2s → +4s → +5s（封顶）
        assertEquals(listOf(0L, 2_000L, 6_000L), retryTimes)
        assertEquals(11_000L, testScheduler.currentTime)
    }

    @Test
    fun retry_after_capped_at_sixty_seconds_by_default() {
        assertEquals(30_000L, retryDelayMillis(0, httpErrorWithRetryAfter("30")))
        assertEquals(60_000L, retryDelayMillis(0, httpErrorWithRetryAfter("120")))
    }

    @Test
    fun retry_after_follows_raised_max_delay() {
        val backoff = RetryBackoff(baseDelayMs = 1_000L, maxDelayMs = 300_000L)
        assertEquals(5_000L, retryDelayMillis(0, httpErrorWithRetryAfter("5"), backoff))
        assertEquals(120_000L, retryDelayMillis(0, httpErrorWithRetryAfter("120"), backoff))
        assertEquals(300_000L, retryDelayMillis(0, httpErrorWithRetryAfter("600"), backoff))
    }

    @Test
    fun http_429_maps_to_rate_limit() {
        val info = httpError(429).toRetryErrorInfo()
        assertEquals(RetryErrorKind.RATE_LIMIT, info.kind)
        assertEquals(429, info.statusCode)
    }

    @Test
    fun http_5xx_maps_to_server_error() {
        assertEquals(RetryErrorKind.SERVER_ERROR, httpError(500).toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SERVER_OVERLOADED, httpError(503).toRetryErrorInfo().kind)
        assertEquals(503, httpError(503).toRetryErrorInfo().statusCode)
        assertEquals(RetryErrorKind.GATEWAY_TIMEOUT, httpError(502).toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.GATEWAY_TIMEOUT, httpError(504).toRetryErrorInfo().kind)
        assertEquals(504, httpError(504).toRetryErrorInfo().statusCode)
    }

    @Test
    fun gateway_502_and_504_respectConfiguredRetriesAndUseLongerBackoff() {
        // 502 与 504 同为网关类：触发瘦身判定、退避下限一致
        assertTrue(isGatewayTimeoutError(httpError(502)))
        assertTrue(isGatewayTimeoutError(httpError(504)))
        assertTrue(isGatewayTimeoutError(StreamApiException("502", "bad gateway")))
        assertTrue(isGatewayTimeoutError(StreamApiException("bad_gateway", "bad gateway")))
        assertFalse(isGatewayTimeoutError(httpError(500)))
        assertFalse(isGatewayTimeoutError(RuntimeException("tokens used: 1504")))
        // 总次数尊重用户设置，不再被封顶成 2（网关）或 20（普通错误）：填 1000 就是 1000
        assertEquals(1000, effectiveMaxRetries(httpError(502), 1000))
        assertEquals(1000, effectiveMaxRetries(httpError(504), 1000))
        assertEquals(1000, effectiveMaxRetries(httpError(500), 1000))
        assertEquals(0, effectiveMaxRetries(httpError(504), 0))
        assertEquals(0, effectiveMaxRetries(httpError(500), -3))
        assertEquals(5_000L, retryDelayMillis(0, httpError(502), jitterRandom = { 0.0 }))
        // 退避封顶保留：第 100 次重试单次等待仍不超过 30 秒
        assertEquals(30_000L, retryDelayMillis(100, httpError(504), jitterRandom = { 0.0 }))
    }

    @Test
    fun gateway_stageBudget_onlyTriggersSlimming_notTotalCap() {
        val stage = GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE
        // 大上下文 504 零原样重发：阶段预算恒为 0，第一次失败就抛回上层瘦身
        assertEquals(0, stage)
        assertEquals(0, effectiveMaxRetries(httpError(504), 1000, gatewayStageRetries = stage))
        // 瘦身重发不计入用户次数：已用原样重试从总次数里扣，阶段预算不变
        assertEquals(
            0,
            effectiveMaxRetries(httpError(504), 1000, gatewayStageRetries = stage, alreadyUsedRetries = 3)
        )
        // 瘦身五级用完后不设阶段预算：用户剩余次数全部继续重试（自定义生效）
        assertEquals(1000, effectiveMaxRetries(httpError(504), 1000, alreadyUsedRetries = 0))
        assertEquals(994, effectiveMaxRetries(httpError(504), 1000, alreadyUsedRetries = 6))
        // 阶段预算只收紧网关错误，普通错误仍用剩余总次数
        assertEquals(
            997,
            effectiveMaxRetries(httpError(500), 1000, gatewayStageRetries = stage, alreadyUsedRetries = 3)
        )
        // 阶段预算为 0 时用户次数再大也不原样重发大包；用完即停
        assertEquals(0, effectiveMaxRetries(httpError(504), 1, gatewayStageRetries = stage))
        assertEquals(
            0,
            effectiveMaxRetries(httpError(504), 6, gatewayStageRetries = stage, alreadyUsedRetries = 6)
        )
    }

    @Test
    fun stream_gatewayError_retriesConfiguredCount_notCappedAtTwoOrTwenty() = runTest {
        var attempts = 0
        val displayed = mutableListOf<Pair<Int, Int>>()
        try {
            streamWithStaircaseRetry(
                maxRetries = 25,
                backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
                attemptOnce = {
                    attempts++
                    throw httpError(504)
                },
                onRetry = { attempt, max, _ -> displayed += attempt to max },
                jitterRandom = { 0.0 }
            )
            org.junit.Assert.fail("Expected HttpException")
        } catch (_: HttpException) {
            // 首次 + 25 次重试；UI 展示始终是第 x/25 次，不变成 x/2
            assertEquals(26, attempts)
            assertEquals((1..25).map { it to 25 }, displayed)
        }
    }

    @Test
    fun stream_badResponseStatusCode400_retriesThenRecovers() = runTest {
        // 线上形态 HTTP 400 openai_error/bad_response_status_code：此前确定性
        // 快速失败一次都不重试；现在按网关类瞬时错误退避重发，恢复即继续。
        var attempts = 0
        val displayed = mutableListOf<Pair<Int, Int>>()
        streamWithStaircaseRetry(
            maxRetries = 6,
            backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
            attemptOnce = {
                attempts++
                if (attempts < 3) {
                    throw HttpException(
                        Response.error<Any>(
                            400,
                            ("""{"error":{"message":"openai_error",""" +
                                """"code":"bad_response_status_code"}}""").toResponseBody(null)
                        )
                    ).enrichWithHttpErrorBody()
                }
            },
            onRetry = { attempt, max, info ->
                displayed += attempt to max
                assertEquals(RetryErrorKind.SERVER_ERROR, info.kind)
                assertEquals(400, info.statusCode)
            },
            jitterRandom = { 0.0 }
        )
        assertEquals(3, attempts)
        assertEquals(listOf(1 to 6, 2 to 6), displayed)
    }

    @Test
    fun stream_badResponseStatusCode504_retriesThenRecovers() = runTest {
        // 线上形态 HTTP 504 openai_error/bad_response_status_code（外层直接
        // 504、不包 400）：此前包装识别只认 400，上游码解析为未知，
        // 网关判定/瘦身触发不了；现在外层 504 即上游码，按网关超时重试。
        val error = HttpException(
            Response.error<Any>(
                504,
                ("""{"error":{"message":"openai_error",""" +
                    """"code":"bad_response_status_code"}}""").toResponseBody(null)
            )
        ).enrichWithHttpErrorBody()
        assertEquals(504, error.badResponseUpstreamStatusCode())
        assertTrue(error.isBadResponseStatusCodeError())
        assertTrue(isGatewayTimeoutError(error))
        assertTrue(isRetriableNetworkError(error))
        assertEquals(RetryErrorKind.GATEWAY_TIMEOUT, error.toRetryErrorInfo().kind)
        assertEquals(504, error.toRetryErrorInfo().statusCode)

        var attempts = 0
        streamWithStaircaseRetry(
            maxRetries = 6,
            backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
            attemptOnce = {
                attempts++
                if (attempts < 3) {
                    throw HttpException(
                        Response.error<Any>(
                            504,
                            ("""{"error":{"message":"openai_error",""" +
                                """"code":"bad_response_status_code"}}""").toResponseBody(null)
                        )
                    ).enrichWithHttpErrorBody()
                }
            },
            jitterRandom = { 0.0 }
        )
        assertEquals(3, attempts)
    }

    @Test
    fun stream_gateway504AfterContent_resendsWithinPostContentLimit() = runTest {
        // 思考/正文已流出一段后网关 504 掐断：此前结构化错误已吐字
        // 一律不重发、整轮直接报错；现在按已吐字限次重发并恢复。
        assertTrue(isPostContentResendable(httpError(504), recentlyBackgrounded = false))
        assertTrue(isPostContentResendable(httpError(502), recentlyBackgrounded = false))
        assertFalse(isPostContentResendable(httpError(500), recentlyBackgrounded = false))

        var attempts = 0
        streamWithStaircaseRetry(
            maxRetries = 1000,
            backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
            attemptOnce = { onContent ->
                attempts++
                onContent()
                if (attempts <= POST_CONTENT_RESEND_LIMIT) throw httpError(504)
            },
            jitterRandom = { 0.0 }
        )
        assertEquals(POST_CONTENT_RESEND_LIMIT + 1, attempts)
    }

    /**
     * 模拟 LlmRequestPipeline 的跨阶段累计：瘦身阶段零原样重发、瘦身重发
     * 不计入用户次数，瘦身用完后以最小包用满用户设置值原样重试。
     */
    @Test
    fun stream_slimStages_thenContinueWithRemainingConfiguredRetries() = runTest {
        val userMaxRetries = 10
        var attempts = 0
        var consumed = 0
        val displayed = mutableListOf<Int>()
        val stageBudgets = listOf(
            GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE,
            GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE,
            null
        )
        for (stageBudget in stageBudgets) {
            try {
                streamWithStaircaseRetry(
                    maxRetries = userMaxRetries,
                    backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
                    gatewayStageRetries = stageBudget,
                    alreadyUsedRetries = consumed,
                    attemptOnce = {
                        attempts++
                        throw httpError(504)
                    },
                    onRetry = { attempt, max, _ ->
                        consumed++
                        assertEquals(userMaxRetries, max)
                        displayed += attempt
                    },
                    jitterRandom = { 0.0 }
                )
                org.junit.Assert.fail("Expected HttpException")
            } catch (_: HttpException) {
                // 瘦身重发不计入用户次数（与流水线一致），不消耗 consumed
            }
        }
        // 两级瘦身各 1 次发送（零原样重发）+ 最小包首次与用户全部重试
        assertEquals(2 + 1 + userMaxRetries, attempts)
        assertEquals(userMaxRetries, consumed)
        assertEquals((1..userMaxRetries).toList(), displayed)
    }

    @Test
    fun http_504_uses_longer_backoff() {
        assertEquals(5_000L, retryDelayMillis(0, httpError(504), jitterRandom = { 0.0 }))
        assertEquals(10_000L, retryDelayMillis(1, httpError(504), jitterRandom = { 0.0 }))
        assertEquals(30_000L, retryDelayMillis(5, httpError(504), jitterRandom = { 0.0 }))
    }

    @Test
    fun timeout_exceptions_map_to_timeout() {
        assertEquals(RetryErrorKind.TIMEOUT, SocketTimeoutException().toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.TIMEOUT, InterruptedIOException().toRetryErrorInfo().kind)
    }

    @Test
    fun network_exceptions_map_to_specific_kinds() {
        assertEquals(RetryErrorKind.DNS_FAILED, UnknownHostException().toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_REFUSED, ConnectException().toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SSL_ERROR, SSLException("handshake failed").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_RESET, IOException("Connection reset by peer").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_RESET, IOException("unexpected end of stream").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.NETWORK, IOException("SSE 流被中断").toRetryErrorInfo().kind)
        // HTTP/2 流重置（OkHttp StreamResetException 文案）归连接中断且可重试
        assertEquals(
            RetryErrorKind.CONNECTION_RESET,
            IOException("stream was reset: INTERNAL_ERROR").toRetryErrorInfo().kind
        )
        assertEquals(
            RetryErrorKind.CONNECTION_RESET,
            IOException("stream was reset: REFUSED_STREAM").toRetryErrorInfo().kind
        )
        assertEquals(true, isRetriableNetworkError(IOException("stream was reset: INTERNAL_ERROR")))
        // 被包装成非 IOException 时靠文案兜底：可重试 + 归类连接中断
        val wrapped = IllegalStateException(
            "LLM stream failed", IOException("stream was reset: INTERNAL_ERROR")
        )
        assertEquals(RetryErrorKind.CONNECTION_RESET, wrapped.toRetryErrorInfo().kind)
        assertEquals(
            true,
            isRetriableNetworkError(IllegalStateException("stream was reset: INTERNAL_ERROR"))
        )
    }

    @Test
    fun nonstandard_http_status_maps_to_network_retry() {
        val info = rawHttpError(120).toRetryErrorInfo()
        assertEquals(RetryErrorKind.NETWORK, info.kind)
        assertEquals(120, info.statusCode)
        assertEquals(true, isRetriableNetworkError(rawHttpError(120)))
    }

    @Test
    fun stream_api_codes_map_to_specific_kinds() {
        assertEquals(RetryErrorKind.RATE_LIMIT, StreamApiException("rate_limit_exceeded", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.RATE_LIMIT, StreamApiException("insufficient_quota", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SERVER_OVERLOADED, StreamApiException("server_is_overloaded", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SERVER_ERROR, StreamApiException("internal_error", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.UNKNOWN, StreamApiException("some_other", "m").toRetryErrorInfo().kind)
    }

    @Test
    fun retriable_network_error_classification() {
        // 429 归多 Key 切换，不再走网络重试
        assertEquals(false, isRetriableNetworkError(httpError(429)))
        // 408 与 5xx 仍视为瞬时故障
        assertEquals(true, isRetriableNetworkError(httpError(408)))
        assertEquals(true, isRetriableNetworkError(httpError(500)))
        assertEquals(true, isRetriableNetworkError(httpError(503)))
        // 鉴权/权限/计费类由多 Key 切换处理，不走同 Key 网络重试
        // （普通 403 无 Key 可切时改走退避重试，见下方确定性判定）
        assertEquals(false, isRetriableNetworkError(httpError(401)))
        assertEquals(false, isRetriableNetworkError(httpError(402)))
        assertEquals(false, isRetriableNetworkError(httpError(403)))
        // 流内限流/额度码同样直接交给多 Key 切换
        assertEquals(false, isRetriableNetworkError(StreamApiException("rate_limit_exceeded", "m")))
        assertEquals(false, isRetriableNetworkError(StreamApiException("insufficient_quota", "m")))
        // 流内服务端故障仍可重试
        assertEquals(true, isRetriableNetworkError(StreamApiException("server_is_overloaded", "m")))
        // 流内请求参数/上下文超限错误不应原样重试；上下文超限交给上层压缩后重发
        assertEquals(false, isRetriableNetworkError(StreamApiException("InvalidParameter", "m")))
        assertEquals(false, isRetriableNetworkError(StreamApiException("BadRequest", "m")))
        assertEquals(
            false,
            isRetriableNetworkError(
                StreamApiException("InvalidParameter", "Input exceeds the context limit (1048568 tokens). Please shorten the input.")
            )
        )
    }

    @Test
    fun stream_contextOverflow_isNotRetriedByStaircase() = runTest {
        var attempts = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
                attemptOnce = {
                    attempts++
                    throw StreamApiException(
                        "InvalidParameter",
                        "Input exceeds the context limit (1048568 tokens). Please shorten the input."
                    )
                }
            )
            org.junit.Assert.fail("Expected context overflow exception")
        } catch (_: StreamApiException) {
            assertEquals(1, attempts)
        }
    }

    @Test
    fun status_code_null_for_non_http_errors() {
        assertNull(SocketTimeoutException().toRetryErrorInfo().statusCode)
        assertNull(IOException().toRetryErrorInfo().statusCode)
        assertNull(StreamApiException("server_is_overloaded", "m").toRetryErrorInfo().statusCode)
    }

    @Test
    fun retryStaircase_retries_error_codes_beyond_network_errors() = runTest {
        var attempts = 0
        try {
            retryStaircase<Unit>(
                maxRetries = 2,
                backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L)
            ) {
                attempts++
                throw IllegalStateException("HTTP 400 invalid_request_error")
            }
            org.junit.Assert.fail("Expected IllegalStateException")
        } catch (_: IllegalStateException) {
            assertEquals(3, attempts)
        }
        assertEquals(true, isRetriableConversationError(IllegalStateException("HTTP 400 bad request")))
        assertEquals(false, isRetriableConversationError(StreamApiException(
            "InvalidParameter",
            "Input exceeds the context limit (1048568 tokens). Please shorten the input."
        )))
        assertEquals(false, isRetriableConversationError(StreamApiException(
            "request_too_large",
            "request body exceeds limit"
        )))
    }

    /** 单 Key 无候选可切时，429 由调用方按限流退避重试（Retry-After 优先、指数退避兑底）。 */
    @Test
    fun single_key_429_retries_with_backoff_instead_of_failing() = runTest {
        var attempts = 0
        val result = retryStaircase(
            maxRetries = 3,
            backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
            jitterRandom = { 0.0 }
        ) {
            attempts++
            if (attempts < 3) throw httpError(429)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
        // 两次限流退避：10ms + 20ms
        assertEquals(30L, testScheduler.currentTime)
    }

    /**
     * 回归：流内鉴权/权限/计费码必须进不可重试集合，否则会被判可重试而绕过切 Key 回调、
     * 同 Key 反复重试。覆盖 Anthropic type 与 Gemini status 两套别名及数字码。
     */
    @Test
    fun stream_auth_permission_billing_codes_are_not_retriable() {
        listOf(
            "authentication_error", "invalid_api_key", "permission_error",
            "PERMISSION_DENIED", "UNAUTHENTICATED", "unauthorized", "forbidden",
            "billing_error", "401", "402", "403"
        ).forEach { code ->
            assertEquals(
                "流内码 $code 应不可重试、先走切 Key",
                false, isRetriableNetworkError(StreamApiException(code, "m"))
            )
        }
    }

    /** Anthropic/Gemini 服务端别名与数字码的重试/限流/UI 分类。 */
    @Test
    fun anthropic_gemini_alias_classification() {
        // Gemini RESOURCE_EXHAUSTED（429）：限流，不可重试、先切 Key，耗尽后按限流退避
        val exhausted = StreamApiException("RESOURCE_EXHAUSTED", "m")
        assertEquals(false, isRetriableNetworkError(exhausted))
        assertEquals(true, isRateLimitError(exhausted))
        assertEquals(RetryErrorKind.RATE_LIMIT, exhausted.toRetryErrorInfo().kind)

        // Gemini UNAVAILABLE（503）/ Anthropic overloaded_error（529）：服务端过载，同 Key 重试
        listOf("UNAVAILABLE", "overloaded_error", "503", "529").forEach { code ->
            val e = StreamApiException(code, "m")
            assertEquals("流内码 $code 应可重试", true, isRetriableNetworkError(e))
            assertEquals("流内码 $code 不是限流", false, isRateLimitError(e))
            assertEquals(RetryErrorKind.SERVER_OVERLOADED, e.toRetryErrorInfo().kind)
        }

        // Gemini DEADLINE_EXCEEDED（504）：网关超时，同 Key 重试
        listOf("DEADLINE_EXCEEDED", "504").forEach { code ->
            val e = StreamApiException(code, "m")
            assertEquals(true, isRetriableNetworkError(e))
            assertEquals(RetryErrorKind.GATEWAY_TIMEOUT, e.toRetryErrorInfo().kind)
        }

        // Anthropic api_error（500）/ Gemini INTERNAL：服务端错误，同 Key 重试
        listOf("api_error", "INTERNAL", "500", "502").forEach { code ->
            val e = StreamApiException(code, "m")
            assertEquals(true, isRetriableNetworkError(e))
            assertEquals(RetryErrorKind.SERVER_ERROR, e.toRetryErrorInfo().kind)
        }

        // Anthropic not_found_error（404）：模型不存在，不可重试
        listOf("not_found_error", "model_not_found", "404").forEach { code ->
            val e = StreamApiException(code, "m")
            assertEquals("流内码 $code 应不可重试", false, isRetriableNetworkError(e))
            assertEquals(RetryErrorKind.UNKNOWN, e.toRetryErrorInfo().kind)
        }

        // 数字码 429（Gemini error.code 优先于 status 被取到）：限流且带状态码给 UI
        val numeric429 = StreamApiException("429", "m")
        assertEquals(false, isRetriableNetworkError(numeric429))
        assertEquals(true, isRateLimitError(numeric429))
        assertEquals(RetryErrorKind.RATE_LIMIT, numeric429.toRetryErrorInfo().kind)
        assertEquals(429, numeric429.toRetryErrorInfo().statusCode)
        assertEquals(503, StreamApiException("503", "m").toRetryErrorInfo().statusCode)

        // 408 可重试；区间外私有 errcode 与未知码保持原有「默认可重试」语义
        assertEquals(true, isRetriableNetworkError(StreamApiException("408", "m")))
        assertEquals(true, isRetriableNetworkError(StreamApiException("1002", "m")))
        assertEquals(true, isRetriableNetworkError(StreamApiException("some_other", "m")))
        assertEquals(true, isRetriableNetworkError(StreamApiException(null, "m")))
    }

    /** 流内鉴权/限流别名必须触发切 Key 回调，切换成功后退避再重发（不立即连打限流窗口）。 */
    @Test
    fun stream_auth_and_rate_limit_aliases_trigger_key_switch() = runTest {
        listOf("authentication_error", "PERMISSION_DENIED", "RESOURCE_EXHAUSTED", "429").forEach { code ->
            var attempts = 0
            var switchCalls = 0
            streamWithStaircaseRetry(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 10_000L, maxDelayMs = 10_000L),
                onKeyFailure = { _, canRetry ->
                    switchCalls++
                    canRetry
                },
                attemptOnce = {
                    attempts++
                    if (attempts == 1) throw StreamApiException(code, "m")
                },
                jitterRandom = { 0.0 }
            )
            assertEquals("流内码 $code 应触发切 Key", 1, switchCalls)
            assertEquals(2, attempts)
            // 每次切 Key 重发前按退避等待 10 秒（虚拟时间累计）。
            assertTrue(testScheduler.currentTime >= 10_000L)
        }
    }

    /** 服务端瞬时别名同 Key 退避重试，不触发切 Key 回调。 */
    @Test
    fun stream_server_aliases_retry_same_key_without_key_switch() = runTest {
        listOf("overloaded_error", "api_error", "UNAVAILABLE", "DEADLINE_EXCEEDED").forEach { code ->
            var attempts = 0
            var switchCalls = 0
            streamWithStaircaseRetry(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
                onKeyFailure = { _, _ ->
                    switchCalls++
                    true
                },
                attemptOnce = {
                    attempts++
                    if (attempts == 1) throw StreamApiException(code, "m")
                }
            )
            assertEquals("流内码 $code 不应触发切 Key", 0, switchCalls)
            assertEquals(2, attempts)
        }
    }

    /** jitter 只加不减（至多 +25%）、不越封顶、零退避保持零；注入固定随机值可精确断言。 */
    @Test
    fun backoff_jitter_only_adds_and_respects_cap() {
        assertEquals(1_000L, exponentialDelayMillis(0, jitterRandom = { 0.0 }))
        assertEquals(1_125L, exponentialDelayMillis(0, jitterRandom = { 0.5 }))
        assertEquals(1_250L, exponentialDelayMillis(0, jitterRandom = { 1.0 }))
        // 已达封顶时不再上浮
        assertEquals(10_000L, exponentialDelayMillis(6, jitterRandom = { 1.0 }))
        // 随机源越界时钳制，不产生负等待或超额等待
        assertEquals(1_000L, exponentialDelayMillis(0, jitterRandom = { -1.0 }))
        assertEquals(1_250L, exponentialDelayMillis(0, jitterRandom = { 2.0 }))
        val zero = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L)
        assertEquals(0L, exponentialDelayMillis(0, zero, jitterRandom = { 1.0 }))
        // 普通网络错误走带 jitter 的指数退避；504 的 5 秒下限同样只加不减
        assertEquals(1_250L, retryDelayMillis(0, IOException("boom"), jitterRandom = { 1.0 }))
        assertEquals(6_250L, retryDelayMillis(0, httpError(504), jitterRandom = { 1.0 }))
    }

    /** 服务端 Retry-After 精确遵守、不叠加 jitter。 */
    @Test
    fun retry_after_is_not_jittered() {
        assertEquals(30_000L, retryDelayMillis(0, httpErrorWithRetryAfter("30"), jitterRandom = { 1.0 }))
        val stream = StreamApiException("RESOURCE_EXHAUSTED", "m", retryAfterMillis = 7_000L)
        assertEquals(7_000L, retryDelayMillis(0, stream, jitterRandom = { 1.0 }))
    }

    /** 504 尊重 Retry-After：服务端等更久以服务端为准，更短也不早于 504 退避下限。 */
    @Test
    fun http_504_respects_retry_after() {
        assertEquals(
            20_000L,
            retryDelayMillis(0, httpErrorWithRetryAfter("20", code = 504), jitterRandom = { 0.0 })
        )
        assertEquals(
            5_000L,
            retryDelayMillis(0, httpErrorWithRetryAfter("2", code = 504), jitterRandom = { 0.0 })
        )
        // 与其它 Retry-After 一致封顶 60 秒；用户调大最大延迟后如实遵守
        assertEquals(
            60_000L,
            retryDelayMillis(0, httpErrorWithRetryAfter("120", code = 504), jitterRandom = { 0.0 })
        )
        val raised = RetryBackoff(baseDelayMs = 1_000L, maxDelayMs = 300_000L)
        assertEquals(
            120_000L,
            retryDelayMillis(0, httpErrorWithRetryAfter("120", code = 504), raised, jitterRandom = { 0.0 })
        )
        // 流内 DEADLINE_EXCEEDED 同样用 504 退避并尊重流内 retryAfterMillis
        assertEquals(
            5_000L,
            retryDelayMillis(0, StreamApiException("DEADLINE_EXCEEDED", "m"), jitterRandom = { 0.0 })
        )
        assertEquals(
            20_000L,
            retryDelayMillis(
                0,
                StreamApiException("DEADLINE_EXCEEDED", "m", retryAfterMillis = 20_000L),
                jitterRandom = { 0.0 }
            )
        )
    }

    @Test
    fun nonStreamTimeout_isAmbiguousAndNotRetried() = runTest {
        var attempts = 0
        try {
            retryStaircase(maxRetries = 3) {
                attempts++
                withRequestTimeout(10) { delay(1_000) }
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: AmbiguousRequestTimeoutException) {
            // 服务端可能已生成计费：只发一次，绝不自动重发。
            assertEquals(1, attempts)
            assertEquals(false, isRetriableConversationError(e))
        }
    }

    @Test
    fun deterministic400_isNotRetried() = runTest {
        var attempts = 0
        try {
            retryStaircase<Unit>(maxRetries = 5, backoff = RetryBackoff(0L, 0L)) {
                attempts++
                throw httpError(400)
            }
            org.junit.Assert.fail("Expected HttpException")
        } catch (_: HttpException) {
            assertEquals(1, attempts)
        }
        assertEquals(true, isDeterministicClientError(httpError(400)))
        // 2xx/3xx 以异常到达原样重发无意义，不进退避重试。
        assertEquals(true, isDeterministicClientError(rawHttpError(302)))
        assertEquals(true, isDeterministicClientError(HttpException(Response.success<Any>(null))))
        assertEquals(false, isDeterministicClientError(httpError(429)))
        assertEquals(false, isDeterministicClientError(httpError(503)))
    }

    /**
     * 余额/额度与普通 403 都不是确定性失败：先走切 Key（isRetriableNetworkError
     * 为 false），无 Key 可切时退避重试（余额至少 5 秒起、普通 403 与 429 同口径
     * 指数退避）；流内明确权限码与 401 仍确定性快速失败。
     */
    @Test
    fun balance_and_plain_403_are_not_deterministic_but_permission_codes_are() {
        assertFalse(isRetriableNetworkError(httpBalanceError()))
        assertFalse(isDeterministicClientError(httpBalanceError()))
        assertFalse(isDeterministicClientError(StreamApiException("insufficient_balance", "m")))
        assertFalse(isDeterministicClientError(StreamApiException("insufficient_quota", "m")))
        // 普通 403：原始 / enrich 包装 / 流内数字码都不确定性快速失败
        assertFalse(isDeterministicClientError(httpError(403)))
        assertFalse(isDeterministicClientError(httpError(403).enrichWithHttpErrorBody()))
        assertFalse(isDeterministicClientError(StreamApiException("403", "m")))
        assertFalse(isDeterministicClientError(IllegalStateException("wrapped", httpError(403))))
        // 流内明确权限码与鉴权码仍快速失败，不被普通 403 口径带偏
        assertTrue(isDeterministicClientError(StreamApiException("permission_error", "m")))
        assertTrue(isDeterministicClientError(StreamApiException("PERMISSION_DENIED", "m")))
        assertTrue(isDeterministicClientError(StreamApiException("forbidden", "m")))
        assertTrue(isDeterministicClientError(httpError(401)))
        assertTrue(isDeterministicClientError(httpError(402)))
        // UI 摘要：403 归 FORBIDDEN 并带状态码
        assertEquals(RetryErrorKind.FORBIDDEN, httpError(403).toRetryErrorInfo().kind)
        assertEquals(403, httpError(403).toRetryErrorInfo().statusCode)
        assertEquals(
            RetryErrorKind.FORBIDDEN,
            StreamApiException("403", "m").toRetryErrorInfo().kind
        )
    }

    /** 单 Key 普通 403：按用户重试次数指数退避重试（与 429 同口径），不再快速失败。 */
    @Test
    fun single_key_plain_403_retries_with_backoff_until_budget_exhausted() = runTest {
        var attempts = 0
        try {
            retryStaircase<Unit>(
                maxRetries = 2,
                backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
                jitterRandom = { 0.0 }
            ) {
                attempts++
                throw httpError(403)
            }
            org.junit.Assert.fail("Expected HttpException")
        } catch (e: HttpException) {
            assertEquals(403, e.code())
        }
        // 首次 + 2 次重试，等待 10ms + 20ms
        assertEquals(3, attempts)
        assertEquals(30L, testScheduler.currentTime)
    }

    /** 单 Key 普通 403 恢复后重试成功；带 Retry-After 时按服务端等待。 */
    @Test
    fun single_key_plain_403_recovers_and_retry_after_wins() = runTest {
        var attempts = 0
        val result = retryStaircase(
            maxRetries = 3,
            backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
            jitterRandom = { 0.0 }
        ) {
            attempts++
            if (attempts < 3) throw httpError(403)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(30L, testScheduler.currentTime)
        // Retry-After 优先于指数退避（与 429 同口径）
        assertEquals(
            7_000L,
            retryDelayMillis(0, httpErrorWithRetryAfter("7", code = 403), jitterRandom = { 0.0 })
        )
    }

    /** 流式普通 403 未吐字时退避重发；已吐字后绝不重发（保持原规则）。 */
    @Test
    fun stream_plain_403_retries_before_content_but_not_after() = runTest {
        var attempts = 0
        streamWithStaircaseRetry(
            maxRetries = 2,
            backoff = RetryBackoff(baseDelayMs = 10L, maxDelayMs = 20L),
            attemptOnce = {
                attempts++
                if (attempts < 2) throw httpError(403)
            },
            jitterRandom = { 0.0 }
        )
        assertEquals(2, attempts)
        assertEquals(10L, testScheduler.currentTime)

        var afterContentAttempts = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 3,
                backoff = RetryBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
                attemptOnce = { onContent ->
                    afterContentAttempts++
                    onContent()
                    throw httpError(403)
                }
            )
            org.junit.Assert.fail("Expected HttpException")
        } catch (e: HttpException) {
            assertEquals(403, e.code())
        }
        assertEquals(1, afterContentAttempts)
    }

    /** 余额退避：至少 5 秒起逐次翻倍封顶 60 秒；Retry-After 优先。 */
    @Test
    fun balance_backoff_five_seconds_doubling_capped_at_sixty_retry_after_wins() {
        assertEquals(
            listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L),
            (0..5).map { retryDelayMillis(it, httpBalanceError(), jitterRandom = { 0.0 }) }
        )
        // 流内余额码同口径，流内 retryAfterMillis 优先
        assertEquals(
            5_000L,
            retryDelayMillis(0, StreamApiException("insufficient_balance", "m"), jitterRandom = { 0.0 })
        )
        assertEquals(
            7_000L,
            retryDelayMillis(
                0,
                StreamApiException("insufficient_balance", "m", retryAfterMillis = 7_000L),
                jitterRandom = { 0.0 }
            )
        )
        // Retry-After 优先于 5 秒下限（服务端最清楚额度何时刷新），仍封顶 60 秒
        assertEquals(2_000L, retryDelayMillis(0, httpBalanceError(retryAfter = "2"), jitterRandom = { 0.0 }))
        assertEquals(60_000L, retryDelayMillis(0, httpBalanceError(retryAfter = "90"), jitterRandom = { 0.0 }))
        // enrich 包装后 Retry-After 沿 cause 链仍能取到
        val enriched = httpBalanceError(retryAfter = "9").enrichWithHttpErrorBody()
        assertEquals(9_000L, retryDelayMillis(0, enriched, jitterRandom = { 0.0 }))
    }

    /** 单 Key 余额不足：按用户重试次数退避重试（5 秒、10 秒），不再快速失败。 */
    @Test
    fun single_key_balance_retries_with_backoff_until_budget_exhausted() = runTest {
        var attempts = 0
        try {
            retryStaircase<Unit>(maxRetries = 2, jitterRandom = { 0.0 }) {
                attempts++
                throw httpBalanceError()
            }
            org.junit.Assert.fail("Expected HttpException")
        } catch (e: HttpException) {
            assertEquals(403, e.code())
        }
        // 首次 + 2 次重试，等待 5 秒 + 10 秒
        assertEquals(3, attempts)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    /** 单 Key 余额恢复后重试成功；流式同理（未吐字时）。 */
    @Test
    fun single_key_balance_recovers_and_succeeds() = runTest {
        var attempts = 0
        val result = retryStaircase(maxRetries = 3, jitterRandom = { 0.0 }) {
            attempts++
            if (attempts < 3) throw httpBalanceError()
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(15_000L, testScheduler.currentTime)

        var streamAttempts = 0
        streamWithStaircaseRetry(
            maxRetries = 2,
            attemptOnce = {
                streamAttempts++
                if (streamAttempts < 2) {
                    throw StreamApiException("insufficient_balance", "Insufficient account balance")
                }
            },
            jitterRandom = { 0.0 }
        )
        assertEquals(2, streamAttempts)
        // 非流式已等 15 秒，流式余额退避再等 5 秒
        assertEquals(20_000L, testScheduler.currentTime)
    }

    /**
     * 瞬时断流文案补全且沿 cause 链匹配：包装层无信息、cause 带断流文案或
     * IOException 时仍可重试并归类连接中断；结构化 401 优先于包装层断流词。
     */
    @Test
    fun transient_disconnect_messages_match_along_cause_chain() {
        listOf(
            "broken pipe", "connection closed", "connection aborted",
            "premature end of file", "stream closed", "stream aborted",
            "request aborted", "connection terminated"
        ).forEach { phrase ->
            val wrapped = IllegalStateException("LLM stream failed", RuntimeException(phrase))
            assertTrue("断流文案 $phrase 应可重试", isRetriableNetworkError(wrapped))
            assertEquals(
                "断流文案 $phrase 应归类连接中断",
                RetryErrorKind.CONNECTION_RESET,
                wrapped.toRetryErrorInfo().kind
            )
            assertTrue(isRetriableNetworkError(IllegalStateException(phrase)))
        }
        // cause 是 IOException 断流、包装层是普通异常：同样可重试
        val ioWrapped = IllegalStateException("LLM stream failed", IOException("Broken pipe"))
        assertTrue(isRetriableNetworkError(ioWrapped))
        assertEquals(RetryErrorKind.CONNECTION_RESET, ioWrapped.toRetryErrorInfo().kind)
        // 结构化错误优先：包装层带断流词但 cause 是 401，仍先走切 Key
        val authWrapped = IllegalStateException("connection closed", httpError(401))
        assertFalse(isRetriableNetworkError(authWrapped))
        // 包装的 503 / 流内服务端码沿 cause 链定性
        assertTrue(isRetriableNetworkError(IllegalStateException("wrapped", httpError(503))))
        assertFalse(
            isRetriableNetworkError(
                IllegalStateException("wrapped", StreamApiException("insufficient_balance", "m"))
            )
        )
    }

    @Test
    fun keySwitch_countsTowardTotalRetries() = runTest {
        var attempts = 0
        try {
            retryStaircase<Unit>(
                maxRetries = 2,
                backoff = RetryBackoff(0L, 0L),
                onKeyFailure = { _, _ -> true }
            ) {
                attempts++
                throw httpError(401)
            }
            org.junit.Assert.fail("Expected HttpException")
        } catch (_: HttpException) {
            // 首次 + 2 次 Key 切换重发，总次数不被切换重置放大。
            assertEquals(3, attempts)
        }
    }

    /** 裸 abort/aborted 不再算断流：只有明确的连接/流中断短语才可重试。 */
    @Test
    fun bareAbort_isNotTransientDisconnect() {
        assertFalse(isRetriableNetworkError(IllegalStateException("abort")))
        assertFalse(isRetriableNetworkError(IllegalStateException("aborted")))
        assertEquals(RetryErrorKind.UNKNOWN, IllegalStateException("abort").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.NETWORK, IOException("abort").toRetryErrorInfo().kind)
        // 明确短语仍可重试
        assertTrue(isRetriableNetworkError(IllegalStateException("connection aborted")))
        assertTrue(isRetriableNetworkError(IllegalStateException("request aborted")))
    }

    /** cause 链确定性错误优先否决外层瞬时/限流/余额包装。 */
    @Test
    fun deterministicCause_vetoesTransientAndSoftClassifications() {
        val serverWrapper = StreamApiException("server_error", "m").apply {
            initCause(httpError(401))
        }
        assertFalse(isRetriableNetworkError(serverWrapper))
        assertTrue(isDeterministicClientError(serverWrapper))

        val gatewayWrapper = IllegalStateException(
            "wrapped",
            StreamApiException("server_is_overloaded", "m").apply {
                initCause(StreamApiException("invalid_request_error", "bad param"))
            }
        )
        assertFalse(isRetriableNetworkError(gatewayWrapper))

        // 限流文案 + 鉴权 cause：不按限流退避
        assertFalse(isRateLimitError(IllegalStateException("rate limit", httpError(401))))
        assertTrue(isDeterministicClientError(IllegalStateException("rate limit", httpError(401))))

        // 余额包装 + 鉴权 cause：确定性快速失败，不按余额退避
        val balanceWithAuthCause = StreamApiException("insufficient_balance", "m").apply {
            initCause(StreamApiException("authentication_error", "bad key"))
        }
        assertFalse(balanceWithAuthCause.isBalanceOrQuotaError())
        assertTrue(isDeterministicClientError(balanceWithAuthCause))
    }
}
