package com.hulicode.feature.settings.presentation.component

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hulicode.R
import com.hulicode.feature.settings.data.local.ProviderPreset
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderProfile
import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MODEL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_PROFILE_ID
import com.hulicode.feature.agent.domain.provider.model.KeyRotationStrategy
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.core.net.ProxyType
import com.hulicode.feature.agent.domain.provider.model.sanitized

/** 供应商编辑页的表单状态：字段值、列表项、配置组装与脏检查。 */
internal class ProviderEditorState(
    private val context: Context,
    private val initialProvider: AIProviderConfig?,
    presetPrefill: ProviderPreset?,
    profilePrefill: ProviderProfile? = null
) {
    var name by mutableStateOf(initialProvider?.name ?: profilePrefill?.displayName ?: presetPrefill?.name ?: "")
    var apiKey by mutableStateOf(initialProvider?.apiKey ?: "")
    var multiKeyEnabled by mutableStateOf(initialProvider?.multiKeyEnabled ?: false)
    val apiKeys = mutableStateListOf<ProviderKey>().apply { addAll(initialProvider?.apiKeys ?: emptyList()) }
    var keyRotationStrategy by mutableStateOf(initialProvider?.keyRotationStrategy ?: KeyRotationStrategy.SEQUENTIAL)
    var keyCooldownMinutes by mutableIntStateOf(initialProvider?.keyCooldownMinutes ?: 5)
    var keySwitchStatusCodes by mutableStateOf(
        initialProvider?.keySwitchStatusCodes?.joinToString(",") ?: ""
    )
    var maxConcurrentRequests by mutableStateOf(
        (initialProvider?.maxConcurrentRequests
            ?: if (profilePrefill?.id == FREE_PROVIDER_PROFILE_ID) {
                FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
            } else {
                DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
            }).toString()
    )
    var baseUrl by mutableStateOf(initialProvider?.baseUrl ?: profilePrefill?.baseUrl ?: presetPrefill?.baseUrl ?: "")
    var vendorProfileId by mutableStateOf(
        if (initialProvider != null) initialProvider.vendorProfileId else profilePrefill?.id
    )
    var useFullUrl by mutableStateOf(initialProvider?.useFullUrl ?: false)
    var useResponseApi by mutableStateOf(initialProvider?.useResponseApi ?: false)
    var useResponseWebSocket by mutableStateOf(initialProvider?.useResponseWebSocket ?: false)
    var anthropicCacheBreakpoints by mutableStateOf(initialProvider?.anthropicCacheBreakpoints ?: true)
    var openaiChatCacheKey by mutableStateOf(initialProvider?.openaiChatCacheKey ?: false)
    var dashboardScriptPath by mutableStateOf(initialProvider?.dashboardScriptPath ?: "")
    val scriptParams = mutableStateListOf<Pair<String, String>>().apply {
        addAll(initialProvider?.scriptParams?.toList() ?: emptyList())
    }
    val customHeaders = mutableStateListOf<Pair<String, String>>().apply {
        addAll(initialProvider?.customHeaders?.toList() ?: emptyList())
    }
    var proxyEnabled by mutableStateOf(initialProvider?.proxyEnabled ?: false)
    var proxyType by mutableStateOf(initialProvider?.proxyType ?: ProxyType.HTTP)
    var proxyHost by mutableStateOf(initialProvider?.proxyHost ?: "")
    var proxyPort by mutableIntStateOf(initialProvider?.proxyPort ?: 0)
    var proxyUsername by mutableStateOf(initialProvider?.proxyUsername ?: "")
    var proxyPassword by mutableStateOf(initialProvider?.proxyPassword ?: "")
    var isEnabled by mutableStateOf(initialProvider?.isEnabled ?: true)
    var type by mutableStateOf(
        initialProvider?.type
            ?: profilePrefill?.type
            ?: presetPrefill?.type?.let { runCatching { ProviderType.valueOf(it) }.getOrNull() }
            ?: ProviderType.OPENAI
    )
    val providerId: String = initialProvider?.id ?: java.util.UUID.randomUUID().toString()
    val models = mutableStateListOf<String>().apply {
        val prefilledModels = when {
            initialProvider != null -> initialProvider.models
            profilePrefill != null -> profilePrefill.presets.map { it.model }.distinct()
            else -> presetPrefill?.models ?: emptyList()
        }
        addAll(prefilledModels)
    }

    var defaultModel by mutableStateOf(
        initialProvider?.defaultModel
            ?: if (profilePrefill?.id == FREE_PROVIDER_PROFILE_ID) FREE_PROVIDER_MODEL else ""
    )
    var selectedModel by mutableStateOf(
        initialProvider?.selectedModel
            ?: if (profilePrefill?.id == FREE_PROVIDER_PROFILE_ID) FREE_PROVIDER_MODEL else ""
    )

    private var lastSubmittedConfig by mutableStateOf(if (initialProvider != null) currentConfig() else null)

    fun currentConfig() = AIProviderConfig(
        id = providerId,
        name = name.ifEmpty { context.getString(R.string.provider_new) },
        type = type,
        vendorProfileId = vendorProfileId,
        apiKey = apiKey,
        multiKeyEnabled = multiKeyEnabled,
        apiKeys = apiKeys.toList(),
        keyRotationStrategy = keyRotationStrategy,
        keyCooldownMinutes = keyCooldownMinutes,
        keySwitchStatusCodes = keySwitchStatusCodes.split(",").mapNotNull { it.trim().toIntOrNull() },
        maxConcurrentRequests = maxConcurrentRequests.toIntOrNull()
            ?.coerceIn(0, 1024)
            ?: DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS,
        baseUrl = baseUrl.ifBlank { defaultProviderBaseUrl(type) },
        useFullUrl = useFullUrl,
        isEnabled = isEnabled,
        defaultModel = defaultModel,
        models = models.toList(),
        selectedModel = selectedModel,
        useResponseApi = useResponseApi,
        useResponseWebSocket = useResponseWebSocket,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints,
        openaiChatCacheKey = openaiChatCacheKey,
        dashboardScriptPath = dashboardScriptPath,
        dashboardRefreshInterval = initialProvider?.dashboardRefreshInterval ?: 5,
        customHeaders = customHeaders.filter { it.first.isNotBlank() }.toMap(),
        sortOrder = initialProvider?.sortOrder ?: -1,
        proxyEnabled = proxyEnabled,
        proxyType = proxyType,
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUsername = proxyUsername,
        proxyPassword = proxyPassword,
        scriptParams = scriptParams.filter { it.first.isNotBlank() }.toMap()
    ).sanitized()

    /**
     * 应用厂商档案：预填名称、OpenAI 协议、Base URL、推荐模型与品牌图标；用户可继续修改。
     */
    fun applyVendorProfile(profile: ProviderProfile) {
        // Switching endpoint must not carry old secrets or sensitive config.
        apiKey = ""; apiKeys.clear(); multiKeyEnabled = false
        customHeaders.clear(); proxyEnabled = false; proxyHost = ""; proxyPort = 0
        proxyUsername = ""; proxyPassword = ""; dashboardScriptPath = ""; scriptParams.clear()
        vendorProfileId = profile.id
        name = profile.displayName
        type = profile.type
        baseUrl = profile.baseUrl
        models.clear()
        models.addAll(profile.presets.map { it.model }.distinct())
        if (profile.id == FREE_PROVIDER_PROFILE_ID) {
            // 免费通道默认小并发、模型锁定唯一免费模型，保存后直接可用。
            maxConcurrentRequests = FREE_PROVIDER_MAX_CONCURRENT_REQUESTS.toString()
            defaultModel = FREE_PROVIDER_MODEL
            selectedModel = FREE_PROVIDER_MODEL
            useFullUrl = false
        }
    }

    /** 应用 Huli 公益站等官方预设；不自动清空已添加的模型（预设自带模型时覆盖）。 */
    fun applyOfficialPreset(preset: ProviderPreset) {
        // Switching endpoint must not carry old secrets or sensitive config.
        apiKey = ""; apiKeys.clear(); multiKeyEnabled = false
        customHeaders.clear(); proxyEnabled = false; proxyHost = ""; proxyPort = 0
        proxyUsername = ""; proxyPassword = ""; dashboardScriptPath = ""; scriptParams.clear()
        vendorProfileId = null
        name = preset.name
        baseUrl = preset.baseUrl
        runCatching { ProviderType.valueOf(preset.type.uppercase()) }.getOrNull()?.let { type = it }
        if (preset.models.isNotEmpty()) {
            models.clear()
            models.addAll(preset.models.distinct())
        }
    }

    
    /** 切回自定义：仅解除厂商档案绑定，保留当前字段供继续编辑。 */
    fun clearVendorProfile() {
        vendorProfileId = null
    }

    // 新建场景下判断用户是否填写了实质内容：名称、API Key、Base URL 任一非空白，或已添加模型 / DIY 脚本参数。
    // 全空白时退出编辑页（防止新建一个名为「默认供应商」的空记录）。
    fun hasSubstantiveInput(): Boolean =
        initialProvider != null ||
            name.isNotBlank() ||
            apiKey.isNotBlank() ||
            apiKeys.any { it.value.isNotBlank() } ||
            baseUrl.isNotBlank() ||
            dashboardScriptPath.isNotBlank() ||
            scriptParams.any { it.first.isNotBlank() } ||
            customHeaders.any { it.first.isNotBlank() } ||
            models.isNotEmpty()

    fun saveCurrent(onSave: (AIProviderConfig) -> Unit) {
        if (!hasSubstantiveInput()) return
        // 保存时才校验 Key：未填 Key 且非免 Key 预设（免费模型/本地）不落盘，
        // 返回即放弃添加，不再拦截返回强制输入。
        val hasKey = apiKey.isNotBlank() || apiKeys.any { it.value.isNotBlank() }
        val config = currentConfig()
        // 空 Key 只保存真正免 Key 的配置：本地运行时，或档案+端点+模型仍钉扎的免费通道。
        // 选了免费预设又改掉 Base URL/模型时不再落盘一个看似免费却不可用的条目。
        if (!hasKey && !config.allowsEmptyApiKey) return
        if (config == lastSubmittedConfig) return
        onSave(config)
        lastSubmittedConfig = config
    }
}
