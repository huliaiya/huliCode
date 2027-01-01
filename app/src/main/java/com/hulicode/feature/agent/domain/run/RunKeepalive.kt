package com.hulicode.feature.agent.domain.run

import android.content.Context
import android.os.PowerManager
import com.hulicode.core.util.AppCoroutineExceptionHandler
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行期保活：有会话/命令/待重试在执行时持有 CPU 唤醒锁，并以独立 owner
 * 登记前台服务（不冒充用户常驻开关）。引用计数配对 acquire/release：
 * 旧轮次结束、队列/通知/目标重试接续新轮次时计数不归零，保活不出现空档——
 * 空档里服务一旦撤下，退后台后再启动前台服务会被 Android 12+ 拒绝，
 * 运行就被系统冻结/回收中断。
 */
@Singleton
class RunKeepalive @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler("保活看门狗")
    )

    private val wakeLock by lazy {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HuliCode:AgentWorkflow")
            .apply { setReferenceCounted(false) }
    }

    private val lock = Any()
    private var holdCount = 0
    private var generation = 0L
    private var watchdogJob: Job? = null

    fun acquire() {
        synchronized(lock) {
            holdCount++
            if (holdCount > 1) return
            val gen = ++generation
            acquireWakeLockLocked()
            // owner 登记/摘除与计数同锁且带 generation：release 归零的 stop
            // 若在锁外发出，紧随的 acquire 可能先 start、旧 stop 后到，
            // 把新一轮的 owner 摘掉（服务停了而计数为 1）；同锁串行化后
            // start/stop 顺序与计数变化一致，generation 再兜底 intent 乱序，
            // 服务侧忽略过期 generation 的启停。
            // startSession 抛错（后台启动前台服务被拒等）不能逃逸到调用方
            // （含停止收尾的 invokeOnCompletion）变未捕获异常闪退。
            runCatching { TerminalKeepaliveService.startSession(context, OWNER, gen) }
                .onFailure { FileLogger.e(TAG, "保活登记失败", it) }
            startWatchdogLocked(gen)
        }
    }

    fun release() {
        synchronized(lock) {
            if (holdCount == 0) return
            holdCount--
            if (holdCount > 0) return
            val gen = ++generation
            watchdogJob?.cancel()
            watchdogJob = null
            if (wakeLock.isHeld) {
                runCatching { wakeLock.release() }
                    .onFailure { FileLogger.e(TAG, "release wakeLock failed", it) }
            }
            runCatching { TerminalKeepaliveService.stopSession(context, OWNER, gen) }
                .onFailure { FileLogger.e(TAG, "保活摘除失败", it) }
        }
    }

    private fun acquireWakeLockLocked() {
        // 每次都重新延长超时（非引用计数锁重复 acquire 只续期）。
        runCatching { wakeLock.acquire(KEEPALIVE_TIMEOUT_MS) }
            .onFailure { FileLogger.e(TAG, "acquire wakeLock failed", it) }
    }

    /**
     * 看门狗：运行期间周期复查前台服务与唤醒锁。
     * 服务可能因后台启动被拒从未拉起、或被厂商功耗治理杀掉而进程还活着；
     * owner 登记幂等，重复 startSession 不会重复计数，可安全重试，
     * 回到前台后最迟一个周期内补上。唤醒锁被系统收回时同样补拿。
     */
    private fun startWatchdogLocked(gen: Long) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                val stillHeld = synchronized(lock) { holdCount > 0 && gen == generation }
                if (!stillHeld) break
                synchronized(lock) {
                    // 复查与重启同锁：探测期间若已 release 归零（或新一轮已
                    // acquire 换了 generation），不能再把 owner 登记回去，
                    // 否则计数为 0 而服务常驻、或摘掉新一轮的登记。
                    if (holdCount <= 0 || gen != generation) return@synchronized
                    // 每周期幂等重登记，不以 isRunning 为前提：服务被厂商杀后
                    // 以新实例重建（常驻/终端 owner 恢复）时服务「在运行」但
                    // agent-run owner 已不在登记表，只查 isRunning 补不回来，
                    // 等其它 owner 结束服务停掉，运行出现保活空档被冻结。
                    // 重登记同时让服务 ensureForeground 续期其 WakeLock/WiFiLock。
                    val delivered = runCatching {
                        TerminalKeepaliveService.startSession(context, OWNER, gen)
                    }.onFailure { FileLogger.e(TAG, "保活重登记失败", it) }.getOrDefault(false)
                    if (!delivered) {
                        FileLogger.w(TAG, "保活登记投递失败（后台启动被拒/划掉抑制），下周期重试")
                    }
                    // 每周期续期而非等过期再补拿，避免超时点附近 CPU 睡眠空档。
                    acquireWakeLockLocked()
                }
            }
        }
    }

    private companion object {
        const val TAG = "AgentRunManager"
        const val OWNER = "agent-run"
        const val KEEPALIVE_TIMEOUT_MS = 60 * 60 * 1000L
        // 看门狗周期 60s：唤醒锁超时 1h，每周期续期绰绰有余；
        // 服务被杀后 owner 补登记最迟延迟一个周期，换取运行期更少唤醒。
        const val WATCHDOG_INTERVAL_MS = 60_000L
    }
}

