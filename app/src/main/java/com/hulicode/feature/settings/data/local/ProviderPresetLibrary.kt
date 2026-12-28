package com.hulicode.feature.settings.data.local

import android.content.Context
import com.hulicode.core.net.RepoDataFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 内置/动态 provider 的展示预设：包含 name/type/baseUrl 及推荐与推广扩展属性。 */
@Serializable
data class ProviderPreset(
    val id: String,
    val name: String,
    /** 协议类型：OPENAI / ANTHROPIC / GEMINI。 */
    val type: String,
    /** Base URL，选中后自动填充，可在编辑页修改。 */
    val baseUrl: String,
    /** 关联的模型 id 列表（可选，选中后导入为可用模型）。 */
    val models: List<String> = emptyList(),
    /** 是否推荐/置顶 */
    val isRecommended: Boolean = false,
    /** 徽标/标签文案（如「推荐」、「赞助」） */
    val badge: String? = null,
    /** 供应商官网或推广注册链接 */
    val websiteUrl: String? = null,
    /** 特性/福利标签列表（如 ["注册送10元"]） */
    val tags: List<String> = emptyList()
)

/**
 * 官方及自定义 provider 预设库：
 * 采用双轨机制：
 * 1. 启动时由后台异步预热拉取（[refreshFromNetworkIfStale]），写磁盘并更新内存 [cached]；
 * 2. 任何 UI 读取（[loadOfficial]）均同步从「内存 -> 磁盘已下载文件 -> 内置 assets」读取，
 *    绝对不发起网络请求，毫秒级直接返回。
 */
object ProviderPresetLibrary {
    const val PROVIDERS_ASSET_FILE_NAME = "providers.json"
    const val REMOTE_PROVIDERS_PATH = "data/providers.json"

    /** 远程预设条数上限（与仓库数据校验一致）。 */
    private const val MAX_PRESETS = 20

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cached: List<ProviderPreset>? = null

    @Volatile
    private var lastRefreshAttemptMs = 0L

    /**
     * 远程预设运行时钉扎（与 scripts/check-data-files.py 同口径）：镜像/CDN 内容不可信，
     * 已知 id 的主机/端口/路径/type/models 必须全部命中钉扎表，未知 id 一律丢弃——
     * 新增预设须随 App 版本更新钉扎表，不能靠远程数据悄悄塞一个把 Key 发往陌生
     * 主机、陌生端口/路径、换协议类型或注入未钉扎模型 id 的「推荐」供应商。
     * websiteUrl 同样只放行白名单主机。无签名基础设施时这是能落地的最强校验；
     * 签名（仓库侧私钥签 data 文件、App 内置公钥验签）仍待补。
     */
    internal data class PinnedProvider(
        val hosts: Set<String>,
        /** 允许的显式端口（null 表示 URL 不得带端口，即默认 443）。 */
        val ports: Set<Int?>,
        /** 允许的 baseUrl 路径（精确匹配）。 */
        val paths: Set<String>,
        val types: Set<String>,
        /** 允许的模型 id 全集；远程列表中未钉扎的模型被剥掉。 */
        val models: Set<String>
    )

    internal val PINNED_PROVIDERS: Map<String, PinnedProvider> = mapOf(
        "hulicode" to PinnedProvider(
            hosts = setOf("aiapi.huliaiya.icu"),
            ports = setOf(null, 443),
            paths = setOf("", "/"),
            types = setOf("OPENAI"),
            // 公益站模型由网关账号体系下发，预设不携带模型 id；远程注入的一律剥掉。
            models = emptySet()
        )
    )

