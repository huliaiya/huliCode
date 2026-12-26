package com.hulicode.feature.agent.domain.preferences

import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty

/** 重复思考检测方式。 */
enum class LoopDetectionMode {
    /** 仅本地规则判定，命中后自动重试（不结束对话），超限才停。 */
    LOCAL_ONLY,
    /** 本地疑似后先发辅助模型确认（默认）；未选辅助模型时回退本地规则。 */
    LOCAL_WITH_JUDGE,
    /** 本地只做疑似触发，一律由辅助模型定性；未选辅助模型时回退本地规则。 */
    JUDGE_ONLY;

    companion object {
        fun fromStorage(value: String?): LoopDetectionMode =
            entries.firstOrNull { it.name == value } ?: LOCAL_WITH_JUDGE
    }
}

/**
 * 防循环相关偏好（深度思考设置：检测开关/方式/辅助模型、单轮思考双上限、工具重复阈值、重复惩罚）。
 * 由 settings 侧 DataStore 仓储实现并绑定。
 *
 * 各项含义：
 * - [maxReasoningDurationSec]：单轮思考最长时长（秒）；0 表示按思考档位默认（最高档 10 分钟），
 *   非 0 时仍需受 [ReasoningLoopDefaults.ABSOLUTE_MAX_DURATION_SEC]（30 分钟）硬上限约束。
 * - [maxReasoningTokens]：单轮思考 token 上限；0 表示按模型默认（输出上限与上下文一半取小），
 *   非 0 时仍需受 [ReasoningLoopDefaults.ABSOLUTE_MAX_REASONING_TOKENS]（65536）硬上限约束。
 * - [toolLoopRepeatLimit]：同一工具相同参数连续出现多少次判定工具循环（默认 3，范围 2..10）。
 * - [frequencyPenalty] / [presencePenalty]：OpenAI 兼容 Chat Completions 与支持该参数的 Gemini 默认值；
 *   null 表示不发送（跳过）。
 */
data class ReasoningLoopSettings(
    /** 重复思考检测总开关；关了完全不检测、不打断。 */
    val detectionEnabled: Boolean = false,
    val detectionMode: LoopDetectionMode = LoopDetectionMode.LOCAL_WITH_JUDGE,
    /** 辅助判定模型引用（供应商 id + 模型 id）；任一为空表示未选，回退本地规则。 */
    val judgeProviderId: String = "",
    val judgeModel: String = "",
    val maxReasoningDurationSec: Int = 0,
    val maxReasoningTokens: Int = 0,
    val toolLoopRepeatLimit: Int = ReasoningLoopDefaults.DEFAULT_TOOL_LOOP_REPEAT_LIMIT,
    val frequencyPenalty: Float? = RepetitionPenalty.DEFAULT_FREQUENCY_PENALTY,
    val presencePenalty: Float? = RepetitionPenalty.DEFAULT_PRESENCE_PENALTY
)

/** 防循环默认值、合法范围与绝对硬上限；代码与设置说明共用同一组常量。 */
object ReasoningLoopDefaults {
    /** 单轮思考最长时长的绝对上限：30 分钟（用户可以在设置里调大，但不会超过该值）。 */
    const val ABSOLUTE_MAX_DURATION_SEC: Int = 30 * 60
    const val ABSOLUTE_MAX_DURATION_MS: Long = ABSOLUTE_MAX_DURATION_SEC * 1_000L

    /** 设置里自定义的单轮思考时长最小值（秒）。 */
    const val MIN_CUSTOM_DURATION_SEC: Int = 10
    const val MIN_DURATION_MS: Long = MIN_CUSTOM_DURATION_SEC * 1_000L

    /** 单轮思考 token 上限的绝对上限。 */
    const val ABSOLUTE_MAX_REASONING_TOKENS: Int = 65_536
    const val MIN_REASONING_TOKENS: Int = 256

    /** 无进展看门狗：持续思考但无工具/正文/信息量增长时，90 秒预警，180 秒打断。 */
    const val DEFAULT_WATCHDOG_WARN_MS: Long = 90_000L
    const val DEFAULT_WATCHDOG_ABORT_MS: Long = 180_000L

    /** 同一工具相同参数连续次数阈值。 */
    const val DEFAULT_TOOL_LOOP_REPEAT_LIMIT: Int = 3
    const val MIN_TOOL_LOOP_REPEAT_LIMIT: Int = 2
    const val MAX_TOOL_LOOP_REPEAT_LIMIT: Int = 10

    /** 同一轮确认循环后最多自动重试次数；超限才停并提示。 */
    const val MAX_AUTO_RETRIES_PER_TURN: Int = 2

    /** 辅助模型判定超时（毫秒）。 */
    const val JUDGE_TIMEOUT_MS: Long = 30_000L

    /** 两工具来回横跳判定所需的完整往返轮数（A→B→A→B→A→B 为 3 轮）。 */
    const val DEFAULT_TOOL_LOOP_ALTERNATE_CYCLES: Int = 3

    /**
     * 按思考档位的默认单轮时长：最低档 2 分钟，逐档递增，最高档 10 分钟；未设档位 5 分钟。
     */
    fun defaultReasoningDurationMs(effort: String?): Long = when (ReasoningEffort.fromApiValue(effort)) {
        ReasoningEffort.NONE,
        ReasoningEffort.MINIMAL,
        ReasoningEffort.LOW -> 120_000L
        ReasoningEffort.MEDIUM -> 240_000L
        ReasoningEffort.HIGH -> 360_000L
        ReasoningEffort.XHIGH -> 480_000L
        ReasoningEffort.MAX -> 600_000L
        null -> 300_000L
    }
}

/** agent 运行时读取防循环偏好的端口；settings 仓储实现并在 [com.hulicode.feature.settings.di.SettingsPortsModule] 绑定。 */
interface ReasoningLoopPreferences {
    suspend fun reasoningLoopSettings(): ReasoningLoopSettings

    companion object {
        val Default: ReasoningLoopPreferences = object : ReasoningLoopPreferences {
            override suspend fun reasoningLoopSettings(): ReasoningLoopSettings = ReasoningLoopSettings()
        }
    }
}
