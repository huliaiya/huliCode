package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_GATE_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRequestConcurrencyLimiterTest {
    @Test
    fun zeroMeansUnlimited() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 0) {
                releaseFirst.await()
            }
        }
        limiter.withPermit("provider-a", maxConcurrentRequests = 0) {
            secondEntered.complete(Unit)
        }

        assertTrue(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.await()
    }

    @Test
    fun cancellingQueuedRequestRemovesItFromTheQueue() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        val releaseFirst = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) { releaseFirst.await() }
        }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1, onQueued = { queued.complete(Unit) }) { }
        }

        queued.await()
        cancelled.cancelAndJoin()
        releaseFirst.complete(Unit)
        first.await()

        var nextEntered = false
        limiter.withPermit("provider-a", maxConcurrentRequests = 1) { nextEntered = true }
        assertTrue(nextEntered)
    }

    @Test
    fun queuesRequestsPerProviderAndAllowsOtherProvidersToProceed() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val secondQueuePosition = CompletableDeferred<Int>()

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                releaseFirst.await()
            }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit(
                "provider-a",
                maxConcurrentRequests = 1,
                onQueued = { secondQueuePosition.complete(it) }
            ) {
                secondEntered.complete(Unit)
            }
        }
        var otherProviderEntered = false
        limiter.withPermit("provider-b", maxConcurrentRequests = 1) {
            otherProviderEntered = true
        }

        assertFalse(secondEntered.isCompleted)
        assertEquals(1, secondQueuePosition.await())
        assertTrue(otherProviderEntered)

        releaseFirst.complete(Unit)
        first.await()
        second.await()
        assertTrue(secondEntered.isCompleted)
    }

    @Test
    fun raisingLimitAdmitsQueuedRequestsImmediately() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) { releaseFirst.await() }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                secondEntered.complete(Unit)
            }
        }
        assertFalse(secondEntered.isCompleted)
        limiter.updateLimit("provider-a", 2)
        second.await()
        assertTrue(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.await()
    }

    @Test
    fun staleSnapshotDoesNotOverwriteAuthoritativeLimit() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        // 配置保存写入权威上限 1；旧快照（不限/更高）到达不能覆盖或绕过。
        limiter.updateLimit("provider-a", 1)
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 0) {
                releaseFirst.await()
            }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 99) {
                secondEntered.complete(Unit)
            }
        }
        assertFalse(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.await()
        second.await()
        assertTrue(secondEntered.isCompleted)
    }

    @Test
    fun authoritativeUnlimitedIgnoresStaleFiniteSnapshot() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        limiter.updateLimit("provider-a", 0)
        val releaseFirst = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                releaseFirst.await()
            }
        }
        var secondEntered = false
        limiter.withPermit("provider-a", maxConcurrentRequests = 1) { secondEntered = true }
        assertTrue(secondEntered)
        releaseFirst.complete(Unit)
        first.await()
    }

    @Test
    fun backoffReleasesPermitForQueuedRequest() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        val secondEntered = CompletableDeferred<Unit>()
        var attempts = 0
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                retryStaircase(
                    maxRetries = 1,
                    backoff = RetryBackoff(baseDelayMs = 10_000, maxDelayMs = 10_000),
                    jitterRandom = { 0.0 }
                ) {
                    attempts++
                    if (attempts == 1) throw java.io.IOException("reset")
                    "ok"
                }
            }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                secondEntered.complete(Unit)
            }
        }
        // 退避等待期间许可已释放：第二个请求不等退避结束即可进入。
        second.await()
        assertTrue(secondEntered.isCompleted)
        assertEquals(1, attempts)
        testScheduler.advanceTimeBy(10_000)
        assertEquals("ok", first.await())
    }

    @Test
    fun removeLimit_retiresInFlightGateSoNewRequestsAreNotConstrainedByIt() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        limiter.updateLimit("provider-a", 1)
        val releaseFirst = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                releaseFirst.await()
            }
        }
        // 供应商删除后同 id 重建：新请求建新 gate，不被旧 gate 的在途
        // 计数/旧上限约束（旧请求继续用旧 gate 到结束）。
        limiter.removeLimit("provider-a")
        var secondEntered = false
        limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
            secondEntered = true
        }
        assertTrue(secondEntered)
        releaseFirst.complete(Unit)
        first.await()
    }

    @Test
    fun replaceAuthoritativeLimitsSyncsRestoredConfigAndAdmitsWaiters() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        limiter.updateLimit("provider-a", 1)
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                releaseFirst.await()
            }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 1) {
                secondEntered.complete(Unit)
            }
        }
        assertFalse(secondEntered.isCompleted)
        // 备份恢复把上限调高到 2：全量同步后排队者立即放行，
        // 不等当前请求结束，也不被恢复前的权威值压住。
        limiter.replaceAuthoritativeLimits(mapOf("provider-a" to 2))
        assertTrue(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.await()
        second.await()
    }

    @Test
    fun replaceAuthoritativeLimitsClearsRemovedProviderAndRemoveLimitForgets() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        limiter.updateLimit("provider-a", 1)
        // 恢复后 provider-a 已不在库里：权威值清除，新快照上限生效。
        limiter.replaceAuthoritativeLimits(emptyMap())
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-a", maxConcurrentRequests = 2) {
                releaseFirst.await()
            }
        }
        limiter.withPermit("provider-a", maxConcurrentRequests = 2) {
            secondEntered.complete(Unit)
        }
        assertTrue(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        first.await()

        // 删除供应商清权威值：同 id 重建不继承旧上限 1。
        limiter.updateLimit("provider-b", 1)
        limiter.removeLimit("provider-b")
        val releaseB = CompletableDeferred<Unit>()
        val secondBEntered = CompletableDeferred<Unit>()
        val firstB = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("provider-b", maxConcurrentRequests = 2) {
                releaseB.await()
            }
        }
        limiter.withPermit("provider-b", maxConcurrentRequests = 2) {
            secondBEntered.complete(Unit)
        }
        assertTrue(secondBEntered.isCompleted)
        releaseB.complete(Unit)
        firstB.await()
    }

    @Test
    fun freeGateLimit_isCleanedAgainstZeroAndLargeValues() = runTest {
        val limiter = ProviderRequestConcurrencyLimiter()
        // appControl/备份恢复写入 0 或 256 也绕不过免费并发 2。
        limiter.updateLimit(FREE_PROVIDER_GATE_ID, 256)
        val releases = List(2) { CompletableDeferred<Unit>() }
        val entered = List(2) { CompletableDeferred<Unit>() }
        val jobs = List(2) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                limiter.withPermit(FREE_PROVIDER_GATE_ID, maxConcurrentRequests = 0) {
                    entered[index].complete(Unit)
                    releases[index].await()
                }
            }
        }
        assertTrue(entered.all { it.isCompleted })
        var thirdEntered = false
        val third = async(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit(FREE_PROVIDER_GATE_ID, maxConcurrentRequests = 256) {
                thirdEntered = true
            }
        }
        assertFalse(thirdEntered)
        // 备份恢复全量同步写 0 同样压到 2，不放行第三个。
        limiter.replaceAuthoritativeLimits(mapOf(FREE_PROVIDER_GATE_ID to 0))
        assertFalse(thirdEntered)
        releases.forEach { it.complete(Unit) }
        jobs.forEach { it.await() }
        third.await()
        assertTrue(thirdEntered)
    }
}
