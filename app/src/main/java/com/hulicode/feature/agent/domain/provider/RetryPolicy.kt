package com.hulicode.feature.agent.domain.provider

import com.hulicode.core.net.LocalPolicyException
import com.hulicode.core.net.NetworkStatus
import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import retrofit2.await
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * 参考 opencode 的网络请求重试策略：指数退避，仅针对瞬时故障。
 */
private const val TAG = "RetryPolicy"

// 对应 opencode 的 attempts = 3（最多 2 次重试）→ 提升至 6 次重试以应对不稳定网络
const val MAX_NETWORK_RETRIES = 6

/**
 * 大上下文网关错误（502/504）首阶段原样重发的次数：2。
 * 504 多为瞬时网关拥堵，手动重发同一包常能过；此前恒为 0、第一次
 * 504 就激进裁剪/压缩是误判。先退避原样重试（计入用户次数），连续
 * 失败才抛给上层换更小的包；已瘦身阶段不再原样重试。
 *
 * 这只是「何时触发下一级瘦身」的阶段预算，**不是总重试上限**：瘦身重发
 * 不计入用户次数、压缩级数始终预留；用户在「偏好设置 → 网络」填的值
 * （填 1000 就是 1000、填 0 不自动重发）管普通/原样重试，瘦身五级
 * 用完后以最小包继续用剩余次数重试。仅当上层明确传入阶段预算
 * （见 retryStaircase/streamWithStaircaseRetry 的 gatewayStageRetries）时才生效；
 * 小上下文与非对话调用不传，网关错误同样按用户次数原样重试。
 */
const val GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE = 2

/**
 * 已吐字后断流整请求重发的单独上限：已生成的部分大概率已被服务端计费，
 * 整请求重发等于再生成一遍。未吐字的重试次数完全尊重用户设置（填 1000
 * 就是 1000，不封顶）；但已吐字重发与用户次数取小、最多这么多次，
 * 避免默认 6 次时极端情况下 7 次生成费用。用户填 0/1 时分别不重发/只重发 1 次。
 */
const val POST_CONTENT_RESEND_LIMIT = 2

/** 退后台时已吐字断流重发上限：后台链路被收回/切换更频繁，长回复多次
 * 断流时 2 次很快耗尽整轮中断；前台保持 2 次防重复计费。仍与用户次数取小。 */
const val BACKGROUND_POST_CONTENT_RESEND_LIMIT = 5

/**
 * 本次调用实际允许的重试次数：用户配置的总次数减去本轮已用次数（[alreadyUsedRetries]，
 * 含此前阶段的原样重试；瘦身重发不计入），不设任何额外封顶。仅当上层传入
 * [gatewayStageRetries] 且本次是网关类错误时，再按阶段预算收紧，以便及时触发
 * 下一级瘦身；阶段预算只提前瘦身，不减少总次数。
 */
internal fun effectiveMaxRetries(
    error: Throwable,
    configuredMaxRetries: Int,
    gatewayStageRetries: Int? = null,
    alreadyUsedRetries: Int = 0
): Int {
    val remaining = (configuredMaxRetries.coerceAtLeast(0) - alreadyUsedRetries.coerceAtLeast(0))
        .coerceAtLeast(0)
    return if (gatewayStageRetries != null && isGatewayTimeoutError(error)) {
        min(remaining, gatewayStageRetries.coerceAtLeast(0))
    } else {
        remaining
    }
}

/**
 * 网络重试的指数退避参数：首次重试等 [baseDelayMs]，之后每次翻倍，单次不超过 [maxDelayMs]。
 * 由用户在「偏好设置 → 网络」配置；服务端 `Retry-After` 指定的等待同样以 [maxDelayMs] 为上限（不低于 60 秒）。
 */
data class RetryBackoff(
    val baseDelayMs: Long,
    val maxDelayMs: Long
)

/** 默认退避：首次 1 秒、逐次翻倍、单次最长 10 秒（对应 opencode 的 factor=2, maxDelay=10000）。 */
val DEFAULT_RETRY_BACKOFF = RetryBackoff(baseDelayMs = 1_000L, maxDelayMs = 10_000L)

/**
 * 网络不可用时单次等待恢复的上限；超时后照常重试，交由重试逻辑自行失败。
 * 退后台后网络被系统收回/切换链路（Wi-Fi ⇄ 移动网络、Doze 维护窗口）的
 * 恢复常以分钟计，30 秒上限会让有限的重试次数在断网窗口内被逐个烧掉、
 * 回到前台时轮次已经报错中断；放宽到 2 分钟，等待期间不消耗重试次数。
 */
private const val NETWORK_WAIT_TIMEOUT_MS = 120_000L

/**
 * 每次流式尝试从发起请求到首个有效内容的等待上限，包含等待响应头。
 *
 * OkHttp 的 readTimeout 已设为无限制，首个内容之前由应用层取消请求兜底，
 * 故放宽到 5 分钟以容纳慢启动与长思考模型。
 */
const val FIRST_BYTE_TIMEOUT_MS = 300_000L

/** keepalive 最多顺延首内容截止的次数：总等待不超过 (1 + 本值) × 首字节超时。 */
internal const val MAX_KEEPALIVE_EXTENSIONS = 3

/**
 * 非流式请求单次尝试的超时兜底。全局 OkHttp readTimeout 为 0（流式需要），
 * 非流式 complete 若不另设上限，服务端挂死会让调用方永久等待。
 * [timeoutMs] <= 0 表示用户明确不限制，原样执行。
 */
/** 非流式超时取首字节设置与默认值的较大者；用户设 0（不限制）时保持不限制。 */
fun nonStreamTimeoutMs(firstByteTimeoutMs: Long): Long =
    if (firstByteTimeoutMs <= 0) 0 else max(firstByteTimeoutMs, FIRST_BYTE_TIMEOUT_MS)

/**
 * 非流式请求本地超时：请求已经发出、服务端可能已生成并计费，只是响应没回来。
 * 此时自动重发等于重复生成重复计费（二轮审查），故与连接层超时区分，
 * 重试判定对它一律不重发，交用户决定是否手动重试整轮。
 */
class AmbiguousRequestTimeoutException(timeoutMs: Long) :
    SocketTimeoutException("Request timeout after ${timeoutMs}ms (server may have completed and billed)")

suspend fun <T> withRequestTimeout(timeoutMs: Long, block: suspend () -> T): T {
    if (timeoutMs <= 0) return block()
    return withTimeoutOrNull(timeoutMs) { block() }
        ?: throw AmbiguousRequestTimeoutException(timeoutMs)
}

class FirstContentGuard {
    @Volatile private var close: (() -> Unit)? = null
    @Volatile private var cancelCall: (() -> Unit)? = null
    private var received = false
    private var expired = false
    @Volatile private var closed = false
    internal var timer: Job? = null

    // keepalive 续期：服务端在长思考期间发的 ping/注释行证明连接活着，
    // 应顺延首内容截止而不是被首字节超时误杀；但续期总量封顶（见 MAX_KEEPALIVE_EXTENSIONS），
    // 只发 ping 永不吐字的上游仍会在有限时间内被判超时。
    private var keepaliveScope: CoroutineScope? = null
    private var keepaliveTimeoutMs = 0L
    private var keepaliveExtensions = 0
    private var onKeepaliveExpire: (() -> Unit)? = null

    internal fun attachTimer(
        scope: CoroutineScope,
        timeoutMs: Long,
        onExpire: () -> Unit
    ) {
        synchronized(this) {
            keepaliveScope = scope
            keepaliveTimeoutMs = timeoutMs
            onKeepaliveExpire = onExpire
        }
    }

    /** 收到服务端 keepalive（SSE 注释行 / ping 事件 / 空 data）时顺延首内容截止。 */
    fun keepalive() {
        synchronized(this) {
            if (received || expired || closed) return
            val scope = keepaliveScope ?: return
            if (keepaliveTimeoutMs <= 0) return
            if (keepaliveExtensions >= MAX_KEEPALIVE_EXTENSIONS) return
            keepaliveExtensions++
            timer?.cancel()
            val onExpire = onKeepaliveExpire ?: return
            timer = scope.launch {
                delay(keepaliveTimeoutMs)
                if (expire()) onExpire()
            }
        }
    }

    fun attach(close: () -> Unit) {
        this.close = close
        if (closed) closeBody()
    }

    suspend fun awaitBody(call: retrofit2.Call<okhttp3.ResponseBody>): okhttp3.ResponseBody {
        cancelCall = { call.cancel() }
        if (closed) call.cancel()
        return call.await()
    }

    fun receivedContent() {
        synchronized(this) {
            received = true
            timer?.cancel()
        }
    }

    internal fun expire(): Boolean = synchronized(this) {
        if (received || expired) false else {
            expired = true
            true
        }
    }

