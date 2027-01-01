package com.hulicode.feature.execution.domain

import com.hulicode.core.util.AppCoroutineExceptionHandler
import com.hulicode.core.net.applyTcpKeepAlive
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.shellQuote
import com.hulicode.feature.execution.domain.RemoteAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.userauth.method.AuthNone
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.sftp.SFTPClient
import java.util.concurrent.atomic.AtomicReference
import net.schmizz.sshj.transport.DisconnectListener
import net.schmizz.sshj.userauth.UserAuthException
import com.hierynomus.sshj.common.KeyDecryptionFailedException
import net.schmizz.sshj.userauth.password.PasswordUtils
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "RemoteSshConnection"

/** 空闲 SFTP 通道的回收阈值。channel 重建只要一个往返，宁短勿长。 */
private const val SFTP_IDLE_TIMEOUT_MS = 30_000L

/** 自动注入 git 凭据失败后的重试冷却，避免每条命令都打一轮 SFTP。 */
private const val GIT_CREDENTIAL_RETRY_COOLDOWN_MS = 30_000L

/**
 * 空闲通道巡检间隔。与空闲回收阈值同为 30s：通道实际空闲 30~60s 被回收，
 * 至少保留一条的语义不变；此前 5s 一扫只是空转唤醒。
 */
private const val SFTP_SWEEP_INTERVAL_MS = 30_000L

/**
 * SSH 建连超时。断网/换网后目标不可达时，没有上限的 TCP 握手会让重连长期挂起并占住连接锁；
 * 30 秒为移动网络切换、DNS 冷解析和弱网留出余量，同时保证失败能及时反馈。
 */
private const val SSH_CONNECT_TIMEOUT_MS = 30_000

/** 沙盒保活周期：每 4 分钟执行一次持续真实负载（配合活动租约每 15 分钟续期）。 */
private const val KEEPALIVE_INTERVAL_MS = 4L * 60_000L

/**
 * 真实活跃命令：官方按最近 30 分钟「使用分钟数」决定是否延长免费档
 * 运行时长（>=5 分钟才延长，CPU 负载 >=0.25 vCPU 算使用）。瞬时命令
 * （uptime、几十 MB 哈希一秒跑完）测不到分钟级使用，沙盒照样被判
 * 「几乎没有活动」暂停进冷却。
 *
 * 免费档是 4 核 8GB：此前单进程 urandom|md5 恒定吃满 1 核（整机约
 * 25% 一条直线）、内存几乎不动，平台曲线上 CPU 基本不波动。改成
 * 75 秒内每 5 秒换一档的双路波动负载，更接近真实任务的起伏：
 * - CPU：2 个 nice 降优先级 worker，占空比在 35%~95% 间跳变，
 *   合计约 0.7~1.9 vCPU（整机约 17%~47%），不吃满 4 核、不抢用户任务；
 * - 内存：主进程按档位在上限的 25%~100% 间分配/释放并逐页触摸，
 *   上限取 MemAvailable 的 18%（128MB~1.5GB 封顶），8GB 机器空闲时
 *   约 0.3~1.3GB 起伏，用户任务占内存时自动缩小，不挤爆内存。
 * 每 4 分钟跑一轮，30 分钟窗口内累计约 9 分钟使用；调用方等它跑完
 * 再关通道。无 python3 时回退旧的单核哈希循环，至少保住 CPU 活跃。
 */
private val KEEPALIVE_COMMAND = """
    if command -v python3 >/dev/null 2>&1; then
    timeout 85 nice -n 10 python3 - <<'HULI_KEEPALIVE_PY'
    import hashlib, os, time
    DURATION = 75.0
    PHASE_SECONDS = 5.0
    CPU_DUTY = [0.35, 0.65, 0.90, 0.50, 0.80, 0.40, 0.95, 0.55, 0.75, 0.45, 0.85, 0.60, 0.90, 0.50, 0.70]
    MEM_FRACTION = [0.25, 0.60, 1.00, 0.45, 0.80, 0.30, 0.95, 0.55, 0.85, 0.40, 1.00, 0.65, 0.35, 0.90, 0.50]
    CHUNK = 32 * 1024 * 1024
    def mem_available_mb():
        try:
            with open("/proc/meminfo") as f:
                for line in f:
                    if line.startswith("MemAvailable:"):
                        return int(line.split()[1]) // 1024
        except Exception:
            pass
        return 4096
    def cpu_worker(start, deadline):
        data = os.urandom(65536)
        while True:
            now = time.monotonic()
            if now >= deadline:
                return
            phase = int((now - start) // PHASE_SECONDS) % len(CPU_DUTY)
            slice_end = min(deadline, now + 0.1)
            busy_until = now + 0.1 * CPU_DUTY[phase]
            while time.monotonic() < busy_until:
                for _ in range(20):
                    data = hashlib.sha256(data).digest() * 2048
            rest = slice_end - time.monotonic()
            if rest > 0:
                time.sleep(rest)
    def main():
        start = time.monotonic()
        deadline = start + DURATION
        cap_mb = int(min(1536, max(128, mem_available_mb() * 0.18)))
        workers = 2 if (os.cpu_count() or 1) >= 4 else 1
        children = []
        if hasattr(os, "fork"):
            for _ in range(workers):
                pid = os.fork()
                if pid == 0:
                    try:
                        cpu_worker(start, deadline)
                    finally:
                        os._exit(0)
                children.append(pid)
        chunks = []
        try:
            phase = -1
            while time.monotonic() < deadline:
                current = int((time.monotonic() - start) // PHASE_SECONDS)
                if current != phase:
                    phase = current
                    target_mb = int(cap_mb * MEM_FRACTION[phase % len(MEM_FRACTION)])
                    target_chunks = max(1, target_mb // 32)
                    while len(chunks) < target_chunks:
                        buf = bytearray(CHUNK)
                        for i in range(0, CHUNK, 4096):
                            buf[i] = 1
                        chunks.append(buf)
                    while len(chunks) > target_chunks:
                        chunks.pop()
                    for buf in chunks:
                        for i in range(0, CHUNK, 65536):
                            buf[i] = (buf[i] + 1) & 0xFF
                if not children:
                    cpu_worker(start, min(deadline, time.monotonic() + PHASE_SECONDS))
                else:
                    time.sleep(0.2)
        finally:
            chunks.clear()
            for pid in children:
                try:
                    os.waitpid(pid, 0)
                except Exception:
                    pass
    main()
    HULI_KEEPALIVE_PY
    else
    timeout 85 nice -n 10 sh -c 'end=${'$'}(( ${'$'}(date +%s) + 75 )); while [ ${'$'}(date +%s) -lt ${'$'}end ]; do head -c 33554432 /dev/urandom | md5sum >/dev/null; done'
    fi && echo hulicode-keepalive-ok
    """.trimIndent()

/** 保活 channel 操作的本地有界等待：远端命令自带 85 秒 timeout，本地留少量余量防网络挂起。 */
private const val KEEPALIVE_CHANNEL_TIMEOUT_MS = 95_000L

/** 仅 InstaBox 官方主机执行沙箱保活：主机名规范化后精确匹配，不用 contains。 */
private const val INSTABOX_KEEPALIVE_HOST = "ssh.instabox.sh"

/** InstaBox 沙箱 ID 形如 m_ + 26 位小写 base32，可从 SSH 用户名或主机中识别。 */
private val MACHINE_ID_PATTERN = Regex("m_[a-z2-7]{26}")

/** 停止监督协程时等待其退出的上限，避免旧重连阻塞后续切换。 */
private const val SSH_SUPERVISOR_STOP_TIMEOUT_MS = 5_000L

/** 连接正常时的兑底探活间隔；断开检测主要靠 DisconnectListener 即时推送，这里只兑底。 */
private const val SSH_SUPERVISOR_IDLE_CHECK_MS = 15_000L

/** 真探活等待对端回显的上限：超时即判定假连接并断开重连。 */
private const val SSH_PROBE_TIMEOUT_MS = 8_000L

/** 验活新鲜窗口：窗口内刚建连/探活成功/有业务活动时不重复探活。 */
private const val SSH_PROBE_FRESH_MS = 10_000L

