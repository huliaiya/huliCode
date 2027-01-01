package com.hulicode.feature.settings.data.remote

import android.content.Context
import android.os.Build
import com.hulicode.R
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.GitHubApi
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.GitHubRateLimitException
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.core.net.applyGitHubMirror
import com.hulicode.core.util.compareVersions
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.hasPrereleaseSuffix
import com.hulicode.core.util.parseVersionTag
import com.hulicode.feature.settings.data.repository.UpdateChannel
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Release 里的一个更新包资产。 */
data class UpdateAsset(
    val name: String,
    val url: String,
    val size: Long,
    /**
     * GitHub API 的 `digest` 字段（形如 `sha256:...`）。较早的 release 可能没有该字段，
     * 缺失时不阻断下载，只跳过摘要校验（签名校验才是安全锚，见 [ApkVerifier]）。
     */
    val sha256: String?
)

/** 单个版本的更新日志与更新包。 */
data class VersionUpdate(
    val tag: String,
    val changelog: String,
    /** 该 Release 未经清理的原始正文（markdown；Atom 回退时为 HTML 转出的纯文本）。 */
    val rawNotes: String = "",
    /** 发布日期（ISO-8601）；接口没给时为 null。 */
    val publishedAt: String? = null,
    val asset: UpdateAsset? = null
)

/** 拉取到的更新信息：最新版本号 + 从当前版本到最新的更新日志。 */
data class UpdateInfo(
    val latestTag: String,
    val changelog: String,
    val updates: List<VersionUpdate>,
    /** 最新 Release 的原始正文（用于更新弹窗渲染 Markdown）；为空表示该 Release 未提供更新说明。 */
    val latestNotes: String = "",
    /** 最新 Release 的发布日期（ISO-8601）；缺失时为 null。 */
    val latestPublishedAt: String? = null,
    /** 本次检查绕开全局代理真直连 GitHub 成功；弹窗须明示，不静默。 */
    val usedDirectFallback: Boolean = false
) {
    /** 最新版本的更新包（应用内下载用）；该 Release 没挂 APK 资产时为 null。 */
    val latestAsset: UpdateAsset? get() = updates.firstOrNull()?.asset
}

