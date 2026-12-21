package com.hulicode.feature.plugin.data.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hulicode.core.net.GitHubApi
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.GitHubTokenLookup
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PluginIndexClientDownloadCancellationTest {

    /** 直连（不走镜像）、不带 token：本测试只关心下载连接的取消。 */
    private val directAccess = object : GitHubMirrorLookup {
        override val mirror = flowOf("")
    }

    private val noToken = object : GitHubTokenLookup {
        override suspend fun tokenFor(host: String): String? = null
    }

    @Test
    fun cancellingDownloadClosesHttpConnection() = runBlocking {
        val server = ServerSocket(0)
        val requestChecked = CountDownLatch(1)
        val disconnected = AtomicBoolean(false)
        val serverFailure = AtomicBoolean(false)
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    var headerEnd = 0
                    while (headerEnd != 0x0D0A0D0A) {
                        val byte = input.read()
                        if (byte < 0) throw IOException("Request ended before headers")
                        headerEnd = (headerEnd shl 8) or byte
                    }
                    var writeOk = true
                    try {
                        socket.getOutputStream().apply {
                            write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 1048576\r\nConnection: keep-alive\r\n\r\n"
                                    .toByteArray()
                            )
                            write(ByteArray(64 * 1024))
                            flush()
                        }
                    } catch (_: IOException) {
                        // 客户端取消会关闭 socket；响应写出期间的 IOException 说明连接已断开，属预期。
                        disconnected.set(true)
                        writeOk = false
                    }
                    requestChecked.countDown()
                    if (!writeOk) return@use
                    // 取消后客户端关闭 socket 可能存在短暂延迟：以短超时循环读至 EOF/异常或 10s 超时，
                    // 避免单次 read 恰逢 SocketTimeoutException 就判定未断开（flaky）。
                    socket.soTimeout = 200
                    val deadline = System.currentTimeMillis() + 10_000
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            if (input.read() < 0) {
                                disconnected.set(true)
                                break
                            }
                        } catch (_: SocketTimeoutException) {
                            // 连接尚未关闭，继续等到 deadline
                        } catch (_: IOException) {
                            disconnected.set(true)
                            break
                        }
                    }
                }
            } catch (_: IOException) {
                serverFailure.set(true)
                requestChecked.countDown()
            } finally {
                server.close()
            }
        }.apply { start() }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val client = PluginIndexClient(context, OkHttpClient.Builder().build(), directAccess, GitHubApi(noToken))
        val progressReceived = CompletableDeferred<Unit>()
        val download = async(Dispatchers.IO) {
            client.download(
                PluginReleaseAsset(
                    version = "1.0.0",
                    name = "plugin_1.0.0.zip",
                    url = "http://127.0.0.1:${server.localPort}/plugin.zip",
                    size = 1024 * 1024L
                )
            ) { _, _ -> progressReceived.complete(Unit) }
        }

        try {
            withTimeout(10_000) { progressReceived.await() }
            assertTrue("The streamed download should still be active", download.isActive)
            download.cancelAndJoin()
            assertTrue(requestChecked.await(10, TimeUnit.SECONDS))
            val disconnectedDeadline = System.currentTimeMillis() + 5_000
            while (!disconnected.get() && System.currentTimeMillis() < disconnectedDeadline) {
                Thread.sleep(20)
            }
            assertTrue("Cancellation should close the download socket", disconnected.get())
            assertTrue("The local server should handle the request", !serverFailure.get())
        } finally {
            download.cancel()
            server.close()
            serverThread.join(5_000)
        }
    }
}