    fun closeBody() {
        closed = true
        runCatching { cancelCall?.invoke() }
        runCatching { close?.invoke() }
    }

    /** 流结束（成功/失败）后取消首内容 timer（含 keepalive 替换出的新 timer），
     * 防泄漏的 timer 在成功后触发、把已完成请求误判超时并取消父协程。 */
    fun finish() {
        synchronized(this) {
            closed = true
            timer?.cancel()
            timer = null
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
suspend fun withFirstContentTimeout(
    timeoutMs: Long,
    block: suspend (FirstContentGuard) -> Unit
) {
    val guard = FirstContentGuard()
    val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
    try {
        coroutineScope {
            val attemptJob = coroutineContext[Job]!!
            // 阻塞 readLine 无法靠协程取消唤醒，必须在进入 cancelling 时取消底层 Call。
            val handle = attemptJob.invokeOnCompletion(onCancelling = true, invokeImmediately = true) {
                if (it != null) guard.closeBody()
            }
            val timer = launch(start = CoroutineStart.LAZY) {
                if (timeoutMs <= 0) return@launch
                delay(timeoutMs)
                if (guard.expire()) {
                    timedOut.set(true)
                    attemptJob.cancel(CancellationException("First content timeout"))
                }
            }
            guard.timer = timer
            guard.attachTimer(CoroutineScope(coroutineContext[Job]!!), timeoutMs) {
                timedOut.set(true)
                attemptJob.cancel(CancellationException("First content timeout"))
            }
            timer.start()
            try {
                block(guard)
            } finally {
                timer.cancel()
                guard.finish()
                handle.dispose()
            }
        }
    } catch (e: Throwable) {
        coroutineContext.ensureActive()
        if (timedOut.get()) throw SocketTimeoutException("First content timeout after ${timeoutMs}ms")
        throw e
    }
}

/**
 * 流式响应「数据块间隔」watchdog：相邻两个数据块之间超过 [timeoutMs] 未到达即调用 [close]，
 * 使阻塞中的读取抛出 IOException，交给重试机制处理。
 *
 * 每收到一个数据块调用一次 [touch] 重新计时；流结束（正常或异常）时调用 [cancel]。
 * [timeoutMs] <= 0 表示不限制，此时两个方法均为空操作。
 */
class StreamIdleWatchdog(
    private val scope: CoroutineScope,
    private val timeoutMs: Long,
    private val close: () -> Unit
) {
    private var timer: Job? = null
    @Volatile private var lastTouchElapsedMs: Long = 0L

    fun touch() {
        if (timeoutMs <= 0) return
        lastTouchElapsedMs = android.os.SystemClock.elapsedRealtime()
        timer?.cancel()
        timer = scope.launch {
            delay(timeoutMs)
            // 冻结/深睡解冻宽限：delay 在进程冻结期间不走、解冻瞬间齐爆，
            // 若实际间隔远超 timeout（中间被冻结），先给一档宽限等数据
            // 到达（touch 会取消本计时），避免把本可恢复的流误杀重发烧次数。
            val overshoot = android.os.SystemClock.elapsedRealtime() - lastTouchElapsedMs - timeoutMs
            if (overshoot > FREEZE_OVERSHOOT_THRESHOLD_MS) {
                delay(FREEZE_GRACE_MS)
            }
            runCatching { close() }
        }
    }

    private companion object {
        const val FREEZE_OVERSHOOT_THRESHOLD_MS = 60_000L
        const val FREEZE_GRACE_MS = 45_000L
    }

    fun cancel() {
        timer?.cancel()
        timer = null
    }
}

/** 在当前协程下创建 [StreamIdleWatchdog]；[timeoutMs] <= 0 时创建的实例不做任何事。 */
suspend fun launchStreamIdleWatchdog(timeoutMs: Long, close: () -> Unit): StreamIdleWatchdog =
    // 创建即武装：首行前也计时。此前只在读到行才 touch，用户把首字超时
    // 设 0、空闲超时设非零时，响应头已到首行永不到达会无限挂起。
    StreamIdleWatchdog(CoroutineScope(coroutineContext[Job]!!), timeoutMs, close)
        .also { it.touch() }

private val TRANSIENT_MESSAGES = listOf(
    // OkHttp HTTP/2 流重置（stream was reset: INTERNAL_ERROR / REFUSED_STREAM /
    // GOAWAY）：上游/中间设备掐断单条流，属瞬时故障，退避重发即可；
    // 被包装成非 IOException 时靠文案兜底识别。
    "stream was reset",
    "stream reset",
    "refused_stream",
    "goaway",
    "connection reset",
    "reset by peer",
    "unexpected end of stream",
    // 对话异常中断的常见断流文案：对端/中间设备直接掐断连接或流，
    // 被包装成非 IOException 时靠文案兜底识别（沿 cause 链匹配）。
    "broken pipe",
    "connection closed",
    "connection aborted",
    "connection abort",
    "connection terminated",
    "connection dropped",
    "premature end",
    "premature close",
    "stream closed",
    "stream aborted",
    "stream interrupted",
    "request aborted",
    "load failed",
    "network connection was lost",
    "network request failed",
    "failed to fetch",
    "econnreset",
    "econnrefused",
    "etimedout",
    "socket hang up",
    // 网关/上游裸断流文案：整条错误只有 "Disconnected" 一个词，
    // 此前不在任何词表里，已吐字后被判不可重发整轮直接失败。
    "disconnected"
)

/** 退避 jitter 幅度：在名义等待之上再随机增加至多该比例，避免多请求同一时刻齐步重试。 */
private const val JITTER_FRACTION = 0.25

/**
 * 给名义退避 [delayMillis] 加 jitter：只加不减（随机增加 0~[JITTER_FRACTION] 倍），
 * 故不会早于配置的退避、504 的等待下限或服务端要求重发；结果不超过 [capMillis]
 * （封顶值本身不再上浮）。[randomValue] 取值 [0, 1]，注入固定值即可单测。
 */
private fun jitteredDelayMillis(delayMillis: Long, capMillis: Long, randomValue: Double): Long {
    if (delayMillis <= 0) return delayMillis
    val extra = (delayMillis * JITTER_FRACTION * randomValue.coerceIn(0.0, 1.0)).toLong()
    return min(delayMillis + extra, max(capMillis, delayMillis))
}

/**
 * 第 [retryIndex] 次重试的指数退避等待：[RetryBackoff.baseDelayMs] 乘以 2 的 [retryIndex] 次方，
 * 封顶 [RetryBackoff.maxDelayMs]，再叠加只加不减的 jitter（见 [jitteredDelayMillis]）。
 *
 * @param jitterRandom jitter 的随机源，返回 [0, 1]；测试注入固定值（如 `{ 0.0 }` 表示无 jitter）
 *        即可断言精确等待，生产默认真随机。
 */
fun exponentialDelayMillis(
    retryIndex: Int,
    backoff: RetryBackoff = DEFAULT_RETRY_BACKOFF,
    jitterRandom: () -> Double = { Random.nextDouble() }
): Long {
    val wait = (backoff.baseDelayMs * 2.0.pow(retryIndex)).toLong()
    val nominal = min(wait, backoff.maxDelayMs)
    return jitteredDelayMillis(nominal, backoff.maxDelayMs, jitterRandom())
}

/**
 * 网络不可用时先等待恢复（最长 [NETWORK_WAIT_TIMEOUT_MS]），避免把有限的重试次数消耗在
 * 完全断网的窗口内（如切后台后网络被系统短暂收回）。超时后照常继续，交由重试逻辑自行失败。
 */
private suspend fun awaitNetworkIfOffline() {
    if (NetworkStatus.isOnline) return
    // 退后台时系统收回网络/Doze 的恢复常以分钟计：等待窗口放宽，
    // 否则有限的重试次数会在断网窗口里被逐个烧掉、回前台时轮次已中断。
    // 等待期间不消耗重试次数（attempt 在等待之后才递增）。
    withPermitReleased {
        // 分片等待、档位动态判定：前台开始等、随后退后台自动升级到后台档；
        // 等满一档仍离线就继续等（可被用户取消），不发请求、不烧重试次数——
        // 此前等满 120s/600s 后照常发一次，长断网仍把次数逐个烧完中断。
        // 每片内挂起等 onlineFlow 事件化唤醒，零轮询（此前每 500ms 查一次 isOnline）。
        while (!NetworkStatus.isOnline) {
            val timeoutMs = if (NetworkStatus.wasRecentlyBackgrounded()) {
                BACKGROUND_NETWORK_WAIT_TIMEOUT_MS
            } else {
                NETWORK_WAIT_TIMEOUT_MS
            }
            withTimeoutOrNull(timeoutMs) {
                NetworkStatus.onlineFlow.first { it }
            }
        }
    }
}

/** 退后台断网时单次等待网络恢复的上限（前台为 [NETWORK_WAIT_TIMEOUT_MS]）。 */
private const val BACKGROUND_NETWORK_WAIT_TIMEOUT_MS = 600_000L

/** 退避/等网络期间临时释放并发许可：等待不占名额，排队请求可先行；
 * 等待结束重新排队获取。取消时不重新获取（许可已释放，收尾统一清理）。 */
private suspend fun withPermitReleased(block: suspend () -> Unit) {
    val suspension = coroutineContext[RequestPermitSuspension] ?: run {
        block()
        return
    }
    suspension.release()
    block()
    coroutineContext.ensureActive()
    suspension.reacquire()
}

/**
 * SSE 流中收到的 error 事件，携带错误码用于重试判定。
 *
 * 对齐 Codex CLI 的错误分类：cyber_policy / invalid_request / context_window_exceeded /
 * quota_exceeded / usage_not_included 等为不可重试；server_error / server_is_overloaded 等默认可重试。
 */
class StreamApiException(
    val code: String?,
    message: String,
    val retryAfterMillis: Long? = null
) : Exception(message.ifBlank { code ?: "stream error" })

/**
 * 流内错误码归一：去空白、转小写。Anthropic 的 type 是小写蛇形（`overloaded_error`），
 * Gemini 的 status 是大写蛇形（`RESOURCE_EXHAUSTED`），统一后同一集合即可覆盖两家别名。
 */
internal fun String?.normalizedStreamCode(): String? =
    this?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

/**
 * 流内数字错误码对应的 HTTP 状态码，如 Gemini error.code 的 `"429"`（数字码优先于
 * status 被取到，故光认 `RESOURCE_EXHAUSTED` 认不到它）。
 *
 * 仅认 400..599：该区间外多为各家私有 errcode（如四位数字），无 HTTP 语义，
 * 返回 null 交回「未知码默认可重试」的原有语义，不擅自改变。
 */
internal fun String?.streamStatusCode(): Int? =
    normalizedStreamCode()?.toIntOrNull()?.takeIf { it in 400..599 }

// 对齐 Codex CLI is_retryable()：这些错误码明确不可重试。
// 限流类（rate_limit_* / resource_exhausted）在此列，是让它们优先走多 Key 自动切换；
// 单 Key 无候选时由调用方按限流退避重试。
// 余额/额度类（insufficient_balance / quota_exceeded / insufficient_quota / usage_* 等）
// 同理在此列以优先切 Key；全部 Key 余额不足或单 Key 时由调用方按余额退避重试
// （余额可能恢复、公益站额度可能刷新），不再确定性快速失败。
// 鉴权/权限/计费类直接引用 KeyFailureClassifier 的 KEY_FAILURE_STREAM_CODES，保证
// 「能切 Key 的流内错误」必然先触发切 Key 回调，而不是被判可重试后同 Key 反复重试。
// 服务端瞬时别名 overloaded_error / api_error（Anthropic 529/500）、unavailable /
// deadline_exceeded（Gemini 503/504）不在此列：同 Key 退避重试即可，换 Key 无益。
private val NON_RETRYABLE_STREAM_CODES =
    NON_KEY_DETERMINISTIC_STREAM_CODES + KEY_FAILURE_STREAM_CODES

/**
 * 对话请求重试判定：会话被拦截、请求取消或触发本地体积保护时停止重试。
 * 上下文超限和 thinking 签名错误交给上层恢复，其余错误按用户配置的次数重试。
 */
fun isRetriableConversationError(t: Throwable): Boolean {
    if (t is CancellationException) return false
    // Error（OOM/StackOverflow/LinkageError）重试只会放大内存压力或烧次数，直接上抛。
    if (t is Error) return false
    // 终局错误（如免费模型每日次数超限）：重试只会再次被本地拦截。
    if (t.hasTerminalProviderError()) return false
    // 非流式本地超时结果不确定（可能已计费），绝不自动重发。
    if (t is AmbiguousRequestTimeoutException) return false
    if (isConversationBlocked(t)) return false
    if (isContextOverflowError(t)) return false
    if (t is ThinkingSignatureInvalidException) return false
    // 确定性参数错（多模态未启用 / max_tokens 超上游上限 / 惩罚参数只许 0）：
    // 原样重发必然同样失败，交上层剥图片/压输出上限/关惩罚参数后纠正重发，
    // 不在这里烧用户重试次数。
    if (t.isMultimodalNotEnabledError() || t.maxOutputTokensLimitFromError() != null ||
        t.isUnsupportedPenaltyError() || t.isUnsupportedMaxTokensFieldError()
    ) return false
    if (t is StreamApiException && t.code.normalizedStreamCode() in NON_RETRYABLE_LOCAL_SIZE_CODES) return false
    return true
}

// 本地请求/响应体积保护属于确定性失败，原样重试只会重复失败。
private val NON_RETRYABLE_LOCAL_SIZE_CODES = setOf(
    "request_too_large",
    "response_too_large"
)

/**
 * 对应 opencode 的 isTransientError，并兼容 Android 的网络异常类型。
 *
 * 除传统的 IOException 判定外，还支持 HTTP 状态码感知：
 * - 408（请求超时）、5xx（500/502/503/504 等）→ 可重试（服务端瞬时故障）
 * - 429（限流）、普通 403 与余额/额度类（如 403 insufficient_balance）→ 不走这里，
 *   先交给多 Key 自动切换；无 Key 可切或切完后由调用方按限流/403/余额退避重试
 *   （见 [isRateLimitError]、[Throwable.isForbidden403Error] 与
 *   [Throwable.isBalanceOrQuotaError]）
 * - 其他 4xx → 不重试（客户端错误，重试无意义）
 *
 * 沿 cause 链匹配：断流常被上层包成 IllegalStateException 等非 IOException，
 * 只看顶层会漏判。结构化错误（流内码/HTTP 状态码）优先于文案兜底——包装层
 * 文案里偶然出现断流词、cause 却是 401 时，仍应先走切 Key 而非同 Key 重试。
 */
fun isRetriableNetworkError(t: Throwable): Boolean {
    // 网关 opaque 包装 400（bad_response_status_code）：上游错误体不可读、
    // 不指出具体参数，按网关类瞬时错误退避重发，不按普通 400 快速失败
    // （见 isBadResponseStatusCodeError）；取消/本地策略/证书仍优先否决。
    if (t.isBadResponseStatusCodeError()) {
        var veto: Throwable? = t
        var vetoDepth = 0
        while (veto != null && vetoDepth < MAX_CAUSE_DEPTH) {
            if (veto is CancellationException || veto is AmbiguousRequestTimeoutException ||
                veto is LocalPolicyException || veto is TerminalProviderException ||
                veto is java.security.cert.CertificateException
            ) return false
            veto = veto.cause
            vetoDepth++
        }
        return true
    }
    if (t.hasTerminalProviderError()) return false
    // 第一遍沿 cause 链全扫描：确定性拒绝直接否决（哪怕外层是 503/server_error
    // 这类瞬时包装），结构化瞬时错误先记下、扫完整条链确认无否决才定性。
    // 本地策略确定性拒绝（公网明文、跨源重定向）与证书校验失败原样重试
    // 必然同样失败，不进重试循环；取消与非流式本地超时（可能已计费）同理。
    var structuredRetriable = false
    var cause: Throwable? = t
    var depth = 0
    while (cause != null && depth < MAX_CAUSE_DEPTH) {
        if (cause is CancellationException) return false
        if (cause is AmbiguousRequestTimeoutException) return false
        if (cause is LocalPolicyException) return false
        if (cause is java.security.cert.CertificateException) return false
        if (cause is javax.net.ssl.SSLHandshakeException &&
            cause.cause is java.security.cert.CertificateException
        ) return false
        if (cause is StreamApiException) {
            // 上下文超限需要上层先压缩历史再重试；原样重发只会浪费退避和额度。
            if (isContextOverflowError(cause)) return false
            // 数字码按 HTTP 状态码同等判定（与下方 HttpException 分支一致）：408/5xx 可重试，
            // 其余 4xx（含 401/403/404/429）不走同 Key 网络重试、先走多 Key 切换，
            // 无 Key 可切时 403/429 再由确定性判定放行退避重试。
            val status = cause.code.streamStatusCode()
            if (status != null) {
                if (status == 408 || status >= 500) structuredRetriable = true else return false
            } else {
                val code = cause.code.normalizedStreamCode()
                if (code != null && code in NON_RETRYABLE_STREAM_CODES) return false
                structuredRetriable = true
            }
        }
        // HTTP 状态码感知：408/5xx 视为瞬时故障可重试；429、普通 403 与余额类 403 归多 Key 切换；
        // 1xx 或非 2xx-5xx 的非标准状态码（如代理网关返回 120）也按链路异常重试。
        if (cause is HttpException) {
            val code = cause.code()
            if (code == 408 || code >= 500 || isNonStandardHttpStatus(code)) {
                structuredRetriable = true
            } else {
                return false
            }
        }
        if (cause is EnrichedHttpException) {
            val code = cause.statusCode
            if (code == 408 || code >= 500 || isNonStandardHttpStatus(code)) {
                structuredRetriable = true
            } else {
                return false
            }
        }
        cause = cause.cause
        depth++
    }
    if (structuredRetriable) return true

    // 第二遍沿 cause 链：原生网络异常类型或瞬时断流文案命中即视为可重试。
    cause = t
    depth = 0
    while (cause != null && depth < MAX_CAUSE_DEPTH) {
        // 兼容原生网络异常（含被包装在 cause 里的 IOException 断流）
        if (cause is SocketTimeoutException || cause is InterruptedIOException ||
            cause is java.net.UnknownHostException || cause is java.net.ConnectException ||
            cause is javax.net.ssl.SSLException || cause is IOException) {
            return true
        }
        val message = cause.message?.lowercase()
        if (message != null && TRANSIENT_MESSAGES.any { message.contains(it) }) return true
        cause = cause.cause
        depth++
    }
    return false
}

/**
 * 已吐字后是否仍可整请求重发：仅限真传输层断流，且单独限次
 * （见 [POST_CONTENT_RESEND_LIMIT]，与用户次数取小）。
 *
 * 前台收紧识别：只认连接重置/EOF/流重置/看门狗掐断等明确的传输层形态
 * （SocketException、EOFException、重置文案），泛化 IOException（如解析
 * 失败被包成 IOException、SocketTimeout 停滞）不再放行——那类故障整请求
 * 重发多半同样失败且重复计费。连接建立类失败（Connect/UnknownHost/
 * TLS 握手）发生在吐字之前，吐字后出现说明是包装错位，同样不放行。
 *
 * 退后台放宽：系统收回链路/切换网络时断流形态更杂，泛化 IOException
 * 也可能是真断流；[recentlyBackgrounded]（当前在后台或刚回前台）时
 * 泛化 IOException 放行，保证退后台仍能恢复。网关超时类结构化错误
 * （502/504、bad_response_status_code 透传 5xx）例外放行：思考/正文
 * 已流出一段后网关才掐断是 504 的常见形态，此前一律不重发、整轮直接
 * 报错（用户报「504 不会重试」）；重发仍受已吐字单独限次与用户总次数
 * 双重封顶。其余结构化服务端错误（HTTP 状态码 / 流内 error 事件）、
 * 非流式本地超时（可能已计费）、证书/本地策略拒绝仍不重发。
 *
 * 重发前上层收到 Retrying 事件会清空已展示的正文/思考与累积器
 * （StreamAccumulator.reset / RunStreamState.onRetrying），工具调用在
 * 本轮流结束前不会执行，故重发不会重复正文或重复执行工具。
 */
internal fun isPostContentResendable(
    t: Throwable,
    recentlyBackgrounded: Boolean = NetworkStatus.wasRecentlyBackgrounded()
): Boolean {
    // 网关超时（502/504）已吐字也重发：先扫硬否决（取消/本地超时/
    // 本地策略/证书），无否决即放行，限次在调用方。
    if (isGatewayTimeoutError(t)) {
        var veto: Throwable? = t
        var vetoDepth = 0
        while (veto != null && vetoDepth < MAX_CAUSE_DEPTH) {
            if (veto is CancellationException || veto is AmbiguousRequestTimeoutException ||
                veto is LocalPolicyException ||
                veto is java.security.cert.CertificateException
            ) return false
            veto = veto.cause
            vetoDepth++
        }
        return true
    }
    var cause: Throwable? = t
    var depth = 0
    var transportDisconnect = false
    var genericIoDisconnect = false
    while (cause != null && depth < MAX_CAUSE_DEPTH) {
        when (cause) {
            is CancellationException -> return false
            is AmbiguousRequestTimeoutException -> return false
            is LocalPolicyException -> return false
            is java.security.cert.CertificateException -> return false
            is StreamApiException -> {
                // 流内 error 事件裸报 Disconnected 是网关断流，不是结构化
                // 服务端拒绝：按传输层断流放行重发（仍受已吐字限次）。
                val code = cause.code.normalizedStreamCode()
                if (cause.message?.trim()?.lowercase() == "disconnected" ||
                    code in setOf("disconnected", "connection_disconnected", "stream_disconnected")
                ) {
                    transportDisconnect = true
                } else {
                    return false
                }
            }
            is HttpException -> return false
            is EnrichedHttpException -> return false
            // 连接建立/TLS 握手失败不可能发生在吐字之后：不算传输层断流。
            is ConnectException -> return false
            is UnknownHostException -> return false
            is javax.net.ssl.SSLHandshakeException -> return false
            is java.net.SocketException -> transportDisconnect = true
            is java.io.EOFException -> transportDisconnect = true
            is IOException -> genericIoDisconnect = true
        }
        val message = cause.message?.lowercase()
        if (message != null && message.containsResetMessage()) {
            transportDisconnect = true
        }
        // 流空闲看门狗/首内容守卫掐断响应体时，阻塞读取常只抛 IOException("closed")。
        if (message != null && message.trim() in CLOSED_STREAM_MESSAGES) {
            transportDisconnect = true
        }
        cause = cause.cause
        depth++
    }
    if (transportDisconnect) return true
    return genericIoDisconnect && recentlyBackgrounded
}

/** 响应体被本地关闭时阻塞读取的裸文案（看门狗掐断的典型形态）。 */
private val CLOSED_STREAM_MESSAGES = setOf("closed", "socket closed", "stream closed", "disconnected")

/**
 * 结构化确定性客户端错误：本地策略拒绝、证书校验失败、HTTP/流内 4xx
 * （403/408/429 除外）。这类错误原样重发必然同样失败，无 Key 可切时快速失败，
 * 不按用户重试次数反复烧额度。
 *
 * 普通 403 与余额/额度类例外：公益站 / 上游 WAF / 网关的 403 常是瞬时限流、
 * 风控或线路拒绝（见 [Throwable.isForbidden403Error]），403
 * insufficient_balance 等余额可能恢复、公益站额度可能刷新；两者都先切 Key，
 * 无 Key 可切或全部 Key 都失败时按用户重试次数退避重试（403 与 429 同口径
 * 指数退避、余额至少 5 秒起），不在此快速失败。真权限拒绝也只重试到用户
 * 次数用完为止。流内明确权限码（permission_error 等）仍是确定性错误。
 */
fun isDeterministicClientError(t: Throwable): Boolean {
    // 终局错误快速失败，不进退避重试烧次数。
    if (t.hasTerminalProviderError()) return true
    if (t.isMultimodalNotEnabledError() || t.maxOutputTokensLimitFromError() != null ||
        t.isUnsupportedPenaltyError() || t.isUnsupportedMaxTokensFieldError()
    ) return true
    // 403 响应体明确鉴权/参数错：切完 Key 快速失败，不按普通 403 退避重试。
    if (t.isExplicitNonRetryable403Error()) return true
    // bad_response_status_code 透传的上游 4xx（401/402/404/422 等）与真实
    // 状态码同口径：403/408/429 例外（退避/切 Key），其余确定性快速失败；
    // 上游 400/408/5xx 或未知是网关瞬时错误，不在此列。
    t.badResponseUpstreamStatusCode()?.let { upstream ->
        if (upstream in 400..499 && upstream != 400 && upstream != 403 &&
            upstream != 408 && upstream != 429
        ) return true
    }
    // 网关 opaque 包装 400 不是确定性参数错，按网关类瞬时错误退避重试。
    if (t.isBadResponseStatusCodeError()) return false
    // 先扫硬否决：本地策略/证书、鉴权与参数类流内码、402/403/400 之外的 4xx。
    // cause 链里只要有这类确定性错误，哪怕外层是余额包装也快速失败。
    var current: Throwable? = t
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val hardVeto = when (current) {
            is LocalPolicyException -> true
            is java.security.cert.CertificateException -> true
            is StreamApiException -> {
                val code = current.code.normalizedStreamCode()
                val status = current.code.streamStatusCode()
                code in AUTH_PERMISSION_STREAM_CODES ||
                    code in NON_KEY_DETERMINISTIC_STREAM_CODES ||
                    (status != null && status in 400..499 && status != 408 &&
                        status != 429 && status != 402 && status != 403 && status != 400)
            }
            is EnrichedHttpException -> current.statusCode in 400..499 &&
                current.statusCode != 408 && current.statusCode != 429 &&
                current.statusCode != 402 && current.statusCode != 403 &&
                current.statusCode != 400
            is HttpException -> current.code() in 400..499 &&
                current.code() != 408 && current.code() != 429 &&
                current.code() != 402 && current.code() != 403 &&
                current.code() != 400
            else -> false
        }
        if (hardVeto) return true
        current = current.cause
        depth++
    }
    // 余额/额度类例外：判定本身已做确定性否决，能走到这里的余额错误按退避重试。
    if (t.isBalanceOrQuotaError()) return false
    current = t
    depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        when (current) {
            is LocalPolicyException -> return true
            is java.security.cert.CertificateException -> return true
            is EnrichedHttpException -> {
                val code = current.statusCode
                // 2xx/3xx 以异常形式到达（重定向未跟随/网关改写）原样重发必然同样结果，
                // 不进退避重试烧次数。403 例外：见上方普通 403 退避口径。
                if (code in 200..399) return true
                if (code in 400..499 && code != 403 && code != 408 && code != 429) return true
            }
            is HttpException -> {
                val code = current.code()
                if (code in 200..399) return true
                if (code in 400..499 && code != 403 && code != 408 && code != 429) return true
            }
            is StreamApiException -> {
                val status = current.code.streamStatusCode()
                if (status != null && status in 400..499 &&
                    status != 403 && status != 408 && status != 429
                ) {
                    return true
                }
                val normalized = current.code.normalizedStreamCode()
                if (normalized in NON_RETRYABLE_STREAM_CODES &&
                    normalized !in RATE_LIMIT_STREAM_CODES
                ) return true
            }
        }
        current = current.cause
        depth++
    }
    return false
}

/**
 * 流内限流错误码（对齐各 provider 的 SSE error.code）：含 Gemini 的 `RESOURCE_EXHAUSTED`。
 * 数字码 `"429"` 不在此列，由 [streamStatusCode] 单独判定。`overloaded_error`/`unavailable`
 * 是服务端过载而非限流，不在此列——全部 Key 过载时不应走限流耗尽的退避重开轮换。
 */
private val RATE_LIMIT_STREAM_CODES = setOf(
    "rate_limit_exceeded",
    "rate_limit_error",
    "too_many_requests",
    "resource_exhausted"
)

/** 限流错误文案兜底：HttpException 被 enrich 包成 IllegalStateException 后只能靠消息文本识别。 */
private val RATE_LIMIT_MESSAGES = listOf(
    "rate limit",
    "too many requests",
    "http 429",
    "resource_exhausted"
)

/** 沿 cause 链查找的最大深度，与 [isKeySwitchFailure] 保持一致。 */
private const val MAX_CAUSE_DEPTH = 5

/**
 * 判断失败是否为限流类错误（HTTP 429 / 流内 rate_limit_*、RESOURCE_EXHAUSTED、数字码 "429" / 服务端限流文案）。
 *
 * 429 归多 Key 自动切换处理，故 [isRetriableNetworkError] 对它返回 false；但当没有可切换的
 * Key（单 Key）且尚未吐字时，退避重试才是正确处理——429 是瞬时限流，常带 Retry-After。
 */
fun isRateLimitError(t: Throwable): Boolean {
    // 终局错误不是限流：不走限流退避/切 Key。
    if (t.hasTerminalProviderError()) return false
    // bad_response_status_code 透传的上游 429 就是限流：切 Key / 限流退避，
    // 不能当网关瞬时错误同 Key 原样重发。外层包装 400 不否决它。
    if (t.badResponseUpstreamStatusCode() == 429) return true
    // cause 链里有确定性错误（鉴权/参数/不存在等）时优先否决限流软分类：
    // 外层 rate limit 文案不能把 401/400 带成退避重试。
    var current: Throwable? = t
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val veto = when (current) {
            is StreamApiException -> {
                val code = current.code.normalizedStreamCode()
                val status = current.code.streamStatusCode()
                code in AUTH_PERMISSION_STREAM_CODES ||
                    code in NON_KEY_DETERMINISTIC_STREAM_CODES ||
                    // 402 不豁免：无余额证据的 402 是确定性计费拒绝（单 Key 快速
                    // 失败），不能靠限流文案变成限流退避（多 Key 耗尽重开与单 Key
                    // 口径不一致）；带余额证据的 402 由 isBalanceOrQuotaError 先行分类。
                    (status != null && status in 400..499 && status != 408 &&
                        status != 429 && status != 403)
            }
            is EnrichedHttpException -> current.statusCode in 400..499 &&
                current.statusCode != 408 && current.statusCode != 429 &&
                current.statusCode != 403
            is HttpException -> current.code() in 400..499 &&
                current.code() != 408 && current.code() != 429 &&
                current.code() != 403
            else -> false
        }
        if (veto) return false
        current = current.cause
        depth++
    }
    current = t
    depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        when (current) {
            is EnrichedHttpException -> if (current.statusCode == 429) return true
            is HttpException -> if (current.code() == 429) return true
            is StreamApiException -> if (current.code.normalizedStreamCode() in RATE_LIMIT_STREAM_CODES ||
                current.code.streamStatusCode() == 429
            ) return true
        }
        current = current.cause
        depth++
    }
    val message = t.message?.lowercase() ?: return false
    return RATE_LIMIT_MESSAGES.any { message.contains(it) }
}

