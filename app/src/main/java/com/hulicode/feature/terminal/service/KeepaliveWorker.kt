package com.hulicode.feature.terminal.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hulicode.feature.terminal.domain.KeepalivePreferences
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * 保活兜底 Worker：周期内检查常驻保活服务是否存活，被杀则重新拉起。
 *
 * START_STICKY 依赖系统在进程回收时重建，既不及时也不保证；WorkManager 由系统统一调度更可靠。
 * 仅在用户开启后台保活开关时被调度（见 [com.hulicode.AIEditorApp]），关闭后任务取消，
 * 故这里仍复查一次开关，避免调度后用户又关闭导致的误拉起。
 */
@HiltWorker
class KeepaliveWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val keepaliveSettings: KeepalivePreferences
) : CoroutineWorker(context, workerParameters) {

    override suspend fun doWork(): Result {
        // 用户划掉任务后抑制期内不拉回（周期任务已被取消，这里兜底在途的一次）。
        if (TerminalKeepaliveService.isTaskRemovedSuppressed(applicationContext)) {
            return Result.success()
        }
        if (!keepaliveSettings.isEnabled()) return Result.success()
        if (!TerminalKeepaliveService.isRunning(applicationContext)) {
            TerminalKeepaliveService.enablePersistent(applicationContext)
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "keepalive-check"
        /**
         * 周期兜底间隔 30 分钟（WorkManager 最小允许 15 分钟）。
         * 常驻保活无 owner 时不再持唤醒锁，兜底拉起的及时性要求降低；
         * 服务被杀后最迟约一个周期（另加系统调度延迟）拉回，换取更少唤醒。
         * 已调度任务在下次 schedule 调用时以 UPDATE 策略换成新周期。
         */
        private const val PERIOD_MINUTES = 30L

        /** 调度周期兜底任务（幂等）。保活开关开启时调用。 */
        fun schedule(context: Context) {
            val request =
                PeriodicWorkRequestBuilder<KeepaliveWorker>(PERIOD_MINUTES, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        /** 取消周期兜底任务。保活开关关闭时调用。 */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }
    }
}