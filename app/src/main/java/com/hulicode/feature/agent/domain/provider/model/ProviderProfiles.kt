package com.hulicode.feature.agent.domain.provider.model

/** 厂商私有的思考开关方言；NONE 表示不额外注入思考字段。 */
enum class ProviderThinkingStyle { NONE, ZHIPU_BODY, ARK_BODY, DASHSCOPE_BODY }

/** 预设模型；[contextTokens] 为已知上下文窗口（0 = 未知，走目录/默认识别）。 */
data class ProviderModelPreset(val model: String, val label: String, val contextTokens: Int = 0)

/** 供应商预设分组，用于可搜索分组列表。 */
enum class ProviderGroup { FREE, DOMESTIC, INTERNATIONAL, AGGREGATOR, LOCAL }

data class ProviderProfile(
    val id: String,
    val displayName: String,
    val type: ProviderType,
    val baseUrl: String,
    val thinkingStyle: ProviderThinkingStyle = ProviderThinkingStyle.NONE,
    val presets: List<ProviderModelPreset>,
    /** 所属分组；默认国内，新增厂商在配置文件中声明。 */
    val group: ProviderGroup = ProviderGroup.DOMESTIC,
    /** 品牌图标键，与 ProviderLogo 映射一致。 */
    val iconKey: String = id,
    /** 获取 API Key 的官方页面；本地运行时为 null。 */
    val getKeyUrl: String? = null,
    /** 展示标签（如「免费额度」「国内直连」「需代理」「无需 Key」）。 */
    val tags: List<String> = emptyList(),
    /** 是否允许空 Key（本地运行时）。 */
    val keylessAllowed: Boolean = false
)

/** 档案层算出的请求体思考字段；字段名与取值只在这里定义。 */
internal data class ProviderThinkingBody(
    val thinking: Map<String, String>? = null,
    val enableThinking: Boolean? = null
)

object ProviderProfiles {

    /** 全量厂商预设由独立配置文件 ProviderCatalog 维护，加厂商只改配置不改代码。 */
    val all: List<ProviderProfile> get() = ProviderCatalog.all

    private val index: Map<String, ProviderProfile> get() = ProviderCatalog.all.associateBy { it.id }

    fun byId(id: String?): ProviderProfile? = ProviderCatalog.byId(id)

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
