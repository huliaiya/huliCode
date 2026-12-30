package com.hulicode.feature.execution.domain

import com.hulicode.core.util.AppCoroutineExceptionHandler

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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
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
    val activityExecutedAt: Long = 0L,
    /** 冷却截止时刻（epoch ms）；0 表示不在冷却。SSH 层据此停重连、到点自动唤醒重连。 */
    val cooldownUntilMs: Long = 0L
)

/**
 * InstaBox 双通道保活（依据官方 auto-pause 文档）：
 * 1. 活动租约：PUT /v1/machines/{id}/activity-leases/{taskID}，ttlSeconds=3600，每 16 分钟续租（与 4 分钟活跃节拍对齐，合并手机射频唤醒），关闭时 DELETE 释放；
 *    租约只防闲置暂停，不算「使用」，不能延长免费档运行时长。
 * 2. 真实活跃：每 4 分钟通过 exec 执行 75 秒 CPU+内存双路波动负载
 *    （命令见 RemoteSshConnection 的 KEEPALIVE_COMMAND），制造平台认可的
 *    活跃以延长运行时长；nice 降优先级、内存按可用量封顶，不抢用户任务。
 *
 * 冷却 409 machine_cooldown 按 retryAfterSeconds/cooldownUntil 等待；operation_conflict 等操作完成再试；
 * 唤醒最长等 45 秒，状态置为「正在唤醒」而非报错。
 */
