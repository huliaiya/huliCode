package com.hulicode.feature.execution.domain

import com.hulicode.core.util.AppCoroutineExceptionHandler
import com.hulicode.core.security.GitCommandGuard
import com.hulicode.core.util.BoundedLineReader
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.LINE_TRUNCATED_NOTE
import com.hulicode.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本地 PRoot 容器命令执行后端，实现 [CommandEngine]。
 *
 * 原有逻辑零变化——仅加 `: CommandEngine` 并给公开方法补 `override`。
 * [CommandEvent] 与 [CommandResult] 已提升为顶层类型（见 [CommandEngine.kt]），
 * 本类不再自行定义。PRoot 专属方法（[startStdioProcess]/[buildProotInvocation]/
 * [incPromptInFlight] 等）不属于接口，仅供本地 MCP stdio / 凭据 helper / 终端 PTY 使用。
 */
/**
 * 一次 PRoot 调用的完整描述：可执行文件 + 参数列表 + 环境变量。
 *
 * [argv] 的第 0 个元素即 proot 二进制路径，其余为参数。
 *
 * 两种消费方都要拿到「完整 argv」：
 *  - [ProcessBuilder] 直接接收 argv 列表；
 *  - Termux TerminalSession 的 cmd 仅用于 execvp 查找可执行文件，真正的 argv 由它的
 *    args 参数原样构成（native execvp(cmd, argv)，不会自动补 argv[0]），故 args 必须
 *    也是「含 argv[0]=proot 二进制」的完整 argv，否则选项整体错位一位、proot 会把
 *    rootfs 路径误当客户机程序（"is not a regular file"）。[executable] 只用于前者的 cmd 槽位。
 */
data class ProotInvocation(
    val argv: List<String>,
    val env: Map<String, String>,
    /**
     * 宿主侧启动进程的工作目录；null 表示沿用调用方默认值。
     * tawcroot 启动时不会 chdir，客户机的内核 cwd 取自宿主进程，落在 rootfs/绑定目录之外时
     * getcwd 返回 ENOENT（dash/bash/git 报 "getcwd() failed"），故需指向 rootfs 根。
     */
    val cwd: String? = null
) {
    val executable: String get() = argv.first()

    /**
     * 供 Termux [com.termux.terminal.TerminalSession] 使用的完整环境数组（"KEY=VALUE"）。
     *
     * [ProcessBuilder] 的 environment() 初始即为父进程（App）环境的副本，再叠加 [env]，
     * 因此 proot 能拿到 ANDROID_ROOT/ANDROID_DATA/LD_LIBRARY_PATH 等系统变量；但
     * TerminalSession 接收的是「完整、不继承父进程」的环境数组，只喂 [env] 会让 proot
     * 这个动态链接的 Android 可执行文件因缺系统环境而 exec 失败、瞬间退出（终端表现为
     * 「会话已结束」而日志无其他报错）。故在此显式合并父进程环境，复刻 ProcessBuilder 语义。
     */
    val ptyEnvArray: Array<String>
        get() = (parentEnvWhitelist() + env).map { "${it.key}=${it.value}" }.toTypedArray()
}

// 父进程环境只透传 Android 系统必需键：App 环境若出现代理鉴权等敏感值，
// 不得默认泄漏进容器。proot 本体需要的 ANDROID_ROOT 等在此列。
private val PARENT_ENV_WHITELIST = setOf(
    "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_STORAGE", "ANDROID_ART_ROOT",
    "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_RUNTIME_ROOT", "BOOTCLASSPATH",
    "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "EXTERNAL_STORAGE",
    "ASEC_MOUNTPOINT", "ANDROID_ASSETS", "ANDROID_BOOTLOGO"
)

internal fun parentEnvWhitelist(): Map<String, String> =
    System.getenv().filterKeys { it in PARENT_ENV_WHITELIST }

@OptIn(InternalCoroutinesApi::class)
internal fun Job.terminateCommandOnCancellation(process: Process) =
    invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause is CancellationException) {
            // 进程销毁可能等待输出管道，不能占住发起取消的线程。
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { process.destroyForcibly() }
            }
        }
    }

