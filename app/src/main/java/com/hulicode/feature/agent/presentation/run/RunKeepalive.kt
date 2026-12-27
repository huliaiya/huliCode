package com.hulicode.feature.agent.presentation.run

import android.content.Context
import android.os.PowerManager
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.terminal.domain.KeepalivePreferences
import com.hulicode.feature.terminal.domain.TerminalSessionManager
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行期保活：有会话在执行时持有 CPU 唤醒锁并让终端常驻服务转为前台，
 * 全部会话结束后按用户的保活开关决定是否撤下。
 */
@Singleton
class RunKeepalive @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val terminalSessionManager: TerminalSessionManager,
    private val keepaliveSettings: KeepalivePreferences
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val wakeLock by lazy {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HuliCode:AgentWorkflow")
            .apply { setReferenceCounted(false) }
    }

    @Volatile
    private var userKeepaliveEnabled = false

    private var wakeLockRenewJob: Job? = null

    /**
     * 保活代次与期望状态（由 [lock] 守护）：续期协程在 delay 后、重新
     * acquire 前必须核对代次未变，否则 release 之后它会把唤醒锁重新
     * 拿回来且无人释放（泄漏到超时）。acquire/release 可来自不同线程。
     */
    private val lock = Any()
    private var generation = 0L
    private var desired = false

    /** 订阅用户保活开关；由 [AgentRunManager.start] 的幂等入口调用一次。 */
    fun start() {
        scope.launch {
            keepaliveSettings.enabledFlow.collect { userKeepaliveEnabled = it }
        }
    }

    fun acquire(hasActiveSessions: () -> Boolean) {
        TerminalKeepaliveService.enablePersistent(context)
        synchronized(lock) {
            desired = true
            val gen = ++generation
            // 每次 acquire 都重新延长超时（非引用计数锁重复 acquire 只续期）：
            // 只在未持有时 acquire 的话，续期协程一旦异常退出，
            // 新会话也续不上，锁会在旧超时点被系统收回。
            runCatching { wakeLock.acquire(KEEPALIVE_TIMEOUT_MS) }
                .onFailure { FileLogger.e(TAG, "acquire wakeLock failed", it) }
            startWakeLockRenewalLocked(gen, hasActiveSessions)
        }
    }

    fun release() {
        synchronized(lock) {
            desired = false
            generation++
            wakeLockRenewJob?.cancel()
            wakeLockRenewJob = null
            if (wakeLock.isHeld) {
                runCatching { wakeLock.release() }
                    .onFailure { FileLogger.e(TAG, "release wakeLock failed", it) }
            }
        }
        if (!userKeepaliveEnabled && !terminalSessionManager.hasBackgroundTabs()) {
            TerminalKeepaliveService.disablePersistent(context)
        }
    }

    /** 须在 [lock] 内调用；新代次直接取代旧续期协程，避免旧闭包/旧节奏续期。 */
    private fun startWakeLockRenewalLocked(gen: Long, hasActiveSessions: () -> Boolean) {
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = scope.launch {
            while (isActive) {
                delay(KEEPALIVE_TIMEOUT_MS - WAKE_LOCK_RENEW_MARGIN_MS)
                if (!hasActiveSessions()) break
                synchronized(lock) {
                    // release/新 acquire 已递增代次时旧协程不得再拿锁。
                    if (desired && gen == generation) {
                        runCatching { wakeLock.acquire(KEEPALIVE_TIMEOUT_MS) }
                            .onFailure { FileLogger.e(TAG, "renew wakeLock failed", it) }
                    }
                }
            }
        }
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "AgentRunManager"
        const val KEEPALIVE_TIMEOUT_MS = 60 * 60 * 1000L
        const val WAKE_LOCK_RENEW_MARGIN_MS = 10 * 60 * 1000L
    }
}
