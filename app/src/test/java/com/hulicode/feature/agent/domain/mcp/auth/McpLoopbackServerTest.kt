package com.hulicode.feature.agent.domain.mcp.auth

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.Socket

/** 回环回调：垃圾连接、裸 code、重复参数都不打死授权，合法回调仍能完成。 */
class McpLoopbackServerTest {

    private fun request(port: Int, target: String) {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write("GET $target HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            // 读完响应确保服务端处理完这条连接再发下一条。
            val buffer = ByteArray(4096)
            while (socket.getInputStream().read(buffer) >= 0) {
                // drain
            }
        }
    }

    @Test
    fun garbage_bareCode_and_duplicateParams_doNotKillAuthorization() = runBlocking {
        val server = McpLoopbackServer(0, "/callback").bind()
        val deferred = async(kotlinx.coroutines.Dispatchers.IO) {
            server.awaitCallback(30_000, "expected-state")
        }
        val port = server.boundPort
        // 大量垃圾连接（远超旧的 32 次尝试上限）不终止等待。
        repeat(40) { request(port, "/favicon.ico") }
        // 裸 code（无 state）拒绝。
        request(port, "/callback?code=evil")
        // 错误 state 拒绝。
        request(port, "/callback?code=evil&state=wrong")
        // 重复 state 参数污染拒绝（即使其中一个是对的）。
        request(port, "/callback?code=evil&state=wrong&state=expected-state")
        // code 与 error 同时出现拒绝。
        request(port, "/callback?code=evil&error=denied&state=expected-state")
        // 合法回调完成授权。
        request(port, "/callback?code=real-code&state=expected-state")

        val callback = deferred.await()
        assertEquals("real-code", callback.code)
        assertEquals("expected-state", callback.state)
    }
}