/** 重试错误的用户可见类别，用于 UI 展示具体原因（而非笼统的「网络波动」）。 */
enum class RetryErrorKind {
    /** HTTP 429 / 服务端 rate limit 类错误。 */
    RATE_LIMIT,
    /** HTTP 403 拒绝（公益站/WAF/网关瞬时拒绝或权限不足），退避重试中。 */
    FORBIDDEN,
    /** HTTP 503 服务过载（或流式错误码 server_is_overloaded / overloaded）。 */
    SERVER_OVERLOADED,
    /** HTTP 5xx（除 503）等服务端错误。 */
    SERVER_ERROR,
    // HTTP 502/504 网关错误：上游模型服务未在网关时限内响应，常见于长上下文/高思考档。
    GATEWAY_TIMEOUT,
    /** 连接/读取超时（含首字节 watchdog 触发的断流）。 */
    TIMEOUT,
    /** 目标端口无服务，连接被拒绝。 */
    CONNECTION_REFUSED,
    /** DNS 解析失败（域名不存在或网络不可达）。 */
    DNS_FAILED,
    /** 连接建立后被对端/中间设备重置（流中断、unexpected end of stream 等）。 */
    CONNECTION_RESET,
    /** TLS/SSL 握手失败。 */
    SSL_ERROR,
    /** 其它网络层故障。 */
    NETWORK,
    /** 无法归类的其它错误。 */
    UNKNOWN
}

