package com.hulicode.feature.settings.presentation.section

import android.content.Context
import com.hulicode.R
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.settings.data.local.CustomModelMetadataStore
import com.hulicode.feature.settings.data.remote.ModelApiService
import com.hulicode.feature.agent.data.repository.CompactionModelSettingsRepository
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ImageGenModelSettingsRepository
import com.hulicode.feature.agent.data.repository.SubagentTierSettingsRepository
import com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository
import com.hulicode.feature.agent.data.repository.VisionModelSettingsRepository
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.DashboardContext
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ModelTestResult
import com.hulicode.feature.agent.domain.provider.model.ProviderDashboardState
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.concurrencyGateId
import com.hulicode.feature.agent.domain.provider.model.effectiveMaxConcurrentRequests
import com.hulicode.feature.agent.domain.provider.model.mergeModelMetadata
import com.hulicode.feature.agent.domain.provider.model.modelMetadataKey
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.settings.domain.service.ProviderDashboardRunner
import com.hulicode.feature.settings.presentation.FetchState
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@ViewModelScoped
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ProviderSettingsStateHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: AIProviderRepository,
    private val modelApiService: ModelApiService,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter,
    private val modelMetadataService: ModelMetadataSource,
    private val providerDashboardRunner: ProviderDashboardRunner,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val visionModelSettingsRepository: VisionModelSettingsRepository,
    private val imageGenModelSettingsRepository: ImageGenModelSettingsRepository,
    private val compactionModelSettingsRepository: CompactionModelSettingsRepository,
    private val titleModelSettingsRepository: TitleModelSettingsRepository,
    private val subagentTierSettingsRepository: SubagentTierSettingsRepository,
    private val customModelMetadataStore: CustomModelMetadataStore
) : SectionStateHolder() {
    private val _providers = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    val providers: StateFlow<List<AIProviderConfig>> = _providers.asStateFlow()

    private val _fetchState = MutableStateFlow<FetchState>(FetchState.Idle)
    val fetchState: StateFlow<FetchState> = _fetchState.asStateFlow()

    private val _testResults = MutableStateFlow<Map<String, ModelTestResult>>(emptyMap())
    val testResults: StateFlow<Map<String, ModelTestResult>> = _testResults.asStateFlow()

    /** 模型元数据缓存，键为 [modelMetadataKey]（渠道 + 模型）——单价与能力都可能因渠道而异。 */
    private val _modelMetadata = MutableStateFlow<Map<String, ModelMetadata>>(emptyMap())
    val modelMetadata: StateFlow<Map<String, ModelMetadata>> = _modelMetadata.asStateFlow()

    private val _testing = MutableStateFlow<Set<String>>(emptySet())
    val testing: StateFlow<Set<String>> = _testing.asStateFlow()

    private val _dashboardTestState = MutableStateFlow<ProviderDashboardState>(ProviderDashboardState.Idle)
    val dashboardTestState: StateFlow<ProviderDashboardState> = _dashboardTestState.asStateFlow()

    private val _dashboardScripts = MutableStateFlow<List<String>>(emptyList())
    /** 可用面板脚本文件名（打开脚本选择器时经 [loadDashboardScripts] 异步加载）。 */
    val dashboardScripts: StateFlow<List<String>> = _dashboardScripts.asStateFlow()

    private val _providerDashboards = MutableStateFlow<Map<String, ProviderDashboardState>>(emptyMap())
    val providerDashboards: StateFlow<Map<String, ProviderDashboardState>> = _providerDashboards.asStateFlow()

    override fun onAttached() {
        viewModelScope.launch {
            repository.getAllProviders()
                .collectLatest { _providers.value = it }
        }
    }

    fun setProviderEnabled(id: String, isEnabled: Boolean) {
        viewModelScope.launch {
            repository.setProviderEnabled(id, isEnabled)
        }
    }

    /** 批量启用 / 停用提供商（列表多选批量操作）。 */
    fun setProvidersEnabled(ids: Collection<String>, isEnabled: Boolean) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            repository.setProvidersEnabled(ids, isEnabled)
        }
    }

    fun saveProvider(provider: AIProviderConfig) {
        viewModelScope.launch {
            val removedModels = (repository.getProviderById(provider.id)?.models ?: emptyList())
                .toSet() - provider.models.toSet()
            repository.saveProvider(provider)
            if (removedModels.isNotEmpty()) cleanupRemovedModels(provider, removedModels)
            // 保存后重置该提供商在内存中的面板状态，以便主页即时以最新脚本与配置重新加载
            _providerDashboards.update { it - provider.id }
        }
    }

    /**
     * 模型被移出列表后，清掉仍指向它的各处选中态，否则主页与各专用模型仍会拿已删除的模型发请求。
     * 会话绑定模型不在此清理，由 resolveProviderConfig / AIChatPanel 读取时校验回退，避免遍历全部历史会话。
     */
    private suspend fun cleanupRemovedModels(provider: AIProviderConfig, removed: Set<String>) {
        if (provider.selectedModel in removed) {
            repository.setSelectedModel(provider.id, provider.models.firstOrNull() ?: "")
        }
        if (defaultModelSettingsRepository.getDefaultProviderId() == provider.id &&
            defaultModelSettingsRepository.getDefaultModel() in removed
        ) {
            defaultModelSettingsRepository.clear()
        }
        if (visionModelSettingsRepository.getVisionProviderId() == provider.id &&
            visionModelSettingsRepository.getVisionModel() in removed
        ) {
            visionModelSettingsRepository.clear()
        }
        if (imageGenModelSettingsRepository.getImageGenProviderId() == provider.id &&
            imageGenModelSettingsRepository.getImageGenModel() in removed
        ) {
            imageGenModelSettingsRepository.clear()
        }
        if (compactionModelSettingsRepository.getCompactionProviderId() == provider.id &&
            compactionModelSettingsRepository.getCompactionModel() in removed
        ) {
            compactionModelSettingsRepository.clear()
        }
        if (titleModelSettingsRepository.getTitleProviderId() == provider.id &&
            titleModelSettingsRepository.getTitleModel() in removed
        ) {
            titleModelSettingsRepository.clear()
        }
        // 档位绑定的是 provider + model，提供商整个被删时按 provider 直接清档。
        subagentTierSettingsRepository.clearTiersUsingProvider(provider.id)
    }

    /**
     * 供应商被删后清掉仍指向它的专用模型选中态（默认/视觉/生图/压缩/标题/
     * 子代理档位），否则这些引用成孤儿、运行时才失败。此前 UI 删除路径
     * 只删供应商行，清理只在 appControl 删除时做。
     */
    private suspend fun cleanupDeletedProvider(id: String) {
        if (defaultModelSettingsRepository.getDefaultProviderId() == id) {
            defaultModelSettingsRepository.clear()
        }
        if (visionModelSettingsRepository.getVisionProviderId() == id) {
            visionModelSettingsRepository.clear()
        }
        if (imageGenModelSettingsRepository.getImageGenProviderId() == id) {
            imageGenModelSettingsRepository.clear()
        }
        if (compactionModelSettingsRepository.getCompactionProviderId() == id) {
            compactionModelSettingsRepository.clear()
        }
        if (titleModelSettingsRepository.getTitleProviderId() == id) {
            titleModelSettingsRepository.clear()
        }
        subagentTierSettingsRepository.clearTiersUsingProvider(id)
    }

    fun deleteProvider(id: String) {
        viewModelScope.launch {
            repository.deleteProvider(id)
            cleanupDeletedProvider(id)
        }
    }

    /** 批量删除提供商（列表多选批量操作）。 */
    fun deleteProviders(ids: Collection<String>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            repository.deleteProviders(ids)
            ids.forEach { cleanupDeletedProvider(it) }
        }
    }

    /** 提供商列表长按拖拽排序：同步更新内存顺序（reorderable 库要求 onMove 返回前列表已更新，否则拖拽项闪烁），再异步持久化 sortOrder。 */
    fun reorderProviders(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        val current = _providers.value
        if (fromIndex !in current.indices || toIndex !in current.indices) return
        val reordered = current.toMutableList().apply {
            add(toIndex, removeAt(fromIndex))
        }
        _providers.value = reordered
        viewModelScope.launch {
            repository.reorderProviders(reordered)
        }
    }

    fun fetchModels(provider: AIProviderConfig) {
        viewModelScope.launch {
            _fetchState.value = FetchState.Loading
            requestConcurrencyLimiter.withPermit(provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()) {
                modelApiService.fetchModels(provider.effectiveBaseUrl(), provider.firstUsableApiKey, provider.type, provider.useFullUrl, provider.customHeaders, provider.vendorProfileId, provider.effectiveModel)
            }.onSuccess { result ->
                _fetchState.value = FetchState.Success(result.models, result.debugInfo)
                // 只在 resolveModelMetadata 的目录结果之后写回 API 元数据，避免异步覆盖竞态；
                // 同时落进 CustomModelMetadataStore，让运行期压缩/预算计算也用真实窗口。
                resolveModelMetadata(provider.id, provider.type, result.models)
                if (result.apiMetadata.isNotEmpty()) {
                    customModelMetadataStore.putApiMetadataBatch(provider.id, result.apiMetadata)
                    _modelMetadata.update { current ->
                        current + result.apiMetadata.mapKeys { (model, _) -> modelMetadataKey(provider.id, model) }
                    }
                }
            }.onFailure { error ->
                val debug = (error as? com.hulicode.feature.settings.data.remote.FetchModelsException)?.debugInfo
                _fetchState.value = FetchState.Error(
                    error.message ?: context.getString(R.string.settings_models_fetch_failed),
                    debug
                )
            }
        }
    }

    /** 添加模型自动填充的供应商 /models 拉取缓存（5 分钟，同端点+Key 指纹）。 */
    @Volatile
    private var apiMetadataCache: Triple<String, Long, Map<String, ModelMetadata>>? = null

    /**
     * 添加/编辑模型自动填充：先查已拉取缓存，再向供应商 /models 拉取
     * 该模型配置（窗口/能力/思考档位/价格，5 分钟缓存防逐字输入反复
     * 请求），与 models.dev 目录合并（接口字段优先、能力取并集）；
     * 拉取失败静默回退目录结果，不阻断手动填写。
     */
    suspend fun resolveAutoModelMetadata(
        type: ProviderType,
        modelId: String,
        providerId: String? = null,
        provider: AIProviderConfig? = null
    ): ModelMetadata {
        val key = providerId?.takeIf { it.isNotBlank() }?.let { modelMetadataKey(it, modelId) }
        if (key != null) {
            val cached = _modelMetadata.value[key]
            if (cached != null && cached.contextTokens > 0) return cached
        }
        // 钉扎免费条目走 resolve（带 providerId 判定 1M 窗口）；其余走
        // resolveAuto，同名 huli-free 不套免费窗口。
        val catalog = if (provider?.isPinnedFreeProvider == true) {
            modelMetadataService.resolve(provider.id, type, modelId)
        } else {
            modelMetadataService.resolveAuto(type, modelId)
        }
        val config = provider ?: return catalog
        if (config.baseUrl.isBlank() || !config.hasUsableApiKey) return catalog
        val fingerprint = listOf(
            config.id, config.type.name, config.effectiveBaseUrl(),
            config.firstUsableApiKey.hashCode().toString(), config.useFullUrl.toString()
        ).joinToString("|")
        val now = System.currentTimeMillis()
        val apiMetadata = apiMetadataCache
            ?.takeIf { it.first == fingerprint && now - it.second < 5 * 60_000L }
            ?.third
            ?: runCatching {
                // 拉模型同样占并发许可：免费条目共用共享 gate，不能旁路并发 2。
                requestConcurrencyLimiter.withPermit(
                    config.concurrencyGateId(), config.effectiveMaxConcurrentRequests()
                ) {
                    modelApiService.fetchModels(
                        config.effectiveBaseUrl(), config.firstUsableApiKey,
                        config.type, config.useFullUrl, config.customHeaders,
                        config.vendorProfileId, config.effectiveModel
                    )
                }.getOrNull()?.apiMetadata.orEmpty()
            }.getOrDefault(emptyMap()).also { fetched ->
                apiMetadataCache = Triple(fingerprint, now, fetched)
                if (fetched.isNotEmpty() && config.id.isNotBlank()) {
                    customModelMetadataStore.putApiMetadataBatch(config.id, fetched)
                }
            }
        val fromApi = apiMetadata[modelId] ?: return catalog
        val merged = mergeModelMetadata(modelId, catalog, fromApi, capabilityOr = true)
        if (key != null) {
            _modelMetadata.update { it + (key to merged) }
        }
        return merged
    }

    fun resolveModelMetadata(providerId: String, type: ProviderType, modelIds: List<String>) {
        val normalizedIds = modelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (normalizedIds.isEmpty()) return
        viewModelScope.launch {
            val metadata = modelMetadataService.resolveAll(providerId, type, normalizedIds)
            _modelMetadata.update { current ->
                current + metadata.mapKeys { (model, _) -> modelMetadataKey(providerId, model) }
            }
        }
    }

    /**
     * 加载所有已启用 provider 的全部模型元数据，合并进 [modelMetadata]。
     * 供「识图模型」等需要展示跨 provider 模型能力标签的页面在进入时调用--
     * 这些页面不像 ProviderEditor 那样会在编辑单个 provider 时顺带 resolve，
     * 不主动加载则 map 为空、所有模型都被误判为不支持图片。
     *
     * 实现要点（避免设置页卡顿）：
     * - 单协程顺序处理各 provider：首个 resolveAll 触发 catalog 加载（内存/磁盘 24h 缓存/内置 assets）并写入内存缓存，
     *   后续 provider 命中缓存。resolve 链路不发网络请求，models.dev 刷新统一由 App 启动时异步触发。
     * - 全部解析完一次性 update，避免多次 emit 导致设置页反复重组。
     */
    fun loadAllModelMetadata() {
        val enabled = _providers.value.filter { it.isEnabled }
        if (enabled.isEmpty()) return
        viewModelScope.launch {
            val resolved = mutableMapOf<String, ModelMetadata>()
            for (provider in enabled) {
                val ids = provider.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ids.isEmpty()) continue
                modelMetadataService.resolveAll(provider.id, provider.type, ids)
                    .forEach { (model, meta) -> resolved[modelMetadataKey(provider.id, model)] = meta }
            }
            if (resolved.isNotEmpty()) {
                _modelMetadata.update { it + resolved }
            }
        }
    }

    fun resetFetchState() {
        _fetchState.value = FetchState.Idle
    }

    fun testModel(provider: AIProviderConfig, model: String) {
        viewModelScope.launch {
            _testing.update { it + model }
            val result = requestConcurrencyLimiter.withPermit(provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()) {
                modelApiService.testModel(provider.effectiveBaseUrl(), provider.firstUsableApiKey, provider.type, provider.useFullUrl, provider.useResponseApi, model, provider.customHeaders, provider.vendorProfileId)
            }
            _testResults.update { it + (model to result) }
            _testing.update { it - model }
        }
    }

    /**
     * 主页模型弹层用：直接跑一次连通性测试并返回结果。
     * 不落 ViewModel 状态——弹层跨多个 provider，同名模型会撞 key，
     * 测试中的行集合与结果由弹层自己按 provider+模型持有。
     */
    suspend fun runModelTest(provider: AIProviderConfig, model: String): ModelTestResult =
        requestConcurrencyLimiter.withPermit(provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()) {
            modelApiService.testModel(provider.effectiveBaseUrl(), provider.firstUsableApiKey, provider.type, provider.useFullUrl, provider.useResponseApi, model, provider.customHeaders, provider.vendorProfileId)
        }

    fun clearTestResults() {
        _testResults.value = emptyMap()
        _testing.value = emptySet()
    }

    /**
     * 加载可用面板脚本列表（打开脚本选择器时调用）。经引擎在 IO 线程枚举，
     * 远程模式下即远端 `~/.hulicode/scripts`，避免在主线程上做 SFTP 枚举。
     */
    fun loadDashboardScripts() {
        viewModelScope.launch {
            _dashboardScripts.value = withContext(Dispatchers.IO) {
                providerDashboardRunner.listAvailableScripts()
            }
        }
    }

    fun testDashboardScript(provider: AIProviderConfig, scriptPath: String) {
        viewModelScope.launch {
            _dashboardTestState.value = ProviderDashboardState.Loading
            providerDashboardRunner.runScript(provider, scriptPath)
                .onSuccess { result ->
                    _dashboardTestState.value = ProviderDashboardState.Success(result)
                }
                .onFailure { error ->
                    _dashboardTestState.value = ProviderDashboardState.Error(
                        error.message ?: context.getString(R.string.dashboard_exec_failed),
                        error.localizedMessage ?: ""
                    )
                }
        }
    }

    fun clearDashboardTestState() {
        _dashboardTestState.value = ProviderDashboardState.Idle
    }

    fun refreshProviderDashboard(
        provider: AIProviderConfig,
        context: DashboardContext? = null,
        force: Boolean = false
    ) {
        if (provider.dashboardScriptPath.isBlank()) {
            _providerDashboards.update { it - provider.id }
            return
        }
        val current = _providerDashboards.value[provider.id]
        if (!force && current is ProviderDashboardState.Success) return
        if (current is ProviderDashboardState.Loading) return

        // 已有 Success 时不切 Loading，避免 UI 高度塌缩再恢复（收起→展开闪烁）
        val showLoading = current !is ProviderDashboardState.Success
        viewModelScope.launch {
            if (showLoading) {
                _providerDashboards.update { it + (provider.id to ProviderDashboardState.Loading) }
            }
            providerDashboardRunner.runScript(provider, context = context)
                .onSuccess { result ->
                    _providerDashboards.update { it + (provider.id to ProviderDashboardState.Success(result)) }
                }
                .onFailure { error ->
                    // 函数参数 context: DashboardContext 遮蔽了类的 ApplicationContext；
                    // 且此处位于 launch{} 内，this 已变为 CoroutineScope，必须用类标签限定
                    _providerDashboards.update { it + (provider.id to ProviderDashboardState.Error(error.message ?: this@ProviderSettingsStateHolder.context.getString(R.string.dashboard_query_failed))) }
                }
        }
    }

    fun selectModel(providerId: String, model: String) {
        viewModelScope.launch {
            repository.setSelectedModel(providerId, model)
        }
    }
}
