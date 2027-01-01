package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.core.net.DEFAULT_GITHUB_MIRROR
import com.hulicode.core.net.FREE_GITHUB_MIRRORS
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.RepoDataFetcher
import com.hulicode.core.net.applyGitHubMirror
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.net.isValidGitHubMirror
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request

private val Context.githubMirrorDataStore by preferencesDataStore(
    name = "github_mirror_settings",
    corruptionHandler = preferencesCorruptionHandler
)

private val Context.legacyPluginStoreDataStore by preferencesDataStore(
    name = "plugin_store_settings",
    corruptionHandler = preferencesCorruptionHandler
)

data class MirrorProbeResult(
    val mirror: String,
    val latencyMs: Long? = null,
    val error: String? = null
)

data class MirrorSpeedTestState(
    val testing: Boolean = false,
    val selectedMirror: String = "",
    val latencyMs: Long? = null,
    val testedAt: Long = 0L,
    val results: List<MirrorProbeResult> = emptyList(),
    val error: String? = null
)

/**
 * GitHub 加速镜像前缀：更新包、插件商店、仓库数据与插件进程共用的唯一来源。
 *
 * 默认自动测速模式会在每次 App 启动时测速免费节点并选中当前最快者；用户切换到自定义
 * 模式后只使用自己填写的镜像，自动测速不会覆盖；直连模式返回空串。
 */
@Singleton
class GitHubMirrorSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : GitHubMirrorLookup {

    override val mirror: Flow<String> = context.githubMirrorDataStore.data
        .map(::resolveMirror)

    override val mode: Flow<GitHubMirrorMode> = context.githubMirrorDataStore.data
        .map(::resolveMode)

    private val _speedTestState = MutableStateFlow(MirrorSpeedTestState())
    val speedTestState: StateFlow<MirrorSpeedTestState> = _speedTestState.asStateFlow()

    /** 测速互斥：启动测速与更新专用测速不并发重复探活。 */
    private val probeMutex = Mutex()

    /** 更新专用测速排名缓存（时刻 to 排名），短时间内检查+下载共用一次测速。 */
    @Volatile
    private var rankedCache: Pair<Long, List<String>>? = null

    /** 兼容旧调用：非空值切换到自定义镜像，空值切换为直连。 */
    suspend fun setMirror(value: String) {
        val text = value.trim()
        if (!isValidGitHubMirror(text)) return
        if (text.isEmpty()) setDirect() else setCustomMirror(text)
    }

    /** 切换到自动测速模式，不立即覆盖当前已选节点。 */
    suspend fun setAutoMode() {
        context.githubMirrorDataStore.edit { it[KEY_MODE] = GitHubMirrorMode.AUTO.name }
    }

    /** 切换到自定义镜像；自定义模式只使用用户填写的地址。 */
    suspend fun setCustomMirror(value: String) {
        val text = value.trim()
        if (text.isEmpty() || !isValidGitHubMirror(text)) return
        context.githubMirrorDataStore.edit {
            it[KEY_MODE] = GitHubMirrorMode.CUSTOM.name
            it[KEY_MIRROR] = text
        }
    }

    /** 切换到直连 GitHub。 */
    suspend fun setDirect() {
        context.githubMirrorDataStore.edit { it[KEY_MODE] = GitHubMirrorMode.DIRECT.name }
    }

    /** 切换到跟随当前全局代理（不套镜像）。 */
    suspend fun setProxy() {
        context.githubMirrorDataStore.edit { it[KEY_MODE] = GitHubMirrorMode.PROXY.name }
    }

    /**
     * 启动时调用：只有自动模式才测速；自定义/直连模式不发起测速，也不会被覆盖。
     */
    suspend fun refreshAutoMirrorOnStartup() {
        if (mode.first() != GitHubMirrorMode.AUTO) return
        speedTestAndSelect()
    }

    /**
     * 并发测速免费镜像并保存最快的可用节点。测速过程中如果用户切到了自定义/直连模式，
     * 结果不会写回镜像配置。全部测不通时自动切换直连（auto 镜像置空），
     * 不再保留一个用不了的默认镜像让更新一直失败；下次启动/重新测速会再探。
     */
    suspend fun speedTestAndSelect() {
        if (!probeMutex.tryLock()) return
        try {
            if (mode.first() != GitHubMirrorMode.AUTO) return
            _speedTestState.value = _speedTestState.value.copy(testing = true, error = null)
            applyProbeResults(probeAllMirrors())
        } finally {
            probeMutex.unlock()
        }
    }