/**
 * 一次重试对应的错误摘要，随 Retrying 事件一路透传到 UI。
 * [statusCode] 为 HTTP 状态码（如 429/500），非 HTTP 错误为 null。
 */
data class RetryErrorInfo(
    val kind: RetryErrorKind,
    val statusCode: Int? = null
)

/** 把触发重试的异常归类为 UI 可展示的错误摘要。 */
fun Throwable.toRetryErrorInfo(): RetryErrorInfo = when {
    // bad_response_status_code 按透传的上游码展示（429 限流/403 拒绝/5xx 服务端），
    // 上游码未知时按网关服务端错误展示，不显示成未知/参数错。
    badResponseUpstreamStatusCode() != null || isBadResponseStatusCodeError() -> {
        when (val upstream = badResponseUpstreamStatusCode()) {
            429 -> RetryErrorInfo(RetryErrorKind.RATE_LIMIT, upstream)
            403 -> RetryErrorInfo(RetryErrorKind.FORBIDDEN, upstream)
            503, 529 -> RetryErrorInfo(RetryErrorKind.SERVER_OVERLOADED, upstream)
            504, 502, 408 -> RetryErrorInfo(RetryErrorKind.GATEWAY_TIMEOUT, upstream)
            null -> RetryErrorInfo(RetryErrorKind.SERVER_ERROR, 400)
            else -> if (upstream >= 500) {
                RetryErrorInfo(RetryErrorKind.SERVER_ERROR, upstream)
            } else {
                RetryErrorInfo(RetryErrorKind.UNKNOWN, upstream)
            }
        }
    }
    this is EnrichedHttpException -> when {
        statusCode == 429 -> RetryErrorInfo(RetryErrorKind.RATE_LIMIT, statusCode)
        statusCode == 403 -> RetryErrorInfo(RetryErrorKind.FORBIDDEN, statusCode)
        statusCode == 503 || statusCode == 529 ->
            RetryErrorInfo(RetryErrorKind.SERVER_OVERLOADED, statusCode)
        statusCode == 504 || statusCode == 502 || statusCode == 408 ->
            RetryErrorInfo(RetryErrorKind.GATEWAY_TIMEOUT, statusCode)
        statusCode >= 500 -> RetryErrorInfo(RetryErrorKind.SERVER_ERROR, statusCode)
        isNonStandardHttpStatus(statusCode) -> RetryErrorInfo(RetryErrorKind.NETWORK, statusCode)
        else -> RetryErrorInfo(RetryErrorKind.UNKNOWN, statusCode)
    }
    this is HttpException -> when {
        code() == 429 -> RetryErrorInfo(RetryErrorKind.RATE_LIMIT, code())
        code() == 403 -> RetryErrorInfo(RetryErrorKind.FORBIDDEN, code())
        // 503 服务不可用 / 529 Anthropic overloaded
        code() == 503 || code() == 529 -> RetryErrorInfo(RetryErrorKind.SERVER_OVERLOADED, code())
        code() == 504 || code() == 502 || code() == 408 -> RetryErrorInfo(RetryErrorKind.GATEWAY_TIMEOUT, code())
        code() >= 500 -> RetryErrorInfo(RetryErrorKind.SERVER_ERROR, code())
        isNonStandardHttpStatus(code()) -> RetryErrorInfo(RetryErrorKind.NETWORK, code())
        else -> RetryErrorInfo(RetryErrorKind.UNKNOWN, code())
    }
    this is StreamApiException -> streamRetryErrorInfo()
    this is SocketTimeoutException || this is InterruptedIOException -> RetryErrorInfo(RetryErrorKind.TIMEOUT)
    this is UnknownHostException -> RetryErrorInfo(RetryErrorKind.DNS_FAILED)
    this is ConnectException -> RetryErrorInfo(RetryErrorKind.CONNECTION_REFUSED)
    // SSLException / ConnectException / UnknownHostException 都是 IOException 子类，必须先于 IOException 匹配
    this is SSLException -> RetryErrorInfo(RetryErrorKind.SSL_ERROR)
    this is IOException -> if (isConnectionReset(this)) {
        RetryErrorInfo(RetryErrorKind.CONNECTION_RESET)
    } else {
        RetryErrorInfo(RetryErrorKind.NETWORK)
    }
    // 被上层包装（IllegalStateException 等）时沿 cause 链找流重置，
    // 避免已吐字断流只显示 UNKNOWN。
    else -> if (hasConnectionResetCause(this)) {
        RetryErrorInfo(RetryErrorKind.CONNECTION_RESET)
    } else {
        RetryErrorInfo(RetryErrorKind.UNKNOWN)
    }
}

