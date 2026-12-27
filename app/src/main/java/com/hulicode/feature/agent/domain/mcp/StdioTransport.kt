package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.BoundedLineReader
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.LinuxContainerEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.BufferedWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP「stdio」传输实现：把 MCP server 作为容器内的长驻子进程跑起来，
 * 往其 **stdin** 写一行 JSON-RPC、从其 **stdout** 读一行 JSON-RPC（NDJSON），
 * **stderr** 仅作为 server 日志单独消费、不污染协议流。
 *
 * 进程由 [LinuxContainerEngine.startStdioProcess] 在 proot 容器内拉起（如 `npx -y some-server`），
 * 首次 [request]/[notify] 时惰性启动（[startMutex] 串行化）。stdout 读循环把每条带 id 的响应路由到
 * 对应的 pending [CompletableDeferred]；server 主动发来的请求/通知（带 method）当前不支持，记录后忽略。
 *
 * 与 [StreamableHttpTransport] 对等：协议错误以 [McpException] 抛出，由 [McpClient]/[McpManager]
 * 按 server 粒度兜底，单个 server 失败不影响其它 server 与整个 Agent。
 */
class StdioTransport(
    private val serverName: String,
    private val engine: LinuxContainerEngine,
    private val program: String,
    private val programArgs: List<String>,
    private val projectPath: String?,
    private val extraEnv: Map<String, String> = emptyMap(),
    private val runtimeProfile: ContainerProfile = ContainerProfile.BUILTIN_ALPINE,
    private val json: Json = DEFAULT_JSON
) : McpTransport {

    private companion object {
        const val TAG = "McpStdioTransport"

        /** 单次请求等待响应的上限：首跑 `npx -y` 可能要联网下载，给足时间。 */
        const val REQUEST_TIMEOUT_MS = 120_000L

        /** stdin 写入上限：server 不读 stdin 时管道写满会永久阻塞并占住 writeMutex。 */
        const val WRITE_TIMEOUT_MS = 30_000L

        /** stdout 关闭后等进程退出的上限：用于取退出码。 */
        const val EXIT_WAIT_MS = 2_000L

        /** 单行 JSON-RPC 上限：异常 server 输出超长行不能撑爆堆。 */
        const val MAX_LINE_CHARS = 8 * 1024 * 1024
        const val MAX_STDERR_LINE_CHARS = 64 * 1024

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startMutex = Mutex()
    private val writeMutex = Mutex()
    private val idCounter = AtomicLong(0)

    /** 已发出、等待响应的请求：id → 待完成的响应。 */
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcResponse>>()

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var closed = false
    /** 是否曾经成功启动过：区分「还没连」与「连过但死了」（后者需重新握手）。 */
    @Volatile private var startedOnce = false

    override fun needsReconnect(): Boolean = !closed && startedOnce && process == null

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
        ensureStarted()
        val id = idCounter.incrementAndGet()
        val payload = JsonRpcRequest(id = id, method = method, params = params)
        val deferred = CompletableDeferred<JsonRpcResponse>()
        pending[id] = deferred
        FileLogger.d(TAG, "→ [$serverName] $method id=$id")

        try {
            writeLine(json.encodeToString(JsonRpcRequest.serializer(), payload))
        } catch (e: kotlinx.coroutines.CancellationException) {
            pending.remove(id)
            throw e
        } catch (e: Exception) {
            pending.remove(id)
            if (!closed) invalidate()
            throw McpException(message = "[$serverName] 写入 stdin 失败: ${e.message}", cause = e)
        }

        val response = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            pending.remove(id)
            throw e
        }
        if (response == null) {
            pending.remove(id)
            // 超时即半开嫌疑：进程活着但不再应答时 needsReconnect 恒 false，
            // 后续每次调用都要再等满超时。销毁进程标记失效，下次调用重连。
            invalidate()
            throw McpException(message = "[$serverName] 请求 $method 超时（${REQUEST_TIMEOUT_MS}ms）")
        }
        response.error?.let {
            throw McpException(rpcCode = it.code, message = "$method 返回错误 [${it.code}] ${it.message}")
        }
        return response
    }

    override suspend fun notify(method: String, params: JsonObject?) {
        ensureStarted()
        val payload = JsonRpcNotification(method = method, params = params)
        FileLogger.d(TAG, "→ notify [$serverName] $method")
        runCatching { writeLine(json.encodeToString(JsonRpcNotification.serializer(), payload)) }
            .onFailure { FileLogger.w(TAG, "[$serverName] 发送通知 $method 失败: ${it.message}") }
    }

    private val stateLock = Any()

    override fun close() {
        val p: Process?
        val w: BufferedWriter?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            p = process; w = writer
            process = null; writer = null
        }
        FileLogger.i(TAG, "[$serverName] 关闭 stdio 传输")
        scope.cancel()
        runCatching { w?.close() }
        runCatching { p?.destroy() }
        failAllPending("transport 已关闭")
    }

    /** 半开/写阻塞/超时后销毁当前进程并复位，下一次调用重新拉起+握手。 */
    override fun invalidate() {
        val p: Process?
        val w: BufferedWriter?
        synchronized(stateLock) {
            if (closed) return
            p = process; w = writer
            process = null; writer = null
        }
        if (p != null) FileLogger.w(TAG, "[$serverName] 连接失效，销毁子进程等待重连")
        runCatching { w?.close() }
        // destroy 能唤醒阻塞在 stdin 管道上的写入线程，避免 writeMutex 被永久占住。
        runCatching { p?.destroy() }
        failAllPending("连接已失效")
    }

    /** 惰性启动子进程并挂上 stdout 读循环 / stderr 排空。串行化避免并发重复启动。 */
    private suspend fun ensureStarted() = startMutex.withLock {
        if (process != null) return@withLock
        if (closed) throw McpException(message = "[$serverName] transport 已关闭")

        FileLogger.i(TAG, "[$serverName] 启动 stdio server: $program ${programArgs.joinToString(" ")}")
        val p = try {
            engine.startStdioProcess(program, programArgs, projectPath, extraEnv, runtimeProfile)
        } catch (e: Exception) {
            throw McpException(message = "[$serverName] 启动子进程失败: ${e.message}", cause = e)
        }
        synchronized(stateLock) {
            if (closed) {
                // 启动期间被 close：刚拉起的进程不能泄漏成孤儿。
                runCatching { p.destroy() }
                throw McpException(message = "[$serverName] transport 已关闭")
            }
            process = p
            writer = p.outputStream.bufferedWriter()
            startedOnce = true
        }
        scope.launch { readLoop(p) }
        scope.launch { drainStderr(p) }
    }

    /**
     * 同步化写入一行（多个并发请求共享一条 stdin）。阻塞写无法靠协程取消唤醒：
     * 超时后销毁进程（[invalidate]）让写线程抛错退出，writeMutex 才释放，
     * 否则一条写阻塞会拖死该 server 的全部后续调用。
     */
    private suspend fun writeLine(line: String) = writeMutex.withLock {
        val w = writer ?: throw McpException(message = "[$serverName] transport 未启动")
        // 写任务挂在 transport scope 而非当前协程：withContext 的阻塞写在
        // 取消后仍会等写完才返回，超时形同虚设；独立 async 才能真正超时脱身。
        val writeJob = scope.async(Dispatchers.IO) {
            w.write(line)
            w.write("\n")
            w.flush()
        }
        val written = try {
            withTimeoutOrNull(WRITE_TIMEOUT_MS) { writeJob.await(); true }
        } catch (e: kotlinx.coroutines.CancellationException) {
            writeJob.cancel()
            // transport scope 被 close 取消时 writeJob 也取消，但调用方协程
            // 本身未取消：转成普通异常，不能误杀正在调用工具的 agent 轮次。
            if (kotlinx.coroutines.currentCoroutineContext()
                    .let { it[kotlinx.coroutines.Job]?.isActive } == true
            ) {
                throw McpException(message = "[$serverName] transport 已关闭")
            }
            throw e
        }
        if (written == null) {
            invalidate()
            throw McpException(message = "[$serverName] 写入 stdin 超时（${WRITE_TIMEOUT_MS}ms），连接已失效")
        }
    }

    /** 逐行读 stdout，把每条响应按 id 路由到对应 pending；非响应（带 method 或不可解析）忽略。 */
    private fun readLoop(p: Process) {
        val reader = BoundedLineReader(p.inputStream.bufferedReader(), MAX_LINE_CHARS)
        try {
            while (true) {
                val streamLine = reader.readLine() ?: break
                if (streamLine.truncated) {
                    FileLogger.w(TAG, "[$serverName] 跳过超长 stdout 行（>${MAX_LINE_CHARS} 字符）")
                    continue
                }
                val line = streamLine.text
                if (line.isBlank()) continue

                val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
                if (obj == null) {
                    // 提到 INFO 且不截断：规范要求 stdout 只走协议，非 JSON 输出多为 server 启动横幅或 npx 交互提示，
                    // 是排查启动失败的关键线索；若只在 DEBUG 记录，release 包（minLevel=INFO）会看不到。
                    FileLogger.i(TAG, "[$serverName] 跳过非 JSON 行: $line")
                    continue
                }
                // 带 method 的是 server→client 的请求/通知（如 sampling/roots），当前不支持，忽略。
                if (obj.containsKey("method")) {
                    FileLogger.d(TAG, "[$serverName] 忽略 server 主动消息: ${obj["method"]}")
                    continue
                }

                val resp = runCatching { json.decodeFromJsonElement(JsonRpcResponse.serializer(), obj) }.getOrNull()
                if (resp?.id == null) {
                    FileLogger.d(TAG, "[$serverName] 跳过无 id 响应")
                    continue
                }
                val deferred = pending.remove(resp.id)
                if (deferred == null) {
                    FileLogger.w(TAG, "[$serverName] 收到无匹配请求的响应 id=${resp.id}")
                } else {
                    deferred.complete(resp)
                }
            }
        } catch (e: Exception) {
            FileLogger.w(TAG, "[$serverName] stdout 读循环异常结束: ${e.message}")
        } finally {
            FileLogger.i(TAG, "[$serverName] stdout 已结束（进程可能已退出）")
            logExitCode(p)
            // 复位到可重连状态：否则 process 非空会让 ensureStarted 误以为还活着，
            // 后续请求永远写进死进程的 stdin。仅当登记的仍是本进程时复位，
            // 避免误清重连后新进程的登记。残留进程一并销毁。
            val wasCurrent = synchronized(stateLock) {
                if (process === p) {
                    process = null
                    writer = null
                    true
                } else false
            }
            runCatching { p.destroy() }
            // 旧进程读循环收尾不能误杀重连后新进程的在途请求。
            if (wasCurrent) failAllPending("server stdout 已关闭")
        }
    }

    /**
     * stdout 关闭后进程通常随即退出，取退出码记一笔——安装失败/异常终止时可直接看到 `exitCode` 非 0，
     * 无需仅凭 stderr 内容反推。进程尚未退出则在 [EXIT_WAIT_MS] 内等一等；等不到就跳过。
     */
    private fun logExitCode(p: Process) {
        val exited = runCatching { p.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        val code = if (exited) runCatching { p.exitValue() }.getOrNull() else null
        if (code == null) return
        if (code == 0) {
            FileLogger.i(TAG, "[$serverName] 进程已退出 exitCode=0")
        } else {
            FileLogger.w(TAG, "[$serverName] 进程已退出 exitCode=$code")
        }
    }

    /** server 的诊断日志写在 stderr，单独排空并记录（npx 拉包输出也在这，提到 INFO 便于定位安装失败）。 */
    private fun drainStderr(p: Process) {
        val reader = BoundedLineReader(p.errorStream.bufferedReader(), MAX_STDERR_LINE_CHARS)
        runCatching {
            while (true) {
                val line = reader.readLine()?.text ?: break
                if (line.isNotBlank()) FileLogger.i(TAG, "[$serverName] stderr: ${line.take(500)}")
            }
        }
    }

    /** 让所有在途请求以异常收尾（进程退出 / 关闭时调用），避免调用方永久挂起。 */
    private fun failAllPending(reason: String) {
        pending.keys.toList().forEach { id ->
            pending.remove(id)?.completeExceptionally(McpException(message = "[$serverName] $reason"))
        }
    }
}
