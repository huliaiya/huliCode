package com.hulicode.feature.imbridge.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.IncomingMessage
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * 企业微信智能机器人 WebSocket 长连接通道（wss://openws.work.weixin.qq.com，订阅帧鉴权，纯 JSON 文本帧）。
 *
 * 协议完全公开（官方文档），无需公网回调。收 aibot_msg_callback 后交桥接层；
 * 回复走 aibot_respond_msg（透传回调 req_id）；主动推送走 aibot_send_msg。
 *
 * 连接生命周期（rc.30 卡顿/OOM 的根因修复，勿回退）：
 * 此前 connect() 只调 newWebSocket 就立即返回，start() 的 while 循环在成功路径上
 * 没有任何挂起/延迟，于是以忙等速度每秒新建成百上千条 WebSocket：每条都占
 * OkHttp 线程、TLS 缓冲与 socket，旧 socket 又被 ws 字段覆盖、永不关闭，
 * stop() 只能关掉最后一条。表现为全应用卡顿、一直「连接中」、heap 打满 OOM，
 * 删除机器人后也要重启才恢复（泄漏的 socket/线程还在）。
 * 现在每条连接都挂起等待到真正断开（[Connection.closed]）才进入退避重连，
 * 同一时刻至多一条连接；同一机器人服务端也只允许一条长连接、新连接踢旧连接，
 * 高频新建还会触发订阅频率保护并互相踢下线。
 */