/**
 * 流内错误码 → UI 错误摘要：覆盖 Anthropic type（`overloaded_error`/`api_error`/
 * `not_found_error` 等）与 Gemini status（`RESOURCE_EXHAUSTED`/`UNAVAILABLE`/
 * `DEADLINE_EXCEEDED`/`PERMISSION_DENIED` 等）别名；数字码按 HTTP 状态码同等归类，
 * 并把状态码带给 UI（如「速率限制 (429)」）。数字码 403 与 HTTP 403 同归
 * FORBIDDEN；鉴权/未找到类无对应 UI 类别，保持 UNKNOWN。
 */
private fun StreamApiException.streamRetryErrorInfo(): RetryErrorInfo {
    code.streamStatusCode()?.let { status ->
        val kind = when {
            status == 429 -> RetryErrorKind.RATE_LIMIT
            status == 403 -> RetryErrorKind.FORBIDDEN
            status == 503 || status == 529 -> RetryErrorKind.SERVER_OVERLOADED
            status == 504 || status == 502 || status == 408 -> RetryErrorKind.GATEWAY_TIMEOUT
            status >= 500 -> RetryErrorKind.SERVER_ERROR
            else -> RetryErrorKind.UNKNOWN
        }
        return RetryErrorInfo(kind, status)
    }
    if (message?.trim()?.lowercase() == "disconnected" ||
        code.normalizedStreamCode() in setOf("disconnected", "connection_disconnected", "stream_disconnected")
    ) {
        return RetryErrorInfo(RetryErrorKind.CONNECTION_RESET)
    }
    return when (code.normalizedStreamCode()) {
        "rate_limit_exceeded", "rate_limit_error", "too_many_requests",
        "resource_exhausted", "insufficient_quota" -> RetryErrorInfo(RetryErrorKind.RATE_LIMIT)
        "server_is_overloaded", "overloaded", "overloaded_error",
        "unavailable" -> RetryErrorInfo(RetryErrorKind.SERVER_OVERLOADED)
        "deadline_exceeded", "bad_gateway" -> RetryErrorInfo(RetryErrorKind.GATEWAY_TIMEOUT)
        "server_error", "internal_error", "api_error",
        "internal" -> RetryErrorInfo(RetryErrorKind.SERVER_ERROR)
        else -> RetryErrorInfo(RetryErrorKind.UNKNOWN)
    }
}

