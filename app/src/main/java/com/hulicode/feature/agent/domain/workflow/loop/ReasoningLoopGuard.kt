package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopSettings
import com.hulicode.feature.agent.domain.provider.model.ModelContextPolicy
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata

/** 防循环打断的 kind 常量，与 AgentEvent.ReasoningLoopDetected.kind 一致。 */
object LoopKinds {
    const val WATCHDOG = "watchdog"
    const val REASONING_TIMEOUT = "reasoning_timeout"
    const val REASONING_BUDGET = "reasoning_budget"
    const val TOOL_LOOP = "tool_loop"
    const val REASONING_LOOP_ERROR_CODE = "REASONING_LOOP"
    const val TOOL_LOOP_ERROR_CODE = "TOOL_LOOP"
}

/**
 * 单次模型请求的防循环运行配置。由设置与本次请求的思考档位、模型窗口解析而来。
 *
 * - [maxReasoningDurationMs]：单轮思考最长时长，按档位默认（最高档 10 分钟），受 30 分钟绝对上限约束；
 * - [maxReasoningTokens]：单轮思考 token 上限，默认取输出窗口与上下文一半的较小值，受 65536 绝对上限约束；
 * - [watchdogWarnMs] / [watchdogAbortMs]：无进展看门狗预警与打断阈值（默认 90s / 180s）。
 */
data class LoopGuardConfig(
    val detector: StreamLoopConfig = StreamLoopConfig(),
    val watchdogWarnMs: Long = ReasoningLoopDefaults.DEFAULT_WATCHDOG_WARN_MS,
    val watchdogAbortMs: Long = ReasoningLoopDefaults.DEFAULT_WATCHDOG_ABORT_MS,
    val maxReasoningDurationMs: Long = ReasoningLoopDefaults.defaultReasoningDurationMs(null),
    val maxReasoningTokens: Int = 16_384,
    val toolLoop: ToolLoopConfig = ToolLoopConfig()
) {
    init {
        require(watchdogWarnMs > 0) { "watchdogWarnMs 必须大于 0" }
        require(watchdogAbortMs >= watchdogWarnMs) { "watchdogAbortMs 不能小于 watchdogWarnMs" }
        require(maxReasoningDurationMs > 0) { "maxReasoningDurationMs 必须大于 0" }
        require(maxReasoningTokens > 0) { "maxReasoningTokens 必须大于 0" }
    }

    companion object {
        fun resolve(
            settings: ReasoningLoopSettings,
            effort: String?,
            metadata: ModelMetadata?
        ): LoopGuardConfig {
            val defaultDuration = ReasoningLoopDefaults.defaultReasoningDurationMs(effort)
            val configuredDuration = settings.maxReasoningDurationSec
                .takeIf { it > 0 }
                ?.let { it * 1_000L }
                ?: defaultDuration
            val durationMs = configuredDuration.coerceIn(
                ReasoningLoopDefaults.MIN_DURATION_MS,
                ReasoningLoopDefaults.ABSOLUTE_MAX_DURATION_MS
            )

            val contextTokens = metadata?.contextTokens?.takeIf { it > 0 }
                ?: ModelContextPolicy.DEFAULT_CONTEXT_TOKENS
            val outputWindow = metadata?.outputTokens?.takeIf { it > 0 }
                ?: if (metadata != null) {
                    ModelContextPolicy.outputReserveTokens(metadata)
                } else {
                    (contextTokens / 10).coerceIn(1_024, 8_192)
                }
            val autoTokens = minOf(outputWindow, contextTokens / 2)
            val configuredTokens = settings.maxReasoningTokens.takeIf { it > 0 } ?: autoTokens
            val maxTokens = configuredTokens.coerceIn(
                ReasoningLoopDefaults.MIN_REASONING_TOKENS,
                ReasoningLoopDefaults.ABSOLUTE_MAX_REASONING_TOKENS
            )

            return LoopGuardConfig(
                maxReasoningDurationMs = durationMs,
                maxReasoningTokens = maxTokens,
                toolLoop = ToolLoopConfig(
                    repeatLimit = settings.toolLoopRepeatLimit.coerceIn(
                        ReasoningLoopDefaults.MIN_TOOL_LOOP_REPEAT_LIMIT,
                        ReasoningLoopDefaults.MAX_TOOL_LOOP_REPEAT_LIMIT
                    )
                )
            )
        }
    }
}

/** 一次防循环打断的结果。 */
data class LoopAbort(
    val kind: String,
    val excerpt: String,
    val elapsedMs: Long,
    val reasoningTokens: Int,
    val trimReasoningRaw: Long? = null,
    val trimTextRaw: Long? = null,
    val channel: LoopChannel? = null
)

/**
 * 流式请求的防循环运行时：串联 [StreamLoopDetector]（内容重复）、无进展看门狗与单轮思考双上限。
 *
 * 纯 Kotlin，时间由调用方按参数传入（便于单测）；思考 token 用 [ModelContextPolicy.estimateTextTokens]
 * 在流式阶段实时估算（上游 usage 要流结束才返回，无法用于中途打断）。
 */
