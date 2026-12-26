package com.hulicode.feature.agent.domain.provider

/**
 * OpenAI 兼容 Chat Completions / Gemini generateContent 的重复惩罚参数；null 表示请求里不发送该字段。
 *
 * 默认 0.3 / 0.2：温和抑制复读，不破坏正常重复引用；重试防循环时可提升到 [RETRY_FREQUENCY_PENALTY] /
 * [RETRY_PRESENCE_PENALTY]。Anthropic 与 OpenAI Responses 没有该参数，适配器不发送。
 */
data class RepetitionPenalty(
    val frequencyPenalty: Float? = DEFAULT_FREQUENCY_PENALTY,
    val presencePenalty: Float? = DEFAULT_PRESENCE_PENALTY
) {
    companion object {
        const val DEFAULT_FREQUENCY_PENALTY = 0.3f
        const val DEFAULT_PRESENCE_PENALTY = 0.2f
        const val RETRY_FREQUENCY_PENALTY = 0.5f
        const val RETRY_PRESENCE_PENALTY = 0.4f

        val DEFAULT = RepetitionPenalty()
        val DISABLED = RepetitionPenalty(frequencyPenalty = null, presencePenalty = null)
    }
}
