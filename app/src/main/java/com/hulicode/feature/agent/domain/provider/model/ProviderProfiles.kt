package com.hulicode.feature.agent.domain.provider.model

/** 厂商私有的思考开关方言；NONE 表示不额外注入思考字段。 */
enum class ProviderThinkingStyle { NONE, ZHIPU_BODY, ARK_BODY, DASHSCOPE_BODY }

data class ProviderModelPreset(val model: String, val label: String)

data class ProviderProfile(
    val id: String,
    val displayName: String,
    val type: ProviderType,
    val baseUrl: String,
    val thinkingStyle: ProviderThinkingStyle = ProviderThinkingStyle.NONE,
    val presets: List<ProviderModelPreset>
)

/** 档案层算出的请求体思考字段；字段名与取值只在这里定义。 */
internal data class ProviderThinkingBody(
    val thinking: Map<String, String>? = null,
    val enableThinking: Boolean? = null
)

object ProviderProfiles {
    val all: List<ProviderProfile> = listOf(
        ProviderProfile(
            id = "zhipu",
            displayName = "智谱 GLM",
            type = ProviderType.OPENAI,
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            thinkingStyle = ProviderThinkingStyle.ZHIPU_BODY,
            presets = listOf(
                ProviderModelPreset("glm-5.4", "GLM-5.4（旗舰）"),
                ProviderModelPreset("glm-5.3", "GLM-5.3"),
                ProviderModelPreset("glm-5.3-flash", "GLM-5.3-Flash（轻量高速）"),
                ProviderModelPreset("glm-4.6", "GLM-4.6（经典）")
            )
        ),
        ProviderProfile(
            id = "deepseek",
            displayName = "DeepSeek（深度求索）",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.deepseek.com/v1",
            presets = listOf(
                ProviderModelPreset("deepseek-flash", "DeepSeek-V4.1-Flash（快速）"),
                ProviderModelPreset("deepseek-v4-pro", "DeepSeek-V4-Pro（旗舰）")
            )
        ),
        ProviderProfile(
            id = "volces-ark",
            displayName = "豆包（火山方舟）",
            type = ProviderType.OPENAI,
            baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            thinkingStyle = ProviderThinkingStyle.ARK_BODY,
            presets = listOf(
                ProviderModelPreset("doubao-seed-evolving", "豆包 Seed Evolving（Coding/Agent）"),
                ProviderModelPreset("doubao-seed-2-1-pro-260915", "豆包 Seed 2.1 Pro"),
                ProviderModelPreset("doubao-seed-2-1-turbo-260628", "豆包 Seed 2.1 Turbo"),
                ProviderModelPreset("doubao-seed-2-1-lite-260915", "豆包 Seed 2.1 Lite")
            )
        ),
        ProviderProfile(
            id = "dashscope",
            displayName = "通义千问（DashScope）",
            type = ProviderType.OPENAI,
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            thinkingStyle = ProviderThinkingStyle.DASHSCOPE_BODY,
            presets = listOf(
                ProviderModelPreset("qwen3.8-max", "通义千问 3.8 Max（旗舰）"),
                ProviderModelPreset("qwen3.8-flash", "通义千问 3.8 Flash（快速）"),
                ProviderModelPreset("qwen3.7-plus", "通义千问 3.7 Plus（均衡）"),
                ProviderModelPreset("qwen-plus", "通义千问 Plus（通用）")
            )
        ),
        ProviderProfile(
            id = "moonshot",
            displayName = "Kimi（月之暗面）",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.moonshot.cn/v1",
            presets = listOf(
                ProviderModelPreset("kimi-k3.1-pro", "Kimi K3.1 Pro（旗舰）"),
                ProviderModelPreset("kimi-k3.1-pro-highspeed", "Kimi K3.1 Pro 高速版"),
                ProviderModelPreset("kimi-k3", "Kimi K3（上一代旗舰）")
            )
        ),
        ProviderProfile(
            id = "minimax",
            displayName = "MiniMax 开放平台",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.minimaxi.com/v1",
            presets = listOf(
                ProviderModelPreset("MiniMax-M4", "MiniMax M4（旗舰）"),
                ProviderModelPreset("MiniMax-M4-Highspeed", "MiniMax M4 高速版"),
                ProviderModelPreset("MiniMax-M3.1-Flash", "MiniMax M3.1 Flash（轻量）"),
                ProviderModelPreset("MiniMax-M3", "MiniMax M3")
            )
        ),
        ProviderProfile(
            id = "siliconflow",
            displayName = "硅基流动",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.siliconflow.cn/v1",
            presets = listOf(
                ProviderModelPreset("deepseek-ai/DeepSeek-V4.1-Flash", "DeepSeek V4.1 Flash"),
                ProviderModelPreset("deepseek-ai/DeepSeek-V4-Pro", "DeepSeek V4 Pro"),
                ProviderModelPreset("zai-org/GLM-5.3", "GLM-5.3"),
                ProviderModelPreset("Qwen/Qwen3.8-27B", "Qwen3.8 27B")
            )
        ),
        ProviderProfile(
            id = "openrouter",
            displayName = "OpenRouter",
            type = ProviderType.OPENAI,
            baseUrl = "https://openrouter.ai/api/v1",
            presets = listOf(
                ProviderModelPreset("deepseek/deepseek-v4.1-flash-1017", "DeepSeek V4.1 Flash"),
                ProviderModelPreset("anthropic/claude-opus-5.5", "Claude Opus 5.5"),
                ProviderModelPreset("openai/gpt-6-luna", "GPT-6 Luna"),
                ProviderModelPreset("google/gemini-4-neon", "Gemini 4 Neon")
            )
        )
    )

