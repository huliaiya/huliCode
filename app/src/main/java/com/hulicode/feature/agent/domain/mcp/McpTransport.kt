package com.hulicode.feature.agent.domain.mcp

import kotlinx.serialization.json.JsonObject

/**
 * MCP 传输层抽象：把一条 JSON-RPC 请求送达 server 并取回单条响应。
 *
 * 故意做成可插拔接口：远程走 [StreamableHttpTransport]（新）或 [HttpSseTransport]（旧版 SSE），
 * 容器内子进程走 [StdioTransport]，[McpClient] 不感知具体传输实现。
 */
interface McpTransport {
    /**
     * 发送一条需要应答的请求，阻塞直到拿到配对的 [JsonRpcResponse]。
     * 传输/协议错误以 [McpException] 抛出。
     */
    suspend fun request(method: String, params: JsonObject? = null): JsonRpcResponse

    /** 发送一条不需要应答的通知（fire-and-forget）。 */
    suspend fun notify(method: String, params: JsonObject? = null)

    /** 释放底层资源（连接、会话等）。可重复调用。 */
    fun close()

    /**
     * 底层连接是否已死亡、需要在下一次调用前重新握手（initialize）。
     * stdio 子进程退出 / SSE 事件流断开后为 true；无状态 HTTP 恒为 false。
     * 传输自身只负责把状态复位到可重连，重新握手由 [McpClient] 驱动，
     * 避免新进程/新会话收到未 initialize 的 tools/call 被服务端拒绝。
     */
    fun needsReconnect(): Boolean = false

    /**
     * 把当前连接标记为已死（半开/写失败/请求超时后调用）：释放底层进程/流，
     * 使 [needsReconnect] 为 true，下一次调用重新握手。不等同 [close]：
     * invalidate 后传输仍可重连，close 后不可再用。
     */
    fun invalidate() {}
}
