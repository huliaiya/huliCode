package com.hulicode.feature.execution.domain
import com.hulicode.core.util.BoundedLineReader
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.LINE_TRUNCATED_NOTE
import com.hulicode.core.util.StreamLine
import com.hulicode.core.util.shellQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.Signal
import java.io.InputStream
import java.io.InputStreamReader
import javax.inject.Inject

private const val TAG = "RemoteSshEngine"
private const val EXEC_CLOSE_TIMEOUT_MS = 1_000L

/**
 * exec 因 SSH 传输断开而失败时抛出：[started] 表示命令是否已成功下发到远端
 * （exec channel 已打开）。供重连重试逻辑判定写类命令能否安全重跑。
 */
private class ExecTransportLost(val started: Boolean, cause: Throwable) : RuntimeException(cause)

/**
 * 命令已下发后传输断开、且按幂等策略不允许重试时抛出：命令可能已在远端开始执行，
 * 调用方不得当作「未执行」处理。
 */
private class SshCommandInterrupted(cause: Throwable) :
    RuntimeException("SSH 连接中断，命令可能已在远端执行，未自动重试", cause)

/**
 * [CommandEngine] 的远程 SSH 实现：用 sshj exec channel 在远程服务器上执行命令。
 *
 * 共享一个 [RemoteSshConnection]（持有 sshj [SSHClient]）执行命令；文件读写由 [RemoteSftpFileAccess]
 * 走另一条独立的 SFTP transport（见 [RemoteSshConnection.sftp]），两者隔离互不影响。
 *
 * 与 [LinuxContainerEngine] 的语义对应：
 * - [ensureInstalled]：建立/维持 SSH 连接（对应本地解压 rootfs）；
 * - [isContainerInstalled]：SSH 连接是否存活（对应本地 rootfs 是否就绪）；
 * - [isProvisioned]：恒 true（远程工具由用户自行保证，对应本地 apk 装包完成）；
 * - [defaultShell]：/bin/bash（远程服务器通常有 bash）。
 */