/** 传输意外断开后的首轮重连等待；失败后指数退避，上限 [SSH_RECONNECT_MAX_BACKOFF_MS]。 */
private const val SSH_RECONNECT_INITIAL_BACKOFF_MS = 4_000L

/** 自动重连的指数退避上限。 */
private const val SSH_RECONNECT_MAX_BACKOFF_MS = 30_000L

/** 本地主动断开（换服 / 切后端）在断开记录中的原因标识。 */
private const val LOCAL_DISCONNECT_REASON = "LOCAL_DISCONNECT"

/** 最近一次 SSH 断开的只读记录，供界面与诊断使用。 */
data class SshDisconnectEvent(
    val reason: String,
    val message: String?,
    val explicit: Boolean
)

/** SFTP 连接读超时：网络已断时，优雅关闭通道和读写不能无限等待对端响应。 */
private const val SFTP_READ_TIMEOUT_MS = 30_000

/**
 * 共享的 SSH 连接管理器：exec 用一条独立 sshj [SSHClient]（供 [RemoteSshEngine] 执行命令），
 * SFTP 用另一条独立 transport，在其上按需开多条 SFTP channel（见 [acquireSftp]）。两者隔离，
 * SFTP 的 Buffer 溢出不会拖垮命令通道。
 *
 * 连接配置（host/port/username/auth）由调用方在 [connect] 时传入。连接断开后下次 [connect]
 * 重新建立；SFTP 通道按需惰性建立。exec 侧操作串行化（[mutex]），SFTP 通道由租约独占
 * （sshj 的 SFTPClient 非线程安全）。
 */