    /**
     * 更新检查/下载专用：AUTO 时现测速免费节点并按延迟排名，只返回测通的；
     * 全部测不通返回空（调用方自动直连），同时把 auto 镜像置空同步为直连。
     * CUSTOM 只返回用户镜像，DIRECT 返回空。排名缓存 [RANKED_CACHE_MS]，
     * 一次更新的检查与下载不重复测速。
     */
    override suspend fun rankedUpdateMirrors(): List<String> {
        when (mode.first()) {
            GitHubMirrorMode.DIRECT, GitHubMirrorMode.PROXY -> return emptyList()
            GitHubMirrorMode.CUSTOM -> return listOf(mirror.first().trim())
                .filter { it.isNotEmpty() && isValidGitHubMirror(it) }
            GitHubMirrorMode.AUTO -> Unit
        }
        rankedCache?.takeIf { System.currentTimeMillis() - it.first < RANKED_CACHE_MS }
            ?.let { return it.second }
        return probeMutex.withLock {
            rankedCache?.takeIf { System.currentTimeMillis() - it.first < RANKED_CACHE_MS }
                ?.let { return@withLock it.second }
            if (mode.first() != GitHubMirrorMode.AUTO) {
                return@withLock when (mode.first()) {
                    GitHubMirrorMode.CUSTOM -> listOf(mirror.first().trim())
                        .filter { it.isNotEmpty() && isValidGitHubMirror(it) }
                    else -> emptyList()
                }
            }
            _speedTestState.value = _speedTestState.value.copy(testing = true, error = null)
            val ranked = applyProbeResults(probeAllMirrors())
            rankedCache = System.currentTimeMillis() to ranked
            ranked
        }
    }

    private suspend fun probeAllMirrors(): List<MirrorProbeResult> =
        withContext(Dispatchers.IO) {
            coroutineScope {
                FREE_GITHUB_MIRRORS.distinct().map { mirror ->
                    async { probeMirror(mirror) }
                }.awaitAll()
            }
        }

    /**
     * 把一次测速结果写回配置与状态，返回测通的镜像排名（延迟升序）。
     * 有可用节点保存最快者；全部失败保存空串表示自动直连。
     * 期间用户切到自定义/直连时不写回配置（排名仍返回给本次更新用）。
     */
    private suspend fun applyProbeResults(results: List<MirrorProbeResult>): List<String> {
        val ranked = results.filter { it.latencyMs != null }
            .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
        val best = ranked.firstOrNull()
        val now = System.currentTimeMillis()
        context.githubMirrorDataStore.edit { prefs ->
            if (resolveMode(prefs) == GitHubMirrorMode.AUTO) {
                prefs[KEY_AUTO_MIRROR] = best?.mirror.orEmpty()
                prefs[KEY_AUTO_LATENCY] = best?.latencyMs ?: 0L
                prefs[KEY_AUTO_TESTED_AT] = now
            }
        }
        _speedTestState.value = MirrorSpeedTestState(
            testing = false,
            selectedMirror = best?.mirror.orEmpty(),
            latencyMs = best?.latencyMs,
            testedAt = now,
            results = results,
            error = if (best == null) "所有免费镜像测速失败，已自动切换直连" else null
        )
        return ranked.map { it.mirror }
    }

