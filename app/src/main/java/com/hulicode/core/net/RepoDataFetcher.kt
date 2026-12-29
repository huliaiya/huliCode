package com.hulicode.core.net

import android.content.Context
import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 仓库远程数据拉取通用组件：
 * 专门从本仓库（或分支/Tag）拉取 JSON/文本静态数据（如供应商预设、模型列表等）。
 *
 * 节点调度与高可用策略：
 * 1. 偏好设置里配置了 GitHub 加速镜像时，先用镜像访问 raw 源站（仅对 raw 地址生效）；
 * 2. 其次使用 Fastly CDN / jsDelivr 等公共加速节点（国内直连访问速度快、免翻墙）；
 * 3. 依次降级到其他 CDN 镜像；
 * 4. 最终回退直连 GitHub raw 源站兜底；
 * 5. 内置本地磁盘持久化缓存（TTL）与轻量 ETag / If-None-Match 条件请求（防无脑重复下载）；
 * 6. 网络全挂时优雅回退本地已有磁盘缓存或内置 assets。
 */
class RepoDataFetcher(
    private val context: Context,
    private val owner: String = DEFAULT_OWNER,
    private val repo: String = DEFAULT_REPO,
    private val branch: String = DEFAULT_BRANCH,
    private val defaultMaxAgeMs: Long = DEFAULT_CACHE_MAX_AGE_MS,
    private val mirrorProvider: suspend () -> String? = { null },
    private val client: OkHttpClient = DEFAULT_CLIENT,
    /** 全部候选节点的总时限：逐个节点各自超时叠加曾可拖数分钟。 */
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    /**
     * 双节点互证：首个成功节点的内容不再直接采信落盘（镜像投毒时首成功
     * 即毒化缓存 12h）。须两个不同运营方返回一致内容（jsDelivr 的
     * fastly/cdn/gcore 子域同属一个运营方，互证只算一票）、或 GitHub
     * 源站本身成功，才写磁盘缓存；只有单个运营方（哪怕多个子域一致）
     * 成功时降级为只用不落盘：不写缓存、不刷 ETag/缓存时间，下次仍
     * 重新对账，毒化不了 12h 缓存。
     */
    // 默认开启互证：此前默认 false 且无调用方开启，互证是死代码、首成功即落盘。
    private val requireCorroboration: Boolean = true
) {

    /**
     * 单个数据文件的拉取结果
     */
    sealed class FetchResult {
        /** 从网络拉取成功或 304 命中有效缓存 */
        data class Success(val content: String, val fromCache: Boolean) : FetchResult()
        /** 网络请求失败但成功读取本地磁盘缓存 */
        data class FallbackDiskCache(val content: String, val error: Throwable) : FetchResult()
        /** 彻底失败（无本地缓存可用） */
        data class Failure(val error: Throwable) : FetchResult()
    }

    /**
     * 获取数据：若本地缓存未过期直接使用；若已过期则按节点优先级测活并拉取，支持 304 与磁盘兜底。
     *
     * @param pathInRepo 仓库相对路径，如 "data/providers.json"
     * @param maxAgeMs 缓存有效期（毫秒），不传则取构造方法设定的 [defaultMaxAgeMs]；传 0L 则跳过本地有效期检查强制网络对账
     */
    suspend fun fetch(
        pathInRepo: String,
        maxAgeMs: Long = defaultMaxAgeMs
    ): FetchResult = withContext(Dispatchers.IO) {
        val cleanPath = pathInRepo.trim().removePrefix("/")
        // 路径只允许仓库内相对段：拒绝 .. 穿越到其它文件、反斜杠与绝对/协议相对形态，
        // 也避免缓存文件名（/ 换 _）被构造出碰撞。
        if (!isSafeRepoPath(cleanPath)) {
            return@withContext FetchResult.Failure(IllegalArgumentException("Unsafe repo path: $pathInRepo"))
        }
        val cacheFile = getCacheFile(cleanPath)
        val etagFile = getEtagFile(cleanPath)

        val now = System.currentTimeMillis()
        val cachedContent = readCacheBounded(cacheFile)
        val isCacheFresh = cachedContent != null && (now - cacheFile.lastModified() < maxAgeMs)

        // 1. 本地缓存仍在有效期内，直接返回
        if (isCacheFresh) {
            return@withContext FetchResult.Success(cachedContent!!, fromCache = true)
        }

        val cachedEtag = if (etagFile.isFile) runCatching { etagFile.readText(Charsets.UTF_8).trim() }.getOrNull() else null
        val candidateUrls = buildCandidateUrls(cleanPath, mirrorProvider().orEmpty())

        var lastError: Throwable? = null
        val deadlineMs = System.currentTimeMillis() + totalTimeoutMs
        // 互证模式下收集各节点成功结果（host, body, etag, 是否 304）
        val successes = mutableListOf<CorroborationCandidate>()

        // 2. 依次遍历候选节点（受总时限约束，剩余预算传给单次 callTimeout）
        for (url in candidateUrls) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0) {
                lastError = IOException("Repo data fetch exceeded total timeout ${totalTimeoutMs}ms")
                FileLogger.d(TAG, "拉取超过总时限 ${totalTimeoutMs}ms，停止尝试剩余节点: $cleanPath")
                break
            }
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "hulicode-android")
                    .get()

                if (!cachedEtag.isNullOrBlank()) {
                    reqBuilder.header("If-None-Match", cachedEtag)
                }

                client.newBuilder()
                    .callTimeout(remainingMs, TimeUnit.MILLISECONDS)
                    .build()
                    .newCall(reqBuilder.build()).execute().use { response ->
                    // 主机钉扎：重定向后的最终主机必须仍是候选节点本身的主机
                    // （jsDelivr/raw/用户显式配置的镜像），被劫持跳去陌生主机一律按节点失败降级。
                    val expectedHost = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
                    val finalHost = response.request.url.host.lowercase()
                    if (expectedHost == null || finalHost != expectedHost ||
                        response.request.url.scheme != "https"
                    ) {
                        lastError = IOException("Redirected to unexpected host $finalHost for $url")
                        FileLogger.d(TAG, "节点重定向到非预期主机 url=$url finalHost=$finalHost")
                        return@use
                    }
                    when {
                        // 304 未修改：原缓存依旧有效，更新文件修改时间后直接返回
                        response.code == 304 && cachedContent != null -> {
                            if (requireCorroboration) {
                                successes += CorroborationCandidate(
                                    finalHost, cachedContent, cachedEtag, notModified = true
                                )
                            } else {
                                cacheFile.setLastModified(now)
                                return@withContext FetchResult.Success(cachedContent, fromCache = true)
                            }
                        }

                        response.isSuccessful -> {
                            // 镜像/CDN 不可信：有界读取，超大响应按节点失败降级，
                            // 不能整包读入撑爆堆（模型目录等数据文件正常远小于上限）。
                            val body = readBodyBounded(response.body)
                            if (body.trimStart().startsWith("<")) {
                                // 镜像对不存在的文件可能返回 HTML 错误页却给 200，不能当成有效数据落盘
                                lastError = IOException("HTML response from $url")
                                FileLogger.d(TAG, "节点返回 HTML 页面而非数据 url=$url")
                            } else if (body.isNotBlank()) {
                                if (requireCorroboration) {
                                    successes += CorroborationCandidate(
                                        finalHost, body, response.header("ETag")?.trim(),
                                        notModified = false
                                    )
                                    // 已有两运营方一致即可提前结束，不必等全部节点；
                                    // 同运营方子域一致不算互证，须继续等源站/异运营方。
                                    if (successes.groupBy { it.body }.values.any { group ->
                                            group.map { operatorOf(it.host) }.distinct().size >= 2
                                        }) {
                                        return@withContext finishCorroborated(
                                            successes, cacheFile, etagFile, now, cachedContent
                                        )
                                    }
                                } else {
                                    persistCache(cacheFile, etagFile, body, response.header("ETag"))
                                    return@withContext FetchResult.Success(body, fromCache = false)
                                }
                            }
                        }

                        else -> {
                            val errCode = response.code
                            FileLogger.d(TAG, "节点请求失败 url=$url code=$errCode")
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                FileLogger.d(TAG, "节点连接异常 url=$url: ${e.message}")
            }
        }

        // 2b. 互证模式：按互证规则选定结果（可能只用不落盘）。
        if (requireCorroboration && successes.isNotEmpty()) {
            return@withContext finishCorroborated(successes, cacheFile, etagFile, now, cachedContent)
        }

        // 3. 所有节点均不可用时：如果磁盘上有旧缓存，降级使用旧缓存
        if (cachedContent != null) {
            FileLogger.w(TAG, "所有网络节点拉取失败，降级使用磁盘旧缓存: $cleanPath", lastError)
            return@withContext FetchResult.FallbackDiskCache(
                cachedContent,
                lastError ?: IllegalStateException("All remote endpoints failed")
            )
        }

        // 4. 彻底失败
        FetchResult.Failure(lastError ?: IllegalStateException("Failed to fetch $cleanPath from all sources"))
    }

    private fun persistCache(cacheFile: File, etagFile: File, body: String, etag: String?) {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            cacheFile.writeText(body, Charsets.UTF_8)
            if (!etag.isNullOrBlank()) {
                etagFile.writeText(etag.trim(), Charsets.UTF_8)
            } else {
                etagFile.delete()
            }
        }
    }

    private fun finishCorroborated(
        successes: List<CorroborationCandidate>,
        cacheFile: File,
        etagFile: File,
        now: Long,
        cachedContent: String?
    ): FetchResult {
        val (index, persist) = corroborationChoice(successes.map { it.host to it.body })
            ?: return FetchResult.Failure(IllegalStateException("No corroboration candidate"))
        val chosen = successes[index]
        if (persist) {
            if (chosen.notModified && chosen.body == cachedContent) {
                cacheFile.setLastModified(now)
            } else {
                persistCache(cacheFile, etagFile, chosen.body, chosen.etag)
            }
        } else {
            FileLogger.w(
                TAG,
                "仅单个运营方成功且未经源站/异运营方互证，本次降级使用但不落盘缓存: host=${chosen.host}"
            )
        }
        return FetchResult.Success(chosen.body, fromCache = chosen.notModified)
    }

    /**
     * 生成候选节点 URL 列表（[mirror] 非空且合法时，套上镜像的 raw 地址排在最前）：
     * 1. jsDelivr (Fastly CDN 加速)
     * 2. jsDelivr (通用 CDN)
     * 3. jsDelivr GCore 节点
     * 4. raw.githubusercontent.com (GitHub 官方直连兜底)
     */
    fun buildCandidateUrls(path: String, mirror: String = ""): List<String> {
        val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/$path"
        val accelerated = applyGitHubMirror(raw, mirror)
        return buildList {
            if (accelerated != raw) add(accelerated)
            // Fastly 加速的 jsDelivr 节点
            add("https://fastly.jsdelivr.net/gh/$owner/$repo@$branch/$path")
            // 通用 CDN 镜像
            add("https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path")
            // jsDelivr GCore 节点
            add("https://gcore.jsdelivr.net/gh/$owner/$repo@$branch/$path")
            // GitHub 源站兜底
            add(raw)
        }
    }

    /**
     * 同步读取磁盘缓存（不发网络）：存在则返回文本，否则 null。
     * 供「纯只读链路」复用统一缓存目录，避免调用方硬编码缓存路径。
     */
    fun readLocalCache(pathInRepo: String, maxAgeMs: Long = Long.MAX_VALUE): String? {
        val cleanPath = pathInRepo.trim().removePrefix("/")
        if (!isSafeRepoPath(cleanPath)) return null
        val file = getCacheFile(cleanPath)
        // 过期磁盘缓存不再采信（调用方回退内置 assets）：毒化缓存不能无限期生效。
        if (file.isFile && System.currentTimeMillis() - file.lastModified() > maxAgeMs) return null
        return readCacheBounded(file)
    }

    private fun readCacheBounded(file: File): String? {
        if (!file.isFile || file.length() > MAX_BODY_BYTES) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    private fun readBodyBounded(body: okhttp3.ResponseBody?): String =
        readBodyBounded(body, MAX_BODY_BYTES)

    fun clearCache(pathInRepo: String? = null) {
        val dir = File(context.filesDir, CACHE_DIR_NAME)
        if (!dir.exists()) return
        if (pathInRepo == null) {
            dir.deleteRecursively()
        } else {
            val cleanPath = pathInRepo.trim().removePrefix("/")
            if (!isSafeRepoPath(cleanPath)) return
            getCacheFile(cleanPath).delete()
            getEtagFile(cleanPath).delete()
        }
    }

    private fun getCacheFile(path: String): File {
        val safeName = path.replace('/', '_')
        return File(File(context.filesDir, CACHE_DIR_NAME), safeName)
    }

    private fun getEtagFile(path: String): File {
        val safeName = path.replace('/', '_') + ".etag"
        return File(File(context.filesDir, CACHE_DIR_NAME), safeName)
    }

    companion object {
        private const val TAG = "RepoDataFetcher"
        private const val CACHE_DIR_NAME = "repo_data_cache"

        const val DEFAULT_OWNER = "huliaiya"
        const val DEFAULT_REPO = "huliCode"
        const val DEFAULT_BRANCH = "main"

        /** 单个数据文件上限（模型目录约 5MB，32MB 足够且防异常镜像撑爆堆）。 */
        const val MAX_BODY_BYTES = 32L * 1024 * 1024

        /** 默认缓存 12 小时 */
        const val DEFAULT_CACHE_MAX_AGE_MS = 12 * 60 * 60 * 1000L

        /** 全部候选节点总时限（默认 45 秒）。 */
        const val DEFAULT_TOTAL_TIMEOUT_MS = 45_000L

        internal data class CorroborationCandidate(
            val host: String,
            val body: String,
            val etag: String?,
            val notModified: Boolean
        )

        /**
         * 节点所属运营方（信任域）：GitHub 源站、jsDelivr（全部子域同属
         * 一个运营方，被投毒/劫持时可同时返回一致的坏内容，只算一票）、
         * 其余主机（用户显式配置的镜像）各自按主机计。
         */
        internal fun operatorOf(host: String): String {
            val h = host.lowercase()
            return when {
                h == "raw.githubusercontent.com" -> "github-source"
                h == "jsdelivr.net" || h.endsWith(".jsdelivr.net") -> "jsdelivr"
                else -> h
            }
        }

        /**
         * 互证选定：返回 (选中下标, 是否可落盘缓存)。
         * 两运营方内容一致 → 选该组（并列时优先含 GitHub 源站的组）可落盘；
         * 无一致组但源站成功 → 选源站可落盘；仅单个运营方成功（哪怕多个
         * jsDelivr 子域一致）→ 降级可用但不落盘。
         */
        internal fun corroborationChoice(hostsBodies: List<Pair<String, String>>): Pair<Int, Boolean>? {
            if (hostsBodies.isEmpty()) return null
            val groups = hostsBodies.indices.groupBy { hostsBodies[it].second }
            val corroborated = groups.values.filter { group ->
                group.map { operatorOf(hostsBodies[it].first) }.distinct().size >= 2
            }
            if (corroborated.isNotEmpty()) {
                val best = corroborated.maxWithOrNull(
                    compareBy<List<Int>> { group ->
                        group.map { operatorOf(hostsBodies[it].first) }.distinct().size
                    }
                        .thenBy { group -> group.any { hostsBodies[it].first == "raw.githubusercontent.com" } }
                        .thenBy { -it.first() }
                )!!
                // 优先选组内源站那票（其 ETag 与源站口径一致）。
                val chosen = best.firstOrNull {
                    hostsBodies[it].first == "raw.githubusercontent.com"
                } ?: best.first()
                return chosen to true
            }
            val rawIndex = hostsBodies.indexOfFirst { it.first == "raw.githubusercontent.com" }
            if (rawIndex >= 0) return rawIndex to true
            return 0 to false
        }

        /** 仓库相对路径校验：段非空、非 . / ..、无反斜杠与控制字符。 */
        internal fun isSafeRepoPath(path: String): Boolean {
            if (path.isBlank() || path.length > 512 || path.startsWith("/") ||
                path.contains('\\') || path.any { it.isISOControl() }
            ) return false
            return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
        }

        /**
         * 有界读取响应体：超过 [maxBytes] 抛 [IOException]，绝不整包读入撑爆堆。
         * 供赞助等同样经镜像拉取的小 JSON 复用同一上限逻辑。
         */
        internal fun readBodyBounded(body: okhttp3.ResponseBody?, maxBytes: Long): String {
            val source = body?.source() ?: return ""
            val buffer = okio.Buffer()
            while (true) {
                val read = source.read(buffer, 8192)
                if (read == -1L) break
                if (buffer.size > maxBytes) {
                    throw IOException("响应体超过 $maxBytes 字节上限")
                }
            }
            return buffer.readUtf8()
        }

        val DEFAULT_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                .addSensitiveRedirectProtection()
                .followSslRedirects(false)
                .build()
        }
    }
}
