package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import kotlinx.coroutines.CompletableDeferred
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.collections.ArrayDeque

@Singleton
class ProviderRequestConcurrencyLimiter @Inject constructor() {
    private val lock = Any()
    private val gates = mutableMapOf<String, Gate>()

    suspend fun <T> withPermit(
        providerId: String,
        maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS,
        onQueued: suspend (Int) -> Unit = {},
        onAdmitted: suspend () -> Unit = {},
        block: suspend () -> T
    ): T {
        if (providerId.isBlank() || maxConcurrentRequests <= 0) return block()

        val (gate, waiter, requestsAhead) = synchronized(lock) {
            val current = gates[providerId]
            val selected = if (current == null || current.users == 0 && current.limit != maxConcurrentRequests) {
                Gate(maxConcurrentRequests).also { gates[providerId] = it }
            } else {
                // 用户中途改并发上限即时生效：调高后排队者在本轮释放时批量放行，
                // 调低后不再放行到旧上限（见 finally 的放行条件）。
                current.limit = maxConcurrentRequests
                current
            }
            selected.users++
            if (selected.activeRequests < selected.limit && selected.waiters.isEmpty()) {
                selected.activeRequests++
                Triple(selected, null, 0)
            } else {
                val queued = Waiter().also(selected.waiters::addLast)
                Triple(selected, queued, selected.activeRequests + selected.waiters.size - 1)
            }
        }

        var hasPermit = waiter == null
        return try {
            if (waiter != null) {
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
            block()
        } finally {
            val admitted = mutableListOf<Waiter>()
            synchronized(lock) {
                if (hasPermit) {
                    gate.activeRequests--
                    // 按当前 limit 放行：调高时批量放行排队者，
                    // 调低时 active 未降到新 limit 前不再放行。
                    while (gate.activeRequests < gate.limit) {
                        val next = gate.waiters.removeFirstOrNull() ?: break
                        next.granted = true
                        gate.activeRequests++
                        admitted.add(next)
                    }
                } else {
                    waiter?.let(gate.waiters::remove)
                }
                gate.users--
                if (gate.users == 0) gates.remove(providerId, gate)
            }
            admitted.forEach { it.admitted.complete(Unit) }
        }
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
