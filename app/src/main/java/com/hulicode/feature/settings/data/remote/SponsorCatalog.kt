package com.hulicode.feature.settings.data.remote

import android.content.Context
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.RepoDataFetcher
import com.hulicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Request
import org.json.JSONObject

@Serializable
data class SponsorCatalogData(
    val methods: List<SponsorMethod> = emptyList(),
    val users: List<SponsorUser> = emptyList()
)

@Serializable
data class SponsorMethod(
    val id: String,
    val name: Map<String, String> = emptyMap(),
    val subtitle: Map<String, String> = emptyMap(),
    val url: String? = null,
    val qrImageUrl: String? = null,
    val icon: String? = null
)

@Serializable
data class SponsorUser(
    val name: String,
    val avatar: String? = null,
    val url: String? = null
)

/**
 * 赞助数据实时拉取服务：
 * - 赞助方式从仓库 `data/sponsors.json` 拉取（多节点兜底）；
 * - 发电月榜从爱发电公开接口实时读取（最近 31 天发电总额排行），不再使用仓库静态用户名单。
 */
@Singleton
class SponsorCatalog @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mirrorLookup: GitHubMirrorLookup
) {
    suspend fun fetchLatest(): Result<SponsorCatalogData> = withContext(Dispatchers.IO) {
        val (repoData, repoError) = fetchRepoCatalog()
        val monthlyResult = runCatching { fetchAfdianMonthlySponsors() }
        if (repoData != null) {
            Result.success(repoData.copy(users = monthlyResult.getOrDefault(emptyList())))
        } else if (monthlyResult.isSuccess) {
            Result.success(
                SponsorCatalogData(
                    methods = DEFAULT_METHODS,
                    users = monthlyResult.getOrDefault(emptyList())
                )
            )
        } else {
            val error = repoError
                ?: monthlyResult.exceptionOrNull()
                ?: IllegalStateException("Failed to fetch sponsor data")
            FileLogger.w(TAG, "实时拉取赞助数据失败", error)
            Result.failure(error)
        }
    }

    private suspend fun fetchRepoCatalog(): Pair<SponsorCatalogData?, Throwable?> {
        val mirror = runCatching { mirrorLookup.mirror.first() }.getOrDefault("")
        val urls = RepoDataFetcher(context).buildCandidateUrls(REMOTE_PATH, mirror)
        var lastError: Throwable? = null

        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("User-Agent", "hulicode-android")
                    .get()
                    .build()

                RepoDataFetcher.DEFAULT_CLIENT.newCall(request).execute().use { response ->
                    // 主机钉扎：重定向后仍须是候选节点主机，陌生主机内容不采信。
                    val expectedHost = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
                    if (expectedHost == null || response.request.url.host.lowercase() != expectedHost) {
                        lastError = IllegalStateException("Redirected to unexpected host for $url")
                        return@use
                    }
                    if (response.isSuccessful) {
                        // 有界读：镜像不可信，超大响应按节点失败降级，不整包读入。
                        val body = RepoDataFetcher.readBodyBounded(response.body, MAX_SPONSOR_BYTES)
                        val parsed = parseSponsorCatalog(body)
                        if (parsed != null) return parsed to null
                        lastError = IllegalStateException("Invalid sponsors json from $url")
                        FileLogger.d(TAG, "赞助配置格式无效 url=$url")
                    } else {
                        lastError = IllegalStateException("HTTP ${response.code}")
                        FileLogger.d(TAG, "赞助配置请求失败 url=$url code=${response.code}")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                FileLogger.d(TAG, "赞助配置连接异常 url=$url: ${e.message}")
            }
        }
        return null to (lastError ?: IllegalStateException("Failed to fetch $REMOTE_PATH"))
    }

    private fun fetchAfdianMonthlySponsors(): List<SponsorUser> {
        val request = Request.Builder()
            .url("$AFDIAN_TOP_SPONSORS_URL?user_id=$AFDIAN_CREATOR_USER_ID")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", "hulicode-android")
            .header("Accept", "application/json")
            .get()
            .build()
        RepoDataFetcher.DEFAULT_CLIENT.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            if (response.request.url.host.lowercase() != "afdian.com") {
                throw IOException("Redirected to unexpected host")
            }
            val body = RepoDataFetcher.readBodyBounded(response.body, MAX_SPONSOR_BYTES)
            val root = JSONObject(body)
            val ec = root.optInt("ec", -1)
            if (ec != 200) throw IOException(root.optString("em").ifBlank { "爱发电接口错误 $ec" })
            val list = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
            val result = mutableListOf<SponsorUser>()
            for (i in 0 until minOf(list.length(), MAX_SPONSOR_USERS)) {
                val item = list.optJSONObject(i) ?: continue
                val name = item.optString("name").filter { !it.isISOControl() }.trim().take(80)
                val avatar = sanitizeSponsorUrl(item.optString("avatar"), image = true)
                val userId = item.optString("user_id").trim()
                    .takeIf { AFDIAN_USER_ID_PATTERN.matches(it) }
                if (name.isEmpty() && avatar == null) continue
                result += SponsorUser(
                    name = name.ifEmpty { "爱发电用户" },
                    avatar = avatar,
                    url = userId?.let { "https://afdian.com/u/$it" }
                )
            }
            return result.distinctBy { "${it.name}|${it.avatar.orEmpty()}" }
        }
    }

    companion object {
        private const val TAG = "SponsorCatalog"
        const val REMOTE_PATH = "data/sponsors.json"
        const val DEFAULT_AFDIAN_URL = "https://afdian.com/a/hulihulihuli"
        const val AFDIAN_CREATOR_USER_ID = "9f12eec4813a11f1a1ac5254001e7c00"
        const val AFDIAN_TOP_SPONSORS_URL = "https://afdian.com/api/creator/get-top-sponsors"
        private val parserJson = Json { ignoreUnknownKeys = true }

        internal val DEFAULT_METHODS = listOf(
            SponsorMethod(
                id = "afdian",
                name = mapOf("zh" to "爱发电", "en" to "Afdian"),
                url = DEFAULT_AFDIAN_URL,
                icon = "heart"
            )
        )

        /** 赞助数据单文件上限：正常只有几 KB，1 MiB 足够且防镜像撑爆堆。 */
        internal const val MAX_SPONSOR_BYTES = 1024L * 1024
        private const val MAX_SPONSOR_METHODS = 20
        private const val MAX_SPONSOR_USERS = 100
        private val AFDIAN_USER_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val SPONSOR_ID_PATTERN = Regex("^[a-z0-9][a-z0-9_-]*$")

        /**
         * 赞助链接/图片白名单（与 scripts/check-data-files.py 同口径）：只放行
         * https + afdian.com（图片另放行 afdiancdn.com 子域），无 userinfo。
         * 镜像投毒塞的钓鱼链接/追踪图片在这里被剥掉，不进 UI 点击与图片加载。
         */
        internal fun sanitizeSponsorUrl(raw: String?, image: Boolean = false): String? {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
            val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val allowed = host == "afdian.com" ||
                (image && (host == "afdiancdn.com" || host.endsWith(".afdiancdn.com")))
            return value.takeIf { uri.scheme == "https" && allowed && uri.userInfo == null }
        }

        private fun sanitizeTextMap(map: Map<String, String>): Map<String, String> =
            map.entries.take(8).associate { (k, v) ->
                k.filter { !it.isISOControl() }.take(16) to
                    v.filter { !it.isISOControl() }.trim().take(80)
            }.filterValues { it.isNotEmpty() }

        internal fun parseSponsorCatalog(raw: String?): SponsorCatalogData? {
            if (raw.isNullOrBlank() || raw.length > MAX_SPONSOR_BYTES) return null
            val parsed = runCatching { parserJson.decodeFromString<SponsorCatalogData>(raw) }.getOrNull()
                ?: return null
            val seenIds = mutableSetOf<String>()
            val methods = parsed.methods.take(MAX_SPONSOR_METHODS).mapNotNull { method ->
                val id = method.id.trim().lowercase()
                if (!SPONSOR_ID_PATTERN.matches(id) || !seenIds.add(id)) return@mapNotNull null
                method.copy(
                    id = id,
                    name = sanitizeTextMap(method.name),
                    subtitle = sanitizeTextMap(method.subtitle),
                    url = sanitizeSponsorUrl(method.url),
                    qrImageUrl = sanitizeSponsorUrl(method.qrImageUrl, image = true),
                    icon = method.icon?.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                        ?.take(32)?.takeIf { it.isNotEmpty() }
                )
            }
            val users = parsed.users.take(MAX_SPONSOR_USERS).mapNotNull { user ->
                val name = user.name.filter { !it.isISOControl() }.trim().take(80)
                if (name.isEmpty()) return@mapNotNull null
                user.copy(
                    name = name,
                    avatar = sanitizeSponsorUrl(user.avatar, image = true),
                    url = sanitizeSponsorUrl(user.url)
                )
            }
            if (methods.isEmpty() && users.isEmpty()) return null
            return SponsorCatalogData(
                methods = methods.ifEmpty { DEFAULT_METHODS },
                users = users
            )
        }
    }
}
