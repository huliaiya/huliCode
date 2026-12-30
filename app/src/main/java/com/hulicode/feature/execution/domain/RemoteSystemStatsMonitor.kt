package com.hulicode.feature.execution.domain

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.overlay.AppForegroundMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.SSHClient
import javax.inject.Inject
import javax.inject.Singleton

/** 远端系统统计的采样周期。 */
const val REMOTE_STATS_POLL_INTERVAL_MS = 10_000L

/** 单轮 /proc 读取的本地有界等待上限：远端 cat 极快，超时视为连接异常，跳过本轮。 */
private const val REMOTE_STATS_EXEC_TIMEOUT_MS = 5_000L

/** /proc 快照的读取字符上限，防异常远端无限输出。 */
private const val REMOTE_STATS_MAX_SNAPSHOT_CHARS = 32_000

/** 单条 exec 拼齐三个伪文件，避免多轮往返。 */
private const val REMOTE_STATS_COMMAND = "cat /proc/loadavg /proc/meminfo /proc/stat"

/** 远端系统统计快照：1 分钟负载、内存使用率、CPU 使用率（两次采样差）。 */
data class RemoteSystemStats(
    val load1: Float,
    val memoryUsedPercent: Int,
    val cpuUsedPercent: Int,
    /** 本轮采样时刻：消费者据此去重，统计停更时不重复追加假采样点。 */
    val sampledAtMs: Long = System.currentTimeMillis()
)

/**
 * 远端 /proc 轻量轮询：仅在 SSH 已连接、用户开启且 App 在前台时，每 10 秒用一条 exec 读取
 * /proc/loadavg、/proc/meminfo、/proc/stat，解析为 [RemoteSystemStats] 对外只读暴露。
 * 消费者只有首页卡与聊天悬浮行，退后台即暂停轮询（保留最近统计与 CPU 基准），
 * 回前台立即采一轮，第一轮即可用保留的基准算出 CPU%。
 *
 * 与沙盒保活共用「exec 后即关、本地有界等待」的模式；刻意不记为业务活动
 * （不走 [RemoteSshConnection.startExecSession]），不让轮询干扰保活的让路判断。
 * 单轮失败静默跳过；断连、换服或开关关闭即停并清空统计。
 * CPU 使用率需要两次采样差，首次发布在第二个采样周期（约 10 秒后）。
 */
@Singleton
class RemoteSystemStatsMonitor @Inject constructor(
    private val connection: RemoteSshConnection,
    private val sshTuning: SshTuning,
    private val foreground: AppForegroundMonitor
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())

    private val _stats = MutableStateFlow<RemoteSystemStats?>(null)

    /** 最近一次成功的远端统计；断连、关闭或 CPU 两次采样尚未就绪时为 null。 */
    val stats: StateFlow<RemoteSystemStats?> = _stats.asStateFlow()

    /**
     * 上一轮 CPU 累计时间，跨前后台保留：退后台暂停期间不清空，
     * 回前台第一轮采样即可算出 CPU%（跨度为后台时长，属平均值）。
     * 只由单个 pollLoop 读写（collectLatest 保证至多一个在跑），volatile 防取消竞态可见性问题。
     */
    @Volatile
    private var prevCpu: RemoteSystemStatsParser.CpuTimes? = null

    init {
        scope.launch {
            combine(
                connection.connectionState,
                sshTuning.remoteSystemStatsEnabled,
                foreground.isForeground
            ) { state, enabled, isForeground ->
                Triple(state == ConnectionState.CONNECTED, enabled, isForeground)
            }.distinctUntilChanged().collectLatest { (connected, enabled, isForeground) ->
                if (!connected || !enabled) {
                    _stats.value = null
                    prevCpu = null
                    return@collectLatest
                }
                // 后台：暂停轮询，保留最近统计与 prevCpu，回前台 collectLatest 立即重入采样。
                if (!isForeground) return@collectLatest
                pollLoop()
            }
        }
    }

    private suspend fun pollLoop() {
        while (true) {
            val snapshot = readProcSnapshot()
            if (snapshot != null) {
                val cpu = RemoteSystemStatsParser.parseCpuTimes(snapshot)
                val load1 = RemoteSystemStatsParser.parseLoad1(snapshot)
                val memory = RemoteSystemStatsParser.parseMemoryUsedPercent(snapshot)
                val base = prevCpu
                if (cpu != null) prevCpu = cpu
                val cpuPercent = if (cpu != null && base != null) {
                    RemoteSystemStatsParser.cpuUsedPercent(base, cpu)
                } else {
                    null
                }
                if (load1 != null && memory != null && cpuPercent != null) {
                    _stats.value = RemoteSystemStats(load1, memory, cpuPercent)
                }
            }
            delay(REMOTE_STATS_POLL_INTERVAL_MS)
        }
    }

    /**
     * 单轮采样：exec 后即关，本地有界等待。直接在当前 exec client 上开临时 session，
     * 不经 [RemoteSshConnection.startExecSession] 以免计入业务活动；失败返回 null 跳过本轮。
     */
    private suspend fun readProcSnapshot(): String? {
        val client = connection.execClient?.takeIf { it.isConnected && it.isAuthenticated } ?: return null
        return withTimeoutOrNull(REMOTE_STATS_EXEC_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    runInterruptible { readProcSnapshotBlocking(client) }
                } catch (e: Exception) {
                    // 协程取消以线程中断形式到达时必须继续抛出；其余失败静默跳过本轮。
                    currentCoroutineContext().ensureActive()
                    null
                }
            }
        }
    }

    private fun readProcSnapshotBlocking(client: SSHClient): String {
        val session = client.startSession()
        try {
            val cmd = session.exec(REMOTE_STATS_COMMAND)
            val out = StringBuilder(REMOTE_STATS_MAX_SNAPSHOT_CHARS / 2)
            val reader = java.io.BufferedReader(java.io.InputStreamReader(cmd.inputStream))
            val buf = CharArray(2048)
            while (out.length < REMOTE_STATS_MAX_SNAPSHOT_CHARS) {
                val n = reader.read(buf)
                if (n < 0) break
                out.append(buf, 0, n)
            }
            runCatching { cmd.close() }
            return out.toString()
        } finally {
            runCatching { session.close() }
        }
    }
}