/** 流被对端/中间设备中断的常见报错文案，命中则归类为 [RetryErrorKind.CONNECTION_RESET]。 */
private val RESET_MESSAGES = listOf(
    // HTTP/2 流重置：OkHttp StreamResetException 文案为
    // "stream was reset: INTERNAL_ERROR"（或 REFUSED_STREAM/CANCEL 等），
    // 此前不命中任何词被归成泛化 NETWORK，UI 只显示笼统网络错误。
    "stream was reset",
    "stream reset",
    "refused_stream",
    "goaway",
    "connection reset",
    "connection was reset",
    "reset by peer",
    "broken pipe",
    "unexpected end of stream",
    "connection closed",
    "connection aborted",
    "connection abort",
    "connection terminated",
    "connection dropped",
    "premature end",
    "premature close",
    "socket hang up",
    "econnreset",
    "stream closed",
    "stream aborted",
    "stream interrupted",
    "request aborted",
    "disconnected"
)

/** "eof" 只按整词命中：子串匹配会把 thereof 等无关文案误判成断流。 */
private val EOF_WORD_REGEX = Regex("""\beof\b""")

private fun String.containsResetMessage(): Boolean =
    RESET_MESSAGES.any { contains(it) } || EOF_WORD_REGEX.containsMatchIn(this)

private fun isConnectionReset(e: IOException): Boolean {
    val message = e.message?.lowercase() ?: return false
    return message.containsResetMessage()
}

/** 沿 cause 链（有界）查找流/连接重置文案，供包装异常归类与友好文案复用。 */
internal fun hasConnectionResetCause(t: Throwable): Boolean {
    var current: Throwable? = t
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val message = current.message?.lowercase()
        if (message != null && message.containsResetMessage()) return true
        current = current.cause
        depth++
    }
    return false
}

private fun isNonStandardHttpStatus(code: Int): Boolean =
    code in 100..199 || code !in 200..599

/**
 * 解析服务端指定的重试等待毫秒数：[HttpException] 取响应头的 `Retry-After`。
 *
 * `Retry-After` 有两种格式：
 * 1. 秒数（如 `"30"`）→ 直接转为毫秒
 * 2. HTTP 日期（如 `"Fri, 29 Jun 2026 10:00:00 GMT"`）→ 计算距当前时间的差值
 *
 * 流内错误则取 [StreamApiException.retryAfterMillis]（上游在 error 事件里给出的等待）。
 * 其余异常或无 `Retry-After` 头部 → 返回 null。解析失败也返回 null（降级到指数退避）。
 * 沿 cause 链查找：enrich 包装后原始 [HttpException] 挂在 cause 上，服务端
 * 指定的等待不能因此丢失（余额/限流退避都以 Retry-After 优先）。
 */
fun extractRetryAfterMillis(t: Throwable): Long? {
    var current: Throwable? = t
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        if (current is StreamApiException) {
            current.retryAfterMillis?.let { return it }
        }
        if (current is HttpException) {
            val header = current.response()?.headers()?.get("Retry-After")
            if (header != null) {
                // 格式 1：纯秒数
                header.toLongOrNull()?.let { seconds ->
                    return seconds * 1000L
                }
                // 格式 2：HTTP 日期（RFC 1123）
                val parsed = runCatching {
                    val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("GMT")
                    }
                    val retryTime = sdf.parse(header)?.time ?: return@runCatching null
                    val delay = retryTime - System.currentTimeMillis()
                    if (delay > 0) delay else null
                }.getOrNull()
                if (parsed != null) return parsed
            }
        }
        current = current.cause
        depth++
    }
    return null
}

