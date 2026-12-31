package com.hulicode.feature.agent.domain.provider

/**
 * OpenAI 兼容 Chat Completions / Gemini generateContent 的重复惩罚参数；null 表示请求里不发送该字段。
 *
 * 出厂默认不发送（两字段均为 null）：常驻 penalty 会系统性压低代码中高频重复的标识符、关键字与
 * 路径的概率，对代码生成是净负收益。仅用户在设置里显式填写时才下发；确认循环后的重试仍可临时
 * 提升到 [RETRY_FREQUENCY_PENALTY] / [RETRY_PRESENCE_PENALTY]（见 LoopRetryPolicy）。
 * Anthropic 与 OpenAI Responses 没有该参数，适配器不发送。
 */
data class RepetitionPenalty(
    val frequencyPenalty: Float? = null,
    val presencePenalty: Float? = null
) {
    companion object {
        /**
         * 旧出厂默认值（0.3 / 0.2），仅供存量设置的一次性迁移识别「落盘的默认组合」，
         * 不再作为任何请求的默认值下发。
         */
        const val DEFAULT_FREQUENCY_PENALTY = 0.3f
        const val DEFAULT_PRESENCE_PENALTY = 0.2f
        const val RETRY_FREQUENCY_PENALTY = 0.5f
        const val RETRY_PRESENCE_PENALTY = 0.4f

        val DEFAULT = RepetitionPenalty()
        val DISABLED = RepetitionPenalty(frequencyPenalty = null, presencePenalty = null)
    }
}