class ReasoningLoopGuard(
    private val config: LoopGuardConfig,
    private val callStartElapsedMs: Long = 0L
) {
    private val detector = StreamLoopDetector(config.detector)
    private var reasoningStartedAtMs: Long? = null
    private var lastProgressAtMs: Long? = null
    private var watchdogWarned = false
    private var aborted = false

    /** 辅助模型判定正常后置位：本请求剩余流不再做重复检测与看门狗打断（时长/token 硬上限仍生效）。 */
    private var detectionSuppressed = false

    var reasoningTokens: Int = 0
        private set

    fun onRequestStarted(nowMs: Long) {
        if (reasoningStartedAtMs == null) {
            lastProgressAtMs = nowMs
        }
    }

    /** 处理一段思考增量；命中循环/双上限/看门狗时返回打断信息。 */
    fun onReasoningDelta(delta: String, nowMs: Long): LoopAbort? {
        if (aborted || delta.isEmpty()) return null
        if (reasoningStartedAtMs == null) {
            reasoningStartedAtMs = nowMs
            lastProgressAtMs = nowMs
        }
        val update = detector.onReasoningDelta(delta)
        reasoningTokens += ModelContextPolicy.estimateTextTokens(delta)
        if (update.novelInfo) {
            lastProgressAtMs = nowMs
            watchdogWarned = false
        }
        if (!detectionSuppressed) {
            update.detection?.let { detection ->
                aborted = true
                return LoopAbort(
                    kind = detection.kind,
                    excerpt = detection.excerpt,
                    elapsedMs = elapsedMs(nowMs),
                    reasoningTokens = reasoningTokens,
                    trimReasoningRaw = detection.trimRawLength,
                    channel = LoopChannel.REASONING
                )
            }
        }
        checkHardLimits(nowMs)?.let { abort ->
            aborted = true
            return abort
        }
        return null
    }

    /** 处理一段正文增量；正文出现即视为有进展，并独立检测正文复读。 */
    fun onTextDelta(delta: String, nowMs: Long): LoopAbort? {
        if (aborted || delta.isEmpty()) return null
        val update = detector.onTextDelta(delta)
        lastProgressAtMs = nowMs
        watchdogWarned = false
        if (!detectionSuppressed) {
            update.detection?.let { detection ->
                aborted = true
                return LoopAbort(
                    kind = detection.kind,
                    excerpt = detection.excerpt,
                    elapsedMs = elapsedMs(nowMs),
                    reasoningTokens = reasoningTokens,
                    trimTextRaw = detection.trimRawLength,
                    channel = LoopChannel.TEXT
                )
            }
        }
        return null
    }

    /** 辅助模型判定为正常后调用：继续原流，本请求内不再重复触发检测。 */
    fun suppressDetection() {
        detectionSuppressed = true
        watchdogWarned = true
    }

    fun onToolCallDeclared(nowMs: Long) {
        if (aborted) return
        lastProgressAtMs = nowMs
        watchdogWarned = false
    }

    /**
     * 无进展看门狗预警：达到 90 秒且尚未到打断阈值时返回一次 true（同一段停滞只预警一次）。
     * 调用方负责写日志/上报；真正的打断由 [onReasoningDelta] 返回 `kind="watchdog"`。
     */
    fun takeWatchdogWarning(nowMs: Long): Boolean {
        if (aborted) return false
        val start = reasoningStartedAtMs ?: return false
        if (watchdogWarned) return false
        val lastProgress = lastProgressAtMs ?: start
        val stalled = nowMs - lastProgress
        if (stalled >= config.watchdogWarnMs && stalled < config.watchdogAbortMs) {
            watchdogWarned = true
            return true
        }
        return false
    }

    /** 网络重试 / 换 Key 后重放：清空检测窗口与本轮思考计数。 */
    fun resetForRetry() {
        detector.reset()
        reasoningStartedAtMs = null
        lastProgressAtMs = null
        watchdogWarned = false
        aborted = false
        detectionSuppressed = false
        reasoningTokens = 0
    }

    /** 从发起请求到当前的总耗时。 */
    fun elapsedMs(nowMs: Long): Long = (nowMs - callStartElapsedMs).coerceAtLeast(0L)

    private fun checkHardLimits(nowMs: Long): LoopAbort? {
        val start = reasoningStartedAtMs ?: return null
        val elapsed = nowMs - start
        if (elapsed >= config.maxReasoningDurationMs) {
            return LoopAbort(
                kind = LoopKinds.REASONING_TIMEOUT,
                excerpt = "思考超过单轮时长上限（${config.maxReasoningDurationMs / 1000}s）",
                elapsedMs = elapsedMs(nowMs),
                reasoningTokens = reasoningTokens
            )
        }
        if (reasoningTokens >= config.maxReasoningTokens) {
            return LoopAbort(
                kind = LoopKinds.REASONING_BUDGET,
                excerpt = "思考 token 达到上限（${config.maxReasoningTokens}）",
                elapsedMs = elapsedMs(nowMs),
                reasoningTokens = reasoningTokens
            )
        }
        if (detectionSuppressed) return null
        val lastProgress = lastProgressAtMs ?: start
        val stalled = nowMs - lastProgress
        if (stalled >= config.watchdogAbortMs) {
            return LoopAbort(
                kind = LoopKinds.WATCHDOG,
                excerpt = "思考持续输出但 ${stalled / 1000}s 无工具调用/正文/信息量增长",
                elapsedMs = elapsedMs(nowMs),
                reasoningTokens = reasoningTokens
            )
        }
        return null
    }
}