/** 检查更新结果。 */
sealed interface UpdateCheckResult {
    data class UpToDate(val usedDirectFallback: Boolean = false) : UpdateCheckResult
    data class NewVersion(val info: UpdateInfo) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * 从 GitHub Releases 拉取版本信息并生成更新日志；主通道经 [GitHubApi] 直连并附带可选 token，
 * API 不可用或限流时回退到仓库 Releases Atom 源（可走 GitHub 加速镜像）。
 *
 * 稳定版通道过滤预发布（RC），最新版通道包含预发布；只统计严格高于当前版本的 release，
 * 更新日志按版本从高到低拼接（版本号 + 正文，轻量清理 markdown 标题/粗体）。
 * 结果不落盘，由调用方按需展示。
 */
@Singleton
class UpdateCheckService @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val api: GitHubApi,
    private val mirrorLookup: GitHubMirrorLookup
) {
    private val httpClient by lazy { buildClient(direct = false) }

    /** 真直连客户端：镜像与代理路线都用不了时绕开全局代理直连 GitHub。 */
    private val directClient by lazy { buildClient(direct = true) }

    private fun buildClient(direct: Boolean): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .apply { if (direct) proxy(Proxy.NO_PROXY) }
        .proxyAuthenticator(AppProxy.okHttpAuthenticator)
        .addSensitiveRedirectProtection()
        .followSslRedirects(false)
        .build()

    suspend fun checkForUpdate(currentVersion: String, channel: UpdateChannel): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            val apiResult = runCatching { fetchReleasesViaApi() }.fold(
                onSuccess = { (releases, direct) -> resolveUpdates(releases, currentVersion, channel, direct) },
                onFailure = { e -> errorResult(e) }
            )
            if (apiResult !is UpdateCheckResult.Error) {
                recordHighestSeen(apiResult)
                return@withContext apiResult
            }
            val atom = runCatching { fetchReleasesViaAtom() }.getOrNull()
            if (atom != null && atom.first.isNotEmpty()) {
                resolveUpdates(atom.first, currentVersion, channel, atom.second)
                    .also { recordHighestSeen(it) }
            } else {
                apiResult
            }
        }

    private fun errorResult(e: Throwable): UpdateCheckResult.Error =
        if (e is GitHubRateLimitException) {
            val minutes = ceil((e.resetAtEpochSeconds * 1000 - System.currentTimeMillis()) / 60_000.0)
                .toInt()
                .coerceAtLeast(1)
            UpdateCheckResult.Error(context.getString(R.string.about_github_rate_limited, minutes))
        } else {
            UpdateCheckResult.Error(e.message ?: context.getString(R.string.about_network_error))
        }

    private fun resolveUpdates(
        releases: List<ReleaseInfo>,
        currentVersion: String,
        channel: UpdateChannel,
        usedDirectFallback: Boolean = false
    ): UpdateCheckResult {
        val abiToken = preferredAbiToken(Build.SUPPORTED_ABIS.toList())
        val updates = releases
            // 稳定通道双保险：GitHub prerelease 标记与 tag 后缀任一表明预发布即过滤，
            // 防发版竞态/误标把 rc 推给稳定通道用户。
            .filter {
                if (channel == UpdateChannel.STABLE) {
                    !it.prerelease && !hasPrereleaseSuffix(it.version)
                } else {
                    true
                }
            }
            .filter { compareVersions(it.version, currentVersion) > 0 }
            // 双架构分开发版的窗口期 Release 可能只有另一架构的 APK：
            // 本机装不了的版本不算更新（等另一架构补齐后再提示），避免弹窗下载必失败。
            .filter { selectUpdateAsset(it.assets, it.rawTag, abiToken) != null }
            .sortedWith { a, b -> compareVersions(b.version, a.version) }
        return if (updates.isEmpty()) {
            UpdateCheckResult.UpToDate(usedDirectFallback)
        } else {
            val versionUpdates = updates.map { toVersionUpdate(it, abiToken) }
            val latest = updates.first()
            UpdateCheckResult.NewVersion(
                UpdateInfo(
                    latestTag = versionUpdates.first().tag,
                    changelog = versionUpdates.joinToString("\n\n") { "${it.tag}\n${it.changelog}" },
                    updates = versionUpdates,
                    latestNotes = latest.notes.trim(),
                    latestPublishedAt = latest.publishedAt,
                    usedDirectFallback = usedDirectFallback
                )
            )
        }
    }

    private suspend fun fetchReleasesViaApi(): Pair<List<ReleaseInfo>, Boolean> {
        val response = api.getJsonWithRoute("$GITHUB_RELEASES_API?per_page=50", allowDirectFallback = true)
        val body = response.body
        val array = runCatching { JsonParser.parseString(body).asJsonArray }.getOrNull()
            ?: throw IOException(context.getString(R.string.about_parse_version_failed))
        return array.mapNotNull { el ->
            val obj = runCatching { el.asJsonObject }.getOrNull() ?: return@mapNotNull null
            val tag = runCatching { obj.get("tag_name")?.asString }.getOrNull() ?: return@mapNotNull null
            val version = parseVersionTag(tag) ?: return@mapNotNull null
            ReleaseInfo(
                version = version,
                rawTag = tag,
                notes = runCatching { obj.get("body")?.let { if (it.isJsonNull) null else it.asString } }.getOrNull().orEmpty(),
                prerelease = (runCatching { obj.get("prerelease")?.asBoolean }.getOrNull() ?: false) || hasPrereleaseSuffix(version),
                assets = parseAssets(obj),
                publishedAt = obj.get("published_at")?.let { if (it.isJsonNull) null else it.asString }
                    ?.takeIf { it.isNotBlank() }
            )
        } to response.usedDirectFallback
    }

    /**
     * GitHub API 不可用/限流时的回退：读取仓库 Releases Atom 源（可走 GitHub 加速镜像）。
     * Atom 不含资产大小与摘要，按 CI 产物命名生成更新包地址；下载后仍由 [ApkVerifier]
     * 校验包名、签名与版本，摘要缺失时跳过 digest 校验。
     *
     * 镜像是不可信源：它能回滚到旧版、也能伪造更新说明。故镜像结果
     * ①说明一律清空（不展示镜像给的文案）；②最新版本低于本机已见过的
     * 最高版本（单调记录）时整份丢弃、改走直连。直连 GitHub 的 Atom 视为可信。
     */
    /** 返回 (版本列表, 是否真直连)；真直连绕开全局代理，调用方须明示。 */
    private suspend fun fetchReleasesViaAtom(): Pair<List<ReleaseInfo>, Boolean>? {
        // 更新专用代理：AUTO 现测速排名、只试测通的镜像；镜像都用不了
        // （排名为空）或逐个失败后，先经全局代理直连 GitHub，最后真直连
        // （绕开全局代理）兜底。CUSTOM 只试用户镜像，DIRECT 不试镜像。
        val mirrors = runCatchingNonFatal { mirrorLookup.rankedUpdateMirrors() }.getOrDefault(emptyList())
        // 按用户所选路由：PROXY 只经当前代理、DIRECT 只真直连；AUTO/CUSTOM 保持既有兜底链。
        val mode = runCatchingNonFatal { mirrorLookup.mode.first() }.getOrDefault(GitHubMirrorMode.AUTO)
        val candidates = when (mode) {
            GitHubMirrorMode.PROXY -> listOf(Triple(RELEASES_ATOM_URL, true, httpClient))
            GitHubMirrorMode.DIRECT -> listOf(Triple(RELEASES_ATOM_URL, true, directClient))
            GitHubMirrorMode.AUTO, GitHubMirrorMode.CUSTOM -> buildList {
                mirrors.forEach { mirror ->
                    applyGitHubMirror(RELEASES_ATOM_URL, mirror)
                        .takeIf { it != RELEASES_ATOM_URL }
                        ?.let { add(Triple(it, false, httpClient)) }
                }
                add(Triple(RELEASES_ATOM_URL, true, httpClient))
                add(Triple(RELEASES_ATOM_URL, true, directClient))
            }
        }
        for ((url, trusted, client) in candidates) {
            val xml = runCatching { fetchText(url, client) }.getOrNull() ?: continue
            val releases = parseAtomReleases(xml) ?: continue
            if (trusted) return releases to (client === directClient)
            if (isMirrorRollback(releases.map { it.version }, highestSeenVersion())) continue
            return releases.map { it.copy(notes = "") } to false
        }
        return null
    }

    /** 本机已见过的最高更新版本（单调记录，防镜像回滚）；无记录为 null。 */
    private fun highestSeenVersion(): String? =
        context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HIGHEST_SEEN, null)?.takeIf { it.isNotBlank() }

    /** 检查到新版本时把单调记录抬高到该版本（只升不降）。 */
    private fun recordHighestSeen(result: UpdateCheckResult) {
        val latest = (result as? UpdateCheckResult.NewVersion)?.info?.latestTag ?: return
        val version = parseVersionTag(latest) ?: return
        val seen = highestSeenVersion()
        if (seen == null || compareVersions(version, seen) > 0) {
            context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_HIGHEST_SEEN, version).apply()
        }
    }

    private fun fetchText(url: String, client: OkHttpClient): String {
        val request = Request.Builder().url(url).header("User-Agent", "hulicode-android").get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            // Atom 源限长读取：镜像返回无限流时不把整份读进内存。
            if (response.body == null) throw IOException("Empty Atom feed")
            val body = response.peekBody(MAX_ATOM_BYTES + 1).string()
            if (body.length > MAX_ATOM_BYTES) throw IOException("Atom feed too large")
            if (!body.contains("<feed")) throw IOException("Not an Atom feed")
            return body
        }
    }

    private fun parseAtomReleases(xml: String): List<ReleaseInfo>? {
        val entries = ENTRY_REGEX.findAll(xml).map { it.groupValues[1] }.toList()
        if (entries.isEmpty()) return null
        return entries.mapNotNull { entry ->
            val tag = TAG_HREF_REGEX.find(entry)?.groupValues?.get(1)?.trim()
                ?: TAG_ID_REGEX.find(entry)?.groupValues?.get(1)?.trim()
                ?: return@mapNotNull null
            val version = parseVersionTag(tag) ?: return@mapNotNull null
            val content = CONTENT_REGEX.find(entry)?.groupValues?.get(1).orEmpty()
            val publishedAt = PUBLISHED_REGEX.find(entry)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
            ReleaseInfo(
                version = version,
                rawTag = tag,
                notes = atomHtmlToText(content),
                prerelease = hasPrereleaseSuffix(version),
                assets = synthesizeAtomAssets(tag),
                publishedAt = publishedAt
            )
        }.ifEmpty { null }
    }

    private fun synthesizeAtomAssets(tag: String): List<UpdateAsset> {
        val abiToken = preferredAbiToken(
            runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
        ) ?: return emptyList()
        // 与双架构工作流产物命名一致：hulicode-<tag>-<架构>.apk
        val name = "hulicode-$tag-$abiToken.apk"
        return listOf(
            UpdateAsset(
                name = name,
                url = "$RELEASES_DOWNLOAD_BASE/$tag/$name",
                size = 0L,
                sha256 = null
            )
        )
    }

    private fun decodeXmlEntities(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace(Regex("&#(\\d+);")) { it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: it.value }
        .replace(Regex("&#x([0-9a-fA-F]+);")) { it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: it.value }
        .replace("&amp;", "&")

    private fun atomHtmlToText(raw: String): String {
        val html = decodeXmlEntities(raw)
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p>"), "\n")
            .replace(Regex("(?i)<li[^>]*>"), "- ")
            .replace(Regex("(?i)</li>"), "\n")
            .replace(Regex("<[^>]+>"), "")
        return decodeXmlEntities(html)
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun toVersionUpdate(release: ReleaseInfo, abiToken: String?): VersionUpdate {
        val notes = release.notes.trim()
        return VersionUpdate(
            tag = release.rawTag,
            changelog = if (notes.isEmpty()) {
                context.getString(R.string.about_no_changelog)
            } else {
                cleanMarkdown(notes)
            },
            rawNotes = notes,
            publishedAt = release.publishedAt,
            asset = selectUpdateAsset(release.assets, release.rawTag, abiToken)
        )
    }

    /** 轻量清理 markdown：去掉行首标题符与粗体标记，并删除 GitHub 自动生成的标题/链接行，保留纯文本便于直接阅读。 */
    private fun cleanMarkdown(text: String): String = text
        .lines()
        .map { it.trimEnd().replace("**", "") }
        .map { it.replace(Regex("^#{1,6}\\s+"), "") }
        .filterNot { line ->
            val t = line.trim()
            t.startsWith("What's Changed") ||
                t.startsWith("What's New") ||
                t.startsWith("Full Changelog:")
        }
        .joinToString("\n")

    private data class ReleaseInfo(
        val version: String,
        val rawTag: String,
        val notes: String,
        val prerelease: Boolean,
        val assets: List<UpdateAsset>,
        val publishedAt: String? = null
    )

    /** 解析 Release 的资产列表；`digest` 只认 sha256，其它算法（或缺失）一律置 null。 */
    private fun parseAssets(obj: com.google.gson.JsonObject): List<UpdateAsset> =
        obj.getAsJsonArray("assets")?.mapNotNull { el ->
            val asset = runCatching { el.asJsonObject }.getOrNull() ?: return@mapNotNull null
            val name = runCatching { asset.get("name")?.asString }.getOrNull() ?: return@mapNotNull null
            val url = runCatching { asset.get("browser_download_url")?.asString }.getOrNull() ?: return@mapNotNull null
            // 更新包地址只认 https；digest 只认 64 位十六进制，格式不对按无摘要处理
            // （下载侧无摘要时只直连，不走镜像）。
            if (!url.startsWith("https://", ignoreCase = true)) return@mapNotNull null
            val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
            if (host != "github.com" && host?.endsWith(".githubusercontent.com") != true &&
                host != "objects.githubusercontent.com") return@mapNotNull null
            UpdateAsset(
                name = name,
                url = url,
                size = (runCatching { asset.get("size")?.asLong }.getOrNull() ?: 0L).coerceAtLeast(0L),
                sha256 = runCatching { asset.get("digest")?.asString }.getOrNull()
                    ?.takeIf { it.startsWith(SHA256_PREFIX, ignoreCase = true) }
                    ?.substring(SHA256_PREFIX.length)
                    ?.trim()
                    ?.takeIf { digest -> digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }
            )
        } ?: emptyList()

    private companion object {
        const val GITHUB_RELEASES_API = "https://api.github.com/repos/huliaiya/huliCode/releases"
        const val RELEASES_ATOM_URL = "https://github.com/huliaiya/huliCode/releases.atom"
        const val RELEASES_DOWNLOAD_BASE = "https://github.com/huliaiya/huliCode/releases/download"
        const val UPDATE_PREFS = "update_check"
        const val KEY_HIGHEST_SEEN = "highest_seen_version"
        const val SHA256_PREFIX = "sha256:"
        const val MAX_ATOM_BYTES = 2L * 1024 * 1024
        val ENTRY_REGEX = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
        val TAG_HREF_REGEX = Regex("releases/tag/([^\"<\\s]+)")
        val TAG_ID_REGEX = Regex("Repository/\\d+/([^<\\s]+)")
        val CONTENT_REGEX = Regex("<content[^>]*>(.*?)</content>", RegexOption.DOT_MATCHES_ALL)
        val PUBLISHED_REGEX = Regex("<(?:published|updated)>(.*?)</(?:published|updated)>", RegexOption.DOT_MATCHES_ALL)
    }
}

/**
 * 设备主 ABI 对应的资产名架构段：按 [supportedAbis] 的优先顺序取第一个支持的架构
 * （`arm64-v8a` → `arm64`，`x86_64` → `x86_64`）。都不支持时返回 null，调用方退回 universal 包。
 */
/**
 * 镜像 Atom 是否在回滚：镜像给出的最高版本低于本机已见过的最高版本即判定回滚。
 * 无单调记录或镜像无版本时不判定（首次检查只能靠签名/tag 一致兜底）。
 */
internal fun isMirrorRollback(mirrorVersions: List<String>, highestSeen: String?): Boolean {
    if (highestSeen.isNullOrBlank() || mirrorVersions.isEmpty()) return false
    val mirrorMax = mirrorVersions.maxWithOrNull { a, b -> compareVersions(a, b) } ?: return false
    return compareVersions(mirrorMax, highestSeen) < 0
}

internal fun preferredAbiToken(supportedAbis: List<String>): String? =
    supportedAbis.firstNotNullOfOrNull { abi ->
        when (abi.lowercase()) {
            "arm64-v8a" -> "arm64"
            "x86_64" -> "x86_64"
            else -> null
        }
    }

/**
 * 从 Release 资产里挑出更新包。
 *
 * 资产命名有两种历史顺序：`hulicode-<tag>-<架构>.apk`（当前双架构工作流）与
 * `hulicode-<架构>-<tag>.apk`（旧工作流），两种都认；只做精确名匹配，
 * 绝不退让为「文件名含架构段/universal」——退让会选中同 Release 里的
 * debug/test/beta 变体包。精确名没命中返回 null（等正式包补齐后再提示）。
 * 一律按 API 返回的资产名匹配，不自己拼下载 URL。
 */
internal fun selectUpdateAsset(assets: List<UpdateAsset>, rawTag: String, abiToken: String?): UpdateAsset? {
    val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
    val tokens = listOfNotNull(abiToken, "universal").distinct()
    for (token in tokens) {
        apks.firstOrNull { it.name.equals("hulicode-$rawTag-$token.apk", ignoreCase = true) }?.let { return it }
        apks.firstOrNull { it.name.equals("hulicode-$token-$rawTag.apk", ignoreCase = true) }?.let { return it }
    }
    return null
}