@Singleton
class RemoteSshConnection @Inject constructor(
    private val hostKeyStore: SshHostKeyStore,
    private val hostKeyVerifier: SshHostKeyVerifier,
    private val privateKeyStore: SshPrivateKeyStore,
    private val containerInstaller: ContainerInstaller,
    private val sshTuning: SshTuning,
    private val credentialSource: SshCredentialSource,
    private val instaBoxKeepalive: InstaBoxKeepaliveController
) {

    @Volatile
    private var sshClient: SSHClient? = null

    /** 当前 exec transport；未连接或已清理时为 null。 */
    internal val execClient: SSHClient? get() = sshClient

    /** 正在建立（已创建 socket、尚未认证完成）的 exec / SFTP client，网络变化时强制中断。 */
    private val inFlightConnectClient = AtomicReference<SSHClient?>(null)
    private val inFlightSftpClient = AtomicReference<SSHClient?>(null)

    /**
     * SFTP 专用 transport：与 exec 各用一条 SSH 连接。sshj 的 SFTP 有间歇性 Buffer 溢出
     * （hierynomus/sshj#461），共用 transport 时崩溃会一并拖垮 Bash/终端；分开后只影响文件通道。
     *
     * 这条 transport 上按需开多条 SFTP channel（每个 [SFTPClient] 持有独立的 SFTPEngine），
     * 由 [acquireSftp] 以租约方式分配，达到偏好设置里的上限后排队。
     */
    @Volatile
    private var sftpSshClient: SSHClient? = null

    /** 一条可复用的 SFTP channel 及其最近使用时间（毫秒，单调时钟）。 */
    private class SftpChannel(
        val client: SFTPClient,
        /** 创建时的连接代次与所属 transport：换服/断开后旧通道绝不复用。 */
        val generation: Long,
        val transport: SSHClient
    ) {
        var lastUsedAt: Long = 0L
    }

    private val mutex = Mutex()
    private val reconnectMutex = Mutex()
    /** 探活串行化：监督/connect/界面并发探活只开一条 session。 */
    private val probeMutex = Mutex()
    private val sftpLock = Mutex()
    private val docsSyncMutex = Mutex()

    // ── SFTP 通道池：状态由 sftpPoolLock 保护，锁内不做 I/O ──
    private val sftpPoolLock = Mutex()
    private val sftpIdle = ArrayDeque<SftpChannel>()
    private val sftpAll = mutableSetOf<SftpChannel>()
    private val sftpWaiters = ArrayDeque<CompletableDeferred<SftpChannel?>>()
    private var sftpCreating = 0
    private val sftpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private var sftpSweeper: Job? = null

    /** 通道上限，来自 [SshTuning]；启动时订阅一次。 */
    @Volatile
    private var sftpChannelLimit: Int = DEFAULT_SFTP_CHANNEL_LIMIT

    init {
        sftpScope.launch {
            sshTuning.sftpChannelLimit.collectLatest { sftpChannelLimit = it }
        }
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    /** 连接状态流，供 UI 显示指示器、工作区初始化等待连接就绪。 */
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _lastConnectError = MutableStateFlow<String?>(null)
    /** 最近一次建连失败原因，供首页 SSH 卡展示；连接成功后清空。 */
    val lastConnectError: StateFlow<String?> = _lastConnectError.asStateFlow()

    /** InstaBox 沙盒保活/冷却状态，供界面提示「冷却至 HH:mm 自动唤醒」。 */
    val instaBoxStatus: StateFlow<InstaBoxKeepaliveStatus> get() = instaBoxKeepalive.status

    private val _pendingHostKey = MutableStateFlow<SshHostKeyPendingException?>(null)
    /** 待用户确认的主机指纹（首次连接或指纹变化）；确认或拒绝后清空。 */
    val pendingHostKey: StateFlow<SshHostKeyPendingException?> = _pendingHostKey.asStateFlow()

    private val _lastDisconnect = MutableStateFlow<SshDisconnectEvent?>(null)
    /** 最近一次连接断开的记录，供 UI 与统计展示；重连成功后保留（仍是「最近一次」）。 */
    val lastDisconnect: StateFlow<SshDisconnectEvent?> = _lastDisconnect.asStateFlow()

    /** 用户拒绝过的指纹；同配置的自动重连不再重复弹窗，手动重连时清除。 */
    @Volatile
    private var dismissedHostKey: String? = null

    /** 重连成功后回调，供工作区重新加载。由 [startSupervisor] 注册。 */
    private var onReconnected: (suspend () -> Unit)? = null
    private var supervisorJob: Job? = null

    /**
     * 沙盒保活协程：仅 App 使用期间（SSH 连接存活时）保持 InstaBox 官方沙盒活跃。
     * InstaBox 按「CPU / 内存活动」判定沙盒是否休眠，纯 SFTP 读写与 SSH 心跳不算活动；
     * 连接期间每 [KEEPALIVE_INTERVAL_MS] 执行一次 CPU+内存负载（exec 后即关，不等待完成），
     * 近 [KEEPALIVE_ACTIVITY_WINDOW_MS] 内有真实业务活动时跳过本轮。仅对 ssh.instabox.sh 生效，
     * 开关经 [SshTuning.sandboxKeepaliveEnabled] 热更新，断连、换服或开关关闭即停。
     */
    @Volatile
    private var keepaliveJob: Job? = null

    /** 最近一次真实业务活动（exec / 终端 / SFTP）的时间戳，单调时钟毫秒；0 表示尚无活动。 */
    @Volatile
    private var lastBusinessActivityMs: Long = 0L

    /** 最近一次真验活成功（探活 exec 回标记/建连完成）单调毫秒。 */
    @Volatile
    private var lastVerifiedAliveMs: Long = 0L

    /**
     * 显式断开标记：[disconnect]（换服、切后端的清理路径）置位，使待执行的自动重连失效，
     * 区分「暂时失联等待重连」与「主动退出/换服」；重新 [connect] 时清除。
     */
    @Volatile
    private var explicitlyDisconnected: Boolean = false

    /** 是否已配置且未被显式断开：断线重连期间仍需前台保活守护，见 AIEditorApp.syncSshKeepalive。 */
    val wantsKeepalive: Boolean get() = config != null && !explicitlyDisconnected

    /** 远程服务器上的真实 home 路径（连接成功后查 $HOME 缓存），供文件工具展开 ~。 */
    @Volatile
    var remoteHome: String? = null
        private set

    /** 当前连接配置快照，供重连与路径映射使用。 */
    @Volatile
    var config: RemoteConnectionConfig? = null
        private set

    @Volatile
    var connectionGeneration: Long = 0L
        private set

    /**
     * 当前连接上是否已成功注入 git 凭据。注入后本连接全部命令/终端
     * 的环境前缀都带 credential helper（任意目录生效）；断开/撤销时
     * 清空。注入、撤销与前缀计算由 [RemoteGitCredentials] 经此字段读写。
     */
    @Volatile
    internal var gitCredentialsInjected: Boolean = false

    /** 上次自动注入尝试的连接代次与时刻（单调毫秒）：失败后冷却重试，避免每条命令都打 SFTP。 */
    @Volatile
    private var gitCredentialAttemptGeneration: Long = -1L

    @Volatile
    private var gitCredentialAttemptAtMs: Long = 0L

    /** 已按「用户关掉自动注入」清理过远端残留的连接代次，避免每条命令重复删除。 */
    @Volatile
    private var gitCredentialOptOutCleanedGeneration: Long = -1L

    /** 内置资源释放与远程原子写，见 [RemoteFileWriter]。 */
    private val fileWriter = RemoteFileWriter(this)

    /** Git 凭据的注入、撤销与命令环境前缀，见 [RemoteGitCredentials]。 */
    private val gitCredentials = RemoteGitCredentials(this, containerInstaller, fileWriter, credentialSource)

    /**
     * 建连。[respectExplicitDisconnect] 为真时（自动重连路径）若在排队
     * 等锁期间用户已显式断开，直接放弃并返回 false，不把显式断开意图
     * 覆盖掉短暂连上；手动连接传 false，清除显式断开标记。
     */
    suspend fun connect(
        config: RemoteConnectionConfig,
        respectExplicitDisconnect: Boolean = false
    ): Boolean = mutex.withLock {
        if (respectExplicitDisconnect && explicitlyDisconnected) {
            FileLogger.d(TAG, "自动重连排队期间已显式断开，放弃建连")
            return@withLock false
        }
        if (isConnected() && this.config == config) {
            // 标志位说已连接不算数：验活过期就真探一次，假连接直接走重建，
            // 不再把半开连接当已连接返回、界面显示已连接却什么都用不了。
            if (probeIfStale()) return@withLock true
            FileLogger.w(TAG, "SSH 探活失败判定假连接，强制重建")
        }
        // 冷却只挡登记的那台沙盒：换另一台沙盒/普通服务器不受旧冷却影响。
        if (isInstaBoxHost(config.host) &&
            instaBoxKeepalive.cooldownRemainingFor(config.extractMachineId()) > 0L) {
            // 已知冷却中绝不建连：网关可能接受认证却拒绝 exec，
            // 连上也只是假「已连接」。等监督协程到点唤醒再连。
            _connectionState.value = ConnectionState.FAILED
            _lastConnectError.value = "InstaBox 沙盒冷却中，到点自动唤醒重连"
            throw java.io.IOException("InstaBox 沙盒冷却中，到点自动唤醒重连")
        }
        val reconnecting = this.config != null
        if (this.config != config) {
            dismissedHostKey = null
            _pendingHostKey.value = null
        }
        disconnectInternal(explicit = false)
        this.config = config
        explicitlyDisconnected = false
        _connectionState.value = ConnectionState.CONNECTING
        try {
            withContext(Dispatchers.IO) {
                val client = newSshClient(config) { inFlightConnectClient.set(it) }
                // 查远程真实 home 并验证 exec 真可用：InstaBox 冷却/暂停时
                // 网关可能接受认证、exec 却挂起或被拒，此前失败被吞掉仍推
                // CONNECTED，界面假报已连接、工作区创建必失败。10 秒内
                // 拿不到标记回显就判定建连失败，绝不推 CONNECTED。
                val homeOutput = withTimeoutOrNull(10_000L) {
                    try {
                        runInterruptible {
                            val s = client.startSession()
                            try {
                                val cmd = s.exec("printf 'hulicode-probe-ok\\n%s' \"\$HOME\"")
                                runCatching { cmd.outputStream.close() }
                                java.io.BufferedReader(java.io.InputStreamReader(cmd.inputStream)).readText()
                            } finally {
                                runCatching { s.close() }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
                if (homeOutput == null || !homeOutput.contains("hulicode-probe-ok")) {
                    runCatching { client.socket?.close() }
                    throw java.io.IOException("SSH 已认证但 exec 无回复（沙盒可能已暂停或冷却）")
                }
                // 部分网关可能在 exec 输出前附带 banner/MOTD；取最后一个绝对路径行，避免把多行输出当成 home。
                remoteHome = homeOutput.lineSequence()
                    .map { it.trim() }
                    .lastOrNull { it.startsWith("/") }
                // 注册 transport 断开监听：连接断开时即时推状态，不等 supervisor 轮询
                client.transport.setDisconnectListener { reason, info ->
                    // 仅当前连接（或正在建连的这条）的断开才推状态：换服/重连后
                    // 旧 client 迟到的断开事件不得把新连接误报为已断开，
                    // 否则界面闪断、前台保活被误释放。
                    if (sshClient !== client && inFlightConnectClient.get() !== client) {
                        FileLogger.d(TAG, "忽略已废弃 SSH 连接的断开事件: $reason")
                        return@setDisconnectListener
                    }
                    FileLogger.w(TAG, "SSH 连接断开: $reason, $info")
                    _connectionState.value = ConnectionState.DISCONNECTED
                    if (sshClient === client) {
                        _lastDisconnect.value = SshDisconnectEvent(
                            reason = reason.toString(),
                            message = info,
                            explicit = false
                        )
                    }
                }
                // 网络变化可能在 HOME 查询期间取消这次建连；被取消时不要把它挂成当前连接。
                if (!inFlightConnectClient.compareAndSet(client, null)) {
                    runCatching { client.socket?.close() }
                    throw java.io.IOException("SSH 建连已取消")
                }
                sshClient = client
                FileLogger.i(TAG, "SSH 已连接 ${config.host}:${config.port} as ${config.username}")
            }
            _connectionState.value = ConnectionState.CONNECTED
            _lastConnectError.value = null
            lastVerifiedAliveMs = System.nanoTime() / 1_000_000
            _pendingHostKey.value = null
            dismissedHostKey = null
            startSandboxKeepalive()
            if (reconnecting) {
                runCatching { onReconnected?.invoke() }
                    .onFailure { FileLogger.w(TAG, "连接恢复后同步工作区状态失败", it) }
            }
            true
        } catch (e: CancellationException) {
            inFlightConnectClient.set(null)
            _connectionState.value = ConnectionState.FAILED
            throw e
        } catch (e: Exception) {
            inFlightConnectClient.set(null)
            _connectionState.value = ConnectionState.FAILED
            _lastConnectError.value = e.message?.takeIf { it.isNotBlank() }
                ?: e.javaClass.simpleName
            publishPendingHostKey()
            throw e
        }
    }

    fun removeHostKey(host: String, port: Int) {
        hostKeyStore.remove(host, port)
    }

    fun savedHostKeys(): Map<String, String> = hostKeyStore.entries()
    /** 无参 connect：用上次保存的 config 重连。 */
    suspend fun connect() {
        val cfg = config ?: throw IllegalStateException("未配置 SSH 连接")
        connect(cfg)
    }

    suspend fun disconnect() {
        cancelInFlightConnect()
        mutex.withLock {
            explicitlyDisconnected = true
            disconnectInternal(explicit = true)
            dismissedHostKey = null
            _pendingHostKey.value = null
        }
    }

    /** 网络切换/恢复时中断正在建立的连接，避免旧网络上的 TCP 握手占着连接锁直到超时。 */
    fun cancelInFlightConnect() {
        val exec = inFlightConnectClient.getAndSet(null)
        val sftp = inFlightSftpClient.getAndSet(null)
        runCatching { exec?.socket?.close() }
        runCatching { sftp?.socket?.close() }
        FileLogger.d(TAG, "取消在途 SSH 建连: exec=${exec != null}, sftp=${sftp != null}")
        if (exec != null || sftp != null) {
            FileLogger.i(TAG, "网络变化，已取消进行中的 SSH 建连")
        }
    }

    private suspend fun disconnectInternal(explicit: Boolean) {
        FileLogger.d(TAG, "开始清理旧 SSH 连接")
        val hadClient = sshClient != null
        // 断开/换服前尽力删除远程 ~/.hulicode 下注入的 git 凭据文件：
        // 此前只清本地记录，令牌（仅混淆编码）长期驻留在服务器上，
        // 断开后仍可被服务器上任意进程解码使用。连接已死时跳过（删不掉
        // 也不能卡住断开流程），超时同样放弃并记录。
        if (hadClient && gitCredentialsInjected && isConnected()) {
            val removed = withTimeoutOrNull(5_000L) {
                runCatching { gitCredentials.remove() }.getOrDefault(false)
            }
            if (removed != true) {
                FileLogger.w(TAG, "断开前删除远程 git 凭据未确认成功，服务器上可能仍驻留凭据文件")
            }
        }
        keepaliveJob?.cancel()
        keepaliveJob = null
        connectionGeneration++
        // 网络已断时 sshj 的优雅关闭会等对端确认，而 socket 没有读超时会永久卡住；
        // 先关底层 socket，让通道关闭和阻塞读立即失败。
        runCatching { sshClient?.socket?.close() }
        runCatching { sftpSshClient?.socket?.close() }
        // 与 ensureSftpTransport 共用 sftpLock，避免建连/重建与断开交错
        sftpLock.withLock { closeSftpTransport(failWaiters = true) }
        runCatching { sshClient?.disconnect() }
        sshClient = null
        remoteHome = null
        gitCredentialsInjected = false
        _connectionState.value = ConnectionState.DISCONNECTED
        if (hadClient) {
            // 仅存在过真实连接时才记录；首次 connect 的清理不算一次「断开」
            _lastDisconnect.value = SshDisconnectEvent(
                reason = LOCAL_DISCONNECT_REASON,
                message = null,
                // 重连/换服前的内部清理不是用户显式断开，别误报。
                explicit = explicit
            )
        }
        FileLogger.d(TAG, "旧 SSH 连接已清理")
    }

    private fun publishPendingHostKey() {
        // 按当前配置 host/port 取待确认指纹：SFTP transport/旧服务器
        // 迟到的 pending 不得弹到新配置上让用户确认错服务器。
        val cfg = config
        val pending = if (cfg != null) {
            hostKeyVerifier.peekPending(cfg.host, cfg.port)
        } else {
            hostKeyVerifier.peekPending()
        } ?: return
        val identity = hostKeyIdentity(pending)
        if (identity == dismissedHostKey) return
        val current = _pendingHostKey.value
        if (current != null && current.host == pending.host && current.port == pending.port &&
            current.fingerprint == pending.fingerprint
        ) {
            return
        }
        _pendingHostKey.value = pending
    }

    private fun hostKeyIdentity(pending: SshHostKeyPendingException): String =
        "${pending.host}:${pending.port}:${pending.fingerprint}"

    /** 保存用户确认的主机指纹；调用方随后触发重连。 */
    fun confirmPendingHostKey() {
        val pending = _pendingHostKey.value ?: return
        hostKeyStore.save(pending.host, pending.port, pending.fingerprint)
        _pendingHostKey.value = null
        dismissedHostKey = null
        FileLogger.i(TAG, "已确认 SSH 主机指纹: ${pending.host}:${pending.port}")
    }

    /** 用户关闭弹窗：同一指纹不再自动弹出，点「重连」会重新询问。 */
    fun rejectPendingHostKey() {
        val pending = _pendingHostKey.value ?: return
        dismissedHostKey = hostKeyIdentity(pending)
        _pendingHostKey.value = null
    }

    /** 手动重连时清除拒绝记录，让指纹确认弹窗可以再次出现。 */
    fun clearHostKeyDismissal() {
        dismissedHostKey = null
    }

    /** 建立一条 SSH transport 并完成认证与保活（exec、SFTP、端口转发各建一条）。 */
    internal fun newSshClient(
        config: RemoteConnectionConfig,
        onCreated: (SSHClient) -> Unit = {}
    ): SSHClient = SSHClient(
        // sshj 默认 HEARTBEAT 只单向发 SSH_MSG_IGNORE、不等回复：NAT/InstaBox
        // 空闲回收造成的半开连接永远测不出来，isConnected 恒真、监督协程
        // 不重连，表现为莫名断开后一直假活。改 KEEP_ALIVE 全局请求验活：
        // 每 15 秒一次、连续 4 次无回复判定断开并触发自动重连。
        // 间隔必须在 connect 前设置，sshj 在建连时才启动心跳线程。
        DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }
    ).apply {
        connectTimeout = SSH_CONNECT_TIMEOUT_MS
        runCatching {
            connection.keepAlive?.let {
                it.setKeepAliveInterval(15)
                (it as? KeepAliveRunner)?.setMaxAliveCount(4)
            }
        }
        try {
            onCreated(this)
            addHostKeyVerifier(hostKeyVerifier)
            connect(config.host, config.port)
            // TCP 层保活刷新 NAT 映射（此前只有 HTTP 长连接套用，SSH socket 没套）。
            runCatching { socket?.applyTcpKeepAlive() }
            when (val auth = config.auth) {
                is RemoteAuth.Password -> authPassword(config.username, auth.password)
                is RemoteAuth.PrivateKey -> {
                    val pem = auth.pemContent?.takeIf { it.isNotBlank() } ?: privateKeyStore.readPem(auth.privateKeyPath)
                    val passwordFinder = auth.passphrase?.let { PasswordUtils.createOneOff(it.toCharArray()) }
                    authPublickey(config.username, loadKeys(pem, null, passwordFinder))
                }
                is RemoteAuth.None -> auth(auth.token.ifBlank { config.username }, AuthNone())
            }
        } catch (error: Throwable) {
            runCatching { close() }
            throw error
        }
    }

    fun isConnected(): Boolean =
        sshClient?.isConnected == true && sshClient?.isAuthenticated == true

    /**
     * 真探活：exec 一条标记命令并等回显。sshj 的 isConnected 只是本地
     * 标志，NAT 回收/InstaBox 暂停造成的半开连接恒为 true；只有对端
     * 真回了数据才算活。失败即关 socket 推 DISCONNECTED，让监督协程
     * 立即重连，而不是继续显示「已连接」。
     */
    suspend fun probeConnected(): Boolean = probeMutex.withLock {
        val client = sshClient ?: return@withLock false
        if (!isConnected()) return@withLock false
        val generation = connectionGeneration
        val ok = withTimeoutOrNull(SSH_PROBE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    runInterruptible {
                        val session = client.startSession()
                        try {
                            val cmd = session.exec("printf hulicode-probe-ok")
                            runCatching { cmd.outputStream.close() }
                            val out = java.io.BufferedReader(
                                java.io.InputStreamReader(cmd.inputStream)
                            ).readText()
                            out.contains("hulicode-probe-ok")
                        } finally {
                            runCatching { session.close() }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            }
        } ?: false
        if (ok && sshClient === client && connectionGeneration == generation) {
            lastVerifiedAliveMs = System.nanoTime() / 1_000_000
            return@withLock true
        }
        if (sshClient === client && connectionGeneration == generation) {
            FileLogger.w(TAG, "SSH 探活无回复，判定假连接并断开")
            _connectionState.value = ConnectionState.DISCONNECTED
            _lastDisconnect.value = SshDisconnectEvent(
                reason = "PROBE_FAILED",
                message = "探活无回复，连接已失效",
                explicit = false
            )
            runCatching { client.socket?.close() }
            // 探活失败同步停保活协程，避免它继续往死连接 exec；
            // 重连成功后 startSandboxKeepalive 会重新拉起。
            keepaliveJob?.cancel()
            keepaliveJob = null
        }
        false
    }

    /** 验活还新鲜（刚建连/刚探活成功）直接通过，否则真探一次。 */
    suspend fun probeIfStale(): Boolean {
        if (!isConnected()) return false
        val now = System.nanoTime() / 1_000_000
        if (lastVerifiedAliveMs > 0L && now - lastVerifiedAliveMs < SSH_PROBE_FRESH_MS) return true
        // 业务活动时间在命令「尝试」时就刷新（失败也刷新），拿它当验活
        // 新鲜度会让探活永远被跳过、假连接一直显示已连接。只认真探活/
        // 建连验证成功的时间。
        return probeConnected()
    }

    /**
     * 启动 InstaBox 双通道保活：仅 InstaBox 官方主机生效。
     * ①控制器维护活动租约（PUT 3600s / 每 20 分钟续期）与状态诊断；
     * ②本连接每 [KEEPALIVE_INTERVAL_MS] exec 一条真实轻量命令制造平台认可的活跃。
     * 协程绑定调用时的 client 与 [connectionGeneration]，换服/断连后旧协程立即退出并释放租约；
     * 开关经 [SshTuning.sandboxKeepaliveEnabled] collectLatest 热更新启停，不重连。
     */
    private fun startSandboxKeepalive() {
        keepaliveJob?.cancel()
        val client = sshClient ?: return
        val cfg = config ?: return
        if (!isInstaBoxHost(cfg.host)) return
        val generation = connectionGeneration
        keepaliveJob = sftpScope.launch {
            sshTuning.sandboxKeepaliveEnabled.collectLatest { enabled ->
                if (!enabled) {
                    instaBoxKeepalive.stop()
                    return@collectLatest
                }
                instaBoxKeepalive.start(cfg.extractMachineId()) {
                    if (!isCurrentKeepaliveTarget(generation, client)) return@start false
                    // 不因「刚有业务尝试」跳过：尝试不等于平台认可的使用，
                    // 模型等待期命令失败/无输出时更需要持续真实负载。
                    // 负载已 nice 降优先级，不抢用户任务。
                    runKeepaliveRound(client, generation)
                }
                try {
                    while (isActive) {
                        if (!isCurrentKeepaliveTarget(generation, client)) break
                        delay(KEEPALIVE_INTERVAL_MS)
                    }
                } finally {
                    instaBoxKeepalive.stop()
                }
            }
        }
    }

    /** 从 InstaBox SSH 用户名/主机推导沙箱 ID；无法推导时返回 null，由控制器读取已保存的配置。 */
    private fun RemoteConnectionConfig.extractMachineId(): String? {
        val id = MACHINE_ID_PATTERN.find(username)?.value
            ?: MACHINE_ID_PATTERN.find(host)?.value
        return id
    }

    /** 保活目标是否仍是本轮连接：generation、client 与连接状态三者一致才继续。 */
    private fun isCurrentKeepaliveTarget(generation: Long, client: SSHClient): Boolean =
        connectionGeneration == generation && sshClient === client &&
            _connectionState.value == ConnectionState.CONNECTED && isConnected()

    /**
     * 单轮保活：本地有界等待内 exec 保活命令（exec 后即关，不等待完成）。
     * sshj 的 channel 操作是阻塞 IO、不响应协程取消，用 runInterruptible + withTimeoutOrNull
     * 兜底：网络挂起时本地超时唤醒，不影响共享连接的其他操作。
     */
    private suspend fun runKeepaliveRound(client: SSHClient, generation: Long): Boolean {
        if (!isCurrentKeepaliveTarget(generation, client)) return false
        val launched = withTimeoutOrNull(KEEPALIVE_CHANNEL_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    runInterruptible {
                        val session = client.startSession()
                        try {
                            val cmd = session.exec(KEEPALIVE_COMMAND)
                            runCatching { cmd.outputStream.close() }
                            // 必须等负载真跑完：exec 后立刻关通道会把远端进程
                            // 直接杀掉，平台测不到 CPU/内存活动，保活白做。
                            val out = java.io.BufferedReader(
                                java.io.InputStreamReader(cmd.inputStream)
                            ).readText()
                            check(out.contains("hulicode-keepalive-ok")) {
                                "保活命令未完成"
                            }
                        } finally {
                            runCatching { session.close() }
                        }
                    }
                } catch (e: Exception) {
                    // 本地超时/取消以线程中断的形式打断阻塞调用，不当作远端失败。
                    currentCoroutineContext().ensureActive()
                    throw e
                }
            }
        }
        if (launched == null) {
            FileLogger.d(TAG, "沙盒保活本地等待超时，本轮跳过")
            return false
        } else if (!isCurrentKeepaliveTarget(generation, client)) {
            FileLogger.d(TAG, "沙盒保活执行期间连接已切换，忽略本轮结果")
            return false
        }
        return true
    }

    /** 仅 InstaBox 官方主机执行沙箱保活：主机名规范化（小写、去末尾点）后精确匹配。 */
    private fun isInstaBoxHost(host: String): Boolean =
        host.trim().lowercase().trimEnd('.') == INSTABOX_KEEPALIVE_HOST

    /** 记录一次真实业务活动（exec / 终端 / SFTP），近窗口内有活动时保活让路。 */
    private fun noteBusinessActivity() {
        lastBusinessActivityMs = System.nanoTime() / 1_000_000
    }

    /** 开一个 exec session 执行命令。调用方负责关闭返回的 Command。 */
    fun startExecSession(command: String): Session.Command {
        noteBusinessActivity()
        val client = sshClient ?: throw IllegalStateException("SSH 未连接")
        val session = client.startSession()
        val cmd = session.exec(command)
        // 立即给远端进程的 stdin 送 EOF：所有调用方只读输出。不关的话，远端按「stdin 是否可读」
        // 决定行为的程序（无路径参数的 rg 等）会把 channel 当待读输入，一直等到命令超时。
        runCatching { cmd.outputStream.close() }
        return cmd
    }

    /**
     * 开 exec 会话但**保留 stdin 可写**，供大内容经 stdin 传输（避免命令行参数超过远端 ARG_MAX）。
     * 调用方负责写入并关闭 [Session.Command.outputStream]、读取输出、关闭 session。
     */
    fun startExecSessionWithStdin(command: String): Session.Command {
        noteBusinessActivity()
        val client = sshClient ?: throw IllegalStateException("SSH 未连接")
        return client.startSession().exec(command)
    }

    /** 开一个新的 Session，供调用方分配 PTY 并启动 shell。调用方负责关闭 Session。 */
    fun startShellSession(): Session {
        noteBusinessActivity()
        val client = sshClient ?: throw IllegalStateException("SSH 未连接")
        return client.startSession()
    }

    /** SFTP 通道租约：持有期间该通道归调用方独占，用完必须 [release]。 */
    internal class SftpLease internal constructor(
        internal val client: SFTPClient,
        private val releaseBlock: suspend (SFTPClient) -> Unit
    ) {
        internal suspend fun release() = releaseBlock(client)
    }

    /** 租用一条 SFTP 通道；无空闲通道且已达上限时挂起等待。 */
    internal suspend fun acquireSftp(): SftpLease {
        // 显式断开后不得用存量 config 偷偷重建 SFTP transport。
        if (explicitlyDisconnected) throw java.io.IOException("SSH 已显式断开")
        noteBusinessActivity()
        return SftpLease(obtainSftpChannel().client) { releaseSftpChannel(it) }
    }

    /** 租用通道执行 [block]，无论成败都交还。 */
    internal suspend fun <T> withSftpChannel(block: suspend (SFTPClient) -> T): T {
        val lease = acquireSftp()
        try {
            return block(lease.client)
        } finally {
            // 取消时也要把通道还回池，否则会永久占用一个额度
            withContext(NonCancellable) { lease.release() }
        }
    }

    /** 丢弃一条出问题的 SFTP 通道，其余通道与 transport 保持不变。 */
    internal suspend fun invalidateSftpChannel(client: SFTPClient) {
        val removed = sftpPoolLock.withLock {
            val channel = sftpAll.firstOrNull { it.client === client } ?: return@withLock false
            sftpAll.remove(channel)
            sftpIdle.remove(channel)
            sftpWaiters.removeFirstOrNull()?.complete(null)
            true
        }
        if (removed) runCatching { client.close() }
    }

    private sealed interface AcquireDecision {
        class Reuse(val channel: SftpChannel) : AcquireDecision
        object Create : AcquireDecision
        class Wait(val deferred: CompletableDeferred<SftpChannel?>) : AcquireDecision
    }

    private suspend fun obtainSftpChannel(): SftpChannel {
        while (true) {
            val dead = mutableListOf<SftpChannel>()
            val decision = sftpPoolLock.withLock { decideAcquire(dead) }
            dead.forEach { channel -> runCatching { channel.client.close() } }
            when (decision) {
                is AcquireDecision.Reuse -> {
                    // 判定与返回之间换服：旧通道作废重试，不串服。
                    if (decision.channel.generation == connectionGeneration &&
                        decision.channel.transport === sftpSshClient &&
                        !explicitlyDisconnected) {
                        return decision.channel
                    }
                    invalidateSftpChannel(decision.channel.client)
                }
                AcquireDecision.Create -> tryCreateSftpChannel()?.let { return it }
                is AcquireDecision.Wait -> {
                    try {
                        decision.deferred.await()?.let { handed ->
                            if (handed.generation == connectionGeneration &&
                                handed.transport === sftpSshClient &&
                                !explicitlyDisconnected) {
                                return handed
                            }
                            invalidateSftpChannel(handed.client)
                        }
                    } catch (e: CancellationException) {
                        // 在池锁内原子处理取消：要么 waiter 仍在队列（未被移交，直接移除），
                        // 要么 releaseSftpChannel 已把 waiter 移除并完成移交——此时取回通道并归还，
                        // 避免通道既不在 idle 也未租出（名额永久泄漏）。
                        val handed = withContext(NonCancellable) {
                            val reclaimed = sftpPoolLock.withLock {
                                val stillQueued = sftpWaiters.remove(decision.deferred)
                                !stillQueued && decision.deferred.isCompleted
                            }
                            if (reclaimed) {
                                runCatchingNonFatal { decision.deferred.await() }.getOrNull()
                            } else {
                                null
                            }
                        }
                        if (handed != null) {
                            withContext(NonCancellable) { releaseSftpChannel(handed.client) }
                        }
                        throw e
                    }
                }
            }
        }
    }

    /** 在 sftpPoolLock 内判定本次是复用、新建还是排队；已关闭的空闲通道丢入 [dead] 待锁外关闭。 */
    private fun decideAcquire(dead: MutableList<SftpChannel>): AcquireDecision {
        while (sftpIdle.isNotEmpty()) {
            val channel = sftpIdle.removeLast()
            // 换服/断开后旧代次或旧 transport 的通道绝不复用（串服）。
            if (channel.generation == connectionGeneration &&
                channel.transport === sftpSshClient && isSftpChannelOpen(channel.client)) {
                channel.lastUsedAt = System.nanoTime() / 1_000_000
                return AcquireDecision.Reuse(channel)
            }
            sftpAll.remove(channel)
            dead.add(channel)
        }
        if (sftpAll.size + sftpCreating < sftpChannelLimit) {
            sftpCreating++
            return AcquireDecision.Create
        }
        return AcquireDecision.Wait(
            CompletableDeferred<SftpChannel?>().also { sftpWaiters.addLast(it) }
        )
    }

    /** 新建一条 channel 并纳入池；创建期间池被清空或上限被调小时返回 null，由调用方重试。 */
    private suspend fun tryCreateSftpChannel(): SftpChannel? {
        val generationAtStart = connectionGeneration
        val channel = try {
            val transport = ensureSftpTransport()
            SftpChannel(
                withContext(Dispatchers.IO) { transport.newSFTPClient() },
                generationAtStart,
                transport
            )
        } catch (e: Throwable) {
            sftpPoolLock.withLock {
                sftpCreating--
                sftpWaiters.removeFirstOrNull()?.complete(null)
            }
            throw e
        }
        val accepted = sftpPoolLock.withLock {
            sftpCreating--
            // 创建期间换服/断开：旧 transport 的新通道不得进新池。
            if (channel.generation != connectionGeneration ||
                channel.transport !== sftpSshClient || explicitlyDisconnected) {
                sftpWaiters.removeFirstOrNull()?.complete(null)
                false
            } else if (sftpAll.size >= sftpChannelLimit) {
                false
            } else {
                channel.lastUsedAt = System.nanoTime() / 1_000_000
                sftpAll.add(channel)
                true
            }
        }
        if (!accepted) {
            runCatching { channel.client.close() }
            return null
        }
        startSftpSweeper()
        return channel
    }

    /** 交还通道：有等待者时直接移交，否则回到空闲队列；超出上限的通道直接关闭。 */
    private suspend fun releaseSftpChannel(client: SFTPClient) {
        var closeAfter = false
        sftpPoolLock.withLock {
            val channel = sftpAll.firstOrNull { it.client === client } ?: return@withLock
            if (!isSftpChannelOpen(client) || sftpAll.size > sftpChannelLimit ||
                channel.generation != connectionGeneration ||
                channel.transport !== sftpSshClient) {
                sftpAll.remove(channel)
                sftpWaiters.removeFirstOrNull()?.complete(null)
                closeAfter = true
                return@withLock
            }
            channel.lastUsedAt = System.nanoTime() / 1_000_000
            val waiter = sftpWaiters.removeFirstOrNull()
            if (waiter != null) waiter.complete(channel) else sftpIdle.addLast(channel)
        }
        if (closeAfter) runCatching { client.close() }
    }

    private fun isSftpChannelOpen(client: SFTPClient): Boolean =
        runCatching { client.getSFTPEngine().getSubsystem().isOpen }.getOrDefault(false)

    /** 取得可用的 SFTP transport，失效时重建；重建会一并清空其上的通道。 */
    private suspend fun ensureSftpTransport(): SSHClient = sftpLock.withLock {
        if (explicitlyDisconnected) throw java.io.IOException("SSH 已显式断开")
        val cfg = config ?: throw IllegalStateException("SSH 未配置")
        sftpSshClient
            ?.takeIf { it.isConnected && it.isAuthenticated }
            ?.let { return@withLock it }
        closeSftpTransport(failWaiters = false)
        val client = withContext(Dispatchers.IO) {
            try {
                newSshClient(cfg) {
                    it.timeout = SFTP_READ_TIMEOUT_MS
                    inFlightSftpClient.set(it)
                }
            } finally {
                inFlightSftpClient.set(null)
            }
        }
        // 建连期间换服/显式断开：这条 transport 属于旧配置，关闭不用。
        if (config != cfg || explicitlyDisconnected) {
            runCatching { client.socket?.close() }
            runCatching { client.disconnect() }
            throw java.io.IOException("SSH 配置已切换，SFTP 建连作废")
        }
        sftpSshClient = client
        startSftpSweeper()
        client
    }

    /** 关闭 SFTP transport 及其上所有通道。[failWaiters] 为真时唤醒等待者并报错，否则让其重试。 */
    private suspend fun closeSftpTransport(failWaiters: Boolean) {
        sftpSweeper?.cancel()
        sftpSweeper = null
        val channels = sftpPoolLock.withLock {
            val snapshot = sftpAll.toList()
            sftpAll.clear()
            sftpIdle.clear()
            while (true) {
                val waiter = sftpWaiters.removeFirstOrNull() ?: break
                if (failWaiters) {
                    waiter.completeExceptionally(java.io.IOException("SSH 连接已断开"))
                } else {
                    waiter.complete(null)
                }
            }
            snapshot
        }
        channels.forEach { channel -> runCatching { channel.client.close() } }
        runCatching { sftpSshClient?.disconnect() }
        sftpSshClient = null
    }

    private fun startSftpSweeper() {
        if (sftpSweeper?.isActive == true) return
        sftpSweeper = sftpScope.launch {
            while (isActive) {
                delay(SFTP_SWEEP_INTERVAL_MS)
                sweepIdleSftpChannel()
            }
        }
    }

    /** 每轮最多回收一条通道：超出上限时先关最旧的空闲通道，否则回收空闲超时的，且至少保留一条。 */
    private suspend fun sweepIdleSftpChannel() {
        val now = System.nanoTime() / 1_000_000
        val victim = sftpPoolLock.withLock {
            if (sftpIdle.isEmpty()) return@withLock null
            val overLimit = sftpAll.size > sftpChannelLimit
            if (!overLimit && sftpAll.size <= 1) return@withLock null
            val channel = if (overLimit) {
                sftpIdle.first()
            } else {
                sftpIdle.firstOrNull { now - it.lastUsedAt >= SFTP_IDLE_TIMEOUT_MS } ?: return@withLock null
            }
            sftpIdle.remove(channel)
            sftpAll.remove(channel)
            channel
        } ?: return
        runCatching { victim.client.close() }
    }

    /**
     * 若已配置但未连接，立即尝试重连一次。返回是否最终连通。供 App 回到前台时主动触发。
     *
     * 网络恢复、回前台与 supervisor 可能同时触发：用 [reconnectMutex] 合并，等待期间若已被
     * 其它入口连上就直接成功，不再重复建链、也不把状态反复推回 CONNECTING。
     */
    suspend fun tryReconnectIfDisconnected(): Boolean {
        val cfg = config ?: return false
        if (isConnected() && probeIfStale()) return true
        // 已知冷却中直接返回：此前冷却剩余 >0 时整段诊断被跳过、照样
        // 走下面建连，撞暂停网关形成假连接/工作区创建失败循环。
        if (isInstaBoxHost(cfg.host) && instaBoxKeepalive.cooldownRemainingFor(cfg.extractMachineId()) > 0L) {
            _connectionState.value = ConnectionState.FAILED
            return false
        }
        // 先诊断唤醒（冷却会登记截止时间），冷却未结束就等监督协程到点再连。
        if (isInstaBoxHost(cfg.host)) {
            try {
                instaBoxKeepalive.diagnoseAndWake(cfg.extractMachineId() ?: "")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "InstaBox 诊断唤醒失败: ${e.message}")
            }
            val remaining = instaBoxKeepalive.cooldownRemainingFor(cfg.extractMachineId())
            if (remaining > 0L) {
                _connectionState.value = ConnectionState.FAILED
                FileLogger.i(TAG, "InstaBox 沙盒冷却中，${remaining / 1000}s 后自动唤醒重连")
                return false
            }
        }
        if (explicitlyDisconnected) {
            FileLogger.d(TAG, "目标已显式断开（主动退出或换服），跳过自动重连")
            return false
        }
        return reconnectMutex.withLock {
            if (explicitlyDisconnected) return@withLock false
            if (isConnected() && probeIfStale()) return@withLock true
            _connectionState.value = ConnectionState.CONNECTING
            try {
                val connected = connect(cfg, respectExplicitDisconnect = true)
                if (connected) FileLogger.i(TAG, "SSH 重连成功（前台触发）")
                connected
            } catch (e: CancellationException) {
                _connectionState.value = ConnectionState.FAILED
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "SSH 重连失败（前台触发）", e)
                _connectionState.value = ConnectionState.FAILED
                false
            }
        }
    }

    /**
     * 启动连接监督协程：远程模式下定期探活，连接意外断开则自动重连，
     * 重连成功后触发 [onReconnected] 回调（供工作区重新加载）并维护 [connectionState]。
     * 已连接时监听 [connectionState] 等断开事件即时唤醒（兜底每 15 秒探活一次）；
     * 意外断开后立即重连，失败按指数退避（4 秒起步、上限 30 秒）。显式断开
     * （[disconnect]，换服、切后端）不自动重连。幂等：重复调用不会起多个 supervisor。
     * 仅在远程模式下生效。 */
    fun startSupervisor(scope: CoroutineScope, onReconnected: suspend () -> Unit) {
        this.onReconnected = onReconnected
        if (supervisorJob?.isActive == true) return
        supervisorJob = scope.launch {
            var backoffMs = SSH_RECONNECT_INITIAL_BACKOFF_MS
            while (isActive) {
                if (config != null && isConnected()) {
                    backoffMs = SSH_RECONNECT_INITIAL_BACKOFF_MS
                    // 已连接：等断开事件即时唤醒，超时则真探活（此前只回
                    // 循环头看标志位，半开假连接永远测不出来）。
                    val woke = withTimeoutOrNull(SSH_SUPERVISOR_IDLE_CHECK_MS) {
                        _connectionState.first { it != ConnectionState.CONNECTED }
                    }
                    if (woke == null) runCatching { probeIfStale() }
                    continue
                }
                val supervisorCfg = config
                val cooldownRemaining = if (supervisorCfg != null && isInstaBoxHost(supervisorCfg.host)) {
                    instaBoxKeepalive.cooldownRemainingFor(supervisorCfg.extractMachineId())
                } else {
                    0L
                }
                if (config != null && !explicitlyDisconnected && cooldownRemaining > 0L) {
                    // 冷却期不 hammer 重连：睡到截止（分段睡防时钟变化），
                    // 到点唤醒沙盒后立即走正常重连。
                    _connectionState.value = ConnectionState.FAILED
                    delay(cooldownRemaining.coerceAtMost(30_000L))
                    if (instaBoxKeepalive.cooldownRemainingFor(supervisorCfg?.extractMachineId()) <= 0L) {
                        val cfg = config
                        if (cfg != null) {
                            try {
                                instaBoxKeepalive.diagnoseAndWake(cfg.extractMachineId() ?: "")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                FileLogger.w(TAG, "InstaBox 冷却结束唤醒失败: ${e.message}")
                            }
                        }
                    }
                    continue
                }
                if (config == null || explicitlyDisconnected) {
                    // 未配置或主动退出：不自动重连，等手动重连/换服再恢复监督。
                    // 带超时轮询而非死等 CONNECTED：手动重连失败（FAILED）
                    // 且显式标记已清时也要恢复自动重连，此前会永久卡住。
                    backoffMs = SSH_RECONNECT_INITIAL_BACKOFF_MS
                    withTimeoutOrNull(30_000L) {
                        _connectionState.first {
                            it == ConnectionState.CONNECTED ||
                                (config != null && !explicitlyDisconnected)
                        }
                    }
                    continue
                }
                // 连接意外断开：立即重连，失败后指数退避
                runCatching { tryReconnectIfDisconnected() }
                if (!isConnected()) {
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(SSH_RECONNECT_MAX_BACKOFF_MS)
                } else {
                    backoffMs = SSH_RECONNECT_INITIAL_BACKOFF_MS
                }
            }
        }
    }

    suspend fun stopSupervisor() {
        supervisorJob?.let { job ->
            if (withTimeoutOrNull(SSH_SUPERVISOR_STOP_TIMEOUT_MS) { job.cancelAndJoin() } == null) {
                FileLogger.w(TAG, "等待旧 SSH 监督协程退出超时，可能有重连仍在进行")
            }
        }
        supervisorJob = null
        onReconnected = null
    }

    /**
     * 旧版行为：把 ~/workspace 符号链接指向当前工作区。
     *
     * 命令已改为直接 cd 真实工作区路径，运行期不再调用本方法，也不再改写用户服务器上的链接。
     */
    @Deprecated("Runs use the real workspace path as CWD; do not rewrite remote links")
    suspend fun updateWorkspaceSymlink(workspacePath: String) {
        val client = sshClient ?: return
        val ws = workspacePath.trimEnd('/')
        if (ws.isEmpty()) return
        withContext(Dispatchers.IO) {
            runCatching {
                val session = client.startSession()
                val cmd = session.exec(
                    "if [ -d ~/workspace ] && [ ! -L ~/workspace ]; then echo skip; " +
                        "else ln -sfn ${shellQuote(ws)} ~/workspace 2>/dev/null; echo done; fi"
                )
                val out = java.io.BufferedReader(java.io.InputStreamReader(cmd.inputStream)).readText().trim()
                session.close()
                if (out == "skip") {
                    FileLogger.w(TAG, "~/workspace 已是真实目录，跳过符号链接（工作区根可能配成了 ~/workspace）")
                }
            }.onFailure { FileLogger.w(TAG, "更新 workspace 符号链接失败: $ws", it) }
        }
    }

    internal class DocsSyncTarget internal constructor(
        internal val config: RemoteConnectionConfig,
        internal val execClient: SSHClient,
        internal val home: String,
        internal val generation: Long
    ) {
        fun sameConnection(other: DocsSyncTarget): Boolean =
            generation == other.generation && execClient === other.execClient && config == other.config && home == other.home
    }

    internal fun captureDocsSyncTarget(): DocsSyncTarget? {
        val generation = connectionGeneration
        val client = sshClient ?: return null
        val cfg = config ?: return null
        val home = remoteHome ?: return null
        val target = DocsSyncTarget(cfg, client, home, generation)
        return target.takeIf { isCurrentDocsTarget(it) }
    }

    private fun isCurrentDocsTarget(target: DocsSyncTarget): Boolean =
        connectionGeneration == target.generation && sshClient === target.execClient &&
            config == target.config && remoteHome == target.home &&
            _connectionState.value == ConnectionState.CONNECTED && isConnected()

    internal suspend fun uploadDocs(docs: BuiltinDocsSync.Snapshot, target: DocsSyncTarget) =
        withContext(Dispatchers.IO) {
            docsSyncMutex.withLock {
                coroutineScope {
                    val context = currentCoroutineContext()
                    val checkActive = {
                        context.ensureActive()
                        if (!isCurrentDocsTarget(target)) {
                            throw CancellationException("SSH docs sync target changed")
                        }
                    }
                    checkActive()
                    val client = AtomicReference<SSHClient?>()
                    var sftp: SFTPClient? = null
                    // sshj 的阻塞读不响应协程取消；取消时关闭任务专属 transport 以唤醒它。
                    val cancellationCloser = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            runCatching { client.get()?.close() }
                        }
                    }
                    try {
                        val connection = newSshClient(target.config) {
                            client.set(it)
                            it.connectTimeout = 15_000
                            it.timeout = 15_000
                            checkActive()
                        }
                        checkActive()
                        val channel = connection.newSFTPClient()
                        sftp = channel
                        checkActive()
                        BuiltinDocsSync(DocsSftpBackend(channel, target.home, checkActive), checkActive)
                            .sync(docs).also {
                                if (it.changed) {
                                    FileLogger.i(TAG, "内置文档增量同步完成：上传 ${it.uploaded}，删除 ${it.deleted}")
                                }
                            }
                    } finally {
                        withContext(NonCancellable) {
                            runCatching { sftp?.close() }
                            cancellationCloser.cancelAndJoin()
                            runCatching { client.get()?.close() }
                        }
                    }
                }
            }
        }

    /**
     * 释放 App 内置资源（子代理定义、面板示例脚本等）到远程 `~/.hulicode/<subdir>/`。
     * 仅补齐服务器上缺失的文件、**不覆盖已存在**（保留用户修改），脚本赋可执行位。
     * 与 [uploadDocs] 一样在连接/重连后调用——远程模式下全局 agents/scripts 以远端为准，
     * 内置默认需在远端存在才能「开箱即用」。二进制安全（base64 传输）。
     */
    suspend fun uploadBuiltinFiles(
        destSubdir: String,
        files: Map<String, ByteArray>,
        executable: Boolean = false,
        overwrite: Boolean = false
    ) = fileWriter.uploadBuiltinFiles(destSubdir, files, executable, overwrite)

    /**
     * 把 App 的 git 凭据注入远程服务器：写 `~/.hulicode/git-credentials`
     * （权限 600）+ helper（700）+ `gitconfig.credential`。凭据列表由
     * [SshCredentialSource] 提供（每 host 一条）；[host] 为空时全量同步。
     *
     * 生效机制：[RemoteSshEngine] / 终端执行命令时用 `GIT_CONFIG_*`
     * 环境变量 include credential 文件，本连接任意目录的仓库都生效。
     * 不接管 `GIT_CONFIG_GLOBAL`、不写服务器全局配置——用户自己的
     * 署名、代理、helper 照常；断开/关开关时删除远端注入文件。
     *
     * @param workspaceRoot 旧调用兼容参数，不再限定注入范围。
     */
    suspend fun uploadGitCredentialConfig(
        workspaceRoot: String = "",
        platformId: String? = null,
        host: String? = null
    ): Boolean = gitCredentials.upload(workspaceRoot, platformId, host)

    /**
     * 连接后 / 命令前自动注入（默认开）：已注入直接返回；用户按服务器
     * 关掉时清理远端残留（每代次一次）后返回。失败不抛错、不挡命令，
     * 冷却 [GIT_CREDENTIAL_RETRY_COOLDOWN_MS] 后下一条命令再重试；
     * [force] 时绕过冷却（工作区激活、凭据页打开等明确同步点）。
     */
    suspend fun ensureGitCredentialsInjected(force: Boolean = false) {
        val cfg = config ?: return
        if (!isConnected() || gitCredentialsInjected) return
        val generation = connectionGeneration
        val nowMs = System.nanoTime() / 1_000_000
        if (!force && gitCredentialAttemptGeneration == generation &&
            nowMs - gitCredentialAttemptAtMs < GIT_CREDENTIAL_RETRY_COOLDOWN_MS
        ) {
            return
        }
        gitCredentialAttemptGeneration = generation
        gitCredentialAttemptAtMs = nowMs
        val enabled = runCatching {
            credentialSource.shouldAutoInject(cfg.host, cfg.port, cfg.username)
        }.getOrDefault(true)
        if (!enabled) {
            if (gitCredentialOptOutCleanedGeneration != generation) {
                gitCredentialOptOutCleanedGeneration = generation
                runCatching { gitCredentials.remove() }
            }
            return
        }
        runCatching { gitCredentials.upload("") }
            .onFailure { FileLogger.w(TAG, "自动注入 git 凭据失败，稍后重试: ${it.message}") }
    }

    /**
     * 撤销远程注入：删除 App 管理的凭据与 helper 文件，命令不再附加凭证配置。
     * `~/.hulicode/gitconfig` 是旧版实现生成的文件，旧版期间写入其中的用户配置可能只存在于该文件，
     * 这里不作删除。
     */
    suspend fun removeGitCredentialConfig(): Boolean = gitCredentials.remove()

    /**
     * 返回当前远程命令/交互终端都要继承的 Git 凭据配置环境（含无条件
     * 安全钉死）。已注入凭据时任意 [workspacePath] 都带 credential
     * helper；未注入/已撤销时只剩安全钉死，不带凭据键。
     */
    internal fun gitCredentialEnvironmentPrefix(workspacePath: String? = null): String =
        gitCredentials.environmentPrefix(workspacePath)
}

