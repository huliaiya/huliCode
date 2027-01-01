package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.core.util.BoundedLineReader
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.LinuxContainerEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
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

        /** 握手/列工具等待响应的上限：首跑 `npx -y` 可能要联网下载，给足时间。 */
        const val REQUEST_TIMEOUT_MS = 120_000L

        /** tools/call 上限：长工具（构建/下载/批处理）合法地跑数分钟，120 秒会误杀并销毁进程。 */
        const val TOOL_CALL_TIMEOUT_MS = 30L * 60_000L

        /** stdin 写入上限：server 不读 stdin 时管道写满会永久阻塞并占住写队列。 */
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private val startMutex = Mutex()
    private val idCounter = AtomicLong(0)

    /**
     * stdin 写入的单线程队列：所有写严格串行，调用方取消/超时只是放弃等待，
     * 正在写的整行仍由队列线程写完，下一条写不会与之交错损坏 NDJSON。
     * （旧实现写在独立 async 里、写锁由调用方协程持有：取消即释放锁，
     * 后续写与未写完的旧写并发进同一 BufferedWriter。）
     */
    private val writeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mcp-stdio-write-$serverName").apply { isDaemon = true }
    }

    /** 连接代次：invalidate/close 后递增，队列里旧代次的未写任务直接跳过。 */
    private val generation = AtomicLong(0)

    /** 在途请求：所属连接代次 + 待完成的响应。旧代次收尾只能失败自己那代的请求。 */
    private class Pending(val generation: Long, val deferred: CompletableDeferred<JsonRpcResponse>)

    /** 已发出、等待响应的请求：id → 在途请求。 */
    private val pending = ConcurrentHashMap<Long, Pending>()

    private val stderrThrottle = McpLogThrottle()
    private val stdoutThrottle = McpLogThrottle()

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var closed = false
    /** 是否曾经成功启动过：区分「还没连」与「连过但死了」（后者需重新握手）。 */
    @Volatile private var startedOnce = false

    override fun needsReconnect(): Boolean = !closed && startedOnce && process == null

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
        val (gen, w) = ensureStarted()
        val id = idCounter.incrementAndGet()
        val payload = JsonRpcRequest(id = id, method = method, params = params)
        val deferred = CompletableDeferred<JsonRpcResponse>()
        pending[id] = Pending(gen, deferred)
        // 代次竞态：ensureStarted 返回后、登记 pending 前进程已死/被 invalidate 时，
        // failAllPending 已经跑完，本请求会无人收尾等满超时（tools/call 30 分钟）。
        // 登记后复查代次与进程登记，失效立即失败（请求尚未发出，不会误执行），
        // 下一次调用由 McpClient 重新握手。
        val stillCurrent = synchronized(stateLock) {
            !closed && generation.get() == gen && process != null && writer === w
        }
        if (!stillCurrent) {
            pending.remove(id)
            throw McpException(message = "[$serverName] transport 已失效，请重试")
        }
        FileLogger.d(TAG, "→ [$serverName] $method id=$id")

        try {
            writeLine(json.encodeToString(JsonRpcRequest.serializer(), payload), gen, w)
        } catch (e: CancellationException) {
            pending.remove(id)
            throw e
        } catch (e: WriteSkippedException) {
            pending.remove(id)
            throw e
        } catch (e: Throwable) {
            pending.remove(id)
            // 只失效本请求所属代次：旧代次写失败不能销毁已重连的新进程。
            if (!closed) invalidate(gen)
            throw McpException(
                message = "[$serverName] 写入 stdin 失败: ${e.message ?: e.javaClass.simpleName}",
                cause = e
            )
        }

        val timeoutMs = if (method == "tools/call") TOOL_CALL_TIMEOUT_MS else REQUEST_TIMEOUT_MS
        val response = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (e: CancellationException) {
            pending.remove(id)
            throw e
        }
        if (response == null) {
            pending.remove(id)
            // 超时即半开嫌疑：进程活着但不再应答时 needsReconnect 恒 false，
            // 后续每次调用都要再等满超时。销毁本代次进程标记失效，下次调用重连；
            // 若期间已重连到新代次，旧请求的超时不能误杀新进程。
            invalidate(gen)
            throw McpException(message = "[$serverName] 请求 $method 超时（${timeoutMs}ms）")
        }
        response.error?.let {
            throw McpException(rpcCode = it.code, message = "$method 返回错误 [${it.code}] ${it.message}")
        }
        return response
    }

    override suspend fun notify(method: String, params: JsonObject?) {
        val (gen, w) = ensureStarted()
        val payload = JsonRpcNotification(method = method, params = params)
        FileLogger.d(TAG, "→ notify [$serverName] $method")
        try {
            writeLine(json.encodeToString(JsonRpcNotification.serializer(), payload), gen, w)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "[$serverName] 发送通知 $method 失败", e)
        }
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
            generation.incrementAndGet()
        }
        FileLogger.i(TAG, "[$serverName] 关闭 stdio 传输")
        scope.cancel()
        writeExecutor.shutdown()
        runCatching { w?.close() }
        runCatching { p?.destroy() }
        failAllPending("transport 已关闭")
    }

    /** 半开/写阻塞/超时后销毁当前进程并复位，下一次调用重新拉起+握手。 */
    override fun invalidate() = invalidate(generation.get())

    /**
     * 只失效 [gen] 代次：当前已是更新代次（已重连）时直接跳过，
     * 旧代次的超时/写失败/读循环收尾不能误杀新进程与新在途请求。
     */
    private fun invalidate(gen: Long) {
        val p: Process?
        val w: BufferedWriter?
        synchronized(stateLock) {
            if (closed || generation.get() != gen) return
            p = process; w = writer
            process = null; writer = null
            generation.incrementAndGet()
        }
        if (p != null) FileLogger.w(TAG, "[$serverName] 连接失效，销毁子进程等待重连")
        runCatching { w?.close() }
        // destroy 能唤醒阻塞在 stdin 管道上的写入线程，避免写队列被永久占住。
        runCatching { p?.destroy() }
        failAllPending("连接已失效", gen)
    }

    /**
     * 惰性启动子进程并挂上 stdout 读循环 / stderr 排空。串行化避免并发重复启动。
     * 返回当前代次与该代次的 writer，调用方据此把请求钉在这一代上。
     * 启动期间被 invalidate（代次变化）时刚拉起的进程直接销毁并重试，
     * 不能把已失效代次的进程登记成当前连接复活。
     */
    private suspend fun ensureStarted(): Pair<Long, BufferedWriter> = startMutex.withLock {
        var attempts = 0
        while (true) {
            synchronized(stateLock) {
                val w = writer
                if (process != null && w != null) return@withLock generation.get() to w
            }
            if (closed) throw McpException(message = "[$serverName] transport 已关闭")
            if (++attempts > 3) throw McpException(message = "[$serverName] transport 反复失效，启动中止")
            val startGen = generation.get()
            FileLogger.i(TAG, "[$serverName] 启动 stdio server: $program ${programArgs.joinToString(" ")}")
            val p = try {
                engine.startStdioProcess(program, programArgs, projectPath, extraEnv, runtimeProfile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw McpException(
                    message = "[$serverName] 启动子进程失败: ${e.message ?: e.javaClass.simpleName}",
                    cause = e
                )
            }
            var registeredWriter: BufferedWriter? = null
            val registered = synchronized(stateLock) {
                when {
                    closed -> {
                        runCatching { p.destroy() }
                        throw McpException(message = "[$serverName] transport 已关闭")
                    }
                    generation.get() != startGen || process != null -> {
                        // 启动期间已失效/已有更新的进程登记：本进程不能泄漏也不能覆盖。
                        runCatching { p.destroy() }
                        false
                    }
                    else -> {
                        process = p
                        registeredWriter = p.outputStream.bufferedWriter()
                        writer = registeredWriter
                        startedOnce = true
                        true
                    }
                }
            }
            if (registered) {
                scope.launch { readLoop(p, startGen) }
                scope.launch { drainStderr(p) }
                return@withLock startGen to registeredWriter!!
            }
            // 代次已变：回到循环顶部用最新状态重试。
        }
        @Suppress("UNREACHABLE_CODE")
        throw McpException(message = "[$serverName] transport 启动失败")
    }

    /**
     * 串行化写入一行（多个并发请求共享一条 stdin）：写任务进单线程队列，
     * 调用方取消/超时只放弃等待并标记跳过未开始的任务；已开始的整行写
     * 由队列线程写完才轮到下一条，永不交错。写阻塞超时后销毁进程
     * （[invalidate]）让队列线程抛错退出，否则一条写阻塞拖死全部后续调用。
     */
    private suspend fun writeLine(line: String, gen: Long, w: BufferedWriter) {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        try {
            writeExecutor.execute {
                try {
                    if (cancelled.get() || generation.get() != gen) {
                        done.completeExceptionally(WriteSkippedException(serverName))
                        return@execute
                    }
                    w.write(line)
                    w.write("\n")
                    w.flush()
                    done.complete(Unit)
                } catch (e: Throwable) {
                    done.completeExceptionally(e)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            throw McpException(message = "[$serverName] transport 已关闭", cause = e)
        }
        val written = try {
            withTimeoutOrNull(WRITE_TIMEOUT_MS) { done.await(); true }
        } catch (e: CancellationException) {
            cancelled.set(true)
            throw e
        } catch (e: Throwable) {
            // 旧代次的写失败不能连带 invalidate 已重连的新进程。
            if (generation.get() != gen && e !is WriteSkippedException) {
                throw WriteSkippedException(serverName)
            }
            throw e
        }
        if (written == null) {
            cancelled.set(true)
            invalidate(gen)
            throw McpException(message = "[$serverName] 写入 stdin 超时（${WRITE_TIMEOUT_MS}ms），连接已失效")
        }
    }

    /** 逐行读 stdout，把每条响应按 id 路由到对应 pending；非响应（带 method 或不可解析）忽略。 */
    private fun readLoop(p: Process, gen: Long) {
        val reader = BoundedLineReader(p.inputStream.bufferedReader(), MAX_LINE_CHARS)
        try {
            while (true) {
                val streamLine = reader.readLine() ?: break
                if (streamLine.truncated) {
                    val suppressed = stdoutThrottle.tryAcquire()
                    if (suppressed >= 0) {
                        FileLogger.w(TAG, "[$serverName] 跳过超长 stdout 行（>${MAX_LINE_CHARS} 字符）${suppressedNote(suppressed)}")
                    }
                    continue
                }
                val line = streamLine.text
                if (line.isBlank()) continue

                val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
                if (obj == null) {
                    // 提到 INFO 便于排查启动横幅/npx 提示，但截断 + 限流：
                    // 非 JSON 行由 server 控制内容与速率，全量逐行落盘会被洪泛刷爆。
                    val suppressed = stdoutThrottle.tryAcquire()
                    if (suppressed >= 0) {
                        FileLogger.i(TAG, "[$serverName] 跳过非 JSON 行: ${line.take(500)}${suppressedNote(suppressed)}")
                    }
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
                val entry = pending.remove(resp.id)
                if (entry == null) {
                    val suppressed = stdoutThrottle.tryAcquire()
                    if (suppressed >= 0) {
                        FileLogger.w(TAG, "[$serverName] 收到无匹配请求的响应 id=${resp.id}${suppressedNote(suppressed)}")
                    }
                } else if (entry.generation != gen) {
                    // 旧进程的迟到响应不能完成新代次请求。
                    entry.deferred.completeExceptionally(
                        McpException(message = "[$serverName] transport 已失效")
                    )
                } else {
                    entry.deferred.complete(resp)
                }
            }
        } catch (e: Throwable) {
            FileLogger.w(TAG, "[$serverName] stdout 读循环异常结束", e)
        } finally {
            FileLogger.i(TAG, "[$serverName] stdout 已结束（进程可能已退出）")
            logExitCode(p)
            // 复位到可重连状态：否则 process 非空会让 ensureStarted 误以为还活着，
            // 后续请求永远写进死进程的 stdin。仅当登记的仍是本进程时复位，
            // 避免误清重连后新进程的登记。残留进程一并销毁。
            // 清登记与递增代次必须同一临界区：此前分两步，中间 ensureStarted
            // 会以旧代次登记新进程，随后代次被递增，新进程的写入全被当旧代次
            // 跳过、pending 被 failAllPending(gen) 误杀（代次竞态）。
            val wasCurrent = synchronized(stateLock) {
                if (process === p) {
                    process = null
                    writer = null
                    generation.incrementAndGet()
                    true
                } else false
            }
            runCatching { p.destroy() }
            // 旧进程读循环收尾不能误杀重连后新进程的在途请求：只失败本代次的。
            if (wasCurrent) {
                failAllPending("server stdout 已关闭", gen)
            }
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
                if (line.isBlank()) continue
                // stderr 速率由 server 控制：限流落盘，抑制条数汇总带出。
                val suppressed = stderrThrottle.tryAcquire()
                if (suppressed >= 0) {
                    FileLogger.i(TAG, "[$serverName] stderr: ${line.take(500)}${suppressedNote(suppressed)}")
                }
            }
        }.onFailure { FileLogger.w(TAG, "[$serverName] stderr 排空异常结束", it) }
    }

    private fun suppressedNote(suppressed: Long): String =
        if (suppressed > 0) "（另抑制 $suppressed 条同类日志）" else ""

    /**
     * 让在途请求以异常收尾（进程退出 / 关闭时调用），避免调用方永久挂起。
     * [gen] 非 null 时只失败该代次的请求，旧代次收尾不误杀新代次。
     */
    private fun failAllPending(reason: String, gen: Long? = null) {
        pending.entries.toList().forEach { (id, entry) ->
            if (gen != null && entry.generation != gen) return@forEach
            if (pending.remove(id, entry)) {
                entry.deferred.completeExceptionally(
                    McpException(message = "[$serverName] $reason")
                )
            }
        }
    }
}

/** 旧连接代次的排队写入被跳过：不代表当前连接失效，调用方不得据此 invalidate。 */
private class WriteSkippedException(serverName: String) :
    McpException(message = "[$serverName] transport 已失效，写入已跳过")
