package com.hulicode.feature.agent.domain.provider

import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_GATE_ID
import com.hulicode.feature.agent.domain.provider.model.freeConcurrencyLimit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.collections.ArrayDeque
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 退避期间临时释放并发许可的句柄（经协程上下文传递给重试层）：
 * 退避等待不占许可，排队请求可先行；退避结束重新排队获取。
 * release/reacquire 可能被不同协程并发调用，句柄内部必须并发安全。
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

    /**
     * 经 [updateLimit] 写入的权威上限（保存供应商配置时调用）。
     * 此前每个 withPermit 调用方都把自己配置快照里的上限写回 gate：
     * 旧快照的请求（改配置前装配的 provider/judge/生图等）到达时，
     * 会把刚调高/调低的新上限覆盖回旧值；上限为 0 的旧快照甚至直接绕过限流。
     * 现在权威上限一旦写入，withPermit 的入参只作首次建 gate 的种子，不再覆盖。
     */
    private val authoritativeLimits = mutableMapOf<String, Int>()

    /** 用户调高并发上限后立即放行排队者，不等当前请求结束或新请求到达。 */
    fun updateLimit(providerId: String, maxConcurrentRequests: Int) {
        if (providerId.isBlank()) return
        val admitted = synchronized(lock) {
            val limit = normalizeLimit(providerId, maxConcurrentRequests)
            authoritativeLimits[providerId] = limit
            val gate = gates[providerId] ?: return
            gate.limit = limit
            admitWaitersLocked(gate)
        }
        admitted.forEach { it.admitted.complete(Unit) }
    }

    /**
     * 以 [limits] 全量替换权威上限（备份恢复/回滚后按库里供应商同步）：
     * 此前恢复直写 DAO 不通知限流器，权威上限仍是恢复前的值，与库里
     * 配置脱节（恢复调低不生效、恢复调高被旧值压住、已删供应商的旧
     * 上限还留着）。不在 [limits] 里的供应商清除权威值并退役其在途 gate：
     * 在途请求/排队者继续用旧 gate 到结束（不突然放开），但新请求不再
     * 加入旧 gate 受旧上限/旧在途计数约束，而是按新快照建新 gate。
     */
    fun replaceAuthoritativeLimits(limits: Map<String, Int>) {
        val admitted = synchronized(lock) {
            authoritativeLimits.clear()
            limits.forEach { (providerId, maxConcurrentRequests) ->
                if (providerId.isNotBlank()) {
                    authoritativeLimits[providerId] = normalizeLimit(providerId, maxConcurrentRequests)
                }
            }
            // 已移除供应商的 gate 退役：从注册表摘掉，新请求建新 gate；
            // 在途持有者仍引用旧 gate 对象，收尾时按身份摘除不会误删新 gate。
            gates.keys.filter { it !in authoritativeLimits }
                .forEach { gates.remove(it) }
            gates.flatMap { (providerId, gate) ->
                val limit = authoritativeLimits.getValue(providerId)
                gate.limit = limit
                admitWaitersLocked(gate)
            }
        }
        admitted.forEach { it.admitted.complete(Unit) }
    }

    /**
     * 供应商删除后清除其权威上限并退役在途 gate，同 id 重建时不继承旧上限，
     * 新请求也不再加入旧 gate 受旧在途计数约束；在途请求继续用旧 gate 到结束。
     */
    fun removeLimit(providerId: String) {
        if (providerId.isBlank()) return
        synchronized(lock) {
            authoritativeLimits.remove(providerId)
            gates.remove(providerId)
        }
    }

    /** 批量删除供应商后清除权威上限并退役在途 gate。 */
    fun removeLimits(providerIds: Collection<String>) {
        synchronized(lock) {
            providerIds.forEach {
                authoritativeLimits.remove(it)
                gates.remove(it)
            }
        }
    }

    suspend fun <T> withPermit(
        providerId: String,
        maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS,
        onQueued: suspend (Int) -> Unit = {},
        onAdmitted: suspend () -> Unit = {},
        block: suspend () -> T
    ): T {
        if (providerId.isBlank()) return block()

        // 不限时 gate 为 null 直接放行；block 绝不能在锁内执行。
        val gate = synchronized(lock) {
            val authoritative = authoritativeLimits[providerId]
            // 权威上限为不限：直接放行（旧快照的有限值也不能把不限改回有限）。
            if (authoritative == Int.MAX_VALUE) return@synchronized null
            // 无权威上限且入参不限：放行且不建 gate，后续 updateLimit 仍可生效。
            if (authoritative == null && maxConcurrentRequests <= 0 &&
                providerId != FREE_PROVIDER_GATE_ID
            ) return@synchronized null
            val existing = gates[providerId]
            val selected = when {
                existing == null -> Gate(authoritative ?: normalizeLimit(providerId, maxConcurrentRequests))
                    .also { gates[providerId] = it }
                // gate 已空闲且无权威上限时，允许新快照刷新种子上限；有权威上限时绝不被入参覆盖。
                existing.users == 0 && authoritative == null -> {
                    existing.limit = normalizeLimit(providerId, maxConcurrentRequests)
                    existing
                }
                else -> existing
            }
            selected.users++
            selected
        } ?: return block()
        // 上限被调高后到达的新请求，先放行已有排队者再处理自己（公平序）。
        admitWaiters(gate)

        // 许可持有状态原子化：release/reacquire/收尾可能并发，
        // 普通 Boolean 的读-改-写会双重释放（activeRequests 变负、超限放行）。
        val hasPermit = AtomicBoolean(false)
        val acquireMutex = Mutex()

        suspend fun acquire() {
            // 并发 reacquire 串行化：第二个等第一个完成后再看是否已持有，避免重复排队占名额。
            acquireMutex.withLock {
                if (hasPermit.get()) return
                val (waiter, requestsAhead) = synchronized(lock) {
                    if (gate.activeRequests < gate.limit && gate.waiters.isEmpty()) {
                        gate.activeRequests++
                        hasPermit.set(true)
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
                    hasPermit.set(true)
                } catch (failure: Throwable) {
                    synchronized(lock) {
                        if (waiter.granted) {
                            // 已被放行但等待被取消：名额已计入，标记持有交收尾统一释放。
                            hasPermit.set(true)
                        } else {
                            gate.waiters.remove(waiter)
                        }
                    }
                    throw failure
                }
                onAdmitted()
            }
        }

        fun release() {
            // CAS 保证只有真正持有者能释放一次，并发重复 release 直接无操作。
            if (!hasPermit.compareAndSet(true, false)) return
            val admitted = synchronized(lock) {
                gate.activeRequests = (gate.activeRequests - 1).coerceAtLeast(0)
                admitWaitersLocked(gate)
            }
            admitted.forEach { it.admitted.complete(Unit) }
        }

        return try {
            acquire()
            val suspension = RequestPermitSuspension(
                releasePermit = { release() },
                reacquirePermit = { acquire() }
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

    /**
     * 上限清洗：免费通道共享 gate 无论写入方传 0（不限）还是 256 等大值，
     * 一律压到免费并发上限——保存/appControl/备份恢复任一路径漏清洗都
     * 绕不过。其余供应商 0/负数=不限，正数原样。
     */
    private fun normalizeLimit(providerId: String, maxConcurrentRequests: Int): Int =
        if (providerId == FREE_PROVIDER_GATE_ID) {
            freeConcurrencyLimit(maxConcurrentRequests)
        } else if (maxConcurrentRequests <= 0) {
            Int.MAX_VALUE
        } else {
            maxConcurrentRequests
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