/** 远程 SSH 连接状态，供 UI 指示器与工作区初始化时序判断。 */
enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    FAILED
}

/** 把 SSH 连接异常翻译成友好提示，供工具层回显给 AI/用户。 */
fun friendlySshError(e: Throwable): String {
    val msg = e.message.orEmpty()
    return when {
        e is KeyDecryptionFailedException ->
            "SSH 认证失败：私钥口令不正确或私钥格式不受支持（$msg）"
        e is UserAuthException ->
            "SSH 认证失败：用户名、密码或密钥未被服务器接受（$msg）"
        "ECONNREFUSED" in msg || "Connection refused" in msg ->
            "无法连接到 SSH 服务器（连接被拒绝），请确认远程服务器已启动且端口正确"
        "UnknownHost" in msg || "unknown host" in msg ->
            "无法连接到 SSH 服务器（未知主机），请检查主机地址"
        "Auth fail" in msg || "authentication" in msg ->
            "SSH 认证失败，请检查用户名和密码"
        "Network is unreachable" in msg ->
            "网络不可达，请检查网络连接"
        "SocketTimeout" in msg || "timed out" in msg ->
            "连接 SSH 服务器超时，请检查网络或服务器状态"
        "SSH 未连接" in msg ->
            "SSH 未连接，请等待连接恢复或在设置中检查配置"
        else -> "SSH 连接失败: ${e.message ?: "未知错误"}"
    }
}

/** 远程 SSH 连接配置。 */
data class RemoteConnectionConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val auth: RemoteAuth,
    /** 远程服务器上的工作区根路径（AI 的 ~/workspace 映射到此路径）。 */
    val remoteWorkspacePath: String
)
