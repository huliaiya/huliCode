package com.hulicode.feature.agent.domain.provider.model

/**
 * 供应商预设目录（独立配置文件，加厂商只改这里）。
 *
 * 所有 Base URL、获取 Key 链接与标签均按厂商官方文档逐一核对（见 docs-site/docs/guide/providers.md）。
 * 「免费模型」为免注册免费预设：网关只暴露一个免费模型（上下文 1M），不用注册/登录、不用填 Key；每天最多 1000 次为软件硬限制（按实际发送的生成请求计，用满拦截不发送，上海时间凌晨 0 点重置；服务端限流仍可能更早触发）。
 */
object ProviderCatalog {

    val all: List<ProviderProfile> = listOf(
        // ── 免费额度（免注册） ──
        ProviderProfile(
            id = FREE_PROVIDER_PROFILE_ID,
            displayName = "免费模型",
            type = ProviderType.OPENAI,
            baseUrl = FREE_PROVIDER_BASE_URL,
            group = ProviderGroup.FREE,
            iconKey = "hulicode",
            getKeyUrl = null,
            tags = listOf("免费额度", "免注册", "无需 Key", "上下文 1M", "输出 640k", "每天最多 1000 次"),
            keylessAllowed = true,
            presets = listOf(
                ProviderModelPreset(FREE_PROVIDER_MODEL, "免费模型（上下文 1M · 输出 640k · 每天最多 1000 次）", contextTokens = 1_000_000)
            )
        ),

        // ── 国内 ──
        ProviderProfile(
            id = "deepseek",
            displayName = "DeepSeek（深度求索）",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.deepseek.com/v1",
            group = ProviderGroup.DOMESTIC,
            iconKey = "deepseek",
            getKeyUrl = "https://platform.deepseek.com/api_keys",
            tags = listOf("国内直连", "低价"),
            presets = listOf(
                ProviderModelPreset("deepseek-flash", "DeepSeek-V4.1-Flash（快速）"),
                ProviderModelPreset("deepseek-v4-pro", "DeepSeek-V4-Pro（旗舰）")
            )
        ),
        ProviderProfile(
            id = "zhipu",
            displayName = "智谱 GLM",
            type = ProviderType.OPENAI,
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            thinkingStyle = ProviderThinkingStyle.ZHIPU_BODY,
            group = ProviderGroup.DOMESTIC,
            iconKey = "zhipu",
            getKeyUrl = "https://bigmodel.cn/usercenter/proj-mgmt/apikeys",
            tags = listOf("国内直连", "免费模型"),
            presets = listOf(
                ProviderModelPreset("glm-5.4", "GLM-5.4（旗舰）"),
                ProviderModelPreset("glm-5.3", "GLM-5.3"),
                ProviderModelPreset("glm-5.3-flash", "GLM-5.3-Flash（轻量高速）"),
                ProviderModelPreset("glm-4.6", "GLM-4.6（经典）")
            )
        ),
        ProviderProfile(
            id = "volces-ark",
            displayName = "豆包（火山方舟）",
            type = ProviderType.OPENAI,
            baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            thinkingStyle = ProviderThinkingStyle.ARK_BODY,
            group = ProviderGroup.DOMESTIC,
            iconKey = "doubao",
            getKeyUrl = "https://ark.volcengine.com/region:cn-beijing/apiKey",
            tags = listOf("国内直连", "免费额度"),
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
            group = ProviderGroup.DOMESTIC,
            iconKey = "alibaba",
            getKeyUrl = "https://bailian.console.aliyun.com/cn-beijing/model/settings/api-key",
            tags = listOf("国内直连"),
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
            group = ProviderGroup.DOMESTIC,
            iconKey = "moonshot",
            getKeyUrl = "https://platform.kimi.com/console/api-keys",
            tags = listOf("国内直连"),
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
            baseUrl = "https://api.minimax.cn/v1",
            group = ProviderGroup.DOMESTIC,
            iconKey = "minimax",
            getKeyUrl = "https://platform.minimax.cn/user-center/basic-information/interface-key",
            tags = listOf("国内直连"),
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
            group = ProviderGroup.DOMESTIC,
            iconKey = "siliconflow",
            getKeyUrl = "https://cloud.siliconflow.cn/account/ak",
            tags = listOf("国内直连", "免费额度"),
            presets = listOf(
                ProviderModelPreset("deepseek-ai/DeepSeek-V4.1-Flash", "DeepSeek V4.1 Flash"),
                ProviderModelPreset("deepseek-ai/DeepSeek-V4-Pro", "DeepSeek V4 Pro"),
                ProviderModelPreset("zai-org/GLM-5.3", "GLM-5.3"),
                ProviderModelPreset("Qwen/Qwen3.8-27B", "Qwen3.8 27B")
            )
        ),
        ProviderProfile(
            id = "stepfun",
            displayName = "阶跃星辰 StepFun",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.stepfun.com/v1",
            group = ProviderGroup.DOMESTIC,
            iconKey = "stepfun",
            getKeyUrl = "https://platform.stepfun.com/interface-key",
            tags = listOf("国内直连"),
            presets = listOf(
                ProviderModelPreset("step-5", "Step 5"),
                ProviderModelPreset("step-3.7-flash", "Step 3.7 Flash")
            )
        ),
        ProviderProfile(
            id = "baichuan",
            displayName = "百川智能",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.baichuan-ai.com/v1",
            group = ProviderGroup.DOMESTIC,
            iconKey = "baichuan",
            getKeyUrl = "https://platform.baichuan-ai.com/homePage",
            tags = listOf("国内直连"),
            presets = listOf(
                ProviderModelPreset("Baichuan4-Turbo", "百川 4 Turbo"),
                ProviderModelPreset("Baichuan4-Air", "百川 4 Air")
            )
        ),
        // 零一万物开放平台已于 2026-09-03 停服，不再列入可用预设。

        // ── 国外 ──
        ProviderProfile(
            id = "openai",
            displayName = "OpenAI",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "openai",
            getKeyUrl = "https://platform.openai.com/api-keys",
            tags = listOf("需代理"),
            presets = listOf(
                ProviderModelPreset("gpt-5.1", "GPT-5.1"),
                ProviderModelPreset("gpt-5.1-mini", "GPT-5.1 Mini")
            )
        ),
        ProviderProfile(
            id = "anthropic",
            displayName = "Anthropic (Claude)",
            type = ProviderType.ANTHROPIC,
            baseUrl = "https://api.anthropic.com/v1/",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "anthropic",
            getKeyUrl = "https://console.anthropic.com/settings/keys",
            tags = listOf("需代理"),
            presets = listOf(
                ProviderModelPreset("claude-sonnet-4-5", "Claude Sonnet 4.5"),
                ProviderModelPreset("claude-opus-4-5", "Claude Opus 4.5")
            )
        ),
        ProviderProfile(
            id = "gemini",
            displayName = "Google Gemini",
            type = ProviderType.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "gemini",
            getKeyUrl = "https://aistudio.google.com/apikey",
            tags = listOf("免费额度", "需代理"),
            presets = listOf(
                ProviderModelPreset("gemini-2.5-pro", "Gemini 2.5 Pro"),
                ProviderModelPreset("gemini-2.5-flash", "Gemini 2.5 Flash")
            )
        ),
        ProviderProfile(
            id = "xai",
            displayName = "xAI (Grok)",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.x.ai/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "xai",
            getKeyUrl = "https://console.x.ai/team/default/api-keys",
            tags = listOf("需代理"),
            presets = listOf(
                ProviderModelPreset("grok-4", "Grok 4"),
                ProviderModelPreset("grok-4-fast", "Grok 4 Fast")
            )
        ),
        ProviderProfile(
            id = "mistral",
            displayName = "Mistral AI",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.mistral.ai/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "mistral",
            getKeyUrl = "https://console.mistral.ai/api-keys",
            tags = listOf("需代理"),
            presets = listOf(
                ProviderModelPreset("mistral-large-latest", "Mistral Large"),
                ProviderModelPreset("codestral-latest", "Codestral")
            )
        ),
        ProviderProfile(
            id = "cohere",
            displayName = "Cohere",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.cohere.ai/compatibility/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "cohere",
            getKeyUrl = "https://dashboard.cohere.com/",
            tags = listOf("需代理"),
            presets = listOf(ProviderModelPreset("command-a-03-2025", "Command A"))
        ),
        ProviderProfile(
            id = "groq",
            displayName = "Groq",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.groq.com/openai/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "groq",
            getKeyUrl = "https://console.groq.com/keys",
            tags = listOf("免费额度", "推理加速", "需代理"),
            presets = listOf(ProviderModelPreset("llama-3.3-70b-versatile", "Llama 3.3 70B"))
        ),
        ProviderProfile(
            id = "nvidia-nim",
            displayName = "NVIDIA NIM",
            type = ProviderType.OPENAI,
            baseUrl = "https://integrate.api.nvidia.com/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "nvidia",
            getKeyUrl = "https://build.nvidia.com",
            tags = listOf("免费额度", "需代理"),
            presets = listOf(ProviderModelPreset("qwen/qwen3-235b-a22b", "Qwen3 235B A22B"))
        ),
        ProviderProfile(
            id = "cloudflare-workers-ai",
            displayName = "Cloudflare Workers AI",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "cloudflare",
            getKeyUrl = "https://dash.cloudflare.com",
            tags = listOf("免费额度", "需代理"),
            presets = listOf(ProviderModelPreset("@cf/meta/llama-3.3-70b-instruct-fp8-fast", "Llama 3.3 70B FP8"))
        ),
        ProviderProfile(
            id = "together",
            displayName = "Together AI",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.together.ai/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "together",
            getKeyUrl = "https://docs.together.ai/docs/administration/api-keys",
            tags = listOf("需代理"),
            presets = listOf(ProviderModelPreset("meta-llama/Llama-3.3-70B-Instruct-Turbo", "Llama 3.3 70B Turbo"))
        ),
        ProviderProfile(
            id = "fireworks",
            displayName = "Fireworks AI",
            type = ProviderType.OPENAI,
            baseUrl = "https://api.fireworks.ai/inference/v1",
            group = ProviderGroup.INTERNATIONAL,
            iconKey = "fireworks",
            getKeyUrl = "https://app.fireworks.ai",
            tags = listOf("需代理"),
            presets = listOf(ProviderModelPreset("accounts/fireworks/models/deepseek-v3", "DeepSeek V3"))
        ),

        // ── 聚合/中转 ──
        ProviderProfile(
            id = "openrouter",
            displayName = "OpenRouter",
            type = ProviderType.OPENAI,
            baseUrl = "https://openrouter.ai/api/v1",
            group = ProviderGroup.AGGREGATOR,
            iconKey = "openrouter",
            getKeyUrl = "https://openrouter.ai/settings/keys",
            tags = listOf("聚合网关", "需代理"),
            presets = listOf(
                ProviderModelPreset("deepseek/deepseek-v4.1-flash-1017", "DeepSeek V4.1 Flash"),
                ProviderModelPreset("anthropic/claude-opus-5.5", "Claude Opus 5.5"),
                ProviderModelPreset("openai/gpt-6-luna", "GPT-6 Luna"),
                ProviderModelPreset("google/gemini-4-neon", "Gemini 4 Neon")
            )
        ),

        // ── 本地 ──
        ProviderProfile(
            id = "ollama",
            displayName = "Ollama（本地）",
            type = ProviderType.OPENAI,
            baseUrl = "http://localhost:11434/v1/",
            group = ProviderGroup.LOCAL,
            iconKey = "ollama",
            getKeyUrl = null,
            tags = listOf("无需 Key", "本机运行"),
            keylessAllowed = true,
            presets = listOf(
                ProviderModelPreset("qwen3:8b", "Qwen3 8B"),
                ProviderModelPreset("llama3.3:latest", "Llama 3.3")
            )
        ),
        ProviderProfile(
            id = "lm-studio",
            displayName = "LM Studio（本地）",
            type = ProviderType.OPENAI,
            baseUrl = "http://localhost:1234/v1",
            group = ProviderGroup.LOCAL,
            iconKey = "lmstudio",
            getKeyUrl = null,
            tags = listOf("无需 Key", "本机运行"),
            keylessAllowed = true,
            presets = listOf(ProviderModelPreset("local-model", "当前加载的本地模型"))
        )
    )

    private val index = all.associateBy { it.id }

    fun byId(id: String?): ProviderProfile? = id?.trim()?.takeIf { it.isNotEmpty() }?.let { index[it] }

    fun byGroup(group: ProviderGroup): List<ProviderProfile> = all.filter { it.group == group }

    fun search(query: String): List<ProviderProfile> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return all
        return all.filter { profile ->
            profile.displayName.lowercase().contains(q) ||
                profile.id.lowercase().contains(q) ||
                profile.baseUrl.lowercase().contains(q) ||
                profile.tags.any { it.lowercase().contains(q) } ||
                profile.presets.any { it.model.lowercase().contains(q) || it.label.lowercase().contains(q) }
        }
    }
}
