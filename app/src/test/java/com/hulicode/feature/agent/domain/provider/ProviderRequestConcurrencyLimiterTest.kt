package com.hulicode.feature.agent.domain.provider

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
}
