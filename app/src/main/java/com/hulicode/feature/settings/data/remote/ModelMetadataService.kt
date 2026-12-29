package com.hulicode.feature.settings.data.remote

import android.content.Context
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.RepoDataFetcher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.settings.data.local.CustomModelMetadataStore
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MODEL
import com.hulicode.feature.agent.domain.provider.model.mergeModelMetadata
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.data.provider.FreeModelDailyQuota
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ModelMetadataService @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val customModelMetadataStore: CustomModelMetadataStore,
    private val mirrorLookup: GitHubMirrorLookup,
    private val providerRepository: AIProviderRepository
) : ModelMetadataSource {
    private val json = Json { ignoreUnknownKeys = true }
    private val activeCatalogParses = java.util.concurrent.atomic.AtomicInteger(0)

    /** 串行化目录加载：并发的 resolve 会同时穿透 [cached] 未命中的空窗，各自把 5MB 目录读盘并解析一遍。 */
    private val catalogLock = Mutex()

    /** 统一拉取器：模型元数据从独立数据分支拉取，避免每日机器产物污染 main。 */
    private val repoFetcher = RepoDataFetcher(
        context,
        branch = MODELS_BRANCH,
        mirrorProvider = { mirrorLookup.mirror.first() }
    )

    @Volatile
    private var cached: Catalog? = null

    @Volatile
    private var refreshAttemptedThisProcess = false

    override suspend fun resolve(providerId: String, type: ProviderType, modelId: String): ModelMetadata =
        withContext(Dispatchers.IO) {
            val catalog = loadCatalog()
            val auto = findMetadata(catalog, type, modelId)
                ?: default(type, modelId, grantsFreeContext(providerId, modelId))
            mergeCustom(providerId, modelId, auto)
        }

    /**
     * 仅按目录/内置规则识别（不含自定义覆盖），供「手动添加模型」自动填充与重置为默认元数据。
     * 无供应商上下文：同名 huli-free 不套免费模型 1M 窗口（任意供应商把模型
     * 命名为 huli-free 不等于免费通道）；钉扎免费条目的自动填充由调用方
     * 改走 [resolve]（带 providerId 判定）。
     */
    override suspend fun resolveAuto(type: ProviderType, modelId: String): ModelMetadata =
        withContext(Dispatchers.IO) {
            findMetadata(loadCatalog(), type, modelId) ?: default(type, modelId, grantFreeContext = false)
        }

    override suspend fun resolveAll(providerId: String, type: ProviderType, modelIds: List<String>): Map<String, ModelMetadata> =
        withContext(Dispatchers.IO) {
            val catalog = loadCatalog()
            val grantFree = modelIds.any { it.trim() == FREE_PROVIDER_MODEL } &&
                grantsFreeContext(providerId, FREE_PROVIDER_MODEL)
            modelIds.associateWith { modelId ->
                val auto = findMetadata(catalog, type, modelId)
                    ?: default(type, modelId, grantFree && modelId.trim() == FREE_PROVIDER_MODEL)
                mergeCustom(providerId, modelId, auto)
            }
        }

    /**
     * 免费模型 1M 窗口的授予判定：模型须正是 huli-free，且供应商须是
     * 内置免费条目或档案+端点+模型三重钉扎的免费通道。只看模型名会让
     * 任意自备供应商的同名模型白套 1M，压缩/预算按假窗口算、请求超限。
     * 仅 huli-free 时才查库，普通模型零额外开销。
     */
    private suspend fun grantsFreeContext(providerId: String, modelId: String): Boolean {
        if (modelId.trim() != FREE_PROVIDER_MODEL) return false
        if (providerId == FreeModelDailyQuota.BUILTIN_PROVIDER_ID) return true
        val config = runCatching { providerRepository.getProviderById(providerId) }.getOrNull()
        return grantsFreeContext(providerId, modelId, config)
    }

    /** 自定义元数据优先于自动解析（拉取/内置）结果；providerId 为空（未关联配置）时跳过合并。 */
    private suspend fun mergeCustom(providerId: String, modelId: String, auto: ModelMetadata): ModelMetadata {
        if (providerId.isBlank()) return auto
        // 优先级：用户手动自定义 > /v1/models 接口解析 > models.dev 目录/内置默认。
        val fromApi = customModelMetadataStore.getApiMetadata(providerId, modelId)
        val merged = if (fromApi != null) mergeModelMetadata(modelId, auto, fromApi, capabilityOr = true) else auto
        val custom = customModelMetadataStore.get(providerId, modelId)
        return mergeModelMetadata(modelId, merged, custom)
    }

    /** 启动时统一调用：经统一拉取器从本仓库刷新模型目录（12h 缓存，失败静默）。 */
    suspend fun refreshFromNetworkIfStale() {
        if (refreshAttemptedThisProcess) return
        refreshAttemptedThisProcess = true
        withContext(Dispatchers.IO) {
            val fetchStartedNs = System.nanoTime()
            FileLogger.memoryCheckpoint(TAG, "catalog.fetch.start", details = "operation=$fetchStartedNs")
            val result = runCatching { repoFetcher.fetch(MODELS_REPO_PATH) }.getOrNull()
            FileLogger.memoryCheckpoint(
                TAG,
                "catalog.fetch.finished",
                elapsedMs = (System.nanoTime() - fetchStartedNs) / 1_000_000,
                details = "operation=$fetchStartedNs hasContent=${result is RepoDataFetcher.FetchResult.Success || result is RepoDataFetcher.FetchResult.FallbackDiskCache}"
            )
            val body = when (result) {
                is RepoDataFetcher.FetchResult.Success -> result.content
                is RepoDataFetcher.FetchResult.FallbackDiskCache -> result.content
                else -> null
            } ?: return@withContext
            if (body.isBlank()) return@withContext
            // 解析放在锁外：持锁解析 5MB 目录会让同时进来的 resolve（发送消息前的必经路径）一直排队。
            runCatching { parseCatalogWithDiagnostics(body, "refresh").also { fresh -> catalogLock.withLock { cached = fresh } } }
                .onFailure { FileLogger.w(TAG, "解析模型元数据失败", it) }
        }
    }

    /** 纯只读链路：内存 → 本仓库磁盘缓存 → 内置 assets → 空目录（由调用方回退默认值），绝不发网络请求。 */
    private suspend fun loadCatalog(): Catalog = catalogLock.withLock {
        cached?.let { return it }

        val readStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(TAG, "catalog.disk.start", details = "operation=$readStartedNs")
        val diskBody = repoFetcher.readLocalCache(MODELS_REPO_PATH)
        FileLogger.memoryCheckpoint(
            TAG,
            "catalog.disk.finished",
            elapsedMs = (System.nanoTime() - readStartedNs) / 1_000_000,
            details = "operation=$readStartedNs chars=${diskBody?.length ?: 0} present=${diskBody != null}"
        )
        diskBody?.let { body ->
            runCatching { parseCatalogWithDiagnostics(body, "disk") }.getOrNull()?.let {
                cached = it
                return it
            }
        }

        loadCatalogFromAssets()?.let {
            cached = it
            return it
        }

        return Catalog(emptyMap(), emptyMap())
    }

    private fun loadCatalogFromAssets(): Catalog? = runCatching {
        val readStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(TAG, "catalog.assets.start", details = "operation=$readStartedNs")
        val body = context.assets.open(ASSET_FILE_NAME).bufferedReader().use { it.readText() }
        FileLogger.memoryCheckpoint(
            TAG,
            "catalog.assets.ready",
            elapsedMs = (System.nanoTime() - readStartedNs) / 1_000_000,
            details = "operation=$readStartedNs chars=${body.length}"
        )
        parseCatalogWithDiagnostics(body, "assets")
    }.getOrNull()

    private fun parseCatalogWithDiagnostics(body: String, source: String): Catalog {
        val startedNs = System.nanoTime()
        val concurrent = activeCatalogParses.incrementAndGet()
        try {
            FileLogger.memoryCheckpoint(
                TAG,
                "catalog.parse.start",
                details = "operation=$startedNs source=$source chars=${body.length} activeParses=$concurrent"
            )
            val root = json.parseToJsonElement(body)
            FileLogger.memoryCheckpoint(
                TAG,
                "catalog.json.ready",
                elapsedMs = (System.nanoTime() - startedNs) / 1_000_000,
                details = "operation=$startedNs source=$source activeParses=${activeCatalogParses.get()}"
            )
            val catalog = parseCatalog(root)
            FileLogger.memoryCheckpoint(
                TAG,
                "catalog.parse.ready",
                elapsedMs = (System.nanoTime() - startedNs) / 1_000_000,
                details = "operation=$startedNs source=$source providers=${catalog.byProvider.size} models=${catalog.byProvider.values.sumOf { it.size }} activeParses=${activeCatalogParses.get()}"
            )
            return catalog
        } finally {
            activeCatalogParses.decrementAndGet()
        }
    }

    /** 目录中匹配不到模型时的兜底：统一视为文本模型，128k 输入 / 64k 输出。 */
    private fun default(
        type: ProviderType,
        modelId: String,
        grantFreeContext: Boolean
    ): ModelMetadata {
        // 内置/钉扎免费模型：上下文 1M 写死在预设里，目录匹配不到时也不能回落 128k。
        // 授予范围已由 grantsFreeContext 收窄，同名任意供应商不套。
        if (grantFreeContext && modelId.trim() == FREE_PROVIDER_MODEL) {
            return ModelMetadata(
                id = modelId,
                providerId = "hulicode",
                displayName = "免费模型",
                contextTokens = 1_000_000,
                inputTokens = 1_000_000,
                // 免费模型输出上限 640k（用户定版），不再套通用 64k 默认。
                outputTokens = FREE_OUTPUT_TOKENS,
                supportsTools = true,
                supportsVision = false,
                supportsReasoning = false,
                source = ModelMetadata.Source.INFERRED
            )
        }
        return ModelMetadata(
        id = modelId,
        providerId = type.name.lowercase(),
        displayName = modelId,
        contextTokens = DEFAULT_CONTEXT_TOKENS,
        inputTokens = DEFAULT_CONTEXT_TOKENS,
        outputTokens = DEFAULT_OUTPUT_TOKENS,
        supportsTools = true,
        supportsVision = false,
        supportsReasoning = false,
        source = ModelMetadata.Source.INFERRED
        )
    }

    companion object {
        /** reasoning_options 数组（统一成 JsonObject 列表，非数组/空返回空表）。 */
        private fun reasoningOptionEntries(reasoningOptions: JsonElement?): List<JsonObject> =
            reasoningOptions?.takeIf { it !is JsonNull }
                ?.let { runCatching { it.jsonArray }.getOrNull() }
                ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                .orEmpty()

        /** 1M 授予纯判定（单测覆盖）：内置 id 或钉扎免费配置 + 模型正是 huli-free。 */
        internal fun grantsFreeContext(
            providerId: String,
            modelId: String,
            config: AIProviderConfig?
        ): Boolean {
            if (modelId.trim() != FREE_PROVIDER_MODEL) return false
            if (providerId == FreeModelDailyQuota.BUILTIN_PROVIDER_ID) return true
            return config != null && config.id == providerId && config.isPinnedFreeProvider
        }

        /** 从 models.dev 的 reasoning_options 数组中提取 effort 类型的档位 values；无 effort 档位时返回空列表。 */
        fun parseReasoningOptions(reasoningOptions: JsonElement?): List<String> =
            reasoningOptionEntries(reasoningOptions)
                .firstOrNull { it["type"]?.jsonPrimitive?.content == "effort" }
                ?.get("values")?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()

        /**
         * models.dev 的 `toggle` 类型：声明该模型可以开关思考。
         * 具体用哪个线上字段关闭由 [com.hulicode.feature.agent.domain.provider.ReasoningResolver] 按厂商判定。
         */
        fun parseReasoningToggle(reasoningOptions: JsonElement?): Boolean =
            reasoningOptionEntries(reasoningOptions).any { it["type"]?.jsonPrimitive?.content == "toggle" }

        /** models.dev 的 `budget_tokens` 类型：返回 (min, max)，非预算型返回 null。 */
        fun parseReasoningBudget(reasoningOptions: JsonElement?): Pair<Int?, Int?>? =
            reasoningOptionEntries(reasoningOptions)
                .firstOrNull { it["type"]?.jsonPrimitive?.content == "budget_tokens" }
                ?.let { entry ->
                    entry["min"]?.jsonPrimitive?.intOrNull to entry["max"]?.jsonPrimitive?.intOrNull
                }

        /**
         * 解析后的模型目录：[byProvider] 保留目录里的原始 id 大小写；[lowerByProvider] 结构相同但键统一小写
         * （复用同一批 [ModelMetadata] 实例），用于大小写不敏感匹配。
         */
        internal data class Catalog(
            val byProvider: Map<String, Map<String, ModelMetadata>>,
            val lowerByProvider: Map<String, Map<String, ModelMetadata>>
        )

        internal fun parseCatalog(root: JsonElement): Catalog {
            val byProvider = root.jsonObject.mapValues { (providerId, providerEl) ->
                val models = providerEl.jsonObject["models"]?.jsonObject.orEmpty()
                models.mapValues { (_, modelEl) ->
                    val model = modelEl.jsonObject
                    val limit = model["limit"]?.jsonObject
                    val modalities = model["modalities"]?.jsonObject
                    val inputModalities = modalities?.get("input")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.content }
                        .orEmpty()
                    val outputModalities = modalities?.get("output")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.content }
                        .orEmpty()
                    val cost = model["cost"]?.jsonObject
                    val reasoningOptions = model["reasoning_options"]
                    val reasoningLevels = parseReasoningOptions(reasoningOptions)
                    val reasoningBudget = parseReasoningBudget(reasoningOptions)
                    val contextTokens = limit?.get("context")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                        ?: DEFAULT_CONTEXT_TOKENS
                    val outputTokens = (limit?.get("output")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                        ?: DEFAULT_OUTPUT_TOKENS).coerceAtMost(contextTokens)
                    val inputTokens = (limit?.get("input")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                        ?: contextTokens).coerceAtMost(contextTokens)
                    ModelMetadata(
                        id = model["id"]?.jsonPrimitive?.content ?: "",
                        providerId = providerId,
                        displayName = model["name"]?.jsonPrimitive?.content ?: model["id"]?.jsonPrimitive?.content.orEmpty(),
                        contextTokens = contextTokens,
                        inputTokens = inputTokens,
                        outputTokens = outputTokens,
                        supportsTools = model["tool_call"]?.jsonPrimitive?.booleanOrNull == true,
                        supportsVision = "image" in inputModalities || "video" in inputModalities || "pdf" in inputModalities,
                        // 图像输出能力：models.dev 的 modalities.output 标注，或 Nano Banana 系 id 后缀兜底
                        // （内置快照缺 output 模态时也能识别 gemini-*-image 模型）。
                        supportsImageOutput = "image" in outputModalities ||
                            (model["id"]?.jsonPrimitive?.content.orEmpty().endsWith("-image")),
                        supportsReasoning = model["reasoning"]?.jsonPrimitive?.booleanOrNull == true,
                        supportsCustomTemperature = model["temperature"]?.jsonPrimitive?.booleanOrNull == true,
                        reasoningLevels = reasoningLevels.takeIf { it.isNotEmpty() },
                        reasoningCanDisable = parseReasoningToggle(reasoningOptions),
                        reasoningBudgetMin = reasoningBudget?.first,
                        reasoningBudgetMax = reasoningBudget?.second,
                        inputCostUsdPerM = cost?.get("input")?.jsonPrimitive?.doubleOrNull,
                        outputCostUsdPerM = cost?.get("output")?.jsonPrimitive?.doubleOrNull,
                        cacheReadCostUsdPerM = cost?.get("cache_read")?.jsonPrimitive?.doubleOrNull,
                        cacheWriteCostUsdPerM = cost?.get("cache_write")?.jsonPrimitive?.doubleOrNull,
                        source = ModelMetadata.Source.MODELS_DEV
                    )
                }
            }
            return Catalog(
                byProvider = byProvider,
                lowerByProvider = byProvider.mapValues { (_, models) ->
                    models.mapKeys { (id, _) -> id.lowercase() }
                }
            )
        }

        /**
         * 模型 id 匹配：每轮完整名称（精确 → 忽略大小写）优先于已知后缀候选，再逐级剥离 vendor 前缀重试；
         * 所有候选落空后才去掉最后一个连字符后缀一次，每次查找都先偏好 provider，再退到全目录。
         */
        internal fun findMetadata(
            catalog: Catalog,
            type: ProviderType,
            modelId: String
        ): ModelMetadata? {
            val preferred = preferredProviders(type)
            val normalized = if (modelId.startsWith(MODELS_PREFIX, ignoreCase = true)) {
                modelId.substring(MODELS_PREFIX.length)
            } else {
                modelId
            }
            val names = (
                listOf(normalized) +
                    vendorStrippedCandidates(normalized) +
                    providerPrefixStrippedCandidates(normalized) +
                    separatorNormalizedCandidates(normalized)
                ).distinct()
            for (name in names) {
                lookup(catalog.byProvider, preferred, listOf(name))?.let { return it }
                lookup(catalog.lowerByProvider, preferred, listOf(name.lowercase()))?.let { return it }
                lookup(catalog.byProvider, preferred, strippedCandidates(name).drop(1))?.let { return it }
                lookup(catalog.lowerByProvider, preferred, strippedCandidates(name.lowercase()).drop(1))?.let { return it }
            }
            // 中转站常给模型名加渠道前缀（bai-deepseek-v4.1-flash-1214、bu-glm-...）。
            // 原名与已知后缀都匹配不到时，再剥一层短前缀；只接受剥后以已知模型家族开头
            // 且能精确命中的候选，避免把未知模型误认成目录里的其他模型。匹配不到会回退
            // 128k 默认窗口，导致 1M 窗口的模型在约 274k 时就被误判超限并提前压缩。
            val relayCandidates = names.mapNotNull { relayPrefixStrippedCandidate(it) }.distinct()
            for (candidate in relayCandidates) {
                lookup(catalog.byProvider, preferred, listOf(candidate))?.let { return it }
                lookup(catalog.lowerByProvider, preferred, listOf(candidate.lowercase()))?.let { return it }
            }
            // 前缀剥离后继续后缀剥离：bai-glm-5.3-flash-high、bai-deepseek-…-1214-preview
            // 这类渠道前缀 + 能力/预览后缀叠加的写法，剥完前缀还要再剥已知后缀才命中。
            // 精确命中优先于后缀命中，故单独一轮。
            for (candidate in relayCandidates) {
                lookup(catalog.byProvider, preferred, strippedCandidates(candidate).drop(1))
                    ?.let { return it }
                lookup(
                    catalog.lowerByProvider,
                    preferred,
                    strippedCandidates(candidate.lowercase()).drop(1)
                )?.let { return it }
            }
            for (name in names) {
                val lastDash = name.lastIndexOf('-')
                if (lastDash <= name.lastIndexOf('/') + 1) continue
                val candidate = name.substring(0, lastDash)
                lookup(catalog.byProvider, preferred, listOf(candidate))?.let { return it }
                lookup(catalog.lowerByProvider, preferred, listOf(candidate.lowercase()))?.let { return it }
            }
            return null
        }

        private fun preferredProviders(type: ProviderType): List<String> = when (type) {
            ProviderType.OPENAI -> listOf(
                "openai", "openrouter", "deepseek", "groq", "xai", "mistral",
                "togetherai", "alibaba", "moonshot", "github-copilot"
            )
            ProviderType.ANTHROPIC -> listOf("anthropic", "google-vertex-anthropic")
            ProviderType.GEMINI -> listOf("google", "google-vertex")
        }

        /** 在 [catalog]（键大小写已由调用方对齐）里按候选顺序查找：先偏好 provider，再全目录同名键。 */
        private fun lookup(
            catalog: Map<String, Map<String, ModelMetadata>>,
            preferred: List<String>,
            candidates: List<String>
        ): ModelMetadata? {
            for (candidate in candidates) {
                for (provider in preferred) {
                    catalog[provider]?.get(candidate)?.let { return it }
                }
                catalog.values.firstNotNullOfOrNull { models -> models[candidate] }?.let { return it }
            }
            return null
        }

        /**
         * 逐级剥离 vendor 前缀后的候选（`z-ai/glm-5.3-flash` → `glm-5.3-flash`，
         * `@cf/zai-org/glm-5.3-flash` → `zai-org/glm-5.3-flash` → `glm-5.3-flash`）。
         */
        private fun vendorStrippedCandidates(modelId: String): List<String> {
            val candidates = mutableListOf<String>()
            var current = modelId
            while (true) {
                val slash = current.indexOf('/')
                if (slash < 0 || slash == current.lastIndex) break
                current = current.substring(slash + 1)
                candidates.add(current)
            }
            return candidates
        }

        private val KNOWN_MODEL_FAMILY_PREFIXES = listOf(
            "deepseek-", "glm-", "qwen", "kimi-", "minimax-", "gemini-", "claude-",
            "gpt-", "llama-", "mistral-", "grok-", "doubao-", "hunyuan-", "ernie-",
            "phi-", "command-", "nova-"
        )

        /** 剥离一层中转站渠道前缀，如 `bai-deepseek-v4.1-flash-1214` -> `deepseek-v4.1-flash-1214`。 */
        private fun relayPrefixStrippedCandidate(modelId: String): String? {
            val base = modelId.substringAfterLast('/')
            val dash = base.indexOf('-')
            if (dash !in 2..16) return null
            val prefix = base.substring(0, dash)
            if (!prefix.all { it.isLetterOrDigit() }) return null
            val candidate = base.substring(dash + 1)
            val lower = candidate.lowercase()
            return candidate.takeIf {
                '-' in it && KNOWN_MODEL_FAMILY_PREFIXES.any(lower::startsWith)
            }
        }

        /** 生成匹配候选：原始 id 在前，随后迭代剥离常见后缀（能力后缀、日期、版本、OpenRouter 冒号后缀及括号形式）。 */
        private fun strippedCandidates(modelId: String): List<String> {
            val candidates = mutableListOf(modelId)
            var current = modelId
            var changed: Boolean
            do {
                changed = false
                val lower = current.lowercase()
                for (suffix in MODEL_SUFFIXES) {
                    if (current.length > suffix.length && lower.endsWith(suffix)) {
                        current = current.dropLast(suffix.length)
                        candidates.add(current)
                        changed = true
                        break
                    }
                }
                if (changed) continue
                for (suffix in COLON_SUFFIXES) {
                    if (current.length > suffix.length && lower.endsWith(suffix)) {
                        current = current.dropLast(suffix.length)
                        candidates.add(current)
                        changed = true
                        break
                    }
                }
                if (changed) continue
                if (current.endsWith(")")) {
                    val open = current.lastIndexOf('(')
                    if (open > 0) {
                        val candidate = current.substring(0, open).trimEnd('-', '_', ' ')
                        if (candidate.isNotEmpty() && candidate != current) {
                            current = candidate
                            candidates.add(current)
                            changed = true
                            continue
                        }
                    }
                }
                val dateMatch = MODEL_DATE_SUFFIX.find(current)
                if (dateMatch != null && dateMatch.range.first > 0) {
                    val candidate = current.removeRange(dateMatch.range)
                    if (candidate.isNotEmpty()) {
                        current = candidate
                        candidates.add(current)
                        changed = true
                    }
                }
            } while (changed)
            return candidates
        }

        /**
         * 剥离常见 Bedrock / 代理风格前缀：`us.anthropic.claude-...`、`anthropic:claude-...`、
         * `openai/gpt-...` 的斜杠前缀由 [vendorStrippedCandidates] 处理，这里只处理点号与冒号前缀。
         */
        /** 一些中转站把模型名写成 `claude-3.5-sonnet` / `gemini_2_5_pro`，生成统一分隔符候选。 */
        private fun separatorNormalizedCandidates(modelId: String): List<String> {
            val hyphen = modelId.replace('.', '-').replace('_', '-')
            val dotted = modelId.replace('_', '-')
            return listOf(hyphen, dotted).filter { it != modelId && it.isNotBlank() }
        }

        private fun providerPrefixStrippedCandidates(modelId: String): List<String> {
            val candidates = mutableListOf<String>()
            var current = modelId
            while (true) {
                val dot = current.indexOf('.')
                val colon = current.indexOf(':')
                val sep = listOf(dot, colon).filter { it > 0 }.minOrNull() ?: break
                val prefix = current.substring(0, sep).lowercase()
                if (prefix !in PROVIDER_PREFIXES) break
                current = current.substring(sep + 1)
                if (current.isBlank()) break
                candidates.add(current)
            }
            return candidates
        }

        const val TAG = "ModelMetadataService"
        const val ASSET_FILE_NAME = "api.official.json"

        /** 承载 models.dev 全量快照的独立数据分支（CI 每日同步，main 只保留人工提交）。 */
        const val MODELS_BRANCH = "data"

        /** 统一拉取器中的仓库相对路径：本仓库维护的 models.dev 全量快照（CI 每日同步至 [MODELS_BRANCH]）。 */
        const val MODELS_REPO_PATH = "data/models.json"
        const val DEFAULT_CONTEXT_TOKENS = 128_000
        const val DEFAULT_OUTPUT_TOKENS = 64_000
        const val FREE_OUTPUT_TOKENS = 640_000

        /** Gemini 风格的模型 id 前缀（`models/gemini-2.5-pro`），匹配前剥离，忽略大小写。 */
        private const val MODELS_PREFIX = "models/"

        /** 兜底模糊匹配：依次尝试剥离的模型 id 后缀（按匹配顺序，能力变体在后）。 */
        private val MODEL_SUFFIXES = listOf(
            "-non-thinking", "-thinking", "-reasoning", "-preview", "-latest",
            "-experimental", "-exp", "-beta", "-instruct", "-chat", "-base", "-it",
            "-high", "-low", "-medium", "-minimal", "-xhigh", "-max",
            "-fp8", "-bf16", "-int4", "-int8", "-awq", "-gptq", "-gguf", "-q4_0", "-q8_0",
            "(thinking)", "(non-thinking)", "(xhigh)", "(high)", "(low)", "(medium)", "(free)", "(beta)"
        )

        /** OpenRouter 等聚合渠道的冒号后缀（`model:free` / `model:nitro`）。 */
        private val COLON_SUFFIXES = listOf(
            ":free", ":nitro", ":online", ":extended", ":exacto", ":floor", ":thinking"
        )

        /** 日期 / 版本 / 修订版本后缀：`-20250514`、`-2025-05-14`、`-v2`、`:0`。 */
        private val MODEL_DATE_SUFFIX = Regex(
            "(?i)(?:[-_]\\d{8}|[-_]\\d{4}-\\d{2}-\\d{2}|[-_]v\\d+(?:\\.\\d+)?|:\\d+)$"
        )

        /** 常见云厂商 / 代理前缀（Bedrock 的 `us.anthropic.`、聚合站点的 `provider:`）。 */
        private val PROVIDER_PREFIXES = setOf(
            "us", "eu", "ap", "apac", "global",
            "openai", "anthropic", "google", "google-vertex", "google-vertex-anthropic",
            "meta", "mistral", "cohere", "amazon", "bedrock", "deepseek", "xai",
            "moonshot", "moonshotai", "alibaba", "qwen", "zhipu", "zhipuai", "z-ai",
            "groq", "together", "togetherai", "fireworks", "openrouter", "azure",
            "vertex", "github", "github-copilot", "minimax", "minimax-cn",
            "nvidia", "perplexity"
        )
    }
}