    /** 兼容旧引用：id → 钉扎主机集。 */
    internal val PINNED_PROVIDER_HOSTS: Map<String, Set<String>> =
        PINNED_PROVIDERS.mapValues { it.value.hosts }
    private val ALLOWED_WEBSITE_HOSTS = setOf("qun.qq.com")
    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9_-]*$")

    internal fun sanitize(list: List<ProviderPreset>): List<ProviderPreset> {
        val seenIds = mutableSetOf<String>()
        return list.take(MAX_PRESETS).mapNotNull { p ->
            val id = p.id.trim().lowercase()
            if (!ID_PATTERN.matches(id) || !seenIds.add(id)) return@mapNotNull null
            val pinned = PINNED_PROVIDERS[id] ?: return@mapNotNull null
            val type = p.type.uppercase()
            if (type !in pinned.types) return@mapNotNull null
            val base = runCatching { java.net.URI(p.baseUrl.trim()) }.getOrNull() ?: return@mapNotNull null
            val explicitPort = if (base.port == -1) null else base.port
            if (base.scheme != "https" || base.host?.lowercase() !in pinned.hosts ||
                explicitPort !in pinned.ports ||
                (base.path ?: "") !in pinned.paths ||
                base.userInfo != null || base.rawQuery != null || base.rawFragment != null
            ) return@mapNotNull null
            val name = p.name.filter { !it.isISOControl() }.trim().take(80)
            if (name.isEmpty()) return@mapNotNull null
            val site = p.websiteUrl?.let { raw ->
                val u = runCatching { java.net.URI(raw.trim()) }.getOrNull()
                val q = u?.rawQuery.orEmpty().lowercase()
                if (u == null || u.scheme != "https" || u.host?.lowercase() !in ALLOWED_WEBSITE_HOSTS ||
                    (u.port != -1 && u.port != 443) || u.rawFragment != null ||
                    u.userInfo != null ||
                    listOf("authkey=", "token=", "api_key=", "apikey=", "secret=", "password=").any { it in q }
                ) null else raw.trim()
            }
            p.copy(
                id = id, type = type, baseUrl = p.baseUrl.trim(), websiteUrl = site,
                name = name,
                badge = p.badge?.filter { !it.isISOControl() }?.trim()?.take(24)?.takeIf { it.isNotEmpty() },
                // 模型 id 同样钉扎：只保留钉扎表内的，未钉扎的一律剥掉。
                models = p.models.map { it.trim() }
                    .filter { it in pinned.models }
                    .distinct().take(256),
                tags = p.tags.map { it.filter { c -> !c.isISOControl() }.trim().take(40) }
                    .filter { it.isNotEmpty() }.take(8)
            )
        }
    }

    /** 解析 + 清洗 + 排序；清洗后为空返回空表，调用方必须回退 assets、不得缓存空结果。 */
    internal fun parseAndSanitize(content: String): List<ProviderPreset> {
        val parsed = runCatching { json.decodeFromString<List<ProviderPreset>>(content) }.getOrNull()
            ?: return emptyList()
        return sanitize(parsed).sortedWith(
            compareByDescending<ProviderPreset> { it.isRecommended }
                .thenBy { it.name.lowercase() }
        )
    }

    /**
     * 仅供 App 启动阶段（AIEditorApp）在后台协程异步调用：
     * 走 RepoDataFetcher 测活拉取最新配置并持久化，失败完全静默。
     * [mirrorProvider] 返回偏好设置里的 GitHub 加速镜像（空 / null 表示直连），由调用方经依赖注入提供。
     */
    suspend fun refreshFromNetworkIfStale(
        context: Context,
        mirrorProvider: suspend () -> String? = { null }
    ) = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() - lastRefreshAttemptMs < 6 * 60 * 60 * 1000L) return@withContext
        lastRefreshAttemptMs = System.currentTimeMillis()

        // 双节点互证后才落盘：单个镜像首成功不再毒化 12h 缓存。
        val fetcher = RepoDataFetcher(
            context, mirrorProvider = mirrorProvider, requireCorroboration = true
        )
        val remoteResult = runCatching { fetcher.fetch(REMOTE_PROVIDERS_PATH) }.getOrNull()
        val remoteContent = when (remoteResult) {
            is RepoDataFetcher.FetchResult.Success -> remoteResult.content
            is RepoDataFetcher.FetchResult.FallbackDiskCache -> remoteResult.content
            else -> null
        }

        if (!remoteContent.isNullOrBlank()) {
            // 清洗后为空（镜像投毒/格式漂移）绝不写缓存：否则公益站卡片永久消失
            // 且 loadOfficial 拿空表不再回退 assets。保留旧缓存/走 assets 兜底。
            val sorted = parseAndSanitize(remoteContent)
            if (sorted.isNotEmpty()) {
                cached = sorted
            }
        }
    }

    /**
     * UI 专用快速同步读取：
     * 顺序：内存缓存 -> 磁盘下载文件 -> assets 内置文件。
     * 纯本地 IO，绝对不发任何网络请求，秒级返回。
     */
    fun loadOfficial(context: Context): List<ProviderPreset> {
        cached?.takeIf { it.isNotEmpty() }?.let { return it }

        // 1. 尝试直接读取本地磁盘缓存文件（由 RepoDataFetcher 写入）；
        //    清洗后为空视为缓存已被毒化，继续回退 assets，不缓存空表。
        // 磁盘缓存超过 24h 不再采信，回退内置 assets（毒化缓存不能无限期生效）。
        val diskContent = RepoDataFetcher(context)
            .readLocalCache(REMOTE_PROVIDERS_PATH, maxAgeMs = 24 * 60 * 60 * 1000L)
        if (!diskContent.isNullOrBlank()) {
            val sorted = parseAndSanitize(diskContent)
            if (sorted.isNotEmpty()) {
                cached = sorted
                return sorted
            }
        }

        // 2. 兜底读取内置 assets（必定存在，必定瞬间返回）
        val fallback = loadFromAssets(context)
        if (fallback.isNotEmpty()) cached = fallback
        return fallback
    }

    private fun loadFromAssets(context: Context): List<ProviderPreset> = runCatching {
        val text = context.assets.open(PROVIDERS_ASSET_FILE_NAME).bufferedReader().use { it.readText() }
        parseAndSanitize(text)
    }.getOrDefault(emptyList())
}