@Singleton
class LinuxContainerEngine @Inject constructor(
    @param:ApplicationContext private val context: android.content.Context,
    private val containerInstaller: ContainerInstaller,
    private val containerOsDetector: ContainerOsDetector,
    private val containerSettingsRepository: ContainerSettings,
    private val homeResolver: HomeResolver
) : CommandEngine {
    /** 容器初始化的实时进度，供所有入口（终端页/AI/后台终端/MCP）共享同一份状态。 */
    private val _initProgress = MutableStateFlow<ContainerInitState>(ContainerInitState.Idle)
    override val initProgress: StateFlow<ContainerInitState> = _initProgress.asStateFlow()

    /** 串行化容器初始化（含后台 initScope 内的任务创建与执行），避免多入口并发重复解压/配置。 */
    private val initMutex = Mutex()

    /**
     * 容器初始化的独立协程作用域：不随任何页面/调用方取消而中断，
     * 保证退出终端页后初始化仍在后台继续，下次进入可复用或等待其完成。
     */
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())

    /** 当前在途的初始化 job 及其所属 profile id（受 [initMutex] 保护）；仅同一 profile 才复用。 */
    private val initJobs = mutableMapOf<String, Job>()

    /**
     * 当前选中的 profile（缓存自 [containerSettingsRepository.activeProfileFlow]，避免同步读 DataStore）。
     * 启动首帧为内置 Alpine（等同改动前）；切换 profile 或编辑当前 profile 后由 flow collector 更新。
     * fallback 到内置保证安全。
     */
    @Volatile
    private var currentProfile: ContainerProfile = ContainerProfile.BUILTIN_ALPINE

    init {
        CoroutineScope(Dispatchers.IO).launch {
            containerSettingsRepository.activeProfileFlow.collect { profile ->
                currentProfile = profile
            }
        }
    }

    private val lspProcessLauncher = LspProcessLauncher(
        context,
        containerInstaller,
        ::resolveEffectiveRuntime,
        TAG
    )

    /**
     * 当前正在途的凭据请求计数（自定义 credential helper 阻塞等 app 弹窗回填的对数）。
     *
     * 由凭据模块的 CredentialRequestBridge 在收到 helper 的 cred-req 时 inc、
     * 写回 cred-resp 时 dec。[launchKillWatchdog] 据此放宽超时——helper 在途时用户的 git 命令是「正等
     * 用户填凭据」而非「卡死」，watchdog 不应按常规超时强杀，详见其改造注释。
     */
    private val credentialPromptInFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /** 凭据请求进入途（bridge 收到 helper 的 cred-req 时调）。 */
    fun incPromptInFlight() { credentialPromptInFlight.incrementAndGet() }

    /** 凭据请求结束途（bridge 写回 cred-resp 时调）。 */
    fun decPromptInFlight() { credentialPromptInFlight.decrementAndGet() }

    companion object {
        private const val TAG = "LinuxContainerEngine"

        /**
         * 子进程 stdin 的重定向目标。命令执行链路从不向子进程写输入，若留 Java 默认的空管道，
         * 按「stdin 是否可读」决定行为的程序（无路径参数的 rg、等确认的包管理器等）会把它当
         * 待读输入，一直阻塞到命令超时；接空设备让它们立刻拿到 EOF 并走正常分支。
         */
        private val STDIN_FROM_DEV_NULL: ProcessBuilder.Redirect =
            ProcessBuilder.Redirect.from(java.io.File("/dev/null"))

        /** 命令默认超时（毫秒）：未显式指定时套用，避免命令卡死时永久占用会话。 */
        const val DEFAULT_TIMEOUT_MS = 120_000L

        /** 命令超时上限（毫秒）：再大的请求也会被钳到此值，防止事实上的“无限等待”。 */
        const val MAX_TIMEOUT_MS = 1_800_000L

        /** 超时后给进程的优雅退出宽限（毫秒），过后强杀。 */
        private const val TIMEOUT_KILL_GRACE_MS = 200L

        /**
         * 基础包配置版本。对应 assets/hulicode/provision.sh 的版本：改脚本（包清单/安装逻辑/镜像源）时同步 +1，
         * 触发在设备上重新执行该脚本（apk add 幂等，已装包跳过）。
         * 独立于 [ContainerInstaller] 的 rootfs INSTALL_VERSION：rootfs 版本升级会删 rootfs
         * （连带清掉本标记），故新 rootfs 必然重跑配置；同 rootfs 下改脚本则靠本版本号触发。
         * 标记文件由脚本自身写入（内容为下方版本号，或自定义镜像用户选择手动安装时的跳过标记
         * provision-script-skipped），App 端仅读它判断是否完成。
         */
        private const val PROVISION_VERSION = "provision-script-v9"
    }

    /** 标记基础包已按 [PROVISION_VERSION] 配置完成（内容为版本号，或用户手动安装的跳过标记），按当前 profile 的 rootfs 目录存放（内置/自定义各自独立）。 */
    private fun provisionMarker(profile: ContainerProfile): java.io.File =
        java.io.File(containerInstaller.rootfsDirFor(profile), ".provisioned")

    /**
     * 在容器内流式执行命令：每读到一行就 emit 一个 [CommandEvent.Line]，命令结束 emit
     * [CommandEvent.Exit]。首次调用会触发 rootfs 安装（幂等）。
     *
     * 与 [runCommandSync] 共用同一进程构建逻辑，区别仅在于输出按行实时下发，
     * 让终端能看到执行「过程」而非只有最终结果。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），默认 [DEFAULT_TIMEOUT_MS]，上限 [MAX_TIMEOUT_MS]。
     * 超时后强制终止子进程并在末尾追加一行超时提示，[CommandEvent.Exit] 退出码记为 null。
     * 由于 readLine 是阻塞读，单靠协程超时无法打断，这里用独立看门狗 destroy 进程来解除阻塞。
     */
    override fun runCommandStream(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): Flow<CommandEvent> = flow {
        // 未就绪（rootfs 未解压或基础包未配置）时不自动初始化，直接提示用户去终端页完成初始化。
        notReadyHint()?.let {
            emit(CommandEvent.Line(it))
            emit(CommandEvent.Exit(null))
            return@flow
        }
        emitAll(streamExecNoInstall(command, projectPath, timeoutMs))
    }.flowOn(Dispatchers.IO)
    /**
     * 在容器内流式执行命令的「裸」实现：每读到一行就 emit [CommandEvent.Line]，命令结束 emit
     * [CommandEvent.Exit]。**不触发懒安装**（不调 [ensureInstalled]），假定 rootfs 已就绪。
     *
     * 抽出此方法供 [runCommandStream]（先 [ensureInstalled]）与初始化脚本执行（先
     * [ContainerInstaller.installRootfsIfNeed]，不能再触发 ensureInstalled 否则递归）共用，
     * 让初始化也能逐行拿到输出以更新进度。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），默认 [DEFAULT_TIMEOUT_MS]，上限 [MAX_TIMEOUT_MS]。
     * 超时后强制终止子进程并在末尾追加一行超时提示，[CommandEvent.Exit] 退出码记为 null。
     * 由于 readLine 是阻塞读，单靠协程超时无法打断，这里用独立看门狗 destroy 进程来解除阻塞。
     */
    private fun streamExecNoInstall(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): Flow<CommandEvent> = flow {
        val effectiveTimeout = timeoutMs.coerceIn(1L, MAX_TIMEOUT_MS)
        FileLogger.d(TAG, "执行命令(流式) cwd=$projectPath timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
        val process = startContainerProcess(command, projectPath)
        val timedOut = AtomicBoolean(false)
        // 看门狗跑在独立 scope（独立 Job）上：若放进包裹 emit 的 coroutineScope 里，emit 的
        // Job 与 flow 收集者不一致会触发「Flow invariant is violated」。这里仅用它在超时时杀进程。
        val watchScope = CoroutineScope(Dispatchers.IO + Job())
        val watchdog = launchKillWatchdog(watchScope, process, effectiveTimeout, timedOut, command)
        val cancellationHook = currentCoroutineContext()[Job]?.terminateCommandOnCancellation(process)
        val reader = BoundedLineReader(InputStreamReader(process.inputStream))
        try {
            while (true) {
                val line = reader.readLine() ?: break
                emit(CommandEvent.Line(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text))
            }
            val exitCode = runInterruptible { process.waitFor() }
            watchdog.cancel()
            if (timedOut.get()) {
                FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止: ${sanitizeCommandForLog(command)}")
                emit(CommandEvent.Line(timeoutNotice(effectiveTimeout)))
                emit(CommandEvent.Exit(null))
            } else {
                if (exitCode != 0) FileLogger.w(TAG, "命令退出码=$exitCode: ${sanitizeCommandForLog(command)}")
                else FileLogger.v(TAG, "命令完成(退出码 0): ${sanitizeCommandForLog(command)}")
                emit(CommandEvent.Exit(exitCode))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // 看门狗超时 destroy 进程会关闭 stdout 管道，使阻塞中的 readLine 抛 IOException
            //（而非返回 null）。若不在此吸收，异常会让 flow 异常终止、CommandEvent.Exit 不再 emit，
            // 上层 executeStream 的 collect 随即中断，已逐行展示给用户的输出在最终 ToolResult 里丢失。
            // 故此处按是否超时分流：超时则 emit 超时提示 + Exit(null)，保留已 emit 的各行；
            // 非 IO 异常也转成一行提示 + Exit，避免 flow 异常终止丢掉已输出内容。
            watchdog.cancel()
            if (timedOut.get()) {
                FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止(readLine 异常): ${sanitizeCommandForLog(command)}", e)
                emit(CommandEvent.Line(timeoutNotice(effectiveTimeout)))
                emit(CommandEvent.Exit(null))
            } else {
                FileLogger.e(TAG, "命令读输出异常(已保留此前输出): ${sanitizeCommandForLog(command)}", e)
                emit(CommandEvent.Line("[命令执行异常：${e.message}]"))
                emit(CommandEvent.Exit(null))
            }
        } finally {
            // 协程取消（用户离开页面等）时确保子进程被回收，避免泄漏
            cancellationHook?.dispose()
            watchdog.cancel()
            watchScope.cancel()
            runCatching { reader.close() }
            runCatching { process.destroy() }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 在容器内同步执行命令并返回输出。首次调用会触发 rootfs 安装（幂等）。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），默认 [DEFAULT_TIMEOUT_MS]，上限 [MAX_TIMEOUT_MS]。
     * 超时后强制终止子进程，返回已收集到的部分输出并在末尾追加超时提示。
     */
    override suspend fun runCommandSync(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): String = withContext(Dispatchers.IO) {
        // 未就绪时不自动初始化，直接返回引导文案，由用户去终端页完成初始化。
        notReadyHint()?.let { return@withContext it }
        execCaptured(command, projectPath, timeoutMs).output
    }

    /**
     * 同 [runCommandSync]，但一并返回退出码（超时/异常时为 null）。供需要据退出码判成败的调用方
     * 使用——如 git 写操作：git 非零退出码并非进程崩溃，[runCommandSync] 仅返回文本会让上层误报成功。
     */
    override suspend fun runCommandSyncWithExit(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = withContext(Dispatchers.IO) {
        // 未就绪时不自动初始化，直接返回引导文案，由用户去终端页完成初始化。
        notReadyHint()?.let { return@withContext CommandResult(it, null) }
        val r = execCaptured(command, projectPath, timeoutMs)
        CommandResult(r.output, r.exitCode, r.truncated)
    }

    /** 一次容器内执行的内部结果：限幅后的完整输出 + 退出码（超时/异常时为 null）。 */
    private data class ExecResult(val output: String, val exitCode: Int?, val truncated: Boolean = false)

    /**
     * 仅在容器已就绪（rootfs 已安装）时执行命令；不会触发 rootfs 解压。
     *
     * 供只读工具做性能增强使用：例如 search 可优先用 rg，但不能因为一次自动批准的搜索
     * 隐式解压容器或联网安装环境。未安装时返回 null。
     */
    override suspend fun runCommandSyncIfReady(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult? {
        if (!containerInstaller.isInstalledFor(currentProfile)) return null
        val result = execCaptured(command, projectPath, timeoutMs)
        return CommandResult(result.output, result.exitCode, result.truncated)
    }

    override suspend fun runCommandSyncUnbounded(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = withContext(Dispatchers.IO) {
        notReadyHint()?.let { return@withContext CommandResult(it, null) }
        val r = execCaptured(command, projectPath, timeoutMs, unbounded = true)
        CommandResult(r.output, r.exitCode, r.truncated)
    }

    /**
     * 在容器内同步执行命令并捕获输出。**假定 rootfs 已安装**（不做懒安装/配置），
     * 供 [runCommandSync]（先 [ensureInstalled]）与初始化脚本执行（先 [installRootfsIfNeed]）复用，
     * 避免配置流程反向触发 [ensureInstalled] 形成递归。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），钳到 [MAX_TIMEOUT_MS]。超时则强杀进程，
     * 返回已收集的部分输出并在末尾追加超时提示，[ExecResult.exitCode] 记为 null。
     */
    private suspend fun execCaptured(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        unbounded: Boolean = false
    ): ExecResult = withContext(Dispatchers.IO) {
        try {
            val effectiveTimeout = timeoutMs.coerceIn(1L, MAX_TIMEOUT_MS)
            FileLogger.d(TAG, "执行命令(同步) cwd=$projectPath timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
            val process = startContainerProcess(command, projectPath)
            val timedOut = AtomicBoolean(false)
            val cancellationHook = currentCoroutineContext()[Job]?.terminateCommandOnCancellation(process)

            // 限幅累积：超大输出只保留开头+结尾，避免撑爆内存与模型上下文。
            // 不限幅模式（unbounded）保留连续开头、到 MAX_UNBOUNDED_CHARS 为止，
            // 超限即停止并置 truncated（调用方如 git 据此提示「输出过大」）。
            val output = if (unbounded) BoundedOutput.hardCapped(MAX_UNBOUNDED_CHARS) else BoundedOutput()
            // 看门狗与读循环并发：超时则 destroy 进程，使阻塞的 readLine 立即返回 null 退出循环。
            var exitCode: Int? = null
            try {
                coroutineScope {
                    val watchdog = launchKillWatchdog(this, process, effectiveTimeout, timedOut, command)
                    val reader = BoundedLineReader(InputStreamReader(process.inputStream))
                    try {
                        while (true) {
                            val line = reader.readLine() ?: break
                            output.append(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text)
                            output.append("\n")
                        }
                        exitCode = runInterruptible { process.waitFor() }
                    } finally {
                        watchdog.cancel()
                        runCatching { reader.close() }
                    }
                }
            } finally {
                cancellationHook?.dispose()
                runCatching { process.destroy() }
            }

            if (timedOut.get()) {
                FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止: ${sanitizeCommandForLog(command)}")
                output.append(timeoutNotice(effectiveTimeout))
                output.append("\n")
                ExecResult(output.build(), null, output.truncated)
            } else {
                FileLogger.v(TAG, "命令完成(退出码 $exitCode，输出 ${output.totalChars} 字符): ${sanitizeCommandForLog(command)}")
                ExecResult(output.build(), exitCode, output.truncated)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            FileLogger.e(TAG, "执行命令异常: ${sanitizeCommandForLog(command)}", e)
            ExecResult("Error: ${e.message}", null)
        }
    }

    /**
     * 启动看门狗：等待 [timeoutMs] 后若进程仍存活，则标记超时并优雅→强制终止，借此解除
     * 调用方阻塞中的 readLine。返回的 [Job] 由调用方在正常结束时 cancel 掉。
     *
     * **凭据弹窗在途时暂停**：到点若 [credentialPromptInFlight] > 0（自定义 git credential helper
     * 正阻塞等 app 弹窗回填用户的凭据请求），watchdog 不杀——这条 git 命令是「正等用户填凭据」
     * 而非「卡死」，按常规超时强杀会让用户离开几分钟回来发现推送已失败、得重来。改为每轮重查：
     * 在途则宽限一段（1min）再查，直至不在途才杀；绝对上限 [MAX_TIMEOUT_MS]（30min）即便在途
     * 也兜底杀，避免事实无限等待。终端 PTY 路径不经 watchdog（[TerminalSessionManager] 裸 tty），天然最耐等。
     */
    private fun launchKillWatchdog(
        scope: CoroutineScope,
        process: Process,
        timeoutMs: Long,
        timedOut: AtomicBoolean,
        command: String
    ): Job = scope.launch {
        var remaining = timeoutMs
        var totalWaited = 0L
        while (true) {
            delay(remaining)
            if (!process.isAlive) return@launch
            totalWaited += remaining
            val inflight = credentialPromptInFlight.get()
            if (inflight > 0 && totalWaited < MAX_TIMEOUT_MS) {
                // 凭据弹窗在途：宽限 1min（不超过绝对上限），再回查。
                FileLogger.i(TAG, "凭据弹窗在途(${inflight})，watchdog 暂缓，再等 60000ms: ${sanitizeCommandForLog(command)}")
                remaining = minOf(60_000L, MAX_TIMEOUT_MS - totalWaited)
                continue
            }
            // 不在途，或已达 30min 绝对上限：正常超时终止。
            timedOut.set(true)
            FileLogger.w(TAG, "命令执行超过 ${timeoutMs}ms（累计等待 ${totalWaited}ms，inflight=${inflight}），终止进程: ${sanitizeCommandForLog(command)}")
            runCatching { process.destroy() }
            delay(TIMEOUT_KILL_GRACE_MS)
            if (process.isAlive) runCatching { process.destroyForcibly() }
            return@launch
        }
    }

    /** 超时提示行（拼进输出，喂回模型/展示给用户）。 */
    private fun timeoutNotice(timeoutMs: Long): String =
        "[命令执行超时：超过 ${timeoutMs}ms 已被强制终止]"

    /**
     * 启动进程。rootfs/proot 安装就绪才用 PRoot 进入容器；未就绪直接失败
     * 并给出初始化引导，**不回退 Android 原生 shell**——原生 shell 在宿主
     * 侧以 App uid 运行、无容器隔离，命令本应只在容器内执行时回退等于
     * 把宿主文件系统直接交给命令（可读私有目录、改真源）。
     */
    private fun startContainerProcess(command: String, projectPath: String?): Process {
        val profile = currentProfile
        if (!containerInstaller.isInstalledFor(profile)) {
            throw IllegalStateException(
                notReadyHintFor(profile) ?: context.getString(R.string.container_not_ready_hint)
            )
        }
        val processBuilder = buildProcessBuilder(buildProotInvocation(command, projectPath))

        // Redirect stderr to stdout so we capture everything in one stream
        processBuilder.redirectErrorStream(true)
        processBuilder.redirectInput(STDIN_FROM_DEV_NULL)
        return processBuilder.start()
    }

    /** 容器是否已安装就绪（按当前 profile）。 */
    override fun isContainerInstalled(): Boolean = containerInstaller.isInstalledFor(currentProfile)

    /**
     * 基础包是否已配置完成（按当前 profile 的标记）。首次进入终端时由初始化菜单
     * （assets/hulicode/provision.sh）引导安装，完成后脚本写标记；未完成时不影响进入 shell。
     */
    override fun isProvisioned(): Boolean = isProvisionedFor(currentProfile)

    /** 按指定 profile 判断基础包配置是否完成（[defaultShell] 据此选 bash/sh）。 */
    fun isProvisionedFor(profile: ContainerProfile): Boolean {
        val marker = provisionMarker(profile)
        return marker.exists() && marker.readText().trim() == PROVISION_VERSION
    }

    /**
     * 容器未就绪（rootfs 未解压）时返回引导文案，就绪返回 null。
     * 命令执行入口据此不自动初始化、直接失败并引导用户去终端页完成初始化。
     */
    override fun notReadyHint(): String? = notReadyHintFor(currentProfile)

    /** 按指定 profile 判断容器是否就绪（MCP 按运行时容器启动前检查用）。 */
    fun notReadyHintFor(profile: ContainerProfile): String? {
        if (containerInstaller.isInstalledFor(profile)) return null
        return context.getString(R.string.container_not_ready_hint)
    }

    /**
     * 容器默认命令 shell：优先用 profile 指定的 [ContainerProfile.shellPath]；未指定时
     * 按 provision 状态选 `/bin/bash`（脚本已安装 bash）或 `/bin/sh`。
     */
    override fun defaultShell(): String {
        val profile = currentProfile
        profile.shellPath?.takeIf { it.isNotBlank() }?.let { return it }
        return if (isProvisioned()) "/bin/bash" else "/bin/sh"
    }

    /**
     * 幂等地确保容器可用：解压 rootfs/proot（首次耗时）。所有容器（内置/自定义）一致——
     * 基础工具安装不在此阶段自动执行，由进入终端时的初始化菜单（assets/hulicode/provision.sh）
     * 引导用户选择，装包失败也不阻塞进入 shell。
     * 终端页（[TerminalSessionManager]）与 LSP 的显式全新内置 rootfs 准备是仅有的初始化入口；
     * 命令执行入口与 LSP 已就绪容器的按需 ty 安装都不会触发 rootfs 解压/reset。
     *
     * 耗时初始化（解压）在引擎级 [initScope] 中执行，不随调用方（终端页 viewModelScope）
     * 取消而中断——退出终端页后初始化仍在后台继续，下次进入可复用同一 job 或等待其完成。
     * 全程通过 [initProgress] 上报阶段进度。rootfs 解压失败时置 [ContainerInitState.Failed]
     * 并抛异常（不静默置 Ready），让终端页进入失败态、可重试。
     */
    override suspend fun ensureInstalled() = ensureInstalledFor(currentProfile)

    /**
     * 按显式 [profile] 幂等初始化，复用同一 [initMutex]/[initJob]，因此 LSP 的显式准备与
     * 终端首次进入不会并发解压同一 rootfs。仅当该 profile 恰好是当前激活 profile 时才刷新
     * 容器 HOME/OS 缓存（那两个辅助命令按 [currentProfile] 构造 invocation）。
     */
    suspend fun ensureInstalledFor(profile: ContainerProfile) {
        val startedAt = System.currentTimeMillis()
        FileLogger.i(
            TAG,
            "ensureInstalled 开始：profile=${profile.id}(${profile.name}) mode=${profile.mode} " +
                "已安装=${containerInstaller.isInstalledFor(profile)}"
        )
        // 每次进入终端页前确保提取最新的内置文档
        containerInstaller.extractDocs()
        if (containerInstaller.isInstalledFor(profile)) {
            // 旧 rootfs（如已导入的 Ubuntu 26.04）不会重新解压，这里兜底巡检修复已知兼容性问题
            containerInstaller.repairRootfsCompatibility(containerInstaller.rootfsDirFor(profile))
            _initProgress.value = ContainerInitState.Ready
            refreshCachesIfActive(profile)
            FileLogger.i(TAG, "ensureInstalled 完成（快路径，耗时 ${System.currentTimeMillis() - startedAt}ms）")
            logContainerDiagnostics("ensureInstalled 快路径", profile)
            return
        }
        // 启动或复用后台初始化 job；initMutex 只保护 job 的创建/复用，真正的耗时工作在 initScope 里跑。
        // 按 profile 分别登记 job：不同 profile 并发初始化互不替换，
        // 进度只由当前激活 profile 的 job 写入（见 doInit）。
        val job = initMutex.withLock {
            val existing = initJobs[profile.id]
            if (existing == null || !existing.isActive) {
                FileLogger.i(TAG, "创建后台初始化任务：profile=${profile.id}")
                initScope.launch { doInit(profile) }.also { initJobs[profile.id] = it }
            } else {
                FileLogger.i(TAG, "复用进行中的后台初始化任务：profile=${profile.id}")
                existing
            }
        }
        // 后台 job 内部抛出的异常不会由 join 重新抛出，这里挂完成回调记录下来，
        // 避免“日志断在开始安装”后就没了下文。
        job.invokeOnCompletion { cause ->
            if (cause != null) FileLogger.e(TAG, "后台初始化任务异常结束：profile=${profile.id}", cause)
        }
        // 等待完成；若调用方（终端页）被取消，join 抛 CancellationException，但后台 job 继续执行。
        job.join()
        if (containerInstaller.isInstalledFor(profile)) {
            _initProgress.value = ContainerInitState.Ready
            refreshCachesIfActive(profile)
            FileLogger.i(TAG, "ensureInstalled 完成（耗时 ${System.currentTimeMillis() - startedAt}ms）")
            logContainerDiagnostics("ensureInstalled 完成后", profile)
        } else {
            val reason = "容器未安装（缺少 rootfs/proot）"
            FileLogger.e(TAG, "ensureInstalled 失败：$reason（profile=${profile.id}）")
            logContainerDiagnostics("ensureInstalled 失败", profile)
            _initProgress.value = ContainerInitState.Failed(reason)
            throw ContainerNotInitializedException(reason)
        }
    }

    /** HOME/OS 缓存查询的 invocation 基于 currentProfile，仅在显式 profile 即当前项时刷新。 */
    private suspend fun refreshCachesIfActive(profile: ContainerProfile) {
        if (profile.id != currentProfile.id) return
        refreshContainerHome()
        detectAndCacheOsIfNeeded(profile)
    }

    /**
     * dump 一次容器运行环境（rootfs / proot 二进制 / 初始化脚本 / 磁盘空间）到日志。
     *
     * 这些状态平时不打印，一旦用户报“容器起不来/终端一片空白”就只能靠猜。在初始化前后与终端
     * 会话静默时主动各 dump 一次，日志里就有了可定位的证据。同时带上 provision.sh 自己的执行日志
     * 尾部（由脚本写入 /root/.hulicode/provision.log），用于判断初始化菜单到底有没有跑起来。
     */
    fun logContainerDiagnostics(reason: String) = logContainerDiagnostics(reason, currentProfile)

    private fun logContainerDiagnostics(reason: String, profile: ContainerProfile) {
        runCatching {
            val rootfs = containerInstaller.rootfsDirFor(profile)
            val marker = provisionMarker(profile)
            val provision = java.io.File(containerInstaller.hulicodeDir, "provision.sh")
            fun desc(f: java.io.File?): String = when {
                f == null -> "null"
                !f.exists() -> "缺失(${f.absolutePath})"
                f.isDirectory -> "目录(${f.absolutePath})"
                else -> "${f.absolutePath}[${f.length()}B,可执行=${f.canExecute()}]"
            }
            val space = runCatching { rootfs.usableSpace / (1024 * 1024) }.getOrDefault(-1L)
            val ptmx = java.io.File("/dev/ptmx")
            FileLogger.i(
                TAG,
                "容器诊断($reason)：profile=${profile.id} mode=${profile.mode} " +
                    "runtime=${profile.runtime}(effective=${resolveEffectiveRuntime(profile)}) rootfs=${desc(rootfs)} " +
                    "标记=${if (marker.isFile) marker.readText().trim() else "无"} " +
                    "proot=${desc(containerInstaller.prootBin)} loader=${desc(containerInstaller.prootLoader)} " +
                    "loader32=${desc(containerInstaller.prootLoader32)} tawcroot=${desc(containerInstaller.tawcrootBin)} " +
                    "provision.sh=${desc(provision)} " +
                    "nativeLibDir=${containerInstaller.prootBin.parentFile?.absolutePath} 可用空间=${space}MB " +
                    "/dev/ptmx(可读=${ptmx.canRead()},可写=${ptmx.canWrite()})"
            )
            val provisionLog = java.io.File(containerInstaller.hulicodeDir, "provision.log")
            if (provisionLog.isFile) {
                val tail = runCatching { provisionLog.readLines().takeLast(20).joinToString(" | ") }.getOrDefault("")
                FileLogger.i(TAG, "provision 日志尾部（$reason）：$tail")
            } else {
                FileLogger.i(TAG, "provision.log 不存在（初始化脚本从未执行）：${provisionLog.absolutePath}")
            }
        }.onFailure { FileLogger.w(TAG, "输出容器诊断失败", it) }
    }

    /** 在 [initScope] 中真正执行一次性初始化：解压 rootfs（基础工具由进入终端时的初始化菜单引导安装）。 */
    private suspend fun doInit(profile: ContainerProfile) {
        // installRootfsIfNeed 在真正解压/部署时回调更新进度（已安装则快路径不回调）；
        // 非当前 profile 的初始化不覆盖界面进度，避免多 profile 并发互相刷状态。
        containerInstaller.installRootfsIfNeed(profile) {
            if (profile.id == currentProfile.id) _initProgress.value = it
        }
    }

    /** 查容器内 $HOME 并写入 [HomeResolver] 缓存，供各工具展开 ~。 */
    private suspend fun refreshContainerHome() {
        runCatching {
            val result = execCaptured("echo \$HOME", projectPath = null, timeoutMs = 3000)
            val home = result.output.trim().ifEmpty { null }
            if (home != null) homeResolver.containerHome = home
        }.onFailure { FileLogger.w(TAG, "查容器 \$HOME 失败", it) }
    }

    /**
     * 容器首次运行后识别系统类型（读 /etc/os-release 的 ID 字段）并写入缓存；
     * 已有缓存或识别失败跳过，下次运行再试。远程 SSH 无本地 rootfs，不检测。
     */
    private suspend fun detectAndCacheOsIfNeeded(profile: ContainerProfile) {
        if (profile.mode == ExecutionMode.REMOTE_SSH) return
        if (containerOsDetector.cachedOs(profile.id) != null) return
        runCatching {
            val result = execCaptured(
                "if [ -f /etc/os-release ]; then . /etc/os-release 2>/dev/null; echo \"\$ID\"; fi",
                projectPath = null,
                timeoutMs = 3000
            )
            val osId = result.output.trim().lowercase().ifBlank { null }
            if (osId != null && result.exitCode == 0) {
                containerOsDetector.cacheOs(profile.id, osId)
                FileLogger.i(TAG, "容器系统识别: ${profile.id} -> $osId")
            }
        }.onFailure { FileLogger.w(TAG, "容器系统识别失败: ${profile.id}", it) }
    }

    /**
     * 以长驻进程方式在容器内执行命令（如 `sshd -D`）。调用前需保证容器已安装。
     * 与 [runCommandStream] 不同，这里不读取/消费输出流，由调用方决定如何处理（通常丢弃）。
     */
    fun startProotProcess(command: String, projectPath: String?): Process {
        val pb = buildProcessBuilder(buildProotInvocation(command, projectPath))
        pb.redirectErrorStream(true)
        pb.redirectInput(STDIN_FROM_DEV_NULL)
        return pb.start()
    }

    /**
     * 以长驻进程方式在容器内启动一个程序并保留**分离的** stdin/stdout/stderr，供调用方
     * 双向流式通信（如 MCP stdio server：往 stdin 写 JSON-RPC、从 stdout 读 JSON-RPC）。
     *
     * 与 [startProotProcess] 的关键区别：**不** redirectErrorStream，stderr 独立保留，
     * 保证 stdout 是干净的协议流（server 的日志走 stderr，不会污染 JSON-RPC）。
     *
     * [program] 为容器内可执行文件名/路径（如 `npx`），[programArgs] 为其参数，二者经
     * `/bin/sh -c 'exec "$0" "$@"'` 逐项透传，避免 shell 引号/转义问题。[extraEnv] 叠加到
     * 容器默认环境（覆盖同名项）。调用前需保证容器已安装（[ensureInstalled]）。
     */
    fun startStdioProcess(
        program: String,
        programArgs: List<String>,
        projectPath: String?,
        extraEnv: Map<String, String> = emptyMap(),
        profile: ContainerProfile = currentProfile,
        workingDir: String? = null
    ): Process {
        val invocation = buildStdioInvocation(program, programArgs, projectPath, extraEnv, profile, workingDir)
        val pb = buildProcessBuilder(invocation)
        // 刻意不 redirectErrorStream：stdout 留给 JSON-RPC，stderr 由调用方单独消费。
        // 同样刻意不重定向 stdin：这里的 stdin 就是 JSON-RPC 的请求通道，接 /dev/null 会让 server 立刻收到 EOF 退出。
        return pb.start()
    }

    /**
     * LSP 专用 stdio 启动：只构造最小的 PRoot 调用，刻意不复用 [startStdioProcess] 的
     * profile.extraBindings / extraArgs / profile.env / 代理鉴权环境。
     *
     * 用固定 PATH 执行容器内已安装程序（如 gopls），不挂载 App 资产；固定工作区绑定
     * `/root/workspace`，不追加用户 profile 绑定，也不注入会话凭据。调用方必须保证容器
     * 已就绪、工作区路径已做过上层语义校验。
     */
    fun startLspStdioProcess(
        program: String,
        programArgs: List<String>,
        projectPath: String,
        profile: ContainerProfile
    ): Process = lspProcessLauncher.startLspStdioProcess(program, programArgs, projectPath, profile)

    /**
     * 解析实际生效的本地容器运行时：
     * 仅当 profile 启用了实验性 [ContainerRuntime.TAWCROOT]、设备为 Android 10+ 64 位且 APK 内置了
     * `libtawcroot.so` 时才使用 tawcroot；否则安全回退到主力 [ContainerRuntime.PROOT]。
     */
    internal fun resolveEffectiveRuntime(profile: ContainerProfile): ContainerRuntime {
        if (profile.runtime != ContainerRuntime.TAWCROOT) return ContainerRuntime.PROOT
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            FileLogger.w(TAG, "tawcroot 需要 Android 10+，当前 API=${android.os.Build.VERSION.SDK_INT}，回退 PRoot")
            return ContainerRuntime.PROOT
        }
        if (android.os.Build.SUPPORTED_64_BIT_ABIS.isEmpty()) {
            FileLogger.w(TAG, "tawcroot 仅支持 64 位 ABI，当前设备不支持，回退 PRoot")
            return ContainerRuntime.PROOT
        }
        val bin = containerInstaller.tawcrootBin
        if (!bin.exists()) {
            FileLogger.w(TAG, "未找到 libtawcroot.so（${bin.absolutePath}），回退 PRoot")
            return ContainerRuntime.PROOT
        }
        return ContainerRuntime.TAWCROOT
    }

    /**
     * 构造「在容器内直接 exec 某程序（保留分离流）」的调用（PRoot 或实验性 tawcroot）。
     * 用 `sh -c 'exec "$0" "$@"' program arg1 arg2 …` 把参数原样交给 execvp，规避引号问题。
     */
    private fun buildStdioInvocation(
        program: String,
        programArgs: List<String>,
        projectPath: String?,
        extraEnv: Map<String, String>,
        profile: ContainerProfile,
        workingDir: String? = null
    ): ProotInvocation {
        if (resolveEffectiveRuntime(profile) == ContainerRuntime.TAWCROOT) {
            val argv = buildBaseTawcrootArgv(projectPath, profile)
            val cwd = effectiveWorkingDir(projectPath, workingDir)
            val execScript = if (cwd != null) {
                "cd ${shellSingleQuote(cwd)} && exec \"\$0\" \"\$@\""
            } else {
                "exec \"\$0\" \"\$@\""
            }
            argv.add("/bin/sh")
            argv.add("-c")
            argv.add(execScript)
            argv.add(program)
            argv.addAll(programArgs)
            return ProotInvocation(
                argv,
                buildSharedContainerEnv(profile) + safeEnv(profile) +
                    ContainerProfileSafety.sanitizeEnv(extraEnv),
                cwd = containerInstaller.rootfsDirFor(profile).absolutePath
            )
        }
        val argv = buildBaseProotArgv(projectPath, profile, workingDir)
        argv.add("/bin/sh")
        argv.add("-c")
        argv.add("exec \"\$0\" \"\$@\"")
        argv.add(program)
        argv.addAll(programArgs)
        return ProotInvocation(argv, buildContainerEnv(profile) + safeEnv(profile) +
                    ContainerProfileSafety.sanitizeEnv(extraEnv))
    }

    /**
     * 构造进入容器执行 [command] 的完整调用（argv + env）。
     * 暴露给终端会话：Termux TerminalSession 需要把可执行文件与参数分开传入。
     */
    fun buildProotInvocation(command: String, projectPath: String?): ProotInvocation {
        val profile = currentProfile
        if (resolveEffectiveRuntime(profile) == ContainerRuntime.TAWCROOT) {
            val argv = buildBaseTawcrootArgv(projectPath, profile)
            val cwd = effectiveWorkingDir(projectPath, null)
            val fullCmd = if (cwd != null) "cd ${shellSingleQuote(cwd)} && $command" else command
            argv.add(defaultShell())
            argv.add("-c")
            argv.add(fullCmd)
            return ProotInvocation(
                argv,
                buildSharedContainerEnv(profile) + safeEnv(profile),
                cwd = containerInstaller.rootfsDirFor(profile).absolutePath
            )
        }
        val argv = buildBaseProotArgv(projectPath, profile)
        // 用 [defaultShell]：bash 装好后 AI 命令与终端会话都走 bash；装机期间/失败回退 /bin/sh。
        argv.add(defaultShell())
        argv.add("-c")
        argv.add(command)
        return ProotInvocation(argv, buildContainerEnv(profile) + safeEnv(profile))
    }

    private fun effectiveWorkingDir(projectPath: String?, workingDir: String?): String? = when {
        projectPath != null -> workingDir ?: "/root/workspace"
        workingDir != null -> workingDir
        else -> null
    }

    private fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    /** App 私有根：profile 绑定/参数不得把这些目录（或其祖先）绑进容器。 */
    private fun privateRoots(): List<String> = listOfNotNull(
        context.dataDir?.absolutePath,
        context.filesDir.absolutePath,
        context.cacheDir.absolutePath,
        context.getExternalFilesDir(null)?.absolutePath
    )

    private fun canonicalizePath(path: String): String =
        runCatching { java.io.File(path).canonicalPath }.getOrDefault(path)

    /** 启动时净化 profile 绑定：还原落盘的存量恶意绑定、符号链接源在此拦截。 */
    private fun safeBindings(profile: ContainerProfile): List<String> =
        ContainerProfileSafety.sanitizeBindings(profile.extraBindings, privateRoots(), ::canonicalizePath)

    private fun safeExtraArgs(profile: ContainerProfile): List<String> =
        ContainerProfileSafety.sanitizeExtraArgs(profile.extraArgs, privateRoots(), ::canonicalizePath)

    private fun safeEnv(profile: ContainerProfile): Map<String, String> =
        ContainerProfileSafety.sanitizeEnv(profile.env)

    /**
     * 构造实验性 tawcroot 调用的公共前缀 argv（含 `--` 分隔符，不含最终的客户机命令）。
     * tawcroot CLI：`tawcroot [-s] -r ROOTFS [-b SRC:DST]... -- CMD [ARGS...]`
     * 不支持 proot 专属参数（如 `--link2symlink`、`--kill-on-exit`、`-0`、`-w`），故不注入 [ContainerProfile.extraArgs]。
     */
    private fun buildBaseTawcrootArgv(
        projectPath: String?,
        profile: ContainerProfile
    ): MutableList<String> {
        val rootfs = containerInstaller.rootfsDirFor(profile).absolutePath
        val tawcrootBin = containerInstaller.tawcrootBin.absolutePath
        // 不绑定宿主 /proc（同 UID 可读其他进程 environ 里的 IPC token /
        // MCP 密钥）；rootfs 内静态 fake-proc 快照代替。
        FakeProc.ensure(containerInstaller.rootfsDirFor(profile))
        val argv = mutableListOf(
            tawcrootBin,
            "-s",
            "-r", rootfs,
            "-b", "/dev:/dev",
            "-b", "/sys:/sys",
            "-b", "/system:/system"
        )
        if (projectPath != null) {
            argv.add("-b")
            argv.add("$projectPath:/root/workspace")
        }
        val hulicodeDir = containerInstaller.hulicodeDir.apply { mkdirs() }
        // prompts/skills/agents/bin/helper 真源在宿主私有目录：启动前单向
        // 镜像到绑定目录，容器对副本的篡改在此被覆盖/清除，不被宿主采信。
        com.hulicode.core.security.HostPrivateDir.syncBoundCopies(hulicodeDir)
        argv.add("-b")
        argv.add("${hulicodeDir.absolutePath}:/root/.hulicode")
        for (b in safeBindings(profile)) {
            argv.add("-b")
            argv.add(if (':' in b) b else "$b:$b")
        }
        argv.add("--")
        return argv
    }

    /**
     * 构造 PRoot 调用的公共前缀 argv：proot 二进制 + rootfs + 标准绑定 + 伪 root + 工作区绑定，
     * 但**不含**最终的客户机命令（由各调用方自行追加 `/bin/sh -c …` 或 `exec` 形式）。
     */
    private fun buildBaseProotArgv(
        projectPath: String?,
        profile: ContainerProfile,
        workingDir: String? = null
    ): MutableList<String> {
        val rootfs = containerInstaller.rootfsDirFor(profile).absolutePath
        val prootBin = containerInstaller.prootBin.absolutePath
        if (!containerInstaller.prootBin.exists()) {
            // 不可能缺失除非打包配置回退：jniLibs sourceSet 或 packaging.jniLibs.useLegacyPackaging
            // 丢了，此时 nativeLibraryDir 为空，proot 报 ENOENT 而看不出真因。
            FileLogger.e(TAG, "proot 不在 nativeLibraryDir：$prootBin（检查 jniLibs 与 useLegacyPackaging）")
        }
        // 不绑定宿主 /proc（同 UID 可读其他进程 environ 里的 IPC token /
        // MCP 密钥）；rootfs 内静态 fake-proc 快照代替。
        FakeProc.ensure(containerInstaller.rootfsDirFor(profile))
        val argv = mutableListOf(
            prootBin,
            "-r", rootfs,
            "-b", "/dev",
            "-b", "/sys",
            "-b", "/system",  // 绑定 /system 让宿主动态库可用
            "-0"              // 伪 root，apk 等需要
        )

        // 把当前工作区目录绑定到容器内 ~/workspace（即 /root/workspace），使命令与文件工具作用于同一目录
        if (projectPath != null) {
            argv.add("-b")
            argv.add("$projectPath:/root/workspace")
            argv.add("-w")
            argv.add(workingDir ?: "/root/workspace")
        } else if (workingDir != null) {
            // 插件进程不需要工作区绑定，只把 cwd 指向自己的安装目录。
            argv.add("-w")
            argv.add(workingDir)
        }

        // 把 AI 配置目录绑定到容器内 /root/.hulicode（读写）：内含 skills/（load_skill 读到的指令常引用
        // skill 目录里的脚本，AI 用 execute_command 执行 `python /root/.hulicode/skills/<name>/x.py` 等）与
        // mcp.json（MCP 配置）。宿主物理目录独立于 rootfs，容器升级重装不丢用户数据。
        // 基础解释器 python3(3.12) 与 git 由进入终端时的初始化菜单（provision.sh）安装；
        // node 等其他运行时仍由 skill / 用户自行保证。proot 的 -b 要求源路径存在，故先确保目录已建。
        val hulicodeDir = containerInstaller.hulicodeDir.apply { mkdirs() }
        // prompts/skills/agents/bin/helper 真源在宿主私有目录：启动前单向
        // 镜像到绑定目录，容器对副本的篡改在此被覆盖/清除，不被宿主采信。
        com.hulicode.core.security.HostPrivateDir.syncBoundCopies(hulicodeDir)
        argv.add("-b")
        argv.add("${hulicodeDir.absolutePath}:/root/.hulicode")

        // profile 的额外绑定与参数：内置与导入容器默认也在此注入（见 ContainerProfile.DEFAULT_PROOT_ARGS），
        // 与用户手动添加同一条路径，保证参数落在 argv 末尾。
        for (b in safeBindings(profile)) {
            argv.add("-b")
            argv.add(b)
        }
        argv.addAll(safeExtraArgs(profile))

        return argv
    }

    /** 容器内进程的标准环境变量（proot loader / 动态库 / 共享容器环境）。 */
    private fun buildContainerEnv(profile: ContainerProfile): Map<String, String> {
        return mapOf(
            // Android proot 必需的环境变量
            "PROOT_TMP_DIR" to containerInstaller.prootTmpDirFor(profile).apply { mkdirs() }.absolutePath, // Android 没有 /tmp
            // Termux proot 的 loader 分离，必须用 PROOT_LOADER/_32 指向，否则无法注入子进程而起不来。
            "PROOT_LOADER" to containerInstaller.prootLoader.absolutePath,
            "PROOT_LOADER_32" to containerInstaller.prootLoader32.absolutePath,
            "LD_LIBRARY_PATH" to "/system/lib64:/system/lib"
        ) + buildSharedContainerEnv(profile)
    }

    /** PRoot 与 tawcroot 共享的容器内环境变量（PATH / HOME / TMPDIR / GIT / TZ / 代理等）。 */
    private fun buildSharedContainerEnv(profile: ContainerProfile): Map<String, String> {
        // 确保容器内 /tmp 存在（TMPDIR=/tmp）
        containerInstaller.prootTmpDirFor(profile).apply { mkdirs() }
        val gitConfigPairs = listOf("safe.directory" to "*") +
            GitCommandGuard.agentEnvConfigOverrides("/root/.hulicode/git-credential-hulicode")
        val gitConfigEnv = buildMap {
            put("GIT_CONFIG_COUNT", gitConfigPairs.size.toString())
            gitConfigPairs.forEachIndexed { index, (key, value) ->
                put("GIT_CONFIG_KEY_$index", key)
                put("GIT_CONFIG_VALUE_$index", value)
            }
        }
        return mapOf(
            // 说明（statx / seccomp）：旧 proot 5.1.0 的 seccomp 过滤表没有 statx，Node 用 statx 解析
            // 模块路径会拿到未翻译的 ~/workspace/xxx → ENOENT「Cannot find module」。Termux proot
            // (5.1.107.x) 的 seccomp 过滤表已包含 statx，默认 seccomp 模式即可正确翻译，故此处
            // **刻意不设 PROOT_NO_SECCOMP**——这正是 Termux 自己用 proot 的方式；强制全量 ptrace
            // (PROOT_NO_SECCOMP=1) 反而在本设备触发过 ptrace(PEEKDATA) I/O error。
            // 前缀 /root/.hulicode/bin：容器内 hulicode 环境工具（见 ContainerInstaller.extractEnvTool）。
            // /usr/local/bin 供 skills.sh CLI 等自装工具使用：容器内 shell 以非登录方式启动（bash -c），
            // 不加载 /etc/profile，不在此处列出则这些命令名不可达。
            "PATH" to "/root/.hulicode/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin",
            "HOME" to "/root",
            // 宿主进程环境的 TMPDIR 指向 App 缓存目录（/data/user/0/<pkg>/cache），容器内 /data 未挂载、
            // 该路径不存在——mktemp/dpkg 等会因找不到临时目录失败，故显式覆盖为容器内 /tmp。
            "TMPDIR" to "/tmp",
            // git 全局配置指向持久挂载里的 .gitconfig（/root/.hulicode 绑定到宿主 filesDir/hulicode，
            // 跨 rootfs 升级不丢）。credential.helper 经下方 GIT_CONFIG_* 全局注入（见注释）。
            "GIT_CONFIG_GLOBAL" to "/root/.hulicode/.gitconfig",
            // safe.directory=* 关掉 git 的 dubious ownership 检查。用户自选的外部工作区落在
            // sdcardfs/FUSE 存储，其合成的文件属主 uid 与 proot 内 euid(0) 不一致，git 判为可疑属主
            // 后 fatal 拒绝操作——表现为 `git init` 成功（init 不查属主）但随后 `git rev-parse` 全部失败，
            // Git 页因此一直显示「未初始化」。容器是单用户沙盒，不存在跨用户仓库，全量放行是安全的。
            // 用 GIT_CONFIG_COUNT 注入而非写进 .gitconfig：对已初始化的旧容器也立即生效，且不改用户配置文件。
            // Git 页 / 终端 / agent 都经此环境启动，一处覆盖全部本地 git 入口。
            // credential.helper 全局注入：此前 provision.sh 用 includeIf 只对 /root/workspace/
            // 下仓库生效，AI 在 /tmp 克隆的仓库 git push 用不上已保存凭据（ls-remote 在工作区内
            // 能用、push 在 /tmp 不能）。helper 本身按 host 精确匹配、命中已保存凭据仍需用户
            // 批准放行（10 分钟窗口），token 不落盘到仓库配置，故可全局生效覆盖任意目录的
            // clone/pull/push。环境变量注入对已初始化的旧容器也立即生效。
            // 不可信仓库 .git/config 命令键的环境层钉死见下方 gitConfigEnv
            // （GitCommandGuard.agentEnvConfigOverrides 与远程 SSH 共用
            // 同一份清单）：credential.helper 先空值重置清掉仓库预置
            // helper 再挂自己的，fsmonitor 关、ext/fd 永不放行，
            // log.showSignature/gpg.*.program 等单值执行键钉死，防
            // agent 自动放行的 git log 被仓库 config 触发无审批执行。
            // hooksPath/sshCommand/http.proxy 不在此钉死：终端/agent
            // 经审批的 commit/push 仍可使用用户自己的 hooks 与配置。
            // GIT_PAGER=cat 覆盖 pager.<cmd> 通配族（移动终端无分页
            // 需求，agent 捕获输出也不该被分页程序劫持）。
            "GIT_PAGER" to "cat",
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            // 时区跟随手机：容器镜像默认写死 UTC（/etc/localtime → Etc/UTC），注入 TZ 后
            // date/Python/Node/Go/JVM 等按手机当前时区显示；改手机时区后新起的命令即生效。
            "TZ" to containerTimeZone(profile)
            // 全局 HTTP 代理：开启时注入 HTTP_PROXY/HTTPS_PROXY/ALL_PROXY/NO_PROXY，
            // 容器内 curl/git/npm/pip 等一律走代理；关闭或配置不完整时为空 map 不影响直连。
        ) + gitConfigEnv + com.hulicode.core.net.AppProxy.proxyEnv(context)
    }

    /**
     * 容器内时区（TZ 环境变量值），跟随手机当前系统时区。
     *
     * glibc 认 TZ 且优先于 /etc/localtime，注入后容器内所有本地命令都按手机时区显示。
     * 优先用 IANA 名（含 DST 规则），但需 rootfs 的 /usr/share/zoneinfo 里真有该文件——Alpine
     * 等精简镜像默认不带 tzdata，或系统返回 "GMT+08:00" 这类非 IANA 名时会缺失；此时退化成
     * 按当前 UTC 偏移生成的 POSIX 写法（如 `<UTC+8>-8`），不处理 DST 但总能生效。
     */
    private fun containerTimeZone(profile: ContainerProfile): String {
        val timeZone = java.util.TimeZone.getDefault()
        val zoneInfoFile = java.io.File(
            containerInstaller.rootfsDirFor(profile),
            "usr/share/zoneinfo/${timeZone.id}"
        )
        if (zoneInfoFile.isFile) return timeZone.id

        // localMinutes 是本地相对 UTC 的偏移（东八区 = +480）。名字按直观方向写成 UTC+8，
        // POSIX 的 offset 符号与之相反（东八区写作 -8），若两者同号会显示成 "UTC-8" 让人误判西八区。
        // 名字只取整小时（musl 的 std 名不接受 ':'），offset 用完整 hh:mm 保证分钟级时区也精确。
        val localMinutes = timeZone.getOffset(System.currentTimeMillis()) / 60_000
        if (localMinutes == 0) return "UTC0"
        val absMinutes = Math.abs(localMinutes)
        val hours = absMinutes / 60
        val minutes = absMinutes % 60
        val localSign = if (localMinutes > 0) "+" else "-"
        val posixSign = if (localMinutes > 0) "-" else "+"
        val posixOffset = if (minutes == 0) "$hours" else "%d:%02d".format(hours, minutes)
        return "<UTC$localSign$hours>$posixSign$posixOffset"
    }

    private fun buildProcessBuilder(invocation: ProotInvocation): ProcessBuilder {
        val processBuilder = ProcessBuilder(invocation.argv)
        // 清掉父进程全量环境，只保留系统白名单再叠加容器环境。
        processBuilder.environment().clear()
        processBuilder.environment().putAll(parentEnvWhitelist())
        processBuilder.environment().putAll(invocation.env)
        invocation.cwd?.let { processBuilder.directory(java.io.File(it)) }
        return processBuilder
    }

}