/**
 * [runCatching] 的协程版：其余失败照常收进 [Result]，[CancellationException] 原样重抛。
 *
 * 裸 runCatching 罩住挂起调用时会把取消吞成普通失败，调用方随后继续执行后续步骤
 * （落库、入队、启动新一轮），等于取消失效。挂起上下文里凡 runCatching 罩住可能
 * 挂起的调用，一律用本函数；纯同步解析/关闭类 runCatching 不涉及协程取消，保持原样。
 * NonCancellable 清理块内同样保持原样：那里刻意屏蔽取消让收尾完成。
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/**
 * 进程级长驻收集器的重启环：收集体正常返回、抛非取消异常、或抛与本协程取消无关的
 * [CancellationException]（内部超时/子任务取消被误传）时，记日志并退避后重新收集，
 * 不能让收集协程静默退出、后续事件永久无人处理（started 幂等标记还会挡住手动重启）。
 *
 * 只有本协程真的被取消（[isActive] 为 false）才把取消原样上抛。退避封顶，避免
 * StateFlow 重放同一毒状态时忙转刷日志；StateFlow 重收集会重放当前值自愈，
 * SharedFlow 在退避窗口内的事件仍可能丢失，故初始退避取短。
 */
internal suspend fun runCollectorLoop(name: String, block: suspend () -> Unit) {
    var backoffMs = COLLECTOR_INITIAL_BACKOFF_MS
    while (currentCoroutineContext().isActive) {
        val startedAt = System.currentTimeMillis()
        try {
            block()
            FileLogger.w(COLLECTOR_TAG, "收集器 $name 正常返回，退避 ${backoffMs}ms 后重新收集")
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            FileLogger.w(
                COLLECTOR_TAG,
                "收集器 $name 收到与自身取消无关的 CancellationException，退避 ${backoffMs}ms 后重新收集",
                e
            )
        } catch (e: Throwable) {
            // OOM/VM 级错误重启只会放大压力，原样上抛交进程级处理器。
            if (e is VirtualMachineError) throw e
            FileLogger.w(COLLECTOR_TAG, "收集器 $name 异常退出，退避 ${backoffMs}ms 后重新收集", e)
        }
        // 稳定运行过一阵再失败的，退避从头计；一启动就失败的毒状态逐级拉长间隔。
        if (System.currentTimeMillis() - startedAt >= COLLECTOR_STABLE_RUN_MS) {
            backoffMs = COLLECTOR_INITIAL_BACKOFF_MS
        }
        delay(backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(COLLECTOR_MAX_BACKOFF_MS)
    }
}

private const val COLLECTOR_TAG = "CollectorLoop"
private const val COLLECTOR_INITIAL_BACKOFF_MS = 250L
private const val COLLECTOR_MAX_BACKOFF_MS = 5_000L
private const val COLLECTOR_STABLE_RUN_MS = 30_000L
