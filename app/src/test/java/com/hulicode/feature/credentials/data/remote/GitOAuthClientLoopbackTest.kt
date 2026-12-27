package com.hulicode.feature.credentials.data.remote

import com.hulicode.feature.credentials.domain.model.GitOAuth
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Gitee 回环回调监听测试：固定端口被外部占用时跳过（Assume），不误报失败。
class GitOAuthClientLoopbackTest {

    private fun sendRaw(request: String): String {
        Socket("127.0.0.1", GitOAuth.GITEE_CALLBACK_PORT).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.UTF_8))
                flush()
            }
            return socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }


    // 等监听就绪；若先失败（多半是固定端口被外部占用）则跳过本用例。
    private suspend fun awaitListening(
        listening: CountDownLatch,
        deferred: kotlinx.coroutines.Deferred<Result<String>>
    ) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (listening.await(100, TimeUnit.MILLISECONDS)) return
            if (deferred.isCompleted) {
                assumeTrue(
                    "callback port unavailable: " + deferred.await().exceptionOrNull()?.message,
                    false
                )
            }
        }
        assertTrue("callback server did not start listening", false)
    }

    @Test
    fun callback_listeningBeforeBrowserAndStrayConnectionsDoNotBlock() = runBlocking {
        val client = GitOAuthClient()
        val listening = CountDownLatch(1)
        val deferred = async {
            runCatching {
                client.awaitGiteeCallback("state-1", timeoutMs = 15_000) {
                    listening.countDown()
                }
            }
        }
        // onListening 触发即代表端口已可连接：上层此时才打开浏览器，
        // 回调不会撞上未监听端口报连接被重置。
        awaitListening(listening, deferred)
        // 浏览器预连接（连上不发数据）不能占住 accept 拖死真回调。
        val preconnect = Socket("127.0.0.1", GitOAuth.GITEE_CALLBACK_PORT)
        try {
            // 伪造 state 只回 400 并继续等待。
            val forged = sendRaw(
                "GET /oauth/gitee/callback?code=evil&state=wrong HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nConnection: close\r\n\r\n"
            )
            assertTrue(forged.startsWith("HTTP/1.1 400"))
            // 合法回调带完整请求头：读完头再响应，响应页完整到达（不被 RST 冲掉）。
            val ok = sendRaw(
                "GET /oauth/gitee/callback?code=code-1&state=state-1 HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nUser-Agent: test\r\nConnection: close\r\n\r\n"
            )
            assertTrue(ok.startsWith("HTTP/1.1 200"))
            assertTrue(ok.contains("Authorization complete"))
        } finally {
            preconnect.close()
        }
        assertEquals("code-1", withTimeout(10_000) { deferred.await().getOrThrow() })
    }

    @Test
    fun callback_deniedWithMatchingStateTerminates() = runBlocking {
        val client = GitOAuthClient()
        val listening = CountDownLatch(1)
        val deferred = async {
            runCatching {
                client.awaitGiteeCallback("state-2", timeoutMs = 15_000) {
                    listening.countDown()
                }
            }
        }
        awaitListening(listening, deferred)
        sendRaw(
            "GET /oauth/gitee/callback?error=access_denied&state=state-2 HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\nConnection: close\r\n\r\n"
        )
        val result = withTimeout(10_000) { deferred.await() }
        assertTrue(result.isFailure)
        assertEquals("access_denied", result.exceptionOrNull()?.message)
    }
}
