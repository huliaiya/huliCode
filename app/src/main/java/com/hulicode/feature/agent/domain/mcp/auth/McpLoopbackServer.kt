package com.hulicode.feature.agent.domain.mcp.auth

import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest

/** loopback 回调解析结果。 */
data class LoopbackCallback(
    val code: String?,
    val state: String?,
    val error: String?,
    val errorDescription: String?,
    val iss: String? = null
)

/**
 * 监听 127.0.0.1 的 OAuth 回调服务器。授权完成后浏览器重定向到
 * `http://127.0.0.1:<port>/callback?code=...&state=...`，这里接收请求、解析查询串并回一个提示页。
 *
 * 回环端口任何本机进程/网页都可连接：垃圾连接、favicon、伪造 state 的请求只回 400
 * 并继续等待，不计入终止条件——垃圾连接刷满尝试次数打死授权（回环 DoS）不行，
 * 只有总超时/主动取消才结束。单连接有总读时限（逐字慢滴也不能拖过），
 * 请求行有长度上限；无 state 的裸 code、重复参数一律拒绝，state 常量时间校验。
 * 端口用 [bind] 绑定（传 0 时由系统分配），便于上层在固定端口被占用时回退随机端口。
 */
class McpLoopbackServer(
    private val port: Int,
    private val path: String = "/callback"
) {
    private var serverSocket: ServerSocket? = null

    /** 实际绑定的端口；[bind] 之后可用（传 0 时是系统分配的端口）。 */
    val boundPort: Int get() = serverSocket?.localPort ?: port

    /** 绑定本地回环端口。端口被占用时抛 [java.io.IOException]，由上层决定回退策略。 */
    fun bind(): McpLoopbackServer {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
        serverSocket = socket
        return this
    }

    /**
     * 等待合法回调：路径精确匹配且 state 与 [expectedState] 常量时间相等、
     * 且带 code 或 error 的请求才返回；其余连接回 400 后继续等，直到总超时。
     * [expectedState] 必填且非空：裸 code（无 state）永远不接受。
     */
    suspend fun awaitCallback(timeoutMs: Long, expectedState: String): LoopbackCallback =
        withContext(Dispatchers.IO) {
            val socket = serverSocket ?: throw McpOAuthException("回调服务器未启动")
            require(expectedState.isNotEmpty()) { "expectedState 不能为空" }
            val deadline = System.currentTimeMillis() + timeoutMs
            try {
                while (true) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) {
                        throw McpOAuthException("等待授权回调超时")
                    }
                    socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val conn = try {
                        socket.accept()
                    } catch (e: SocketTimeoutException) {
                        throw McpOAuthException("等待授权回调超时", e)
                    } catch (e: SocketException) {
                        // 上层主动 close 会打断 accept，视作用户取消。
                        throw McpOAuthCancelledException(e)
                    } catch (e: Throwable) {
                        FileLogger.e(TAG, "等待授权回调时 accept 失败", e)
                        throw McpOAuthException("等待授权回调失败: ${e.message ?: e.javaClass.simpleName}", e)
                    }
                    // 单条畸形连接处理抛错只记录并继续等待合法回调，不打死整个授权。
                    val callback = try {
                        conn.use { handleConnection(it, expectedState, deadline) }
                    } catch (e: Throwable) {
                        FileLogger.w(TAG, "处理授权回调连接失败，继续等待", e)
                        null
                    }
                    if (callback != null) return@withContext callback
                }
                @Suppress("UNREACHABLE_CODE")
                throw McpOAuthException("等待授权回调超时")
            } finally {
                runCatching { socket.close() }
                serverSocket = null
            }
        }

    fun close() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    /** 处理一条连接：合法回调返回结果，其余回 400 并返回 null 继续等待。 */
    private fun handleConnection(conn: Socket, expectedState: String, deadlineMs: Long): LoopbackCallback? {
        val connDeadline = minOf(deadlineMs, System.currentTimeMillis() + READ_TIMEOUT_MS)
        val reader = java.io.BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.US_ASCII))
        val requestLine = runCatching { readCappedLine(conn, reader, connDeadline) }.getOrNull().orEmpty()
        val parts = requestLine.split(' ')
        val query = if (parts.size >= 2 && parts[0] == "GET") parseQuery(parts[1]) else emptyMap()
        val stateOk = stateMatches(expectedState, query["state"])
        val hasCode = !query["code"].isNullOrBlank()
        val hasError = !query["error"].isNullOrBlank()
        // code 与 error 同时出现是畸形回调，拒绝而非任选其一。
        val ok = query.isNotEmpty() && stateOk && (hasCode xor hasError)
        val body = resultHtml(if (ok) query["error"] else "invalid_request")
        val bytes = body.toByteArray(Charsets.UTF_8)
        runCatching {
            conn.getOutputStream().apply {
                write(
                    ("HTTP/1.1 ${if (ok) "200 OK" else "400 Bad Request"}\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                write(bytes)
                flush()
            }
        }
        if (!ok) return null
        return LoopbackCallback(
            code = query["code"],
            state = query["state"],
            error = query["error"],
            errorDescription = query["error_description"],
            iss = query["iss"]
        )
    }

    /**
     * 限长读请求行，且整条连接有总时限：每次读前按剩余时间重设 soTimeout，
     * 逐字慢滴（每字都赶在单次读超时前）也不能把连接拖过 [deadlineMs]。
     */
    private fun readCappedLine(conn: Socket, reader: java.io.BufferedReader, deadlineMs: Long): String {
        val sb = StringBuilder()
        while (sb.length < MAX_REQUEST_LINE_CHARS) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) break
            conn.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            val c = reader.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    /** 从请求目标里取查询参数；路径必须精确匹配（拒绝 /callbackevil 前缀混淆）。 */
    private fun parseQuery(target: String): Map<String, String> {
        val queryStart = target.indexOf('?')
        val requestPath = if (queryStart < 0) target else target.substring(0, queryStart)
        if (requestPath != path || queryStart < 0) return emptyMap()
        val pairs = target.substring(queryStart + 1)
            .split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) null
                else runCatching {
                    URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                        URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }.getOrNull()
            }
        // 重复参数（如两个 state / 两个 code）是参数污染，整条拒绝，不取首/尾任一。
        if (pairs.size != pairs.distinctBy { it.first }.size) return emptyMap()
        return pairs.toMap()
    }

    private fun resultHtml(error: String?): String {
        // error 来自回调参数，必须转义后再拼 HTML，防回环页面注入。
        val safeError = error.orEmpty()
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").take(200)
        val message = if (error.isNullOrBlank()) {
            "Authorization complete. You can return to HuliCode.<br>授权完成，可以返回 HuliCode。"
        } else {
            "Authorization failed: $safeError<br>授权失败，请返回 HuliCode 重试。"
        }
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>HuliCode</title></head>" +
            "<body style=\"font-family:sans-serif;padding:24px;line-height:1.6\">" +
            "<h3>$message</h3></body></html>"
    }

    private companion object {
        const val TAG = "McpLoopbackServer"
        const val READ_TIMEOUT_MS = 5_000
        const val MAX_REQUEST_LINE_CHARS = 8_192

        fun stateMatches(expected: String, actual: String?): Boolean =
            actual != null && MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8)
            )
    }
}
