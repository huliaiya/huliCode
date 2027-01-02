package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * MCP 添加选路：同一 server 有多个候选形态时挑最好的一个落盘。
 *
 * 顺序固定为远程公网 HTTP → 局域网 HTTP → 本地 stdio：正常用远程，
 * 远程探测不通/不兼容才降到局域网，再不行才用本地命令。以前模型
 * 拿到服务商文档（同时给远程地址、局域网地址和本地命令）时常直接
 * 选本地 stdio，远程明明能用也不用；选路收归系统后不靠模型自觉。
 *
 * 探测只在用户审批通过后、真正执行添加时做（审批详情会列出全部
 * 候选与探测顺序），不预先对未批准的端点发请求。探测是 MCP
 * initialize 握手（SSE 为 GET 事件流），401 视为端点存在、只是
 * 需要授权，仍选远程；404/405/403/5xx/超时视为不兼容继续降级。
 * 全部 HTTP 都不通又没有本地候选时仍保存排名最高的远程条目
 * （停用状态），不丢配置，说明里写清探测失败原因。
 */
object McpRouteSelector {
    private const val TAG = "McpRouteSelector"
    private const val PROBE_TIMEOUT_MS = 4_000

    enum class RouteKind(val label: String) {
        REMOTE("远程 HTTP"),
        LAN("局域网 HTTP"),
        LOCAL("本地 stdio")
    }

    data class Selection(
        val config: McpServerConfig,
        val kind: RouteKind,
        /** 给模型/用户看的选路说明：选了哪条、前面哪条为什么被放弃。 */
        val explanation: String
    )

    fun kindOf(config: McpServerConfig): RouteKind = when {
        config.isStdio -> RouteKind.LOCAL
        isPrivateMcpEndpoint(config.url) -> RouteKind.LAN
        else -> RouteKind.REMOTE
    }

    /** 按远程 → 局域网 → 本地排名，同类保持传入顺序，端点去重。 */
    fun rank(candidates: List<McpServerConfig>): List<McpServerConfig> {
        val seen = mutableSetOf<String>()
        return candidates
            .filter { config ->
                val key = if (config.isStdio) {
                    "stdio:${config.command}:${config.args.joinToString(" ")}"
                } else {
                    "http:${config.url?.trim()?.trimEnd('/')}"
                }
                seen.add(key)
            }
            .sortedBy { kindOf(it).ordinal }
    }

    /**
     * 依次探测 HTTP 候选，第一个兼容的胜出；都不兼容则用本地候选；
     * 没有本地候选时回落排名最高的 HTTP 并在说明里标注探测失败。
     * 只有一个候选时不探测（离线添加远程配置不应被探测挡住）。
     */
    suspend fun select(candidates: List<McpServerConfig>): Selection {
        val ranked = rank(candidates)
        require(ranked.isNotEmpty()) { "MCP 候选为空" }
        if (ranked.size == 1) {
            val only = ranked.first()
            return Selection(only, kindOf(only), "选路：仅一个候选，使用${kindOf(only).label}")
        }
        val failures = mutableListOf<String>()
        for (candidate in ranked) {
            if (candidate.isStdio) {
                val why = if (failures.isEmpty()) {
                    "无 HTTP 候选"
                } else {
                    failures.joinToString("；")
                }
                return Selection(
                    candidate,
                    RouteKind.LOCAL,
                    "选路：$why，已自动切换到本地 stdio 兜底"
                )
            }
            val probe = probeHttp(candidate)
            if (probe.ok) {
                val prefix = if (failures.isEmpty()) {
                    "选路：优先使用${kindOf(candidate).label}"
                } else {
                    "选路：${failures.joinToString("；")}，已自动切换到${kindOf(candidate).label}"
                }
                return Selection(candidate, kindOf(candidate), "$prefix（${probe.detail}）")
            }
            failures += "${kindOf(candidate).label}探测失败（${probe.detail}）"
        }
        val best = ranked.first()
        return Selection(
            best,
            kindOf(best),
            "选路：${failures.joinToString("；")}，且无本地候选；仍保存${kindOf(best).label}条目（停用），网络恢复后在设置页启用"
        )
    }

    private data class ProbeResult(val ok: Boolean, val detail: String)

    private suspend fun probeHttp(config: McpServerConfig): ProbeResult =
        withContext(Dispatchers.IO) {
            val url = config.url.orEmpty()
            var connection: HttpURLConnection? = null
            try {
                // 局域网端点只有手机能到达，钉直连不经代理，与正式连接同口径。
                connection = if (isPrivateMcpEndpoint(url)) {
                    URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
                } else {
                    URL(url).openConnection() as HttpURLConnection
                }
                connection.connectTimeout = PROBE_TIMEOUT_MS
                connection.readTimeout = PROBE_TIMEOUT_MS
                connection.instanceFollowRedirects = false
                config.headers.forEach { (key, value) ->
                    runCatching { connection.setRequestProperty(key, value) }
                }
                if (config.isSse) {
                    connection.requestMethod = "GET"
                    connection.setRequestProperty("Accept", "text/event-stream")
                } else {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setRequestProperty("Accept", "application/json, text/event-stream")
                    connection.setRequestProperty("MCP-Protocol-Version", "2025-03-26")
                    val body = """{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"hulicode-probe","version":"1.0"}}}"""
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                FileLogger.i(TAG, "[${config.name}] 选路探测 ${kindOf(config).label} -> HTTP $code")
                when (code) {
                    200, 202 -> ProbeResult(true, "initialize 握手 HTTP $code")
                    401 -> ProbeResult(true, "端点可达，HTTP 401 需要授权")
                    else -> ProbeResult(false, "HTTP $code")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "[${config.name}] 选路探测失败：${e.message}")
                ProbeResult(false, e.message?.take(80) ?: e.javaClass.simpleName)
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
}
