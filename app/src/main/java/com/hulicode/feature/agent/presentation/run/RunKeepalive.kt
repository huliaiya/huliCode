package com.hulicode.feature.agent.presentation.run

import android.content.Context
import android.os.PowerManager
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
            TerminalKeepaliveService.startSession(context, OWNER)
            startWatchdogLocked(gen)
        }
    }

    fun release() {
        synchronized(lock) {
            if (holdCount == 0) return
            holdCount--
            if (holdCount > 0) return
            generation++
            watchdogJob?.cancel()
            watchdogJob = null
            if (wakeLock.isHeld) {
                runCatching { wakeLock.release() }
                    .onFailure { FileLogger.e(TAG, "release wakeLock failed", it) }
            }
        }
        TerminalKeepaliveService.stopSession(context, OWNER)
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
                if (!TerminalKeepaliveService.isRunning(context)) {
                    FileLogger.i(TAG, "保活服务不在运行，尝试重新拉起")
                    TerminalKeepaliveService.startSession(context, OWNER)
                }
                synchronized(lock) {
                    // 每周期续期而非等过期再补拿，避免超时点附近 CPU 睡眠空档。
                    if (holdCount > 0 && gen == generation) acquireWakeLockLocked()
                }
            }
        }
    }

    private companion object {
        const val TAG = "AgentRunManager"
        const val OWNER = "agent-run"
        const val KEEPALIVE_TIMEOUT_MS = 60 * 60 * 1000L
        const val WATCHDOG_INTERVAL_MS = 15_000L
    }
}
