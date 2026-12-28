package com.hulicode.feature.execution.domain

import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import javax.inject.Inject
import javax.inject.Singleton

/** 沙箱保活状态，供界面展示开关、间隔、最近一次结果与关闭原因。 */
data class InstaBoxKeepaliveStatus(
    val enabled: Boolean = false,
    val machineId: String? = null,
    val state: String = "idle",
    val lastKeepaliveAt: Long = 0L,
    val lastResult: String = "",
    val pauseReason: String = "",
    val leaseRenewedAt: Long = 0L,
    val activityExecutedAt: Long = 0L
)

/**
 * InstaBox 双通道保活（依据官方 auto-pause 文档）：
 * 1. 活动租约：PUT /v1/machines/{id}/activity-leases/{taskID}，ttlSeconds=3600，每 20 分钟续租，关闭时 DELETE 释放；
 *    租约只防闲置暂停，不算「使用」，不能延长免费档运行时长。
 * 2. 真实活跃：每 10 分钟通过 exec 执行一条轻量命令（如 uptime），制造平台认可的活跃以延长运行时长；
 *    不使用烧 CPU 的死循环。
 *
 * 冷却 409 machine_cooldown 按 retryAfterSeconds/cooldownUntil 等待；operation_conflict 等操作完成再试；
 * 唤醒最长等 45 秒，状态置为「正在唤醒」而非报错。
 */
