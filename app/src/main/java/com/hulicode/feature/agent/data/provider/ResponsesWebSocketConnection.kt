package com.hulicode.feature.agent.data.provider

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Gson
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException

internal class ResponsesWebSocketConnection(
    client: OkHttpClient,
    request: Request,
    private val connectTimeoutMs: Long
) {
    private sealed interface Incoming {
        data class Event(val value: JsonObject, val chars: Int = 0) : Incoming
        data class Failure(val error: IOException) : Incoming
    }

    private companion object {
        /**
         * 单帧字符上限：与 SSE 单行上限一致，容纳整块生图 data URL。
         * 注意 OkHttp 把整帧读入内存后才回调 onMessage，此上限只能阻止
         * 超大帧进入解析/队列，不能阻止帧本身的分配（OkHttp 无帧长配置项）；
         * 残留风险限于用户自配的 WS 上游主动下发超大帧。
         */
        const val MAX_FRAME_CHARS = 16 * 1024 * 1024
        /** 队列中未消费事件的总字符上限：慢消费时异常上游不能靠排队撑爆堆。 */
        const val MAX_QUEUED_CHARS = 32L * 1024 * 1024
    }

    private val incoming = Channel<Incoming>(256)
    private val queuedChars = java.util.concurrent.atomic.AtomicLong(0)
    private val gson = Gson()
    private val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
    @Volatile var isOpen = false
        private set
    private val socket: WebSocket = client.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            isOpen = true
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // 先查长度再解析：超大帧不能先整包进 Gson 再谈预算。
            if (text.length > MAX_FRAME_CHARS) {
                offer(Incoming.Failure(IOException("Responses WebSocket frame too large (${text.length} chars)")))
                webSocket.cancel()
                return
            }
            if (queuedChars.addAndGet(text.length.toLong()) > MAX_QUEUED_CHARS) {
                offer(Incoming.Failure(IOException("Responses WebSocket queued events too large")))
                webSocket.cancel()
                return
            }
            runCatching { JsonParser.parseString(text).asJsonObject }
                .onSuccess { offer(Incoming.Event(it), text.length) }
                .onFailure {
                    queuedChars.addAndGet(-text.length.toLong())
                    offer(Incoming.Failure(IOException("Invalid WebSocket JSON event", it)))
                }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            offer(Incoming.Failure(IOException("Unexpected binary WebSocket event")))
            webSocket.cancel()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            isOpen = false
            if (!opened.isCompleted) {
                opened.completeExceptionally(WebSocketHandshakeException(code, reason))
            }
            offer(Incoming.Failure(IOException("Responses WebSocket closed ($code): $reason")))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            isOpen = false
            val error = if (response != null) {
                WebSocketHandshakeException(response.code, response.message, t)
            } else {
                IOException(t.message ?: "Responses WebSocket failed", t)
            }
            if (!opened.isCompleted) opened.completeExceptionally(error)
            offer(Incoming.Failure(error))
        }
    })

    private fun offer(event: Incoming, chars: Int = 0) {
        val wrapped = if (event is Incoming.Event) event.copy(chars = chars) else event
        if (incoming.trySend(wrapped).isFailure) {
            // 入队失败的事件不会被消费，其字符数必须回滚，否则 queuedChars 只增不减误杀后续帧。
            if (chars > 0) queuedChars.addAndGet(-chars.toLong())
            incoming.close(IOException("Responses WebSocket event queue overflow"))
            socket.cancel()
        }
    }

    suspend fun awaitOpen() {
        if (connectTimeoutMs <= 0L) {
            opened.await()
            return
        }
        try {
            withTimeout(connectTimeoutMs) { opened.await() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            socket.cancel()
            coroutineContext.ensureActive()
            throw java.net.SocketTimeoutException("Responses WebSocket handshake timed out after ${connectTimeoutMs}ms")
        } catch (e: Exception) {
            socket.cancel()
            throw e
        }
    }

    fun send(payload: Map<String, Any?>) {
        val text = gson.toJson(payload)
        if (text.length > MAX_FRAME_CHARS) {
            throw com.hulicode.feature.agent.domain.provider.StreamApiException(
                code = "request_too_large",
                message = "请求体过大（超过 ${MAX_FRAME_CHARS / 1024 / 1024}MB），请压缩上下文或减少图片后重试"
            )
        }
        if (!socket.send(text)) {
            throw IOException("Responses WebSocket is not available for sending")
        }
    }

    suspend fun nextEvent(timeoutMs: Long): JsonObject {
        val next = try {
            if (timeoutMs > 0) {
                withTimeout(timeoutMs) { incoming.receive() }
            } else {
                incoming.receive()
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            coroutineContext.ensureActive()
            throw java.net.SocketTimeoutException("Timed out waiting for a Responses WebSocket event")
        } catch (e: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
            throw IOException("Responses WebSocket event channel is closed", e)
        }
        return when (next) {
            is Incoming.Event -> {
                queuedChars.addAndGet(-next.chars.toLong())
                next.value
            }
            is Incoming.Failure -> throw next.error
        }
    }

    fun close() {
        socket.close(1000, "run complete")
        incoming.close()
    }

    fun cancel() {
        socket.cancel()
        incoming.close()
    }
}

internal class WebSocketHandshakeException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null
) : IOException("Responses WebSocket handshake failed with HTTP $statusCode: $message", cause)