@Singleton
class InstaBoxKeepaliveController @Inject constructor(
    private val api: InstaBoxApiClient,
    private val credentials: InstaBoxCredentialStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler())
    private var job: Job? = null
    private var execActivity: (suspend () -> Boolean)? = null
    /**
     * 代次：每次真正 start/stop 自增。旧 maintain/diagnose 协程取消是
     * 异步的，网络请求返回后仍可能写状态、覆盖新一轮的冷却/机器信息；
     * 写状态前校验代次未变，过期协程只读不写。
     */
    private val generation = AtomicInteger(0)
    /** diagnoseAndWake 可被 maintain、SSH 监督、界面并发调用，串行化防状态互踩。 */
    private val diagnoseMutex = Mutex()

    private fun setStatus(gen: Int, transform: (InstaBoxKeepaliveStatus) -> InstaBoxKeepaliveStatus) {
        if (generation.get() == gen) _status.value = transform(_status.value)
    }

    private val _status = MutableStateFlow(InstaBoxKeepaliveStatus())
    val status: StateFlow<InstaBoxKeepaliveStatus> = _status.asStateFlow()

    /** 启动保活；[runLightCommand] 在当前 SSH 连接上执行轻量真实命令，返回是否成功。 */
    fun start(machineId: String?, runLightCommand: suspend () -> Boolean) {
        val resolvedId = machineId?.takeIf { it.isNotBlank() } ?: credentials.readMachineId()
        execActivity = runLightCommand
        if (job?.isActive == true && _status.value.machineId == resolvedId) return
        val gen = generation.incrementAndGet()
        val previousMachineId = _status.value.machineId
        job?.cancel()
        // 换机器时释放旧机器租约（同 taskId、不同机器互不影响）；
        // 此前只取消协程，旧租约要等 TTL 1 小时才过期。
        if (!previousMachineId.isNullOrBlank() && previousMachineId != resolvedId) {
            scope.launch { runCatching { api.releaseLease(previousMachineId, taskId()) } }
        }
        if (resolvedId.isNullOrBlank()) {
            _status.value = _status.value.copy(
                enabled = false,
                state = "missing_machine_id",
                lastResult = "未配置 InstaBox 沙箱 ID"
            )
            return
        }
        credentials.saveMachineId(resolvedId)
        // 重连/重启保活不得清掉已知冷却截止：此前每次 start 都重置状态，
        // 冷却信息丢失后监督协程又去撞暂停网关、界面也不显示冷却。
        val prev = _status.value
        val keepCooldown = if (prev.machineId == resolvedId) prev.cooldownUntilMs else 0L
        _status.value = InstaBoxKeepaliveStatus(
            enabled = true,
            machineId = resolvedId,
            state = if (keepCooldown > System.currentTimeMillis()) "cooldown" else "starting",
            pauseReason = if (keepCooldown > System.currentTimeMillis()) "max_runtime_cooldown" else "",
            cooldownUntilMs = keepCooldown
        )
        val activity = runLightCommand
        job = scope.launch {
            try {
                maintain(resolvedId, gen, activity)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                setStatus(gen) { it.copy(
                    enabled = false,
                    state = "stopped",
                    lastResult = "保活已停止：${e.javaClass.simpleName}"
                ) }
                FileLogger.d(TAG, "InstaBox 保活协程退出: ${e.javaClass.simpleName}")
            }
        }
    }

    /** 停止并释放活动租约，沙盒可恢复正常闲置暂停。 */
    fun stop() {
        val id = _status.value.machineId
        generation.incrementAndGet()
        job?.cancel()
        job = null
        execActivity = null
        val leaseId = taskId()
        if (!id.isNullOrBlank()) {
            scope.launch {
                // stop 后立刻 start 同一机器时，新一轮 maintain 会续同一
                // taskId 租约；迟到的释放会把新租约删掉。执行前复查：
                // 同机已重新启用则跳过释放（租约由新一轮接管）。
                if (_status.value.enabled && _status.value.machineId == id) {
                    FileLogger.d(TAG, "InstaBox 保活已重新启动，跳过旧租约释放")
                    return@launch
                }
                when (api.releaseLease(id, leaseId)) {
                    is InstaBoxApiResult.Ok -> FileLogger.d(TAG, "InstaBox 活动租约已释放")
                    else -> FileLogger.d(TAG, "InstaBox 活动租约释放失败或已过期")
                }
            }
        }
        // 停止保活保留冷却截止：SSH 监督协程靠它停重连、到点自动唤醒。
        val cooling = _status.value.cooldownUntilMs > System.currentTimeMillis()
        _status.value = _status.value.copy(
            enabled = false,
            state = if (cooling) "cooldown" else "stopped",
            lastResult = if (cooling) _status.value.lastResult else "已释放租约并停止保活"
        )
    }

    private suspend fun maintain(machineId: String, gen: Int, activity: suspend () -> Boolean) {
        // 启动先诊断：已闲置暂停就唤醒，冷却中就等到截止再唤醒，
        // 不能盲目续租/exec——暂停时 exec 打到假连接上、续租只会吃 409。
        diagnoseAndWake(machineId)
        var nextLeaseAt = 0L
        var nextActivityAt = 0L
        while (coroutineContext.isActive && generation.get() == gen) {
            val cooldownLeft = cooldownRemainingMs()
            if (cooldownLeft > 0L) {
                // 冷却期不续租、不 exec 撞网关；到点先诊断唤醒再立即续租+活动。
                // 睡满冷却剩余（上限 10 分钟防时钟回拨）：此前每 30 秒醒一次
                // 只查时间，冷却数小时就是数百次无谓唤醒耗电；状态倒计时由
                // 界面按 cooldownUntilMs 自行计算，不依赖本循环刷新。
                delay(cooldownLeft.coerceAtMost(MAX_WAIT_MS))
                if (cooldownRemainingMs() <= 0L) {
                    diagnoseAndWake(machineId)
                    nextLeaseAt = 0L
                    nextActivityAt = 0L
                }
                continue
            }
            val now = System.currentTimeMillis()
            if (now >= nextLeaseAt) {
                handleResult(machineId, gen, api.renewLease(machineId, taskId(), LEASE_TTL_SECONDS)) {
                    setStatus(gen) { it.copy(leaseRenewedAt = System.currentTimeMillis()) }
                }
                nextLeaseAt = System.currentTimeMillis() + LEASE_RENEW_INTERVAL_MS
            }
            if (now >= nextActivityAt) {
                val ok = runCatching { activity.invoke() }.getOrDefault(false)
                if (ok) {
                    setStatus(gen) { it.copy(
                        activityExecutedAt = System.currentTimeMillis(),
                        lastKeepaliveAt = System.currentTimeMillis(),
                        lastResult = "真实活跃已执行",
                        state = "active",
                        cooldownUntilMs = 0L
                    ) }
                } else {
                    setStatus(gen) { it.copy(lastResult = "真实活跃命令未执行成功，正在诊断沙盒状态") }
                    // 活动失败多半是沙盒已暂停/冷却：立即诊断登记冷却截止，
                    // 不能等下一轮续租才发现，期间 SSH 还假报已连接。
                    diagnoseAndWake(machineId)
                }
                nextActivityAt = System.currentTimeMillis() + ACTIVITY_INTERVAL_MS
            }
            // 直接睡到最近的 deadline（租约 16min / 活跃 4min 且对齐），不再空转醒来查时间。
            // 下限 1s 防 deadline 已过时忙等；上限 10min 防系统时钟回拨导致睡过头。
            val waitMs = (minOf(nextLeaseAt, nextActivityAt) - System.currentTimeMillis())
                .coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
            delay(waitMs)
        }
    }

    private suspend fun handleResult(
        machineId: String,
        gen: Int,
        result: InstaBoxApiResult<Unit>,
        onSuccess: () -> Unit
    ) {
        when (result) {
            is InstaBoxApiResult.Ok -> {
                onSuccess()
                setStatus(gen) { it.copy(
                    lastKeepaliveAt = System.currentTimeMillis(),
                    lastResult = "活动租约已续期",
                    state = "active",
                    cooldownUntilMs = 0L,
                    pauseReason = ""
                ) }
            }
            is InstaBoxApiResult.Cooldown -> {
                val untilMs = parseEpochMs(result.cooldownUntil)
                    ?: (System.currentTimeMillis() + result.retryAfterSeconds * 1000L)
                val reason = "沙盒冷却中，${formatClock(untilMs)} 后自动唤醒"
                setStatus(gen) { it.copy(
                    state = "cooldown",
                    lastResult = reason,
                    pauseReason = "max_runtime_cooldown",
                    cooldownUntilMs = untilMs
                ) }
                FileLogger.d(TAG, "InstaBox 冷却中，不高频重试：$reason")
                // 不在这里 delay 冷却全长（最长 135 分钟）：maintain 循环
                // 顶部的冷却分支统一等待、到点 diagnoseAndWake 唤醒；
                // 在此阻塞会让 stop/换机后的旧协程长时间挂着且状态难收敛。
            }
            is InstaBoxApiResult.OperationConflict -> {
                setStatus(gen) { it.copy(state = "waking", lastResult = "正在唤醒") }
                delay((result.retryAfterSeconds * 1000L).coerceIn(1_000L, 45_000L))
            }
            is InstaBoxApiResult.Failure -> {
                val machineState = when (val diag = api.getMachine(machineId)) {
                    is InstaBoxApiResult.Ok -> diag.value
                    else -> null
                }
                if (machineState != null) {
                    // 诊断到冷却必须登记截止时间：此前只写文案，
                    // cooldownRemainingMs 恒为 0，SSH 照样反复重连假连接。
                    val untilMs = parseEpochMs(machineState.cooldownUntil)
                    setStatus(gen) { it.copy(
                        pauseReason = machineState.pauseReason,
                        lastResult = if (untilMs != null && untilMs > System.currentTimeMillis()) {
                            "沙盒冷却中，${formatClock(untilMs)} 后自动唤醒"
                        } else {
                            "沙盒状态：${machineState.pauseReason}"
                        },
                        state = if (untilMs != null && untilMs > System.currentTimeMillis()) "cooldown" else _status.value.state,
                        cooldownUntilMs = untilMs ?: _status.value.cooldownUntilMs
                    ) }
                }
                FileLogger.d(
                    TAG,
                    "InstaBox 租约请求失败: code=${result.code} errorCode=${result.errorCode} pauseReason=${_status.value.pauseReason}"
                )
            }
        }
    }

    private fun taskId(): String = "hulicode-keepalive"

    /** 当前冷却剩余毫秒；不在冷却返回 0。 */
    fun cooldownRemainingMs(): Long =
        (_status.value.cooldownUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    /**
     * 指定机器的冷却剩余：冷却状态只属于登记的那台沙盒。换到另一台
     * 沙盒或普通 SSH 服务器时，旧冷却不得挡住连接；machineId 未知
     * （空）时按当前登记机器算，保持原有停重连行为。
     */
    fun cooldownRemainingFor(machineId: String?): Long {
        val status = _status.value
        if (!machineId.isNullOrBlank() && status.machineId != machineId) return 0L
        return cooldownRemainingMs()
    }

    private fun formatClock(epochMs: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(epochMs))

    /** 检查沙盒状态并区分关闭原因；冷却时按等待时间唤醒，最长等待 45 秒。 */
    suspend fun diagnoseAndWake(machineId: String): InstaBoxMachineState? =
        diagnoseMutex.withLock { diagnoseAndWakeLocked(machineId) }

    private suspend fun diagnoseAndWakeLocked(machineId: String): InstaBoxMachineState? = withContext(Dispatchers.Default) {
        val gen = generation.get()
        val resolvedId = machineId.takeIf { it.isNotBlank() } ?: credentials.readMachineId()
        if (resolvedId.isNullOrBlank()) return@withContext null
        // 诊断的是别的机器时不写当前状态，避免把 A 的冷却登记到 B 头上。
        val ownsStatus = _status.value.machineId.isNullOrBlank() || _status.value.machineId == resolvedId
        fun write(transform: (InstaBoxKeepaliveStatus) -> InstaBoxKeepaliveStatus) {
            if (ownsStatus) setStatus(gen, transform)
        }
        when (val state = api.getMachine(resolvedId)) {
            is InstaBoxApiResult.Ok -> {
                val cooldownUntilMs = parseEpochMs(state.value.cooldownUntil)
                if (cooldownUntilMs != null && cooldownUntilMs > System.currentTimeMillis()) {
                    // 冷却中不发 wake（必吃 409）：直接登记截止等到点。
                    write { it.copy(
                        state = "cooldown",
                        lastResult = "沙盒冷却中，${formatClock(cooldownUntilMs)} 后自动唤醒",
                        pauseReason = "max_runtime_cooldown",
                        cooldownUntilMs = cooldownUntilMs
                    ) }
                    return@withContext state.value
                }
                write { it.copy(
                    pauseReason = state.value.pauseReason,
                    state = if (state.value.pauseReason != "running") "waking" else "active",
                    cooldownUntilMs = if (state.value.pauseReason == "running") 0L else _status.value.cooldownUntilMs
                ) }
                if (state.value.pauseReason == "running") return@withContext state.value
                when (val wake = api.wake(resolvedId)) {
                    is InstaBoxApiResult.Ok -> state.value
                    is InstaBoxApiResult.Cooldown -> {
                        val untilMs = parseEpochMs(wake.cooldownUntil)
                            ?: (System.currentTimeMillis() + wake.retryAfterSeconds * 1000L)
                        write { it.copy(
                            state = "cooldown",
                            lastResult = "沙盒冷却中，${formatClock(untilMs)} 后自动唤醒",
                            pauseReason = "max_runtime_cooldown",
                            cooldownUntilMs = untilMs
                        ) }
                        state.value
                    }
                    is InstaBoxApiResult.OperationConflict -> {
                        write { it.copy(state = "waking", lastResult = "正在唤醒") }
                        state.value
                    }
                    is InstaBoxApiResult.Failure -> state.value
                }
            }
            is InstaBoxApiResult.Cooldown -> {
                val untilMs = parseEpochMs(state.cooldownUntil)
                    ?: (System.currentTimeMillis() + state.retryAfterSeconds * 1000L)
                write { it.copy(
                    state = "cooldown",
                    lastResult = "沙盒冷却中，${formatClock(untilMs)} 后自动唤醒",
                    pauseReason = "max_runtime_cooldown",
                    cooldownUntilMs = untilMs
                ) }
                null
            }
            else -> null
        }
    }

    /** 解析 API 的 ISO 时间（cooldownUntil）为 epoch ms；解析不了返回 null。 */
    private fun parseEpochMs(value: String?): Long? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
        return runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()
            ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
    }

    private companion object {
        const val TAG = "InstaBoxKeepalive"
        const val LEASE_TTL_SECONDS = 3600
        // 16 分钟 = 活跃节拍 4 分钟的整数倍：续租与活跃 exec 同轮执行，
        // 手机只醒一次；此前 15 分钟与 4 分钟错位，每小时多 3~4 次单独
        // 射频唤醒。TTL 3600 秒，16 分钟续租余量仍 >3 倍。
        const val LEASE_RENEW_INTERVAL_MS = 16L * 60_000L
        // 每 4 分钟跑 75 秒持续负载：官方按最近 30 分钟「使用分钟数」
        // 决定是否延长运行时长（>=5 分钟才延长），瞬时命令测不到。
        const val ACTIVITY_INTERVAL_MS = 4L * 60_000L
        const val MIN_WAIT_MS = 1_000L
        const val MAX_WAIT_MS = 10L * 60_000L
    }
}
