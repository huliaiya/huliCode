package com.hulicode.feature.settings.runtime

import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.provider.PluginProviderIds
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.model.concurrencyGateId
import com.hulicode.feature.agent.domain.provider.model.effectiveMaxConcurrentRequests
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.mergeModelMetadata
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.settings.data.local.CustomModelMetadataStore
import com.hulicode.feature.settings.data.remote.ModelApiService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * appControl 的模型级动作（供应商页的模型增删改查）：与供应商 CRUD 分开
 * 放本文件，避免枢纽文件继续膨胀。添加模型时自动向供应商 /models 拉取
 * 模型配置（窗口/能力/思考档位/价格）并与 models.dev 目录合并填充，
 * config 显式字段优先。供应商密钥只在内部请求时使用，永不回显。
 */
@Singleton
class AppControlModelActions @Inject constructor(
    private val providerRepository: AIProviderRepository,
    private val modelApiService: ModelApiService,
    private val customMetadataStore: CustomModelMetadataStore,
    private val metadataSource: ModelMetadataSource,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter
) {
    suspend fun listModels(args: Map<String, JsonElement>): ToolResult {
        val providerId = args.stringArg("provider_id")
        val providers = if (providerId != null) {
            listOf(
                providerRepository.getProviderById(providerId)
                    ?: return ToolResult.Error("未找到提供商：$providerId（先 list_providers 确认）")
            )
        } else {
            providerRepository.getAllProviders().first()
        }
        return ToolResult.Success(buildJsonObject {
            put("providers", buildJsonArray {
                providers.forEach { provider ->
                    add(buildJsonObject {
                        put("providerId", provider.id)
                        put("name", provider.name)
                        put("defaultModel", provider.defaultModel)
                        put("selectedModel", provider.selectedModel)
                        put("models", buildJsonArray {
                            val metadata = metadataSource.resolveAll(
                                provider.id, provider.type, provider.models
                            )
                            provider.models.forEach { model ->
                                add(buildJsonObject {
                                    put("id", model)
                                    metadata[model]?.let { put("config", it.toJson()) }
                                })
                            }
                        })
                    })
                }
            })
        })
    }

    /** 只拉取并返回模型配置（不写入），供添加前预览自动填充结果。 */
    suspend fun fetchModelConfig(args: Map<String, JsonElement>): ToolResult {
        val (provider, model) = providerAndModel(args)
            ?: return ToolResult.Error("fetch_model_config 需要 provider_id 与 model_id，且提供商须存在")
        val (metadata, fromApi, fetchError) = resolveConfig(provider, model, autoFetch = true, persistApiMetadata = false)
        return ToolResult.Success(buildJsonObject {
            put("providerId", provider.id)
            put("modelId", model)
            put("fromProviderApi", fromApi)
            fetchError?.let { put("fetchError", it) }
            put("config", metadata.toJson())
        })
    }

    suspend fun addModel(args: Map<String, JsonElement>): ToolResult {
        val (provider, model) = providerAndModel(args)
            ?: return ToolResult.Error("add_model 需要 provider_id 与 model_id，且提供商须存在")
        if (PluginProviderIds.isPluginId(provider.id)) {
            return ToolResult.Error("提供商 ${provider.id} 由插件注册，模型由插件管理，不能手动添加")
        }
        if (model in provider.models) {
            return ToolResult.Error("模型已存在：$model（改配置用 update_model）")
        }
        val overrides = args.configObject()
        validateConfigKeys(overrides)?.let { return ToolResult.Error(it) }
        val autoFetch = args.boolArg("auto_fetch") ?: true
        val (resolved, fromApi, fetchError) = resolveConfig(provider, model, autoFetch)
        val metadata = applyOverrides(resolved, overrides)
            ?: return ToolResult.Error("add_model config 字段值不合法（窗口须为正整数、价格须为非负数、思考档位须为字符串数组）")
        val setDefault = overrides?.boolField("setAsDefault") == true || provider.defaultModel.isBlank()
        val setSelected = overrides?.boolField("setAsSelected") == true || provider.selectedModel.isBlank()
        providerRepository.saveProvider(
            provider.copy(
                models = provider.models + model,
                defaultModel = if (setDefault) model else provider.defaultModel,
                selectedModel = if (setSelected) model else provider.selectedModel
            )
        )
        customMetadataStore.put(provider.id, model, metadata)
        val saved = providerRepository.getProviderById(provider.id)
        if (saved == null || model !in saved.models) {
            return ToolResult.Error("模型保存后回读失败：$model（请 list_models 核对）")
        }
        return ToolResult.Success(buildJsonObject {
            put("added", true)
            put("providerId", provider.id)
            put("modelId", model)
            put("fromProviderApi", fromApi)
            fetchError?.let { put("fetchError", it) }
            put("config", metadata.toJson())
        })
    }

    suspend fun updateModel(args: Map<String, JsonElement>): ToolResult {
        val (provider, model) = providerAndModel(args)
            ?: return ToolResult.Error("update_model 需要 provider_id 与 model_id，且提供商须存在")
        if (PluginProviderIds.isPluginId(provider.id)) {
            return ToolResult.Error("提供商 ${provider.id} 由插件注册，模型由插件管理，不能手动修改")
        }
        if (model !in provider.models) {
            return ToolResult.Error("模型不存在：$model（先 list_models 确认，新增用 add_model）")
        }
        val newModel = args.stringArg("new_model_id")?.trim()?.takeIf { it.isNotBlank() } ?: model
        if (newModel.length > 512) return ToolResult.Error("new_model_id 过长（<=512）")
        if (newModel != model && newModel in provider.models) {
            return ToolResult.Error("目标模型已存在：$newModel")
        }
        val overrides = args.configObject()
        validateConfigKeys(overrides)?.let { return ToolResult.Error(it) }
        val autoFetch = args.boolArg("auto_fetch") ?: false
        val (resolved, fromApi, fetchError) = resolveConfig(provider, newModel, autoFetch)
        val current = customMetadataStore.get(provider.id, model)
        val base = mergeModelMetadata(newModel, resolved, current)
        val metadata = applyOverrides(base, overrides)
            ?: return ToolResult.Error("update_model config 字段值不合法（窗口须为正整数、价格须为非负数、思考档位须为字符串数组）")
        val setDefault = overrides?.boolField("setAsDefault") == true
        val setSelected = overrides?.boolField("setAsSelected") == true
        providerRepository.saveProvider(
            provider.copy(
                models = provider.models.map { if (it == model) newModel else it },
                defaultModel = when {
                    setDefault -> newModel
                    provider.defaultModel == model -> newModel
                    else -> provider.defaultModel
                },
                selectedModel = when {
                    setSelected -> newModel
                    provider.selectedModel == model -> newModel
                    else -> provider.selectedModel
                }
            )
        )
        if (newModel != model) customMetadataStore.remove(provider.id, model)
        customMetadataStore.put(provider.id, newModel, metadata)
        val savedUpdate = providerRepository.getProviderById(provider.id)
        if (savedUpdate == null || newModel !in savedUpdate.models) {
            return ToolResult.Error("模型更新后回读失败：$newModel")
        }
        return ToolResult.Success(buildJsonObject {
            put("updated", true)
            put("providerId", provider.id)
            put("modelId", newModel)
            if (newModel != model) put("renamedFrom", model)
            put("fromProviderApi", fromApi)
            fetchError?.let { put("fetchError", it) }
            put("config", metadata.toJson())
        })
    }

    suspend fun deleteModel(args: Map<String, JsonElement>): ToolResult {
        val (provider, model) = providerAndModel(args)
            ?: return ToolResult.Error("delete_model 需要 provider_id 与 model_id，且提供商须存在")
        if (PluginProviderIds.isPluginId(provider.id)) {
            return ToolResult.Error("提供商 ${provider.id} 由插件注册，模型由插件管理，不能手动删除")
        }
        if (model !in provider.models) return ToolResult.Error("模型不存在：$model")
        val remaining = provider.models - model
        providerRepository.saveProvider(
            provider.copy(
                models = remaining,
                defaultModel = if (provider.defaultModel == model) {
                    remaining.firstOrNull().orEmpty()
                } else {
                    provider.defaultModel
                },
                selectedModel = if (provider.selectedModel == model) {
                    remaining.firstOrNull().orEmpty()
                } else {
                    provider.selectedModel
                }
            )
        )
        customMetadataStore.remove(provider.id, model)
        val savedDelete = providerRepository.getProviderById(provider.id)
        if (savedDelete != null && model in savedDelete.models) {
            return ToolResult.Error("模型删除后回读仍存在：$model")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("providerId", provider.id)
            put("modelId", model)
            put("remainingModels", JsonArray(remaining.map { JsonPrimitive(it) }))
        })
    }

    /**
     * 解析模型配置：models.dev 目录为底，供应商 /models 接口字段优先
     * （能力取并集）。拉取失败不阻断，返回目录结果并标注 fetchError。
     */
    private suspend fun resolveConfig(
        provider: AIProviderConfig,
        model: String,
        autoFetch: Boolean,
        persistApiMetadata: Boolean = true
    ): Triple<ModelMetadata, Boolean, String?> {
        val catalog = if (provider.isPinnedFreeProvider) {
            metadataSource.resolve(provider.id, provider.type, model)
        } else {
            metadataSource.resolveAuto(provider.type, model)
        }
        if (!autoFetch) return Triple(catalog, false, null)
        if (provider.baseUrl.isBlank() || !provider.hasUsableApiKey) {
            return Triple(catalog, false, "提供商未配置端点或 API Key，已用目录配置填充")
        }
        // 拉模型占并发许可：免费条目共用共享 gate，不旁路并发 2。
        val result = requestConcurrencyLimiter.withPermit(
            provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()
        ) {
            modelApiService.fetchModels(
                provider.effectiveBaseUrl(),
                provider.firstUsableApiKey,
                provider.type,
                provider.useFullUrl,
                provider.customHeaders,
                provider.vendorProfileId,
                model
            )
        }
        val fetched = result.getOrNull()
            ?: return Triple(catalog, false, "向供应商拉取模型配置失败，已用目录配置填充")
        if (persistApiMetadata && fetched.apiMetadata.isNotEmpty()) {
            customMetadataStore.putApiMetadataBatch(provider.id, fetched.apiMetadata)
        }
        val fromApi = fetched.apiMetadata[model]
            ?: return Triple(catalog, false, "供应商模型列表未返回该模型配置，已用目录配置填充")
        return Triple(
            mergeModelMetadata(model, catalog, fromApi, capabilityOr = true),
            true,
            null
        )
    }

    private suspend fun providerAndModel(
        args: Map<String, JsonElement>
    ): Pair<AIProviderConfig, String>? {
        val providerId = args.stringArg("provider_id") ?: return null
        val model = args.stringArg("model_id")?.trim()?.takeIf { it.isNotBlank() && it.length <= 512 }
            ?: return null
        val provider = providerRepository.getProviderById(providerId) ?: return null
        return provider to model
    }

    private fun validateConfigKeys(config: JsonObject?): String? {
        if (config == null) return null
        val unknown = config.keys - ALLOWED_CONFIG_KEYS
        return if (unknown.isEmpty()) {
            null
        } else {
            "config 不支持字段：${unknown.joinToString(", ")}（密钥类字段不接受，改 Key 用 update_provider）"
        }
    }

    /** config 显式字段覆盖自动填充结果；任一字段值不合法返回 null。 */
    private fun applyOverrides(base: ModelMetadata, config: JsonObject?): ModelMetadata? {
        if (config == null) return base
        var result = base
        for ((key, value) in config) {
            val prim = value as? JsonPrimitive
            result = when (key) {
                "displayName" -> result.copy(
                    displayName = prim?.contentOrNull?.trim()?.takeIf { it.isNotBlank() && it.length <= 120 }
                        ?: return null
                )
                "contextTokens" -> result.copy(contextTokens = prim.positiveInt() ?: return null)
                "inputTokens" -> result.copy(inputTokens = prim.positiveInt() ?: return null)
                "outputTokens" -> result.copy(outputTokens = prim.positiveInt() ?: return null)
                "supportsVision" -> result.copy(supportsVision = prim.bool() ?: return null)
                "supportsTools" -> result.copy(supportsTools = prim.bool() ?: return null)
                "supportsReasoning" -> result.copy(supportsReasoning = prim.bool() ?: return null)
                "supportsImageOutput" -> result.copy(supportsImageOutput = prim.bool() ?: return null)
                "supportsCustomTemperature" -> result.copy(
                    supportsCustomTemperature = prim.bool() ?: return null
                )
                "reasoningCanDisable" -> result.copy(reasoningCanDisable = prim.bool() ?: return null)
                "reasoningLevels" -> {
                    val levels = (value as? JsonArray)?.map {
                        (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                            ?.takeIf { level -> level.isNotBlank() && level.length <= 32 }
                            ?: return null
                    } ?: return null
                    if (levels.size > 16) return null
                    result.copy(reasoningLevels = levels.distinct())
                }
                "reasoningBudgetMin" -> result.copy(reasoningBudgetMin = prim.positiveInt() ?: return null)
                "reasoningBudgetMax" -> result.copy(reasoningBudgetMax = prim.positiveInt() ?: return null)
                "reasoningDefaultLevel" -> result.copy(
                    reasoningDefaultLevel = prim?.contentOrNull?.trim()?.lowercase()
                        ?.takeIf { it.isNotBlank() && it.length <= 32 } ?: return null
                )
                "inputCostUsdPerM" -> result.copy(inputCostUsdPerM = prim.nonNegativeDouble() ?: return null)
                "outputCostUsdPerM" -> result.copy(outputCostUsdPerM = prim.nonNegativeDouble() ?: return null)
                "cacheReadCostUsdPerM" -> result.copy(cacheReadCostUsdPerM = prim.nonNegativeDouble() ?: return null)
                "cacheWriteCostUsdPerM" -> result.copy(cacheWriteCostUsdPerM = prim.nonNegativeDouble() ?: return null)
                "modelType" -> result.copy(
                    modelType = when (prim?.contentOrNull?.uppercase()) {
                        "CHAT" -> ModelMetadata.ModelType.CHAT
                        "EMBEDDING" -> ModelMetadata.ModelType.EMBEDDING
                        else -> return null
                    }
                )
                "setAsDefault", "setAsSelected" -> result
                else -> return null
            }
        }
        return result
    }

    private fun ModelMetadata.toJson(): JsonObject = buildJsonObject {
        put("displayName", displayName)
        put("contextTokens", contextTokens)
        inputTokens?.let { put("inputTokens", it) }
        outputTokens?.let { put("outputTokens", it) }
        put("supportsVision", supportsVision)
        put("supportsTools", supportsTools)
        put("supportsReasoning", supportsReasoning)
        put("supportsImageOutput", supportsImageOutput)
        put("supportsCustomTemperature", supportsCustomTemperature)
        put("modelType", modelType.name)
        reasoningLevels?.takeIf { it.isNotEmpty() }?.let { levels ->
            put("reasoningLevels", JsonArray(levels.map { JsonPrimitive(it) }))
        }
        put("reasoningCanDisable", reasoningCanDisable)
        reasoningBudgetMin?.let { put("reasoningBudgetMin", it) }
        reasoningBudgetMax?.let { put("reasoningBudgetMax", it) }
        reasoningDefaultLevel?.let { put("reasoningDefaultLevel", it) }
        inputCostUsdPerM?.let { put("inputCostUsdPerM", it) }
        outputCostUsdPerM?.let { put("outputCostUsdPerM", it) }
        cacheReadCostUsdPerM?.let { put("cacheReadCostUsdPerM", it) }
        cacheWriteCostUsdPerM?.let { put("cacheWriteCostUsdPerM", it) }
    }

    private fun Map<String, JsonElement>.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun Map<String, JsonElement>.boolArg(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.bool()

    private fun Map<String, JsonElement>.configObject(): JsonObject? = when (val raw = this["config"]) {
        is JsonObject -> raw
        is JsonPrimitive -> raw.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        else -> null
    }

    private fun JsonObject.boolField(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.bool()

    private fun JsonPrimitive?.bool(): Boolean? =
        this?.booleanOrNull ?: this?.contentOrNull?.trim()?.lowercase()?.let {
            when (it) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
        }

    private fun JsonPrimitive?.positiveInt(): Int? =
        (this?.intOrNull ?: this?.contentOrNull?.trim()?.toIntOrNull())
            ?.takeIf { it in 1..100_000_000 }

    private fun JsonPrimitive?.nonNegativeDouble(): Double? =
        (this?.doubleOrNull ?: this?.contentOrNull?.trim()?.toDoubleOrNull())
            ?.takeIf { it >= 0.0 && it.isFinite() }

    private companion object {
        val ALLOWED_CONFIG_KEYS = setOf(
            "displayName", "contextTokens", "inputTokens", "outputTokens",
            "supportsVision", "supportsTools", "supportsReasoning",
            "supportsImageOutput", "supportsCustomTemperature",
            "reasoningLevels", "reasoningCanDisable",
            "reasoningBudgetMin", "reasoningBudgetMax", "reasoningDefaultLevel",
            "inputCostUsdPerM", "outputCostUsdPerM",
            "cacheReadCostUsdPerM", "cacheWriteCostUsdPerM",
            "modelType", "setAsDefault", "setAsSelected"
        )
    }
}