// 网关类失败：HTTP 502/504、流内 DEADLINE_EXCEEDED / bad_gateway / 数字码
// 502、504，或网关 opaque 包装 400（bad_response_status_code，上游错误体
// 不可读）。三者同为上游网关/渠道故障，退避下限与大上下文瘦身恢复同样适用；
// 沿 cause 链查找，兼容上层包装过的异常。502/504 只认结构化错误码；
// opaque 包装 400 只认 bad_response_status_code 专属码（见其识别口径），
// 不做泛化消息子串匹配，避免正文里出现 504 数字就误判。
internal fun isGatewayTimeoutError(error: Throwable): Boolean {
    if (error.isBadResponseStatusCodeError()) return true
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val hit = when (current) {
            is HttpException -> current.code() == 502 || current.code() == 504
            // enrich 包装后的顶层是 EnrichedHttpException（cause 才是原
            // HttpException）：cause 链被截断/换层时只看 HttpException 会漏判，
            // 504 退避与大上下文瘦身都触发不了、表现为不重试。
            is EnrichedHttpException -> current.statusCode == 502 || current.statusCode == 504
            is StreamApiException ->
                current.code.normalizedStreamCode() in setOf("deadline_exceeded", "bad_gateway") ||
                    current.code.streamStatusCode() in setOf(502, 504) ||
                    // 大上下文时网关常不回 504、直接裸断流 Disconnected：
                    // 同样走瘦身恢复，不原样重发同一大包反复撞断。
                    current.message?.trim()?.lowercase() == "disconnected" ||
                    current.code.normalizedStreamCode() in
                        setOf("disconnected", "connection_disconnected", "stream_disconnected")
            else -> false
        }
        if (hit) return true
        current = current.cause
        depth++
    }
    return false
}

/**
 * 计算重试等待时间：优先使用服务端 `Retry-After` 指定的延迟，
 * 否则回退到带 jitter 的指数退避 [exponentialDelayMillis]。
 *
 * 对 429（速率限制）尤其重要——尊重服务端要求，避免频繁重试加剧限制；服务端指定的
 * 等待精确遵守、不叠加 jitter。`Retry-After` 的截断上限取 [MAX_RETRY_AFTER_MILLIS]
 * 与 [RetryBackoff.maxDelayMs] 中的较大者：用户调大「最大延迟」后，服务端要求的
 * 长等待会被如实遵守，不会提前重发。
 *
 * @param jitterRandom jitter 随机源，见 [exponentialDelayMillis]；测试注入固定值断言精确等待。
 */
fun retryDelayMillis(
    retryIndex: Int,
    error: Throwable,
    backoff: RetryBackoff = DEFAULT_RETRY_BACKOFF,
    jitterRandom: () -> Double = { Random.nextDouble() }
): Long {
    val serverDelay = extractRetryAfterMillis(error)
        ?.takeIf { it > 0 }
        ?.let { min(it, max(MAX_RETRY_AFTER_MILLIS, backoff.maxDelayMs)) }
    // 502/504 与 opaque 包装 400 是上游网关/渠道故障：立即重发大概率再次撞上同一窗口，退避至少 5 秒起、逐次翻倍（上限 30 秒）。
    // 同时尊重 Retry-After：服务端要求等更久时以服务端为准，要求更短时也不早于 504 的退避下限。
    if (isGatewayTimeoutError(error)) {
        val cap = max(30_000L, backoff.maxDelayMs)
        val nominal = min((5_000L * 2.0.pow(retryIndex)).toLong(), cap)
        return max(jitteredDelayMillis(nominal, cap, jitterRandom()), serverDelay ?: 0L)
    }
    // 余额/额度不足：Retry-After 优先（服务端最清楚额度何时刷新）；没有时
    // 退避至少 5 秒起、逐次翻倍、封顶 60 秒，给余额恢复/额度刷新留窗口，
    // 不按普通网络退避（首次 1 秒）频繁撞同一余额墙。用户调大最大延迟后
    // 封顶随之放宽，与网关退避同口径。
    if (error.isBalanceOrQuotaError()) {
        if (serverDelay != null) return serverDelay
        val cap = max(BALANCE_MAX_DELAY_MILLIS, backoff.maxDelayMs)
        val nominal = min((5_000L * 2.0.pow(retryIndex.coerceAtLeast(0))).toLong(), cap)
        return jitteredDelayMillis(nominal, cap, jitterRandom())
    }
    if (serverDelay != null) return serverDelay
    return exponentialDelayMillis(retryIndex, backoff, jitterRandom)
}

/** Retry-After 等待的默认上限，防止服务端返回过大的值导致无限等待；用户调大最大延迟后以用户值为准。 */
private const val MAX_RETRY_AFTER_MILLIS = 60_000L

/** 余额/额度退避的单次封顶：5 秒起逐次翻倍，单次最长 60 秒（用户调大最大延迟后以用户值为准）。 */
private const val BALANCE_MAX_DELAY_MILLIS = 60_000L

/**
 * 供重试日志使用的错误描述：非 HTTP 错误保持 `类名 message`；[HttpException] 额外读出并附上
 * 上游错误响应体的可读 detail。
 *
 * 此函数会消费 errorBody，而重试日志只在本异常**即将被丢弃**（未达上限、确定会重试）时打印，
 * 故消费无副作用；勿用于仍要向上抛出的异常，否则后续 enrich 将拿不到响应体。
 */
private fun Throwable.describeForRetryLog(): String {
    val base = "${javaClass.simpleName} ${message ?: ""}".trim()
    if (this !is HttpException) return base
    val detail = extractHttpErrorDetail(extractRawErrorBody())
    return if (detail.isBlank()) base else "$base: $detail"
}

/**
 * 在指数退避下重试 [block]（保持原方法名），用于非流式请求。
 *
 * @param onKeyFailure 多 Key 切换回调：在判定为「不可重试」的失败时先调用，入参为
 *        (触发失败, 是否允许重发)。返回 true 表示调用方已切 Key、可重置重试计数并重发；
 *        返回 false（单 Key 无候选、或非 Key 故障）时按原有语义退避重试当前 Key，
 *        次数受 [maxRetries] 约束——限流与普通 403 靠此等过限流/风控窗口、
 *        余额/额度类靠此等余额恢复或额度刷新，全部 Key 鉴权失败则由调用方
 *        在回调内抛终错快速失败。
 *        网络类失败（408/5xx/超时等）不会触发该回调。
 * @param onRetry 重试前回调，参数为 (当前重试次数, 最大重试次数)；用于通知上层"正在重试"。
 *                置于 [block] 之前以保证 `retryStaircase { ... }` 的 trailing lambda 仍绑定到 [block]。
 * @param maxRetries 最大重试次数（不含首次请求），由调用方按「偏好设置 → 网络」传入；0 表示不重试。
 *        这是用户设置的总次数，原样尊重、不另设封顶（填 1000 即最多重试 1000 次）。
 * @param gatewayStageRetries 大上下文网关错误（502/504）本阶段原样重发预算：达到后把错误
 *        抛给上层做下一级瘦身（见 [GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE]）。null 表示
 *        不分阶段，网关错误也按 [maxRetries] 原样重试。阶段预算不减少总次数。
 * @param alreadyUsedRetries 本轮此前阶段已消耗的用户重试次数（原样重试，瘦身重发不计）：
 *        与 [maxRetries] 一起算剩余次数，退避序号与 UI 展示的第几次也从此续数。
 * @param backoff 重试退避参数（首次等待与单次上限），同样来自「偏好设置 → 网络」。
 * @param jitterRandom 退避 jitter 随机源，见 [exponentialDelayMillis]；测试注入固定值断言精确等待。
 */
suspend fun <T> retryStaircase(
    maxRetries: Int = MAX_NETWORK_RETRIES,
    backoff: RetryBackoff = DEFAULT_RETRY_BACKOFF,
    gatewayStageRetries: Int? = null,
    alreadyUsedRetries: Int = 0,
    onKeyFailure: (suspend (Throwable, Boolean) -> Boolean)? = null,
    onRetry: (suspend (attempt: Int, maxRetries: Int, error: RetryErrorInfo) -> Unit)? = null,
    jitterRandom: () -> Double = { Random.nextDouble() },
    block: suspend () -> T
): T {
    var attempt = 0
    while (true) {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            coroutineContext.ensureActive()
            if (!isRetriableConversationError(e)) throw e
            if (!isRetriableNetworkError(e)) {
                if (onKeyFailure?.invoke(e, true) == true) {
                    // Key 切换也是一次重发：计入用户设置的总次数，不重置计数
                    // （此前 attempt=0 让多 Key 轮换可无限放大实际请求数）。
                    val keyEffectiveMax = effectiveMaxRetries(
                        e, maxRetries, gatewayStageRetries, alreadyUsedRetries
                    )
                    if (attempt >= keyEffectiveMax) throw e
                    // 切 Key 后同样退避再重发（尊重 Retry-After/余额/网关口径）：
                    // 此前立即重发，多 Key 轮换会对同一限流窗口连打一串请求。
                    val wait = retryDelayMillis(
                        alreadyUsedRetries.coerceAtLeast(0) + attempt, e, backoff, jitterRandom
                    )
                    attempt++
                    awaitNetworkIfOffline()
                    if (wait > 0) withPermitReleased { delay(wait) }
                    continue
                }
                // 确定性错误（403/408/429 以外的结构化 4xx、本地策略拒绝、证书失败）
                // 无 Key 可切时直接抛错，不按用户次数反复重试；429、普通 403 与
                // 余额/额度类（403 insufficient_balance 等）单 Key 仍走下方退避重试，
                // 无结构化状态码的其余错误仍按用户次数重试（既有设计）。
                if (isDeterministicClientError(e)) throw e
            }
            val effectiveMax = effectiveMaxRetries(e, maxRetries, gatewayStageRetries, alreadyUsedRetries)
            if (attempt >= effectiveMax) throw e
            // 退避序号跨阶段续数：瘦身后不从头等，单次等待仍按退避上限封顶。
            val wait = retryDelayMillis(alreadyUsedRetries.coerceAtLeast(0) + attempt, e, backoff, jitterRandom)
            val totalMax = maxRetries.coerceAtLeast(0)
            val displayAttempt = alreadyUsedRetries.coerceAtLeast(0) + attempt + 1
            FileLogger.w(TAG, "网络请求失败，第 $displayAttempt/$totalMax 次重试（等待 ${wait}ms）: ${e.describeForRetryLog()}")
            onRetry?.invoke(displayAttempt, totalMax, e.toRetryErrorInfo())
            awaitNetworkIfOffline()
            attempt++
            if (wait > 0) withPermitReleased { delay(wait) }
        }
    }
}

