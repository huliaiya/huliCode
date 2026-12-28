package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.collections.ArrayDeque
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 退避期间临时释放并发许可的句柄（经协程上下文传递给重试层）：
 * 退避等待不占许可，排队请求可先行；退避结束重新排队获取。
 */
class RequestPermitSuspension internal constructor(
    private val releasePermit: () -> Unit,
    private val reacquirePermit: suspend () -> Unit
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestPermitSuspension>

    fun release() = releasePermit()
    suspend fun reacquire() = reacquirePermit()
}

@Singleton
class ProviderRequestConcurrencyLimiter @Inject constructor() {
    private val lock = Any()
    private val gates = mutableMapOf<String, Gate>()

    /** 用户调高并发上限后立即放行排队者，不等当前请求结束或新请求到达。 */
    fun updateLimit(providerId: String, maxConcurrentRequests: Int) {
        if (providerId.isBlank()) return
        val admitted = synchronized(lock) {
            val gate = gates[providerId] ?: return
            // 0 表示不限：已有排队者全部放行。
            gate.limit = if (maxConcurrentRequests <= 0) Int.MAX_VALUE else maxConcurrentRequests
            admitWaitersLocked(gate)
        }
        admitted.forEach { it.admitted.complete(Unit) }
    }

    suspend fun <T> withPermit(
        providerId: String,
        maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS,
        onQueued: suspend (Int) -> Unit = {},
        onAdmitted: suspend () -> Unit = {},
        block: suspend () -> T
    ): T {
        if (providerId.isBlank() || maxConcurrentRequests <= 0) return block()

        val gate = synchronized(lock) {
            val current = gates[providerId]
            val selected = if (current == null || current.users == 0 && current.limit != maxConcurrentRequests) {
                Gate(maxConcurrentRequests).also { gates[providerId] = it }
            } else {
                // 用户中途改并发上限即时生效：调高后立即放行排队者（见下方 admit），
                // 调低后不再放行到旧上限。
                current.limit = maxConcurrentRequests
                current
            }
            selected.users++
            selected
        }
        // 新请求带着调高后的上限到达时，先放行已有排队者再处理自己（公平序）。
        admitWaiters(gate)

        var hasPermit = false
        suspend fun acquire() {
            val (waiter, requestsAhead) = synchronized(lock) {
                if (gate.activeRequests < gate.limit && gate.waiters.isEmpty()) {
                    gate.activeRequests++
                    hasPermit = true
                    null to 0
                } else {
                    val queued = Waiter().also(gate.waiters::addLast)
                    queued to (gate.activeRequests + gate.waiters.size - 1)
                }
            }
            if (waiter == null) return
            try {
                onQueued(requestsAhead)
                waiter.admitted.await()
                hasPermit = true
            } catch (failure: Throwable) {
                synchronized(lock) {
                    if (waiter.granted) hasPermit = true else gate.waiters.remove(waiter)
                }
                throw failure
            }
            onAdmitted()
        }

        fun release() {
            val admitted = synchronized(lock) {
                if (!hasPermit) return
                hasPermit = false
                gate.activeRequests--
                admitWaitersLocked(gate)
            }
            admitted.forEach { it.admitted.complete(Unit) }
        }

        return try {
            acquire()
            val suspension = RequestPermitSuspension(
                releasePermit = { release() },
                reacquirePermit = { if (!hasPermit) acquire() }
            )
            withContext(suspension) { block() }
        } finally {
            release()
            synchronized(lock) {
                gate.users--
                if (gate.users == 0) gates.remove(providerId, gate)
            }
        }
    }

    private fun admitWaiters(gate: Gate) {
        val admitted = synchronized(lock) { admitWaitersLocked(gate) }
        admitted.forEach { it.admitted.complete(Unit) }
    }

    /** 调用方须持有 [lock]；返回待唤醒的排队者（锁外 complete 防重入）。 */
    private fun admitWaitersLocked(gate: Gate): List<Waiter> {
        val admitted = mutableListOf<Waiter>()
        while (gate.activeRequests < gate.limit) {
            val next = gate.waiters.removeFirstOrNull() ?: break
            next.granted = true
            gate.activeRequests++
            admitted.add(next)
        }
        return admitted
    }

    private class Gate(var limit: Int) {
        var activeRequests: Int = 0
        var users: Int = 0
        val waiters = ArrayDeque<Waiter>()
    }

    private class Waiter {
        val admitted = CompletableDeferred<Unit>()
        var granted: Boolean = false
    }
}