class WecomBotChannel(
    private val botId: String,
    private val secret: String,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit,
    private val onMessage: (IncomingMessage) -> Unit
) {
    /** 发送回执：平台对每条 aibot_send_msg/aibot_respond_msg 按 req_id 回 errcode。 */
    private data class Receipt(val errcode: Int, val errmsg: String)

    /** 一次连接尝试的句柄：closed 在断开/失败/订阅被拒/被踢时完成一次。 */
    private class Connection {
        val subscribeReqId: String = UUID.randomUUID().toString()
        val closed = CompletableDeferred<Outcome>()

        /** 订阅回执 errcode=0 的时刻；0 表示尚未订阅成功。 */
        @Volatile var subscribedAtMs: Long = 0L

        /** 最近一次 ping 的 req_id，用于认领心跳回执。 */
        @Volatile var lastPingReqId: String? = null

        /** 本条连接最近一帧时刻（心跳看守用），不与新连接共享。 */
        @Volatile var lastFrameAtMs: Long = System.currentTimeMillis()

        // 待认领的发送回执：req_id -> 等待队列（respond_msg 复用回调
        // req_id，同一 req_id 可能并发多条回复，按 FIFO 认领）。
        private val receiptLock = Any()
        private val pendingReceipts = HashMap<String, ArrayDeque<CompletableDeferred<Receipt>>>()
        private var finished = false

        /** 登记回执等待者；连接已终局返回 null，调用方立即报错不静默。 */
        fun registerReceipt(reqId: String): CompletableDeferred<Receipt>? =
            synchronized(receiptLock) {
                if (finished) {
                    null
                } else {
                    val deferred = CompletableDeferred<Receipt>()
                    pendingReceipts.getOrPut(reqId) { ArrayDeque() }.addLast(deferred)
                    deferred
                }
            }

        fun removeReceipt(reqId: String, deferred: CompletableDeferred<Receipt>) {
            synchronized(receiptLock) {
                val queue = pendingReceipts[reqId] ?: return
                queue.remove(deferred)
                if (queue.isEmpty()) pendingReceipts.remove(reqId)
            }
        }

        /** 回执帧认领最旧等待者；无人等待（已超时放弃）返回 false。 */
        fun completeReceipt(reqId: String, receipt: Receipt): Boolean =
            synchronized(receiptLock) {
                val queue = pendingReceipts[reqId] ?: return false
                val deferred = queue.removeFirstOrNull() ?: return false
                if (queue.isEmpty()) pendingReceipts.remove(reqId)
                deferred.complete(receipt)
                true
            }

        fun finish(outcome: Outcome) {
            val waiters: List<CompletableDeferred<Receipt>>
            synchronized(receiptLock) {
                if (finished) return
                finished = true
                waiters = pendingReceipts.values.flatMap { it.toList() }
                pendingReceipts.clear()
            }
            // 连接终局时所有未收到回执的发送立即失败，不让调用方
            // 干等超时、更不能误报成功。
            waiters.forEach {
                it.completeExceptionally(IOException("企业微信机器人连接已断开：${outcome.detail}"))
            }
            if (!closed.isCompleted) closed.complete(outcome)
        }
    }

    private data class Outcome(
        val detail: String,
        /** 被其他客户端接管（disconnected_event）：立即重连会与对方互踢，须长退避。 */
        val kicked: Boolean = false
    )

    /** 回复目标：回调带来的 chatid/chat_type 与须透传的 req_id。 */
    private data class Target(
        val chatId: String,
        val chatType: Int,
        val reqId: String,
        val atMs: Long
    )

    private val lock = Any()
    private val statusLock = Any()

    @Volatile private var running = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var subscribed = false
    @Volatile private var current: Connection? = null

    // 以下字段只在 lock 内读写。
    private var generation = 0
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    private var lastStatus: Pair<String, String?>? = null

    /** msgid 排重，有界 FIFO：满额淘汰最旧，不整表清空（防刷屏后重复处理）。 */
    private val seen = LinkedHashSet<String>()

    /** userId -> 回复目标，有界：满额淘汰任意旧条目，绝不无界增长。 */
    private val targets = ConcurrentHashMap<String, Target>()

    fun isConnected(): Boolean = running && subscribed && ws != null

    fun start() {
        val gen: Int
        val newScope: CoroutineScope
        synchronized(lock) {
            if (running) return
            running = true
            generation += 1
            gen = generation
            newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
            scope = newScope
        }
        val job = newScope.launch { connectLoop(gen, newScope) }
        synchronized(lock) {
            if (running && generation == gen) {
                loopJob = job
            } else {
                // start 后立刻 stop：新循环还没登记就已被叫停，直接取消。
                job.cancel()
            }
        }
    }

    fun stop() {
        val socket: WebSocket?
        val oldScope: CoroutineScope?
        val connection: Connection?
        synchronized(lock) {
            running = false
            generation += 1
            socket = ws
            ws = null
            subscribed = false
            connection = current
            current = null
            oldScope = scope
            scope = null
            loopJob = null
        }
        // 未收到回执的发送立即失败，不等 socket 回调/回执超时。
        connection?.finish(Outcome("连接已停止"))
        // cancel 立即释放 socket 与读写线程，不等关闭握手：
        // 删除/禁用机器人后必须马上停干净，不依赖重启回收。
        runCatching { socket?.cancel() }
        oldScope?.cancel()
        synchronized(seen) { seen.clear() }
        targets.clear()
        emitStatus("stopped", null)
    }

    private suspend fun connectLoop(gen: Int, loopScope: CoroutineScope) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (running && isCurrent(gen)) {
            emitStatus("connecting", null)
            val connection = Connection()
            val outcome = try {
                connectOnce(gen, loopScope, connection)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                imBoundaryLog("WecomBotChannel", "企业微信机器人连接失败，退避重连", e)
                Outcome((e.message ?: "连接失败").take(200))
            }
            if (!running || !isCurrent(gen)) break
            // 连接稳定存活足够久才重置退避：订阅成功后立刻被踢/断开的
            // 抖动连接不能把退避打回 1 秒形成高频重连与订阅风暴。
            val subscribedAt = connection.subscribedAtMs
            if (subscribedAt > 0L && System.currentTimeMillis() - subscribedAt >= STABLE_CONNECTION_MS) {
                backoffMs = INITIAL_BACKOFF_MS
            }
            emitStatus("error", outcome.detail.take(200))
            val waitMs = if (outcome.kicked) maxOf(backoffMs, MAX_BACKOFF_MS) else backoffMs
            delay(waitMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /**
     * 建立一条连接并挂起到它结束。返回前保证 socket 已关闭、心跳已取消，
     * 调用方随后才可按退避新建下一条——同一时刻至多一条连接。
     */
    private suspend fun connectOnce(
        gen: Int,
        loopScope: CoroutineScope,
        connection: Connection
    ): Outcome {
        connection.lastFrameAtMs = System.currentTimeMillis()
        synchronized(lock) {
            if (!running || generation != gen) throw CancellationException("通道已停止")
            current = connection
            subscribed = false
        }
        val socket = client.newWebSocket(
            Request.Builder().url(WSS_URL).build(),
            listener(gen, connection)
        )
        synchronized(lock) {
            if (running && generation == gen && current === connection) {
                ws = socket
            } else {
                // 建连期间已被 stop/新一代取代：这条 socket 不能留。
                runCatching { socket.cancel() }
                throw CancellationException("通道已停止")
            }
        }
        val heartbeat = loopScope.launch { heartbeatLoop(gen, connection, socket) }
        // 订阅看守：socket 连上但订阅回执迟迟不来（或回执缺 errcode
        // 被当普通帧吞掉）时，此前 ping 回执能把 lastFrame 一直刷新、
        // 连接永远停在「连接中」不重连。超时按订阅失败收尾重连。
        val subscribeWatchdog = loopScope.launch {
            delay(SUBSCRIBE_TIMEOUT_MS)
            if (isLive(gen, connection) && connection.subscribedAtMs == 0L) {
                connection.finish(Outcome("订阅超时，未收到订阅回执，正在重连"))
                runCatching { socket.cancel() }
            }
        }
        try {
            return connection.closed.await()
        } finally {
            heartbeat.cancel()
            subscribeWatchdog.cancel()
            synchronized(lock) {
                if (ws === socket) ws = null
                if (current === connection) {
                    current = null
                    subscribed = false
                }
            }
            runCatching { socket.close(1000, "bye") }
        }
    }

    private fun listener(gen: Int, connection: Connection): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isLive(gen, connection)) {
                    runCatching { webSocket.cancel() }
                    return
                }
                connection.lastFrameAtMs = System.currentTimeMillis()
                val sent = runCatching {
                    webSocket.send(
                        JSONObject()
                            .put("cmd", "aibot_subscribe")
                            .put("headers", JSONObject().put("req_id", connection.subscribeReqId))
                            .put(
                                "body",
                                JSONObject().put("bot_id", botId).put("secret", secret)
                            )
                            .toString()
                    )
                }.onFailure { imBoundaryLog("WecomBotChannel", "企业微信机器人订阅帧发送抛错", it) }
                    .getOrDefault(false)
                if (!sent) connection.finish(Outcome("订阅帧发送失败"))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isLive(gen, connection)) return
                connection.lastFrameAtMs = System.currentTimeMillis()
                if (text.length > IM_BRIDGE_MAX_RESPONSE_BYTES) return
                // 入站处理异常不能打死 OkHttp 读线程，也不能刷状态/日志。
                runCatching { handleFrame(connection, text) }
                    .onFailure { imBoundaryLog("WecomBotChannel", "企业微信机器人帧处理失败", it) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runCatching { response?.close() }
                connection.finish(Outcome((t.message ?: "连接断开").take(200)))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connection.finish(
                    Outcome(
                        if (reason.isNotBlank()) "连接已关闭：${reason.take(120)}"
                        else "连接已关闭（$code）"
                    )
                )
            }
        }

    /** 官方要求每 30 秒发 JSON ping 保活；长时间无任何帧（含 ping 回执）判定半开连接并重连。 */
    private suspend fun heartbeatLoop(gen: Int, connection: Connection, socket: WebSocket) {
        while (running && isLive(gen, connection)) {
            delay(HEARTBEAT_MS)
            if (!running || !isLive(gen, connection)) return
            if (System.currentTimeMillis() - connection.lastFrameAtMs > HEARTBEAT_TIMEOUT_MS) {
                connection.finish(Outcome("心跳超时，正在重连"))
                runCatching { socket.cancel() }
                return
            }
            val reqId = UUID.randomUUID().toString()
            connection.lastPingReqId = reqId
            val sent = socket.send(
                JSONObject()
                    .put("cmd", "ping")
                    .put("headers", JSONObject().put("req_id", reqId))
                    .toString()
            )
            if (!sent) {
                connection.finish(Outcome("心跳发送失败"))
                return
            }
        }
    }

    private fun handleFrame(connection: Connection, text: String) {
        val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
        val reqId = frame.optJSONObject("headers")?.optString("req_id").orEmpty()
        // errcode 必须存在且为数字才算回执：缺字段/字符串形态此前被
        // optInt 默认成 0，订阅与发送都会误报成功。
        val errcode = frame.wecomErrcodeOrNull()

        // 订阅回执：只有 errcode=0 才算连上、才报已连接。
        if (reqId == connection.subscribeReqId) {
            when {
                errcode == null -> connection.finish(
                    Outcome("订阅回执缺少 errcode，正在重连")
                )
                errcode == 0 -> {
                    // 重复订阅回执不重复报已连接、不刷新稳定存活计时。
                    if (connection.subscribedAtMs == 0L) {
                        val stillCurrent = synchronized(lock) {
                            if (running && current === connection) {
                                connection.subscribedAtMs = System.currentTimeMillis()
                                subscribed = true
                                true
                            } else {
                                false
                            }
                        }
                        if (stillCurrent) emitStatus("connected", null)
                    }
                }
                else -> {
                    val errmsg = frame.optString("errmsg").take(160)
                    connection.finish(
                        Outcome("订阅失败（$errcode）${if (errmsg.isNotBlank()) "：$errmsg" else ""}")
                    )
                }
            }
            return
        }
        // 心跳回执：失败/缺 errcode 说明连接已不可用，交给退避重连。
        if (reqId.isNotBlank() && reqId == connection.lastPingReqId) {
            if (errcode == null) {
                connection.finish(Outcome("心跳回执缺少 errcode，正在重连"))
            } else if (errcode != 0) {
                connection.finish(Outcome("心跳失败（$errcode），正在重连"))
            }
            return
        }
        // 发送回执：按 req_id 认领等待者，errcode 非 0 由 sendText
        // 抛给调用方，不再静默吞掉（此前回执帧直接落 else 忽略，
        // 平台拒绝也报发送成功）。
        val cmd = frame.optString("cmd")
        if (errcode != null && reqId.isNotBlank() &&
            cmd != "aibot_msg_callback" && cmd != "aibot_event_callback"
        ) {
            connection.completeReceipt(
                reqId,
                Receipt(errcode, frame.optString("errmsg").take(160))
            )
            return
        }

        when (cmd) {
            "aibot_msg_callback" -> {
                val body = frame.optJSONObject("body") ?: return
                parseMessage(body, reqId)?.let { message ->
                    runCatching { onMessage(message) }
                        .onFailure { imBoundaryLog("WecomBotChannel", "企业微信机器人消息回调失败", it) }
                }
            }
            "aibot_event_callback" -> {
                val body = frame.optJSONObject("body") ?: return
                val eventType = body.optJSONObject("event")?.optString("eventtype")
                    ?: body.optString("eventtype")
                if (eventType == "disconnected_event") {
                    // 同一机器人新连接踢旧连接：本端已被接管，长退避避免互踢。
                    connection.finish(
                        Outcome("连接已被其他客户端接管，稍后重试", kicked = true)
                    )
                }
                // enter_chat 等其余事件忽略即可。
            }
            else -> Unit
        }
    }

    private fun parseMessage(body: JSONObject, reqId: String): IncomingMessage? {
        val msgid = body.optString("msgid")
        if (msgid.isNotBlank()) {
            val duplicate = synchronized(seen) {
                if (!seen.add("wecombot:$msgid")) {
                    true
                } else {
                    while (seen.size > MAX_SEEN_IDS) {
                        val eldest = seen.iterator().next()
                        seen.remove(eldest)
                    }
                    false
                }
            }
            if (duplicate) return null
        }
        val from = body.optJSONObject("from")?.optString("userid").orEmpty()
        val chatid = body.optString("chatid")
        val isGroup = body.optString("chattype") == "group" && chatid.isNotBlank()
        val userId = "wecombot:${if (isGroup) chatid else from}:$from"
        // 先记回复目标再判空文本：非文本消息之后也要能回。
        if (from.isNotBlank() || isGroup) {
            if (!targets.containsKey(userId) && targets.size >= MAX_TARGETS) {
                targets.keys.firstOrNull()?.let { targets.remove(it) }
            }
            targets[userId] = Target(
                chatId = if (isGroup) chatid else from,
                chatType = if (isGroup) 2 else 1,
                reqId = reqId,
                atMs = System.currentTimeMillis()
            )
        }
        val text = body.optJSONObject("text")?.optString("content").orEmpty()
        if (text.isBlank()) return null
        return IncomingMessage(
            kind = ChannelKind.WECOMBOT,
            userId = userId,
            text = text,
            messageId = msgid,
            contextToken = body.optString("aibotid"),
            isBot = from.isNotBlank() && (from == botId || from == body.optString("aibotid"))
        )
    }

    suspend fun sendText(target: String, text: String) {
        // 原子捕获当前连接：发送与回执等待必须落在同一条连接上，
        // 不能 socket 是旧的、回执等在新的上（或反之）。
        val (connection, socket) = synchronized(lock) {
            val conn = current
            val sock = ws
            if (!running || conn == null || sock == null || !subscribed) {
                throw IOException("企业微信机器人未连接")
            }
            conn to sock
        }
        val info = targets[target]
        val respondInWindow = info != null && info.reqId.isNotBlank() &&
            System.currentTimeMillis() - info.atMs < RESPOND_WINDOW_MS
        val sendReqId = if (respondInWindow) info!!.reqId else UUID.randomUUID().toString()
        val payload = if (respondInWindow) {
            // 回复回调：必须透传回调 req_id；respond_msg 只接受 stream 形态，
            // 此前发 text+chatid 且 req_id 用随机值，回复会被平台拒绝。
            JSONObject()
                .put("cmd", "aibot_respond_msg")
                .put("headers", JSONObject().put("req_id", info.reqId))
                .put(
                    "body",
                    JSONObject()
                        .put("msgtype", "stream")
                        .put(
                            "stream",
                            JSONObject()
                                .put("id", UUID.randomUUID().toString())
                                .put("finish", true)
                                .put("content", truncateUtf8(text, MAX_STREAM_CONTENT_BYTES))
                        )
                )
        } else {
            // 主动推送（无回调窗口）：aibot_send_msg + 真实 chatid/chat_type。
            // 此前 chatid 解析认的是从不产生的 wecombot:group:/user: 前缀，
            // 实际永远发给 botId 自己。
            val chatId = info?.chatId?.takeIf { it.isNotBlank() }
                ?: target.substringAfterLast(':').takeIf { it.isNotBlank() }
                ?: throw IOException("企业微信机器人回复目标未知")
            JSONObject()
                .put("cmd", "aibot_send_msg")
                .put("headers", JSONObject().put("req_id", sendReqId))
                .put(
                    "body",
                    JSONObject()
                        .put("chatid", chatId)
                        .put("chat_type", info?.chatType ?: 1)
                        .put("msgtype", "text")
                        .put("text", JSONObject().put("content", text))
                )
        }
        // 先登记回执等待者再发送，避免回执先到无人认领；
        // socket.send 返回 true 只说明入队，不算发送成功——
        // 必须等平台按 req_id 回 errcode=0 才报成功，errcode 非 0、
        // 超时无回执、等待期间断开都抛给调用方，不静默。
        val receiptWaiter = connection.registerReceipt(sendReqId)
            ?: throw IOException("企业微信机器人连接已断开")
        try {
            if (!socket.send(payload.toString())) {
                throw IOException("企业微信机器人发送失败（连接已断开）")
            }
            val receipt = withTimeoutOrNull(SEND_RECEIPT_TIMEOUT_MS) { receiptWaiter.await() }
                ?: throw IOException("企业微信机器人发送超时：未收到平台回执")
            if (receipt.errcode != 0) {
                throw IOException(
                    "企业微信机器人发送失败（${receipt.errcode}）" +
                        if (receipt.errmsg.isNotBlank()) "：${receipt.errmsg}" else ""
                )
            }
        } finally {
            connection.removeReceipt(sendReqId, receiptWaiter)
        }
    }

    /** 状态去重：相同状态不重复上报，避免 StateFlow 高频更新拖卡全 UI。 */
    private fun emitStatus(state: String, detail: String?) {
        synchronized(statusLock) {
            val next = state to detail
            if (lastStatus == next) return
            lastStatus = next
            imIsolateCallback("WecomBotChannel", "企业微信机器人状态回调失败") { onStatus(state, detail) }
        }
    }

    private fun isCurrent(gen: Int): Boolean = synchronized(lock) { generation == gen }

    private fun isLive(gen: Int, connection: Connection): Boolean =
        running && current === connection && isCurrent(gen)

    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val builder = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            // 代理对按一个 4 字节字符整体取舍，不截出孤立代理项。
            val charCount = if (ch.isHighSurrogate() && index + 1 < text.length &&
                text[index + 1].isLowSurrogate()
            ) 2 else 1
            val charBytes = when {
                charCount == 2 -> 4
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                else -> 3
            }
            if (bytes + charBytes > maxBytes) break
            builder.append(text, index, index + charCount)
            bytes += charBytes
            index += charCount
        }
        return builder.toString()
    }

    private companion object {
        const val WSS_URL = "wss://openws.work.weixin.qq.com"
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L

        /** 连接稳定存活达到此时长后断开，重连退避才重置。 */
        const val STABLE_CONNECTION_MS = 60_000L
        const val HEARTBEAT_MS = 30_000L

        /** 订阅回执等待上限：超时按订阅失败重连，不无限停在连接中。 */
        const val SUBSCRIBE_TIMEOUT_MS = 15_000L

        /** 发送回执等待上限：超时未收到 errcode 回执按发送失败抛错。 */
        const val SEND_RECEIPT_TIMEOUT_MS = 15_000L
        const val HEARTBEAT_TIMEOUT_MS = 75_000L

        /** respond_msg 流式回复窗口：官方要求开始后 10 分钟内 finish，留余量。 */
        const val RESPOND_WINDOW_MS = 9 * 60_000L

        /** stream content 上限 20480 UTF-8 字节，留余量。 */
        const val MAX_STREAM_CONTENT_BYTES = 20_000
        const val MAX_SEEN_IDS = 2_000
        const val MAX_TARGETS = 256
    }
}