    private suspend fun probeMirror(mirror: String): MirrorProbeResult {
        val url = applyGitHubMirror(TEST_URL, mirror)
        if (url == TEST_URL) return MirrorProbeResult(mirror, error = "镜像地址无效")
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "hulicode-android")
                .get()
                .build()
            val started = System.nanoTime()
            SPEED_TEST_CLIENT.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return MirrorProbeResult(mirror, error = "HTTP ${response.code}")
                }
                val body = response.body?.string().orEmpty()
                if (body.isBlank() || body.trimStart().startsWith("<")) {
                    return MirrorProbeResult(mirror, error = "返回内容无效")
                }
                val latency = (System.nanoTime() - started) / 1_000_000
                MirrorProbeResult(mirror, latencyMs = latency)
            }
        } catch (e: Exception) {
            MirrorProbeResult(mirror, error = e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 一次性把旧的「更新包下载镜像」（SharedPreferences）与「插件商店镜像」（DataStore）合并到新 key，
     * 之后删掉两个旧 key。插件商店侧配置过就以它为准（用户显式填过），否则沿用更新侧的值；
     * 新 key 已写过则只补齐模式字段。
     */
    suspend fun migrateLegacyIfNeeded() {
        val current = context.githubMirrorDataStore.data.first()
        // 用户已选过模式（直连/代理只写 KEY_MODE、不写 KEY_MIRROR）时绝不迁移覆盖，
        // 否则下次打开会被旧配置迁移重置回自动测速。
        if (current.contains(KEY_MODE)) return
        if (current.contains(KEY_MIRROR)) {
            if (!current.contains(KEY_MODE)) {
                val inferred = resolveMode(current)
                context.githubMirrorDataStore.edit { it[KEY_MODE] = inferred.name }
            }
            return
        }
        val legacyPlugin = runCatchingNonFatal {
            context.legacyPluginStoreDataStore.data.first()[KEY_LEGACY_PLUGIN]
        }.getOrNull()?.trim().orEmpty()
        val legacyUpdate = context
            .getSharedPreferences(LEGACY_UPDATE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LEGACY_UPDATE, null)
            ?.trim()
        val legacy = legacyPlugin.ifEmpty { legacyUpdate.orEmpty() }
        context.githubMirrorDataStore.edit { prefs ->
            if (legacy.isEmpty()) {
                prefs[KEY_MODE] = GitHubMirrorMode.AUTO.name
            } else if (legacy == DEFAULT_GITHUB_MIRROR) {
                prefs[KEY_MODE] = GitHubMirrorMode.AUTO.name
                prefs[KEY_AUTO_MIRROR] = legacy
            } else {
                prefs[KEY_MODE] = GitHubMirrorMode.CUSTOM.name
                prefs[KEY_MIRROR] = legacy
            }
        }
        context.getSharedPreferences(LEGACY_UPDATE_PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_LEGACY_UPDATE).apply()
        runCatching { context.legacyPluginStoreDataStore.edit { it.remove(KEY_LEGACY_PLUGIN) } }
    }

    private fun resolveMode(prefs: Preferences): GitHubMirrorMode {
        prefs[KEY_MODE]?.let { raw ->
            return runCatching { GitHubMirrorMode.valueOf(raw) }.getOrDefault(GitHubMirrorMode.AUTO)
        }
        if (!prefs.contains(KEY_MIRROR)) return GitHubMirrorMode.AUTO
        val legacy = prefs[KEY_MIRROR].orEmpty().trim()
        return when {
            legacy.isEmpty() -> GitHubMirrorMode.DIRECT
            legacy == DEFAULT_GITHUB_MIRROR -> GitHubMirrorMode.AUTO
            else -> GitHubMirrorMode.CUSTOM
        }
    }

    private fun resolveMirror(prefs: Preferences): String = when (resolveMode(prefs)) {
        // KEY_AUTO_MIRROR 存在但为空 = 测速全失败已自动直连；从未测速（无 key）才用默认镜像。
        GitHubMirrorMode.AUTO -> if (prefs.contains(KEY_AUTO_MIRROR)) {
            prefs[KEY_AUTO_MIRROR].orEmpty().trim()
                .takeIf { it.isNotEmpty() && isValidGitHubMirror(it) }.orEmpty()
        } else {
            DEFAULT_GITHUB_MIRROR
        }
        GitHubMirrorMode.CUSTOM -> prefs[KEY_MIRROR].orEmpty().trim()
        GitHubMirrorMode.DIRECT, GitHubMirrorMode.PROXY -> ""
    }

    private companion object {
        val KEY_MODE = stringPreferencesKey("mirror_mode")
        val KEY_MIRROR = stringPreferencesKey("mirror")
        val KEY_AUTO_MIRROR = stringPreferencesKey("auto_mirror")
        val KEY_AUTO_LATENCY = longPreferencesKey("auto_mirror_latency_ms")
        val KEY_AUTO_TESTED_AT = longPreferencesKey("auto_mirror_tested_at")
        const val LEGACY_UPDATE_PREFS = "update_check_prefs"
        const val KEY_LEGACY_UPDATE = "download_mirror"
        val KEY_LEGACY_PLUGIN = stringPreferencesKey("download_mirror")

        const val RANKED_CACHE_MS = 10 * 60 * 1000L
        const val TEST_URL = "https://raw.githubusercontent.com/huliaiya/huliCode/main/README.md"
        val SPEED_TEST_CLIENT = RepoDataFetcher.DEFAULT_CLIENT.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
}