/**
 * 流式请求的重试封装（保持原方法名）。
 *
 * @param onKeyFailure 多 Key 切换回调：在判定为「不可重试」的失败时先调用，入参为
 *        (触发失败, 是否允许重发)。仅当本次尝试尚未收到任何内容时才会传入允许重发；
 *        已吐字时仍可能切换（供后续请求用新 Key）但不会重发，避免用户看到重复内容。
 *        返回 false（单 Key 无候选、或非 Key 故障）时按原有语义退避重试当前 Key，
 *        次数受 [maxRetries] 约束（含限流、普通 403 与余额/额度类；已吐字仍
 *        不重发）；全部 Key 鉴权失败由调用方在回调内抛终错快速失败。
 * @param onRetry 重试前回调，参数为 (当前重试次数, 最大重试次数)；用于通知上层"正在重试"。
 *                回调在 delay 之前调用，确保 UI 能立即展示重试状态。声明为 suspend 以便
 *                调用方在其中通过 Flow 的 emit() 推送重试事件。
 * @param attemptOnce 单次流式请求；收到内容后调用 onContent，以判定 Key 切换时是否允许重发。
 * @param maxRetries 最大重试次数（不含首次请求），由调用方按「偏好设置 → 网络」传入；0 表示不重试。
 *        这是用户设置的总次数，原样尊重、不另设封顶（填 1000 即最多重试 1000 次）。
 * @param gatewayStageRetries 大上下文网关错误（502/504）本阶段原样重发预算：达到后把错误
 *        抛给上层做下一级瘦身（见 [GATEWAY_IDENTICAL_RETRIES_PER_SLIM_STAGE]）。null 表示
 *        不分阶段，网关错误也按 [maxRetries] 原样重试。阶段预算不减少总次数。
 * @param alreadyUsedRetries 本轮此前阶段已消耗的用户重试次数（原样重试，瘦身重发不计）：
 *        与 [maxRetries] 一起算剩余次数，退避序号与 UI 展示的第几次也从此续数。
 * @param alreadyUsedPostContentResends 本轮此前阶段已消耗的已吐字断流重发次数：
 *        已吐字限次按整轮计数，管线纠正/瘦身进入新阶段时不清零；与
 *        [POST_CONTENT_RESEND_LIMIT] 比较，总次数仍受 [maxRetries] 封顶。
 * @param onPostContentResend 每次实际发生已吐字重发时回调，供调用方把计数
 *        记回整轮预算（阶段结束/抛错后仍保留）。
 * @param backoff 重试退避参数（首次等待与单次上限），同样来自「偏好设置 → 网络」。
 * @param jitterRandom 退避 jitter 随机源，见 [exponentialDelayMillis]；测试注入固定值断言精确等待。
 */
suspend fun streamWithStaircaseRetry(
    maxRetries: Int = MAX_NETWORK_RETRIES,
    backoff: RetryBackoff = DEFAULT_RETRY_BACKOFF,
    gatewayStageRetries: Int? = null,
    alreadyUsedRetries: Int = 0,
    alreadyUsedPostContentResends: Int = 0,
    onPostContentResend: () -> Unit = {},
    onKeyFailure: (suspend (Throwable, Boolean) -> Boolean)? = null,
    attemptOnce: suspend (onContent: () -> Unit) -> Unit,
    onRetry: (suspend (attempt: Int, maxRetries: Int, error: RetryErrorInfo) -> Unit)? = null,
    jitterRandom: () -> Double = { Random.nextDouble() }
) {
    var attempt = 0
    // 已吐字断流重发单独计数：与用户总次数取小（见 POST_CONTENT_RESEND_LIMIT），
    // 未吐字重试不占这个名额、仍完全按用户次数。计数从本轮此前阶段已用次数
    // 续起，管线纠正/瘦身重发进入新阶段不清零（整轮最多限次）。
    var postContentResends = alreadyUsedPostContentResends.coerceAtLeast(0)
    while (true) {
        var receivedContent = false
        try {
            attemptOnce { receivedContent = true }
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            coroutineContext.ensureActive()
            if (!isRetriableConversationError(e)) throw e
            if (!isRetriableNetworkError(e)) {
                // 已吐字时切 Key 只供后续请求用、绝不重发本请求（结构化错误
                // 不走断流重发）；此处再硬门控，不只靠调用方遵守 canRetry。
                if (onKeyFailure?.invoke(e, !receivedContent) == true && !receivedContent) {
                    // Key 切换计入总次数，不重置（见 retryStaircase 同口径）；
                    // 切后退避再重发，不对同一限流窗口立即连打。
                    val keyEffectiveMax = effectiveMaxRetries(
                        e, maxRetries, gatewayStageRetries, alreadyUsedRetries
                    )
                    if (attempt >= keyEffectiveMax) throw e
                    val wait = retryDelayMillis(
                        alreadyUsedRetries.coerceAtLeast(0) + attempt, e, backoff, jitterRandom
                    )
                    attempt++
                    awaitNetworkIfOffline()
                    if (wait > 0) withPermitReleased { delay(wait) }
                    continue
                }
                if (!receivedContent && isDeterministicClientError(e)) throw e
            }
            // 已吐字后仅真传输层断流可重发（见 isPostContentResendable，前台
            // 收紧、退后台放宽）：链路被收回/切换时流常吐到一半才断，
            // 不重发整轮就直接中断；重发前 Retrying 事件会清空已展示
            // 正文/思考，不会重复展示，工具在本轮流结束前未执行。
            // 网关超时（502/504）已吐字也重发（见 isPostContentResendable），
            // 其余结构化服务端错误已吐字仍不重发。已吐字重发单独限次并与
            // 用户次数取小（已生成部分可能已计费，防多次整请求重发重复计费）；
            // 用户填 0 即不重发、填 1000 已吐字也最多重发 POST_CONTENT_RESEND_LIMIT 次。
            if (receivedContent && !isPostContentResendable(e)) throw e
            val postContentLimit = if (NetworkStatus.wasRecentlyBackgrounded()) {
                BACKGROUND_POST_CONTENT_RESEND_LIMIT
            } else {
                POST_CONTENT_RESEND_LIMIT
            }
            if (receivedContent && postContentResends >= postContentLimit) throw e
            val effectiveMax = effectiveMaxRetries(e, maxRetries, gatewayStageRetries, alreadyUsedRetries)
            if (attempt >= effectiveMax) throw e
            if (receivedContent) {
                postContentResends++
                onPostContentResend()
            }
            // 退避序号跨阶段续数：瘦身后不从头等，单次等待仍按退避上限封顶。
            val wait = retryDelayMillis(alreadyUsedRetries.coerceAtLeast(0) + attempt, e, backoff, jitterRandom)
            val totalMax = maxRetries.coerceAtLeast(0)
            val displayAttempt = alreadyUsedRetries.coerceAtLeast(0) + attempt + 1
            FileLogger.w(TAG, "流式请求失败，第 $displayAttempt/$totalMax 次重试（等待 ${wait}ms）: ${e.describeForRetryLog()}")
            onRetry?.invoke(displayAttempt, totalMax, e.toRetryErrorInfo())
            awaitNetworkIfOffline()
            attempt++
            if (wait > 0) withPermitReleased { delay(wait) }
        }
    }
}