class RemoteSshEngine @Inject constructor(
    private val connection: RemoteSshConnection
) : CommandEngine {

    private val _initProgress = MutableStateFlow<ContainerInitState>(ContainerInitState.Idle)
    override val initProgress: StateFlow<ContainerInitState> = _initProgress.asStateFlow()

    private val connectMutex = Mutex()

    override fun runCommandStream(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): Flow<CommandEvent> = channelFlow {
        ensureInstalled()
        val effectiveTimeout = timeoutMs.coerceIn(1L, CommandEngine.MAX_TIMEOUT_MS)
        FileLogger.d(TAG, "执行命令(远程流式) cwd=$projectPath timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
        // 已推给消费者即视为命令产生了输出：断线重试只在未输出任何内容时进行，避免重复输出。
        val emittedAny = java.util.concurrent.atomic.AtomicBoolean(false)

        suspend fun attemptOnce() {
            val session = try {
                connection.startExecSession(buildCdCommand(command, projectPath))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ExecTransportLost(started = false, e)
            }
            var reachedEof = false
            try {
                val stdoutReader = BoundedLineReader(InputStreamReader(session.inputStream))
                val stderrReader = BoundedLineReader(InputStreamReader(session.errorStream))
                try {
                    reachedEof = withTimeoutOrNull(effectiveTimeout) {
                        coroutineScope {
                            // stderr 必须与 stdout 并发读取：sshj 的 stderr 是独立数据流，不读会丢错误输出，
                            // 且远端写满 channel 窗口后会阻塞在 stderr 写入，导致 stdout 永不结束直到超时。
                            val stderrJob = launch(Dispatchers.IO) {
                                try {
                                    while (true) {
                                        val line = stderrReader.readInterruptibly() ?: break
                                        emittedAny.set(true)
                                        send(CommandEvent.Line(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text))
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    FileLogger.w(TAG, "读取远程 stderr 异常: ${e.message}")
                                }
                            }
                            while (true) {
                                val line = stdoutReader.readInterruptibly() ?: break
                                emittedAny.set(true)
                                send(CommandEvent.Line(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text))
                            }
                            stderrJob.join()
                        }
                        true
                    } ?: false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw ExecTransportLost(started = true, e)
                }
            } finally {
                closeExecSession(session, terminate = !reachedEof)
            }
            if (reachedEof) {
                val exitCode = session.exitStatus
                if (exitCode != 0) FileLogger.w(TAG, "命令退出码=$exitCode: ${sanitizeCommandForLog(command)}")
                else FileLogger.v(TAG, "命令完成(退出码 0): ${sanitizeCommandForLog(command)}")
                send(CommandEvent.Exit(exitCode))
            } else {
                FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms): ${sanitizeCommandForLog(command)}")
                send(CommandEvent.Line("[命令执行超时：超过 ${effectiveTimeout}ms]"))
                send(CommandEvent.Exit(null))
            }
        }

        try {
            withTransportLostRetry(command, extraRetryGate = { !emittedAny.get() }) { attemptOnce() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SshCommandInterrupted) {
            send(CommandEvent.Line("[${e.message}：${e.cause?.message}]"))
            send(CommandEvent.Exit(null))
        } catch (e: Exception) {
            FileLogger.e(TAG, "命令读输出异常(已保留此前输出): ${sanitizeCommandForLog(command)}", e)
            send(CommandEvent.Line("[命令执行异常：${e.message}]"))
            send(CommandEvent.Exit(null))
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun runCommandSync(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): String = withContext(Dispatchers.IO) {
        ensureInstalled()
        execCaptured(command, projectPath, timeoutMs).output
    }

    override suspend fun runCommandSyncWithExit(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = withContext(Dispatchers.IO) {
        ensureInstalled()
        execCaptured(command, projectPath, timeoutMs)
    }

    override suspend fun runCommandSyncIfReady(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult? {
        if (!isContainerInstalled()) return null
        return runCatching { execCaptured(command, projectPath, timeoutMs) }
            .getOrElse {
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "远程命令执行失败(连接可能已断): ${sanitizeCommandForLog(command)}", it)
                null
            }
    }

    override suspend fun runCommandSyncUnbounded(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = withContext(Dispatchers.IO) {
        ensureInstalled()
        execCaptured(command, projectPath, timeoutMs, unbounded = true)
    }

    /**
     * 传输断开韧性：exec 失败且连接确实已断时，自动重连并把同一命令重跑一次。
     * 命令已下发时仅只读命令可安全重试（[RemoteCommandRetryPolicy]）；写类命令
     * 拿不准是否已在远端生效时抛 [SshCommandInterrupted]，不重复执行。
     * [extraRetryGate] 供流式路径传入「尚未输出任何内容」的附加条件。
     */
    private suspend fun <T> withTransportLostRetry(
        command: String,
        extraRetryGate: () -> Boolean = { true },
        attempt: suspend () -> T
    ): T =
        try {
            attempt()
        } catch (e: ExecTransportLost) {
            val original = e.cause ?: IllegalStateException("SSH 传输断开")
            // 标志位存活不算数：真探活通过才说明不是传输层断开；
            // 假连接探活失败会推 DISCONNECTED，走下面重连重试。
            if (connection.isConnected() && connection.probeConnected()) throw original
            if (!RemoteCommandRetryPolicy.canRetry(command, commandStarted = e.started) || !extraRetryGate()) {
                FileLogger.w(
                    TAG,
                    "SSH 传输断开且命令不重试（已下发=${e.started}，可能已在远端执行）: ${sanitizeCommandForLog(command)}",
                    original
                )
                throw SshCommandInterrupted(original)
            }
            FileLogger.w(TAG, "SSH 传输断开，重连后重试命令: ${sanitizeCommandForLog(command)}", original)
            if (!connection.tryReconnectIfDisconnected()) throw original
            FileLogger.i(TAG, "SSH 已恢复，重试命令: ${sanitizeCommandForLog(command)}")
            try {
                attempt()
            } catch (e2: ExecTransportLost) {
                throw e2.cause ?: original
            }
        }

    private suspend fun execCaptured(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        unbounded: Boolean = false
    ): CommandResult = withTransportLostRetry(command) {
        withContext(Dispatchers.IO) { execCapturedOnce(command, projectPath, timeoutMs, unbounded) }
    }

    private suspend fun execCapturedOnce(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        unbounded: Boolean
    ): CommandResult = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceIn(1L, CommandEngine.MAX_TIMEOUT_MS)
        FileLogger.d(TAG, "执行命令(远程同步) cwd=$projectPath timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
        val session = try {
            connection.startExecSession(buildCdCommand(command, projectPath))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ExecTransportLost(started = false, e)
        }
        val output = if (unbounded) BoundedOutput.hardCapped(MAX_UNBOUNDED_CHARS) else BoundedOutput()
        var reachedEof = false
        try {
            try {
                reachedEof = withTimeoutOrNull(effectiveTimeout) {
                    suspend fun appendOutput(stream: InputStream) {
                        val reader = BoundedLineReader(InputStreamReader(stream))
                        while (true) {
                            val line = reader.readInterruptibly() ?: break
                            output.append(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text)
                            output.append("\n")
                        }
                    }
                    coroutineScope {
                        // 与 stdout 并发读取 stderr：串行读到 stdout EOF 后才读 stderr 时，
                        // 远端大量 stderr 输出可能因 channel 流控与 stdout 互相等待而死锁。
                        val stderrJob = launch(Dispatchers.IO) { appendOutput(session.errorStream) }
                        appendOutput(session.inputStream)
                        stderrJob.join()
                    }
                    true
                } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ExecTransportLost(started = true, e)
            }
        } finally {
            closeExecSession(session, terminate = !reachedEof)
        }
        val exitCode = if (reachedEof) session.exitStatus else null
        if (!reachedEof) FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms): ${sanitizeCommandForLog(command)}")
        FileLogger.v(TAG, "命令完成(远程, 退出码 $exitCode，输出 ${output.totalChars} 字符): ${sanitizeCommandForLog(command)}")
        CommandResult(output.build(), exitCode, output.truncated)
    }

    private suspend fun BoundedLineReader.readInterruptibly(): StreamLine? = try {
        runInterruptible { readLine() }
    } catch (e: Exception) {
        // sshj 把读等待的线程中断转换成 InterruptedIOException。
        currentCoroutineContext().ensureActive()
        throw e
    }

    private suspend fun closeExecSession(session: Session.Command, terminate: Boolean) {
        withContext(NonCancellable) {
            withTimeoutOrNull(EXEC_CLOSE_TIMEOUT_MS) {
                runInterruptible {
                    // 只关闭此命令的 channel；提前关闭输入流会让 sshj 拒收晚到的数据。
                    if (terminate && session.isOpen) runCatching { session.signal(Signal.TERM) }
                    runCatching { session.close() }
                }
            }
        }
    }

    override fun isContainerInstalled(): Boolean = connection.isConnected()

    override fun isProvisioned(): Boolean = true

    override fun defaultShell(): String = "/bin/bash"

    override suspend fun ensureInstalled() = connectMutex.withLock {
        if (connection.isConnected() && connection.probeIfStale()) {
            // 命令前自动注入 git 凭据（默认开）：工作区激活同步漏掉/
            // 重连后未同步时在这里兜底，AI shell git push 不再报
            // could not read Username。已注入时零开销直接返回。
            connection.ensureGitCredentialsInjected()
            _initProgress.value = ContainerInitState.Ready
            return@withLock
        }
        _initProgress.value = ContainerInitState.InstallingPackages(line = "正在连接 SSH 服务器…")
        try {
            connection.connect()
            connection.ensureGitCredentialsInjected()
            _initProgress.value = ContainerInitState.Ready
        } catch (e: Exception) {
            FileLogger.e(TAG, "SSH 连接失败", e)
            val friendly = friendlySshError(e)
            _initProgress.value = ContainerInitState.Failed(friendly)
            throw RuntimeException(friendly, e)
        }
    }

    /**
     * 拼接 cd 到 projectPath 再执行 command 的完整命令；projectPath 为 null 则直接执行。
     * 使用真实工作区路径（quoted），不再依赖 ~/workspace 符号链接；cd 失败时直接退出，
     * 避免命令在服务器 home 等错误目录下继续执行。
     */
    private fun buildCdCommand(command: String, projectPath: String?): String {
        val prefix = gitCredentialEnvPrefix(projectPath)
        if (projectPath == null) return prefix + command
        return prefix + "cd ${shellQuote(projectPath)} || exit 1; $command"
    }

    /**
     * 凭证经 GIT_CONFIG_* 环境变量按命令注入，任意目录生效。
     *
     * 不用 GIT_CONFIG_GLOBAL 接管全局配置：那会把 App 生成的文件当成唯一全局配置，
     * `git config --global`（署名、代理等）也写进该文件，注入时整份重写就会丢失；
     * 同时读不到 ~/.config/git/config 与系统级配置。环境变量只影响当前 git 进程，
     * 用户自己的全局配置照常生效。未注入时只剩安全钉死，不带凭据键。
     */
    private fun gitCredentialEnvPrefix(projectPath: String?): String =
        connection.gitCredentialEnvironmentPrefix(projectPath)
}
