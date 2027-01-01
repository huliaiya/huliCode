package com.hulicode.feature.plugin.data.index

import android.content.Context
import android.graphics.BitmapFactory
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.GitHubApi
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.applyGitHubMirror
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.domain.PluginApi
import com.hulicode.feature.plugin.domain.PluginManifestParser
import com.hulicode.feature.plugin.domain.SemVer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class PluginIndexSnapshot(
    val index: PluginIndexDocument,
    val stale: Boolean,
    val fetchedAt: Long
)

internal data class PluginStoreRanking(
    val scores: Map<String, Double?>,
    val generatedAt: Long,
    val repositories: Map<String, String>,
    val periods: List<PluginStoreRankingPeriod>,
    val recommendationPriorities: Map<String, List<Long>>
)

internal data class PluginStoreRankingPeriod(val startsAt: Long, val recommendations: List<String>)

data class PluginLogoCacheEntry(
    val file: File,
    val isFresh: Boolean,
    val lastModified: Long
)

/** 一条 Release 更新日志；[body] 是 Release 正文的 Markdown。 */
data class PluginReleaseNote(
    val tag: String,
    val title: String?,
    val publishedAt: String?,
    val body: String,
    val prerelease: Boolean
)

/**
 * 商店详情页的 GitHub 仓库指标：[downloads] 是该插件最近 300 个 Release 中
 * 所有版本 zip 资产的下载量之和，[releases] 是只包含该插件资产的 Release 更新日志（新到旧）。
 */
data class PluginRepoStats(
    val stars: Int?,
    val downloads: Long?,
    val releases: List<PluginReleaseNote>,
    val fetchedAt: Long,
    /** 网络刷新失败时返回了过期缓存。 */
    val stale: Boolean = false
)

internal const val PLUGIN_LOGO_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
internal const val PLUGIN_INDEX_CACHE_TTL_MS = 60L * 60 * 1000
internal const val PLUGIN_REPO_STATS_CACHE_TTL_MS = 60L * 60 * 1000

internal fun isPluginIndexCacheFresh(lastFetchedAt: Long, now: Long): Boolean =
    lastFetchedAt > 0L && now - lastFetchedAt < PLUGIN_INDEX_CACHE_TTL_MS

internal fun isPluginLogoCacheFresh(lastModified: Long, now: Long): Boolean =
    now - lastModified < PLUGIN_LOGO_CACHE_TTL_MS

internal fun isPluginRepoStatsCacheFresh(fetchedAt: Long, now: Long): Boolean =
    fetchedAt > 0L && now - fetchedAt < PLUGIN_REPO_STATS_CACHE_TTL_MS

data class PluginReleaseAsset(
    val version: String,
    val name: String,
    val url: String,
    val size: Long,
    /** GitHub API 返回的资产摘要（`sha256:<hex>`），经直连 api.github.com 取得，作为镜像下载的钉扎值。 */
    val digest: String? = null,
    /** 索引条目钉扎的包 SHA-256（裸 hex）；非空时与 [digest] 一并校验。 */
    val indexSha256: String? = null
)

/** 归一化 SHA-256 摘要为裸小写 hex；格式非法返回 null。 */
internal fun normalizeSha256Digest(raw: String?): String? {
    val hex = raw?.trim()?.lowercase()?.removePrefix("sha256:")?.trim() ?: return null
    return hex.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
}

/**
 * 校验下载包摘要：GitHub 资产 digest 与索引钉扎（若有）都必须与实际 SHA-256 一致。
 * 任一钉扎缺失/格式非法/不一致都拒绝（fail-closed），镜像或索引单方被攻陷不能换包。
 * 返回拒绝原因，null 表示通过。
 */
internal fun pluginPackageDigestRejectReason(
    actualSha256: String,
    assetDigest: String?,
    indexSha256: String?
): String? {
    val pinned = normalizeSha256Digest(assetDigest)
        ?: return "Release 资产缺少可校验的 sha256 digest，拒绝安装"
    if (pinned != actualSha256.lowercase()) return "插件包 sha256 与 Release 资产 digest 不一致，拒绝安装"
    if (indexSha256 != null) {
        val indexPinned = normalizeSha256Digest(indexSha256)
            ?: return "索引钉扎的 sha256 格式非法，拒绝安装"
        if (indexPinned != actualSha256.lowercase()) return "插件包 sha256 与索引钉扎不一致，拒绝安装"
    }
    return null
}

data class DownloadedPluginPackage(
    val file: File,
    val asset: PluginReleaseAsset
)

class PluginIndexException(message: String, cause: Throwable? = null) : IOException(message, cause)

class NoMatchingReleaseException(message: String) : IOException(message)