@Singleton
class InstaBoxKeepaliveController @Inject constructor(
    private val api: InstaBoxApiClient,
    private val credentials: InstaBoxCredentialStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var execActivity: (suspend () -> Boolean)? = null

    private val _status = MutableStateFlow(InstaBoxKeepaliveStatus())
    val status: StateFlow<InstaBoxKeepaliveStatus> = _status.asStateFlow()

    /** 启动保活；[runLightCommand] 在当前 SSH 连接上执行轻量真实命令，返回是否成功。 */
    fun start(machineId: String?, runLightCommand: suspend () -> Boolean) {
        val resolvedId = machineId?.takeIf { it.isNotBlank() } ?: credentials.readMachineId()
        execActivity = runLightCommand
        if (job?.isActive == true && _status.value.machineId == resolvedId) return
        job?.cancel()
        if (resolvedId.isNullOrBlank()) {
            _status.value = _status.value.copy(
                enabled = false,
                state = "missing_machine_id",
                lastResult = "未配置 InstaBox 沙箱 ID"
            )
            return
        }
        credentials.saveMachineId(resolvedId)
        _status.value = InstaBoxKeepaliveStatus(enabled = true, machineId = resolvedId, state = "starting")
        job = scope.launch {
            try {
                maintain(resolvedId)
            } catch (e: Exception) {
                _status.value = _status.value.copy(
                    enabled = false,
                    state = "stopped",
                    lastResult = "保活已停止：${e.javaClass.simpleName}"
                )
                FileLogger.d(TAG, "InstaBox 保活协程退出: ${e.javaClass.simpleName}")
            }
        }
    }

    /** 停止并释放活动租约，沙盒可恢复正常闲置暂停。 */
    fun stop() {
        val id = _status.value.machineId
        job?.cancel()
        job = null
        execActivity = null
        val leaseId = taskId()
        if (!id.isNullOrBlank()) {
            scope.launch {
                when (api.releaseLease(id, leaseId)) {
                    is InstaBoxApiResult.Ok -> FileLogger.d(TAG, "InstaBox 活动租约已释放")
                    else -> FileLogger.d(TAG, "InstaBox 活动租约释放失败或已过期")
                }
            }
        }
        _status.value = _status.value.copy(enabled = false, state = "stopped", lastResult = "已释放租约并停止保活")
    }

    private suspend fun maintain(machineId: String) {
        var nextLeaseAt = 0L
        var nextActivityAt = 0L
        while (coroutineContext.isActive) {
            val now = System.currentTimeMillis()
            if (now >= nextLeaseAt) {
                handleResult(machineId, api.renewLease(machineId, taskId(), LEASE_TTL_SECONDS)) {
                    _status.value = _status.value.copy(leaseRenewedAt = System.currentTimeMillis())
                }
                nextLeaseAt = System.currentTimeMillis() + LEASE_RENEW_INTERVAL_MS
            }
            if (now >= nextActivityAt) {
                val ok = runCatching { execActivity?.invoke() ?: false }.getOrDefault(false)
                if (ok) {
                    _status.value = _status.value.copy(
                        activityExecutedAt = System.currentTimeMillis(),
                        lastKeepaliveAt = System.currentTimeMillis(),
                        lastResult = "真实活跃已执行",
                        state = "active"
                    )
                } else {
                    _status.value = _status.value.copy(lastResult = "轻量活跃命令未执行成功，等待下轮")
                }
                nextActivityAt = System.currentTimeMillis() + ACTIVITY_INTERVAL_MS
            }
            // 直接睡到最近的 deadline（租约 20min / 活跃 10min），不再每 30s 空转醒来查时间。
            // 下限 1s 防 deadline 已过时忙等；上限 10min 防系统时钟回拨导致睡过头。
            val waitMs = (minOf(nextLeaseAt, nextActivityAt) - System.currentTimeMillis())
                .coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
            delay(waitMs)
        }
    }

    private suspend fun handleResult(
        machineId: String,
        result: InstaBoxApiResult<Unit>,
        onSuccess: () -> Unit
    ) {
        when (result) {
            is InstaBoxApiResult.Ok -> {
                onSuccess()
                _status.value = _status.value.copy(
                    lastKeepaliveAt = System.currentTimeMillis(),
                    lastResult = "活动租约已续期",
                    state = "active"
                )
            }
            is InstaBoxApiResult.Cooldown -> {
                val reason = result.cooldownUntil?.let { "冷却至 $it" } ?: "冷却剩余 ${result.retryAfterSeconds} 秒"
                _status.value = _status.value.copy(state = "cooldown", lastResult = reason)
                FileLogger.d(TAG, "InstaBox 冷却中，不高频重试：$reason")
                delay((result.retryAfterSeconds * 1000L).coerceIn(1_000L, 135 * 60_000L))
            }
            is InstaBoxApiResult.OperationConflict -> {
                _status.value = _status.value.copy(state = "waking", lastResult = "正在唤醒")
                delay((result.retryAfterSeconds * 1000L).coerceIn(1_000L, 45_000L))
            }
            is InstaBoxApiResult.Failure -> {
                val machineState = when (val diag = api.getMachine(machineId)) {
                    is InstaBoxApiResult.Ok -> diag.value
                    else -> null
                }
                if (machineState != null) {
                    _status.value = _status.value.copy(
                        pauseReason = machineState.pauseReason,
                        lastResult = "沙盒状态：${machineState.pauseReason}"
                    )
                }
                FileLogger.d(
                    TAG,
                    "InstaBox 租约请求失败: code=${result.code} errorCode=${result.errorCode} pauseReason=${_status.value.pauseReason}"
                )
            }
        }
    }

    private fun taskId(): String = "hulicode-keepalive"

    /** 检查沙盒状态并区分关闭原因；冷却时按等待时间唤醒，最长等待 45 秒。 */
    suspend fun diagnoseAndWake(machineId: String): InstaBoxMachineState? = withContext(Dispatchers.Default) {
        when (val state = api.getMachine(machineId)) {
            is InstaBoxApiResult.Ok -> {
                _status.value = _status.value.copy(
                    pauseReason = state.value.pauseReason,
                    state = if (state.value.pauseReason != "running") "waking" else "active"
                )
                if (state.value.pauseReason == "running") return@withContext state.value
                when (val wake = api.wake(machineId)) {
                    is InstaBoxApiResult.Ok -> state.value
                    is InstaBoxApiResult.Cooldown -> {
                        _status.value = _status.value.copy(
                            state = "cooldown",
                            lastResult = "冷却剩余 ${wake.retryAfterSeconds} 秒",
                            pauseReason = "max_runtime_cooldown"
                        )
                        state.value
                    }
                    is InstaBoxApiResult.OperationConflict -> {
                        _status.value = _status.value.copy(state = "waking", lastResult = "正在唤醒")
                        state.value
                    }
                    is InstaBoxApiResult.Failure -> state.value
                }
            }
            is InstaBoxApiResult.Cooldown -> {
                _status.value = _status.value.copy(
                    state = "cooldown",
                    lastResult = "冷却剩余 ${state.retryAfterSeconds} 秒",
                    pauseReason = "max_runtime_cooldown"
                )
                null
            }
            else -> null
        }
    }

    private companion object {
        const val TAG = "InstaBoxKeepalive"
        const val LEASE_TTL_SECONDS = 3600
        const val LEASE_RENEW_INTERVAL_MS = 20L * 60_000L
        const val ACTIVITY_INTERVAL_MS = 10L * 60_000L
        const val MIN_WAIT_MS = 1_000L
        const val MAX_WAIT_MS = 10L * 60_000L
    }
}
