package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.FileLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 单个 MCP server 的会话客户端：负责握手、列举工具、转发工具调用。
 *
 * 生命周期：[connect] 完成 initialize → notifications/initialized → tools/list 后，
 * [tools] 即为该 server 暴露的工具描述符；[callTool] 把一次调用转成 `tools/call`。
 * 任何一步失败都抛 [McpException]，由上层（McpManager）按 server 粒度兜底，不影响其它 server。
 */
class McpClient(
    val serverName: String,
    private val transport: McpTransport,
    /** 该连接对应的项目工作区根；后台绑定运行据此拒绝跨项目调用。 */
    val workspacePath: String? = null,
    /** 建立连接时的执行后端实例；与绑定实例不一致时拒绝调用。 */
    val backendInstanceId: String? = null,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private companion object {
        const val TAG = "McpClient"
        const val PROTOCOL_VERSION = "2025-06-18"
        /** tools/call 结果文本上限：异常 server 返回超大 content 不能撑爆上下文/内存。 */
        const val MAX_RESULT_CHARS = 512 * 1024
        /** tools/list 分页上限：异常 server 无限翻页/海量工具不能拖死握手与注册表。 */
        const val MAX_TOOL_PAGES = 50
        const val MAX_TOOLS = 512
        const val MAX_CURSOR_CHARS = 4096
        const val MAX_TOOL_NAME_CHARS = 256
        const val MAX_TOOL_DESCRIPTION_CHARS = 8192
    }

    @Volatile
    var tools: List<McpToolDescriptor> = emptyList()
        private set

    /**
     * 串行化全部握手（首连与重连）：握手进行中其他调用在此等待，
     * 不能在 initialize 已完成、initialized/tools/list 未完成时抢先发 tools/call
     * （半握手放行会被服务端拒绝，且工具表还是旧的）。
     */
    private val handshakeMutex = Mutex()

    @Volatile
    private var closed = false

    /**
     * 完整握手（initialize → initialized → tools/list）是否已成功完成。
     * 半握手（initialize 成功但 initialized/tools/list 失败、或从未 connect）时
     * 传输层 needsReconnect 可能为 false（HTTP 无状态、stdio 进程还活着），
     * 此前 callTool 会直接发 tools/call 被服务端拒绝且工具表为空/陈旧；
     * 现在以本标记为准，未完成一律先补完整握手再放行。
     */
    @Volatile
    private var handshakeComplete = false

    /** 工具表变化回调（重连刷新后）：上层据此重注册工具并更新状态显示。 */
    @Volatile
    var onToolsChanged: ((List<McpToolDescriptor>) -> Unit)? = null

    /** 连接状态回调：true=已（重）连通，false=重连失败/连接失效；needsAuth 表示 401 需重新授权。 */
    @Volatile
    var onConnectionChanged: ((Boolean, String?, Boolean) -> Unit)? = null

    /** 回调隔离：上层状态回调抛任何 Throwable 只记录，不能反过来打断连接/调用本身。 */
    private fun notifyConnectionChanged(connected: Boolean, error: String?, needsAuth: Boolean) {
        runCatching { onConnectionChanged?.invoke(connected, error, needsAuth) }
            .onFailure { FileLogger.w(TAG, "[$serverName] 连接状态回调失败", it) }
    }

    /**
     * 连接已死（stdio 进程退出 / SSE 断流 / 半开失效）时在下一次调用前重新握手。
     * 当前失败的那次调用不自动重发——tools/call 可能已在服务端执行，重发不安全；
     * 重连只保证后续调用可用，不再永久卡在死连接上。
     *
     * 与首连共用 [handshakeMutex]：等待者拿到锁后重新判断 needsReconnect，
     * 握手只做一次，且任何调用都不会在半握手状态下放行。
     */
    private suspend fun ensureConnected() {
        if (closed) throw McpException(message = "[$serverName] 客户端已关闭")
        handshakeMutex.withLock {
            if (closed) throw McpException(message = "[$serverName] 客户端已关闭")
            if (handshakeComplete && !transport.needsReconnect()) return
            FileLogger.i(TAG, "[$serverName] 连接未就绪（握手完成=$handshakeComplete），重新握手")
            try {
                connectLocked()
                notifyConnectionChanged(true, null, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Error 也要同步连接状态再上抛，由 McpManager/McpTool 边界转错误降级。
                notifyConnectionChanged(false, e.message, e is McpAuthRequiredException)
                throw e
            }
        }
    }

    /** 完整握手：initialize → initialized 通知 → tools/list。返回拿到的工具数。 */
    suspend fun connect(): Int = handshakeMutex.withLock { connectLocked() }

    private suspend fun connectLocked(): Int {
        if (closed) throw McpException(message = "[$serverName] 客户端已关闭")
        // 任一步失败都保持未完成：下一次调用补完整握手，不半握手放行。
        handshakeComplete = false
        FileLogger.i(TAG, "[$serverName] 开始连接")
        initialize()
        transport.notify("notifications/initialized")
        val count = refreshToolsLocked()
        handshakeComplete = true
        FileLogger.i(TAG, "[$serverName] 握手完成，发现 $count 个工具")
        return count
    }

    private suspend fun initialize() {
        val params = buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            putJsonObject("capabilities") { /* 客户端暂不声明额外能力 */ }
            putJsonObject("clientInfo") {
                put("name", "hulicode-editor")
                put("version", "1.0.0")
            }
        }
        FileLogger.i(TAG, "[$serverName] 发送 initialize（协议 v$PROTOCOL_VERSION）")
        val t0 = System.currentTimeMillis()
        transport.request("initialize", params)
        FileLogger.i(TAG, "[$serverName] initialize 完成（${System.currentTimeMillis() - t0}ms）")
        // 返回的 serverInfo / capabilities 暂不使用，只要不报错即视为握手成功。
    }

    /**
     * 重新拉取工具列表（配置变更或手动刷新时调用）；与握手互斥，不与半握手交错。
     * 握手未完成时不能只发 tools/list（服务端会拒绝），先补完整握手。
     */
    suspend fun refreshTools(): Int = handshakeMutex.withLock {
        if (closed) throw McpException(message = "[$serverName] 客户端已关闭")
        if (!handshakeComplete || transport.needsReconnect()) connectLocked()
        else refreshToolsLocked()
    }

    private suspend fun refreshToolsLocked(): Int {
        FileLogger.i(TAG, "[$serverName] 拉取工具列表 tools/list")
        val t0 = System.currentTimeMillis()
        val previous = tools
        // tools/list 分页：按 nextCursor 逐页拉完（只取第一页会漏掉后续工具）。
        // 页数/总数/cursor 长度都有上限，重复 cursor 视为服务端异常直接报错，
        // 避免无限翻页拖死握手；同名工具保留首个。
        val collected = LinkedHashMap<String, McpToolDescriptor>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            pages++
            if (pages > MAX_TOOL_PAGES) {
                throw McpException(message = "[$serverName] tools/list 分页超过 $MAX_TOOL_PAGES 页，已中止")
            }
            val params = cursor?.let { buildJsonObject { put("cursor", it) } }
            val response = transport.request("tools/list", params)
            val result = response.result
                ?: throw McpException(message = "[$serverName] tools/list 无 result")
            val page = runCatching {
                json.decodeFromJsonElement(McpToolsListResult.serializer(), result)
            }.getOrElse {
                throw McpException(message = "[$serverName] 解析工具列表失败: ${it.message}", cause = it)
            }
            for (descriptor in page.tools) {
                if (descriptor.name.isBlank() || descriptor.name.length > MAX_TOOL_NAME_CHARS) continue
                collected.putIfAbsent(
                    descriptor.name,
                    descriptor.copy(
                        description = descriptor.description?.take(MAX_TOOL_DESCRIPTION_CHARS),
                        inputSchema = descriptor.inputSchema?.let { McpSchemaGuard.sanitize(it) }
                    )
                )
                if (collected.size > MAX_TOOLS) {
                    throw McpException(message = "[$serverName] tools/list 工具数超过 $MAX_TOOLS 上限，已中止")
                }
            }
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (next.length > MAX_CURSOR_CHARS) {
                throw McpException(message = "[$serverName] tools/list nextCursor 过长，已中止")
            }
            if (!seenCursors.add(next)) {
                throw McpException(message = "[$serverName] tools/list nextCursor 重复（分页环），已中止")
            }
            cursor = next
        }
        tools = collected.values.toList()
        // 重连后工具表可能增删/改 schema：通知上层重注册，不能只换 client.tools
        // 而让 ToolRegistry 里留着旧工具（新工具不可用、已删工具仍可调用）。
        if (tools != previous) {
            runCatching { onToolsChanged?.invoke(tools) }
                .onFailure { FileLogger.w(TAG, "[$serverName] 工具表变更回调失败", it) }
        }
        FileLogger.i(TAG, "[$serverName] tools/list 完成，${tools.size} 个工具（${System.currentTimeMillis() - t0}ms）")
        return tools.size
    }

    /**
     * 执行一次工具调用，返回扁平化为文本的结果（喂回模型）与是否报错。
     * MCP 的 `tools/call` 结果是 content 块数组；这里把 text 块拼接，其它类型给出占位描述。
     * [McpCallResult.isError] 直接取自结果里的 `isError` 字段，避免把文本前缀当判据。
     */
    suspend fun callTool(toolName: String, arguments: JsonObject): McpCallResult {
        ensureConnected()
        val params = buildJsonObject {
            put("name", toolName)
            put("arguments", arguments)
        }
        val response = try {
            transport.request("tools/call", params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 调用失败且连接已失效/需授权：状态显示同步，不再假报已连接。
            // 401 刷新重试后仍失败说明令牌已失效，状态须落 NEEDS_AUTH 而非 CONNECTED。
            if (transport.needsReconnect() || e is McpAuthRequiredException) {
                if (transport.needsReconnect()) handshakeComplete = false
                notifyConnectionChanged(false, e.message, e is McpAuthRequiredException)
            }
            throw e
        }
        val result = response.result ?: throw McpException(message = "[$serverName] tools/call 无 result")

        val isError = (result["isError"] as? JsonPrimitive)?.contentOrNull == "true"
        return McpCallResult(flattenContent(result["content"]), isError)
    }

    /**
     * 把 content 数组里的块转成纯文本：text 块取 text；其它块给类型占位。
     * 构建过程即封顶（不先全量拼接再截断）：异常 server 返回海量块/超长文本
     * 不能在截断前就把内存撑爆。
     */
    private fun flattenContent(content: kotlinx.serialization.json.JsonElement?): String {
        val array = content as? JsonArray ?: return ""
        val sb = StringBuilder()
        for (block in array) {
            if (sb.length >= MAX_RESULT_CHARS) break
            val obj = block as? JsonObject ?: continue
            val piece = when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                "text" -> (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                "image" -> "[image content]"
                "resource" -> "[resource content]"
                else -> (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            }
            val room = MAX_RESULT_CHARS - sb.length
            sb.append(piece.take(room))
            if (sb.length < MAX_RESULT_CHARS) sb.append("\n")
        }
        return sb.toString().trimEnd()
    }

    fun close() {
        closed = true
        handshakeComplete = false
        transport.close()
    }
}

/** 一次 `tools/call` 的结果：扁平化文本 + 是否报错（源自 MCP 结果的 `isError` 字段）。 */
data class McpCallResult(val text: String, val isError: Boolean)