@Singleton
class PluginIndexClient @Inject constructor(
    @param:ApplicationContext private val context: Context,
    client: OkHttpClient,
    private val mirrorLookup: GitHubMirrorLookup,
    private val api: GitHubApi
) {
    private val http = client.newBuilder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .cache(null)
        .proxyAuthenticator(AppProxy.okHttpAuthenticator)
        .build()
    private val downloadHttp = http.newBuilder()
        // 慢速镜像可能耗时超过一分钟；readTimeout 仍会中断长时间无数据的连接。
        .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    private val cacheRoot = File(context.filesDir, "plugin-index-cache")
    private val logoCacheRoot = File(context.cacheDir, "plugin-store-icons")
    private val logoRefreshLocks = ConcurrentHashMap<String, Mutex>()
    private val repoStatsLocks = ConcurrentHashMap<String, Mutex>()
    private val storeRankingProbes = ConcurrentHashMap<String, StoreRankingProbe>()

    suspend fun readCachedIndex(source: PluginIndexSource): PluginIndexSnapshot? = withContext(Dispatchers.IO) {
        val file = cacheFile(source)
        val index = readCache(file) ?: return@withContext null
        PluginIndexSnapshot(index, stale = true, fetchedAt = file.lastModified())
    }

    suspend fun fetchIndex(source: PluginIndexSource, forceRefresh: Boolean = false): PluginIndexSnapshot =
        withContext(Dispatchers.IO) {
            val cached = cacheFile(source)
            if (!forceRefresh && isPluginIndexCacheFresh(source.lastFetchedAt, System.currentTimeMillis())) {
                readCache(cached)?.let { index ->
                    return@withContext PluginIndexSnapshot(index, stale = true, fetchedAt = source.lastFetchedAt)
                }
            }
            // 官方索引不走加速镜像：镜像被攻陷时可整体替换索引（改仓库指向、
            // 省略钉扎、冻结版本），官方源只接受 TLS 直连的固定地址。
            val official = PluginOfficialRepositories.isOfficialSource(source)
            val url = if (official) source.indexUrl else accelerated(source.indexUrl)
            val bytes = try {
                getBytes(url, MAX_INDEX_BYTES, noCache = forceRefresh)
            } catch (e: IOException) {
                FileLogger.w(TAG, "拉取插件索引失败: ${source.id}", e)
                if (forceRefresh) throw e
                val fallback = readCache(cached) ?: throw e
                return@withContext PluginIndexSnapshot(fallback, stale = true, fetchedAt = cached.lastModified())
            }
            val index = try {
                PluginIndexParser.parse(bytes).also { parsed ->
                    if (official) validateOfficialIndexFreshness(parsed, readCache(cached))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "解析插件索引失败: ${source.id}", e)
                val error = e as? PluginIndexException
                    ?: PluginIndexException("插件索引解析失败: ${e.message ?: e.javaClass.simpleName}", e)
                if (forceRefresh) throw error
                val fallback = readCache(cached) ?: throw error
                return@withContext PluginIndexSnapshot(fallback, stale = true, fetchedAt = cached.lastModified())
            }
            runCatching { writeCache(cached, bytes) }
                .onFailure { FileLogger.w(TAG, "写入插件索引缓存失败: ${source.id}", it) }
            PluginIndexSnapshot(index, stale = false, fetchedAt = System.currentTimeMillis())
        }

    internal suspend fun readCachedStoreRanking(source: PluginIndexSource): PluginStoreRanking? =
        withContext(Dispatchers.IO) {
            val probe = storeRankingProbes[source.id]
            if (probe?.missing == true) null else readStoreRankingCache(storeRankingCacheFile(source))
        }

    internal suspend fun fetchStoreRanking(
        source: PluginIndexSource,
        forceRefresh: Boolean = false
    ): PluginStoreRanking? = withContext(Dispatchers.IO) {
        val url = storeRankingUrl(source.indexUrl) ?: return@withContext null
        val file = storeRankingCacheFile(source)
        val probe = storeRankingProbes.computeIfAbsent(source.id) { StoreRankingProbe() }
        probe.lock.withLock {
            val cached = if (probe.missing) null else readStoreRankingCache(file)
            val now = System.currentTimeMillis()
            val checkedRecently = now - probe.lastFailedAt in 0L until STORE_RANKING_REFRESH_MS
            val cachedRecently = cached != null && now - file.lastModified() in 0L until STORE_RANKING_REFRESH_MS
            if (!forceRefresh && (checkedRecently || cachedRecently)) return@withLock cached

            val bytes = try {
                val rankingUrl = if (PluginOfficialRepositories.isOfficialSource(source)) {
                    url
                } else {
                    accelerated(url)
                }
                getBytes(rankingUrl, MAX_INDEX_BYTES, noCache = forceRefresh)
            } catch (e: HttpStatusException) {
                if (e.statusCode == 404 || e.statusCode == 410) {
                    file.delete()
                    probe.missing = true
                    probe.lastFailedAt = System.currentTimeMillis()
                    return@withLock null
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "拉取插件商店排行失败: ${source.id}", e)
                null
            }
            val ranking = bytes?.let(::parseStoreRanking)
            if (bytes == null || ranking == null || (cached != null && ranking.generatedAt < cached.generatedAt)) {
                probe.lastFailedAt = System.currentTimeMillis()
                return@withLock cached?.takeIf { System.currentTimeMillis() - it.generatedAt <= STORE_RANKING_MAX_AGE_MS }
            }
            probe.lastFailedAt = 0
            try {
                writeStoreRankingCache(file, bytes)
                probe.missing = false
            } catch (e: Throwable) {
                FileLogger.w(TAG, "写入插件商店排行缓存失败: ${source.id}", e)
            }
            ranking
        }
    }

    suspend fun readPluginLogoCache(url: String): PluginLogoCacheEntry? = withContext(Dispatchers.IO) {
        logoCacheFile(url)?.let(::logoCacheEntry)
    }

    suspend fun refreshPluginLogo(url: String): PluginLogoCacheEntry? = withContext(Dispatchers.IO) {
        val file = logoCacheFile(url) ?: return@withContext null
        val lock = logoRefreshLocks.computeIfAbsent(url) { Mutex() }
        lock.withLock {
            logoCacheEntry(file)?.takeIf { it.isFresh } ?: run {
                try {
                    downloadLogo(url, file)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "刷新插件图标失败，使用缓存", e)
                    return@withLock logoCacheEntry(file)
                }
                logoCacheEntry(file)
            }
        }
    }

    /**
     * 读取商店详情所需的仓库指标：星标数、该插件 zip 的累计下载量与 Release 更新日志。
     * 缓存有效期内直接复用；刷新失败时回退到过期缓存，两者都没有则返回 null。
     * 非 GitHub 仓库或网络不可用时返回 null，不影响详情页其余内容。
     */
    suspend fun fetchRepoStats(plugin: PluginIndexPlugin, forceRefresh: Boolean = false): PluginRepoStats? =
        withContext(Dispatchers.IO) {
            val repo = parseGitHubRepo(plugin.repository) ?: return@withContext null
            val file = repoStatsCacheFile(plugin)
            val lock = repoStatsLocks.computeIfAbsent(file.name) { Mutex() }
            lock.withLock {
                val cached = readRepoStatsCache(file)
                if (!forceRefresh && cached != null &&
                    isPluginRepoStatsCacheFresh(cached.fetchedAt, System.currentTimeMillis())
                ) {
                    return@withLock cached.toStats(stale = false)
                }
                try {
                    val (owner, name) = repo
                    val repoInfo = apiGet<GitHubRepo>("$GITHUB_API/repos/$owner/$name")
                    val releases = fetchAllReleases(owner, name)
                    val stats = RepoStatsCache(
                        stars = repoInfo.stargazersCount,
                        downloads = sumPluginDownloads(plugin.id, releases),
                        releases = pluginReleaseNotes(plugin.id, releases),
                        fetchedAt = System.currentTimeMillis()
                    )
                    // 缓存写失败不影响本次展示，下次仍会重新拉取。
                    try {
                        writeRepoStatsCache(file, stats)
                    } catch (e: Throwable) {
                        FileLogger.w(TAG, "写入插件仓库缓存失败: ${plugin.id}", e)
                    }
                    stats.toStats(stale = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "读取插件仓库信息失败: ${plugin.id}", e)
                    cached?.toStats(stale = true)
                }
            }
        }

    fun isCompatible(plugin: PluginIndexPlugin): Boolean {
        val minimum = plugin.minPluginApiVersion?.let { SemVer.parse(it) ?: return false } ?: return true
        return PluginApi.VERSION >= minimum
    }

    /**
     * 解析插件对应的 Release 资产。
     * version 为空时取 latest Release 中 `{id}_*.zip` 的最高版本；有 version 时精确查找 `{id}_{version}.zip`。
     */
    suspend fun resolveRelease(plugin: PluginIndexPlugin): PluginReleaseAsset = try {
        resolveReleaseInternal(plugin)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw e
    } catch (e: Throwable) {
        FileLogger.w(TAG, "解析插件 Release 失败: ${plugin.id}", e)
        throw PluginIndexException("解析插件 Release 失败: ${e.message ?: e.javaClass.simpleName}", e)
    }

    private suspend fun resolveReleaseInternal(plugin: PluginIndexPlugin): PluginReleaseAsset =
        withContext(Dispatchers.IO) {
        val (owner, repo) = parseGitHubRepo(plugin.repository)
            ?: throw NoMatchingReleaseException("不是 GitHub 仓库: ${plugin.repository}")
        val expectedName = plugin.version?.let { assetName(plugin.id, it) }
        val releases = if (plugin.version == null) {
            listOf(apiGet<GitHubRelease>("$GITHUB_API/repos/$owner/$repo/releases/latest"))
        } else {
            apiGet<List<GitHubRelease>>("$GITHUB_API/repos/$owner/$repo/releases?per_page=100")
        }
        val candidates = releases
            .filterNot { it.draft }
            .flatMap { release -> release.assets.map { asset -> release to asset } }
        val matched = when {
            expectedName != null -> candidates.firstOrNull { it.second.name == expectedName }
            else -> candidates
                .mapNotNull { pair ->
                    val version = assetVersion(plugin.id, pair.second.name) ?: return@mapNotNull null
                    pair to version
                }
                .maxByOrNull { SemVer.parse(it.second) ?: SemVer(0, 0, 0) }
                ?.let { it.first }
        } ?: throw NoMatchingReleaseException("未找到插件资产: ${expectedName ?: "${plugin.id}_*.zip"}")
        val asset = matched.second
        val version = (if (expectedName != null) plugin.version else assetVersion(plugin.id, asset.name))
            ?: throw PluginIndexException("插件索引缺少版本号，拒绝安装: ${plugin.id}")
        // 索引钉扎与 GitHub 资产 digest 先互校：不一致说明索引或仓库有一方被改，直接拒绝，
        // 不必等下载完才发现。两者都缺失时 download 仍会 fail-closed。
        val assetDigest = normalizeSha256Digest(asset.digest)
        val indexDigest = plugin.sha256?.let { normalizeSha256Digest(it) }
        if (plugin.sha256 != null && indexDigest == null) {
            throw PluginIndexException("索引钉扎的 sha256 格式非法，拒绝安装: ${plugin.id}")
        }
        if (assetDigest != null && indexDigest != null && assetDigest != indexDigest) {
            throw PluginIndexException("索引钉扎 sha256 与 Release 资产 digest 不一致，拒绝安装: ${plugin.id}")
        }
        PluginReleaseAsset(
            version = version,
            name = asset.name,
            url = asset.browserDownloadUrl,
            size = asset.size,
            digest = asset.digest,
            indexSha256 = plugin.sha256
        )
    }

    suspend fun download(
        asset: PluginReleaseAsset,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): DownloadedPluginPackage = try {
        downloadInternal(asset, onProgress)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw e
    } catch (e: Throwable) {
        FileLogger.w(TAG, "下载插件包失败: ${asset.name}", e)
        throw PluginIndexException("下载插件包失败: ${e.message ?: e.javaClass.simpleName}", e)
    }

    private suspend fun downloadInternal(
        asset: PluginReleaseAsset,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadedPluginPackage = withContext(Dispatchers.IO) {
        if (asset.size <= 0 || asset.size > MAX_ARCHIVE_BYTES) {
            throw PluginIndexException("资产大小非法: ${asset.size}")
        }
        val acceleratedUrl = accelerated(asset.url)
        val bytes = try {
            getBytes(
                acceleratedUrl,
                asset.size,
                noCache = true,
                expectedSize = asset.size,
                onProgress = onProgress,
                client = downloadHttp
            )
        } catch (e: IOException) {
            // 镜像失败且地址确实被改写过：回退直连重试一次，仍失败就把直连的错误抛出去
            if (acceleratedUrl == asset.url) throw e
            getBytes(
                asset.url,
                asset.size,
                noCache = true,
                expectedSize = asset.size,
                onProgress = onProgress,
                client = downloadHttp
            )
        }
        val actualSha256 = sha256(bytes)
        pluginPackageDigestRejectReason(actualSha256, asset.digest, asset.indexSha256)?.let { reason ->
            throw PluginIndexException("$reason: ${asset.name}")
        }
        val file = File(context.cacheDir, "plugin-${actualSha256.take(16)}.zip")
        file.writeBytes(bytes)
        DownloadedPluginPackage(file, asset)
    }

    // 官方索引防冻结/回滚：generated_at 存在时不得早于已缓存索引，
    // 且不得超过最大年龄（镜像或仓库被冻结在旧版时拒绝并回退缓存/报错）。
    private fun validateOfficialIndexFreshness(
        index: PluginIndexDocument,
        cached: PluginIndexDocument?
    ) {
        val generatedAt = index.generatedAt?.let {
            runCatching { Instant.parse(it) }.getOrNull()
        } ?: return
        val now = Instant.now()
        if (generatedAt.isBefore(now.minusSeconds(OFFICIAL_INDEX_MAX_AGE_SECONDS))) {
            throw PluginIndexException("官方索引已过期（generated_at=$generatedAt），拒绝使用")
        }
        val cachedAt = cached?.generatedAt?.let {
            runCatching { Instant.parse(it) }.getOrNull()
        }
        if (cachedAt != null && generatedAt.isBefore(cachedAt)) {
            throw PluginIndexException("官方索引回滚（generated_at=$generatedAt），拒绝使用")
        }
    }

    /** 偏好设置里配置了 GitHub 加速镜像时给 GitHub 地址套上镜像；其他主机的索引仓库保持原地址。 */
    private suspend fun accelerated(url: String): String =
        applyGitHubMirror(url, mirrorLookup.mirror.first())

    private fun assetName(id: String, version: String): String = "${id}_$version.zip"

    private fun assetVersion(id: String, name: String): String? = pluginAssetVersion(id, name)

    /** 按页拉取全部 Release；仓库通常只有一页，超过上限时只统计最近的一部分。 */
    private suspend fun fetchAllReleases(owner: String, repo: String): List<GitHubRelease> {
        val releases = mutableListOf<GitHubRelease>()
        for (page in 1..MAX_RELEASE_PAGES) {
            val batch = apiGet<List<GitHubRelease>>(
                "$GITHUB_API/repos/$owner/$repo/releases?per_page=100&page=$page"
            )
            releases += batch
            if (batch.size < 100) break
        }
        return releases
    }

    private fun repoStatsCacheFile(plugin: PluginIndexPlugin): File {
        val key = sha256("${plugin.repository.lowercase()}#${plugin.id}".toByteArray())
        return File(File(cacheRoot, "meta"), "$key.json")
    }

    private fun writeRepoStatsCache(file: File, stats: RepoStatsCache) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        temp.writeText(PluginIndexJson.encodeToString(stats))
        temp.renameTo(file)
    }

    private fun readRepoStatsCache(file: File): RepoStatsCache? {
        if (!file.isFile) return null
        return runCatching { PluginIndexJson.decodeFromString<RepoStatsCache>(file.readText()) }.getOrNull()
    }

    private fun parseGitHubRepo(repository: String): Pair<String, String>? {
        val uri = runCatching { URI(repository) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "github.com") return null
        val segments = uri.path.trim('/').split('/')
        if (segments.size != 2 || segments.any { it.isBlank() }) return null
        return segments[0] to segments[1].removeSuffix(".git")
    }

    /** 经 [GitHubApi] 直连 api.github.com（可选 token、限流感知），解析失败按「没有匹配的 Release」处理。 */
    private suspend inline fun <reified T> apiGet(url: String): T {
        val body = try {
            api.getJson(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "GitHub API 请求失败", e)
            throw IOException("GitHub API 请求失败: ${e.message ?: e.javaClass.simpleName}", e)
        }
        return try {
            PluginIndexJson.decodeFromString<T>(body)
        } catch (e: Throwable) {
            FileLogger.w(TAG, "GitHub Release 响应解析失败", e)
            throw NoMatchingReleaseException("GitHub Release 响应解析失败")
        }
    }

    private suspend fun getBytes(
        url: String,
        maxBytes: Long,
        noCache: Boolean,
        expectedSize: Long? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        client: OkHttpClient = http
    ): ByteArray = try {
        getBytesInternal(url, maxBytes, noCache, expectedSize, onProgress, client)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw e
    } catch (e: Throwable) {
        FileLogger.w(TAG, "下载插件索引数据失败", e)
        throw IOException("下载失败: ${e.message ?: e.javaClass.simpleName}", e)
    }

    private suspend fun getBytesInternal(
        url: String,
        maxBytes: Long,
        noCache: Boolean,
        expectedSize: Long?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        client: OkHttpClient
    ): ByteArray = withContext(Dispatchers.IO) {
        // 商店索引/资产/图标 URL 可由自定义索引源与镜像改写：逐跳做 SSRF 校验并手动
        // 跟随重定向，禁止重定向到内网/本机（此前 OkHttp 自动跟随且无校验）。
        val noRedirect = client.newBuilder().followRedirects(false).build()
        var current = url
        repeat(6) { hop ->
            val pinned = com.hulicode.core.util.UrlSafety.pinnedClient(noRedirect, current)
            val builder = Request.Builder().url(current).header("User-Agent", "hulicode-plugin-index")
            if (noCache) builder.cacheControl(CacheControl.Builder().noCache().build())
            pinned.newCall(builder.build()).execute().use { response ->
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw IOException("重定向缺少 Location: $current")
                    current = try {
                        URI(current).resolve(location).toString()
                    } catch (e: Throwable) {
                        throw IOException("重定向地址非法: $location", e)
                    }
                    if (hop == 5) throw IOException("重定向次数过多: $url")
                    return@use
                }
                if (!response.isSuccessful) throw HttpStatusException(response.code, current)
                val body = response.body ?: throw IOException("空响应: $current")
                val declared = body.contentLength()
                if (declared > maxBytes) throw IOException("响应超过大小限制: $current")
                if (expectedSize != null && declared > 0 && declared != expectedSize) {
                    throw IOException("响应大小 $declared 与声明 $expectedSize 不一致")
                }
                val output = java.io.ByteArrayOutputStream(
                    if (declared in 1..maxBytes) declared.toInt() else 8192
                )
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                body.byteStream().use { stream ->
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) throw IOException("响应超过大小限制: $current")
                        output.write(buffer, 0, read)
                        runCatching { onProgress(total, expectedSize ?: declared) }
                            .onFailure { FileLogger.w(TAG, "插件下载进度回调失败", it) }
                    }
                }
                if (expectedSize != null && total != expectedSize) {
                    throw IOException("响应大小 $total 与声明 $expectedSize 不一致")
                }
                return@withContext output.toByteArray()
            }
        }
        throw IOException("重定向次数过多: $url")
    }

    private fun logoCacheFile(url: String): File? {
        if (url.length > MAX_LOGO_URL_LENGTH) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        val key = sha256(url.toByteArray(Charsets.UTF_8))
        return File(logoCacheRoot, "$key.img")
    }

    private fun logoCacheEntry(file: File): PluginLogoCacheEntry? {
        if (!file.isFile || file.length() == 0L) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            file.delete()
            return null
        }
        val lastModified = file.lastModified()
        return PluginLogoCacheEntry(
            file = file,
            isFresh = isPluginLogoCacheFresh(lastModified, System.currentTimeMillis()),
            lastModified = lastModified
        )
    }

    private suspend fun downloadLogo(url: String, file: File) {
        val bytes = getBytes(accelerated(url), MAX_LOGO_BYTES, noCache = true)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("插件图标格式无效")

        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("无法写入插件图标缓存")
        } finally {
            temp.delete()
        }
    }

    private fun cacheFile(source: PluginIndexSource): File = File(File(cacheRoot, source.id), "index.json")

    private fun writeCache(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        temp.writeBytes(bytes)
        temp.renameTo(file)
    }

    private fun readCache(file: File): PluginIndexDocument? {
        if (!file.isFile) return null
        return runCatching { PluginIndexParser.parse(file.readBytes()) }
            .onFailure { FileLogger.w(TAG, "读取插件索引缓存失败", it) }
            .getOrNull()
    }

    private fun storeRankingUrl(indexUrl: String): String? {
        val url = indexUrl.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val path = url.pathSegments
        val rawFile = when (url.host) {
            RAW_GITHUB_HOST -> path.size >= 4
            "github.com" -> path.size >= 5 && path[2] == "raw"
            else -> false
        }
        if (!rawFile || path.last().isBlank()) return null
        val (owner, repo) = path
        if (!GITHUB_OWNER.matches(owner) || !GITHUB_REPOSITORY.matches(repo)) return null
        return "https://$RAW_GITHUB_HOST/$owner/$repo/$STORE_RANKING_PATH"
    }

    private fun storeRankingCacheFile(source: PluginIndexSource): File =
        File(File(cacheRoot, source.id), STORE_RANKING_PATH)

    private fun readStoreRankingCache(file: File): PluginStoreRanking? = try {
        file.inputStream().use { input ->
            val size = input.channel.size()
            if (size !in 1L..MAX_INDEX_BYTES) return@use null
            val bytes = ByteArray(size.toInt())
            DataInputStream(input).readFully(bytes)
            if (input.read() == -1) parseStoreRanking(bytes) else null
        }
    } catch (e: Throwable) {
        FileLogger.w(TAG, "读取插件商店排行缓存失败", e)
        null
    }

    private fun writeStoreRankingCache(file: File, bytes: ByteArray) {
        val dir = requireNotNull(file.parentFile)
        dir.mkdirs()
        val temp = File.createTempFile("${file.name}.", ".tmp", dir)
        try {
            temp.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("无法替换插件商店排行缓存")
        } finally {
            temp.delete()
        }
    }

    private fun parseStoreRanking(bytes: ByteArray): PluginStoreRanking? {
        val stats = try {
            PluginIndexJson.decodeFromString<StoreRankingDocument>(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (e: Throwable) {
            FileLogger.w(TAG, "解析插件商店排行失败", e)
            return null
        }
        if (stats.schemaVersion != STORE_RANKING_SCHEMA_VERSION || stats.plugins.size > MAX_STORE_RANKING_ENTRIES) return null
        val generatedAt = try {
            OffsetDateTime.parse(stats.generatedAt)
        } catch (_: DateTimeParseException) {
            return null
        }
        if (generatedAt.offset != ZoneOffset.UTC) return null
        val generatedInstant = generatedAt.toInstant()
        val now = Instant.now()
        if (generatedInstant > now.plusMillis(STORE_RANKING_CLOCK_SKEW_MS) ||
            generatedInstant < now.minusMillis(STORE_RANKING_MAX_AGE_MS)
        ) return null
        val periods = parseStoreRankingPeriods(stats.periods, generatedInstant.epochSecond, stats.plugins.keys) ?: return null
        val scores = mutableMapOf<String, Double?>()
        val repositories = mutableMapOf<String, String>()
        val recommendationPriorities = mutableMapOf<String, List<Long>>()
        for ((id, entry) in stats.plugins) {
            if (!PluginManifestParser.isValidPluginId(id) || !GITHUB_REPOSITORY_KEY.matches(entry.repository) ||
                entry.recommendation.size != periods.size
            ) return null
            val score = if (entry.score == JsonNull) null else {
                if (entry.score.isString) return null
                val number = entry.score.content.toDoubleOrNull() ?: return null
                if (!number.isFinite() || number < 0.0) return null
                number
            }
            scores[id] = score
            repositories[id] = entry.repository
            recommendationPriorities[id] = entry.recommendation.map { value ->
                val content = value.content
                val priority = content.toLongOrNull() ?: return null
                if (value.isString || priority !in -MAX_STORE_RECOMMENDATION_PRIORITY..MAX_STORE_RECOMMENDATION_PRIORITY ||
                    (content != priority.toString() && content != "-0")
                ) return null
                priority
            }
        }
        return PluginStoreRanking(scores, generatedInstant.toEpochMilli(), repositories, periods, recommendationPriorities)
    }

    private fun parseStoreRankingPeriods(
        periods: List<StoreRankingPeriodDocument>,
        generatedAtSeconds: Long,
        pluginIds: Set<String>
    ): List<PluginStoreRankingPeriod>? {
        val elapsedInDay = Math.floorMod(
            generatedAtSeconds - STORE_RANKING_DAY_START_SECONDS,
            STORE_RANKING_PERIOD_SECONDS * STORE_RANKING_PERIODS_PER_DAY
        )
        val elapsedPeriods = (elapsedInDay / STORE_RANKING_PERIOD_SECONDS).toInt()
        if (periods.size != STORE_RANKING_PERIODS_PER_DAY - elapsedPeriods) return null
        val firstStart = generatedAtSeconds - elapsedInDay % STORE_RANKING_PERIOD_SECONDS
        return periods.mapIndexed { index, period ->
            val start = try {
                OffsetDateTime.parse(period.startsAt)
            } catch (_: DateTimeParseException) {
                return null
            }
            val ids = period.recommendations
            if (start.offset != ZoneOffset.UTC || start.nano != 0 ||
                start.toEpochSecond() != firstStart + index * STORE_RANKING_PERIOD_SECONDS ||
                ids.size > MAX_STORE_RANKING_RECOMMENDATIONS || ids.toSet().size != ids.size || !pluginIds.containsAll(ids)
            ) return null
            PluginStoreRankingPeriod(start.toInstant().toEpochMilli(), ids)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class HttpStatusException(val statusCode: Int, url: String) : IOException("HTTP $statusCode: $url")

    private class StoreRankingProbe {
        val lock = Mutex()
        @Volatile var missing: Boolean = false
        var lastFailedAt: Long = 0
    }

    @Serializable
    private data class StoreRankingDocument(
        @SerialName("schema_version") val schemaVersion: Int,
        @SerialName("generated_at") val generatedAt: String,
        val plugins: Map<String, StoreRankingEntry>,
        val periods: List<StoreRankingPeriodDocument>
    )

    @Serializable
    private data class StoreRankingPeriodDocument(
        @SerialName("starts_at") val startsAt: String,
        val recommendations: List<String>
    )

    @Serializable
    private data class StoreRankingEntry(
        val score: JsonPrimitive,
        val repository: String,
        val recommendation: List<JsonPrimitive>
    )

    @Serializable
    private data class GitHubRepo(
        @SerialName("stargazers_count") val stargazersCount: Int? = null
    )

    @Serializable
    internal data class GitHubRelease(
        @SerialName("tag_name") val tagName: String = "",
        val name: String? = null,
        val body: String? = null,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        @SerialName("published_at") val publishedAt: String? = null,
        val assets: List<GitHubAsset> = emptyList()
    )

    @Serializable
    internal data class GitHubAsset(
        val name: String,
        @SerialName("browser_download_url") val browserDownloadUrl: String,
        val size: Long = 0,
        @SerialName("download_count") val downloadCount: Int = 0,
        /** GitHub 为每个 Release 资产计算的摘要，形如 `sha256:<hex>`；旧资产可能缺失。 */
        val digest: String? = null
    )

    @Serializable
    internal data class RepoStatsCache(
        val stars: Int? = null,
        val downloads: Long? = null,
        val releases: List<ReleaseNoteCache> = emptyList(),
        @SerialName("fetched_at") val fetchedAt: Long = 0
    ) {
        fun toStats(stale: Boolean): PluginRepoStats = PluginRepoStats(
            stars = stars,
            downloads = downloads,
            releases = releases.map { it.toNote() },
            fetchedAt = fetchedAt,
            stale = stale
        )
    }

    @Serializable
    internal data class ReleaseNoteCache(
        val tag: String = "",
        val title: String? = null,
        @SerialName("published_at") val publishedAt: String? = null,
        val body: String = "",
        val prerelease: Boolean = false
    ) {
        fun toNote(): PluginReleaseNote = PluginReleaseNote(
            tag = tag,
            title = title,
            publishedAt = publishedAt,
            body = body,
            prerelease = prerelease
        )
    }

    internal companion object {
        const val GITHUB_API = "https://api.github.com"
        private const val RAW_GITHUB_HOST = "raw.githubusercontent.com"
        private val GITHUB_OWNER = Regex("[A-Za-z0-9-]+")
        private val GITHUB_REPOSITORY = Regex("[A-Za-z0-9_.-]+")
        private val GITHUB_REPOSITORY_KEY = Regex("[a-z0-9_.-]+/[a-z0-9_.-]+")
        const val TAG = "PluginIndexClient"
        const val MAX_INDEX_BYTES = 2L * 1024 * 1024
        private const val OFFICIAL_INDEX_MAX_AGE_SECONDS = 180L * 24 * 60 * 60
        private const val STORE_RANKING_PATH = "data/stats.json"
        private const val STORE_RANKING_SCHEMA_VERSION = 3
        private const val STORE_RANKING_REFRESH_MS = 60L * 60 * 1000
        private const val STORE_RANKING_MAX_AGE_MS = 72L * 60 * 60 * 1000
        private const val STORE_RANKING_CLOCK_SKEW_MS = 5L * 60 * 1000
        private const val STORE_RANKING_DAY_START_SECONDS = 20L * 60 * 60
        private const val STORE_RANKING_PERIOD_SECONDS = 6L * 60 * 60
        private const val STORE_RANKING_PERIODS_PER_DAY = 4
        private const val MAX_STORE_RANKING_RECOMMENDATIONS = 4
        private const val MAX_STORE_RECOMMENDATION_PRIORITY = 1_000_000_000L
        // 排行覆盖完整官方索引，因此与索引的插件数量上限一致。
        private const val MAX_STORE_RANKING_ENTRIES = 5_000

        /** 与 [com.hulicode.feature.plugin.data.PluginPackageReader.Limits.maxArchiveBytes] 保持一致。 */
        const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
        const val MAX_LOGO_BYTES = 5L * 1024 * 1024
        const val MAX_LOGO_URL_LENGTH = 1024
        const val MAX_RELEASE_PAGES = 3
        const val MAX_CHANGELOG_RELEASES = 10
        const val MAX_CHANGELOG_BODY_CHARS = 8_000

        /** 判断资产名是否属于该插件的某个版本；格式固定为 `{id}_{version}.zip`。 */
        internal fun pluginAssetVersion(id: String, name: String): String? {
            val prefix = "${id}_"
            if (!name.startsWith(prefix) || !name.endsWith(".zip")) return null
            val version = name.removePrefix(prefix).removeSuffix(".zip")
            return version.takeIf { !it.startsWith("v") && SemVer.parse(it) != null }
        }

        /** 累计该插件在已拉取 Release（最多 300 个）中的 zip 资产下载量；没有匹配资产返回 null。 */
        internal fun sumPluginDownloads(id: String, releases: List<GitHubRelease>): Long? {
            var matched = false
            var total = 0L
            releases.asSequence().filterNot { it.draft }.forEach { release ->
                release.assets.forEach { asset ->
                    if (pluginAssetVersion(id, asset.name) != null) {
                        matched = true
                        total += asset.downloadCount.coerceAtLeast(0)
                    }
                }
            }
            return if (matched) total else null
        }

        /** 只保留包含该插件资产的 Release，按接口返回的新到旧顺序截取更新日志。 */
        internal fun pluginReleaseNotes(id: String, releases: List<GitHubRelease>): List<ReleaseNoteCache> =
            releases.asSequence()
                .filterNot { it.draft }
                .filter { release -> release.assets.any { pluginAssetVersion(id, it.name) != null } }
                .take(MAX_CHANGELOG_RELEASES)
                .map { release ->
                    ReleaseNoteCache(
                        tag = release.tagName,
                        title = release.name?.takeIf { it.isNotBlank() },
                        publishedAt = release.publishedAt,
                        body = release.body.orEmpty().take(MAX_CHANGELOG_BODY_CHARS),
                        prerelease = release.prerelease
                    )
                }
                .toList()
    }
}