    private val index: Map<String, ProviderProfile> = all.associateBy { it.id }

    fun byId(id: String?): ProviderProfile? = id?.trim()?.takeIf { it.isNotEmpty() }?.let { index[it] }

    /**
     * 按厂商方言计算开启思考时应注入的请求体字段。
     * ZHIPU_BODY / ARK_BODY 对支持的模型注入 `thinking.type=enabled`；
     * DASHSCOPE_BODY 对 qwen3 思考系列注入 `enable_thinking=true`。关闭思考由适配器侧的关闭开关优先处理。
     */
    internal fun thinkingBody(style: ProviderThinkingStyle, model: String): ProviderThinkingBody? {
        val id = normalizedModelId(model)
        if (id.isEmpty()) return null
        return when (style) {
            ProviderThinkingStyle.NONE -> null
            ProviderThinkingStyle.ZHIPU_BODY ->
                if (supportsGlmThinking(id)) ProviderThinkingBody(thinking = ENABLED_THINKING) else null
            ProviderThinkingStyle.ARK_BODY ->
                if (DOUBAO_SEED_THINKING.matches(id)) ProviderThinkingBody(thinking = ENABLED_THINKING) else null
            ProviderThinkingStyle.DASHSCOPE_BODY ->
                if (supportsQwenThinking(id)) ProviderThinkingBody(enableThinking = true) else null
        }
    }

    private val ENABLED_THINKING = mapOf("type" to "enabled")

    private val GLM_VERSION = Regex("""glm-(\d+)(?:\.(\d+))?""")
    private val DOUBAO_SEED_THINKING = Regex("""^doubao-seed(?:[-_.]|$)""")
    private val QWEN_NON_THINKING_MARKERS = listOf("instruct", "non-thinking", "coder", "-asr", "-mt-", "translation")

    private fun normalizedModelId(model: String): String =
        model.trim().lowercase().substringAfterLast('/')

    /** glm-4.5 及以上（含 glm-4.6 / glm-5 系）开放 thinking.type 开关。 */
    private fun supportsGlmThinking(id: String): Boolean {
        val match = GLM_VERSION.find(id) ?: return false
        val major = match.groupValues[1].toIntOrNull() ?: return false
        val minor = match.groupValues[2].toIntOrNull() ?: 0
        return major > 4 || (major == 4 && minor >= 5)
    }

    /** qwen3 思考系列：qwen3 / qwen3.x 混合思考与 thinking 变体，排除 instruct / coder 等非思考型号。 */
    private fun supportsQwenThinking(id: String): Boolean {
        if (!id.startsWith("qwen3")) return false
        return QWEN_NON_THINKING_MARKERS.none { id.contains(it) }
    }
}
