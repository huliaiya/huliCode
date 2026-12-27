package com.hulicode.feature.plugin.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.domain.InstalledPlugin
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val TAG = "PluginShizukuPermissionRepository"

private val Context.pluginShizukuDataStore by preferencesDataStore(
    name = "plugin_shizuku_permissions",
    corruptionHandler = preferencesCorruptionHandler
)

/** 使用者对某个插件的 Shizuku 授权。 */
@Serializable
data class PluginShizukuGrant(
    val grantedAt: Long,
    /** 授权绑定的包摘要与安装代际；旧记录缺失时视为未授权（换包不继承）。 */
    val archiveSha256: String? = null,
    val installRevision: String? = null
)

/**
 * 插件级 Shizuku 授权。
 *
 * 与“启用即信任”的其他插件能力不同，Shizuku 可以操作整个 Android 系统，必须由使用者
 * 在插件详情里单独授权。授权后该插件可直接执行任意 Shizuku 命令，不再按命令过滤。
 */
@Singleton
class PluginShizukuPermissionRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val json = Json { ignoreUnknownKeys = true }

    val grants: Flow<Map<String, PluginShizukuGrant>> =
        context.pluginShizukuDataStore.data.map { prefs -> decode(prefs[KEY]) ?: emptyMap() }

    suspend fun grant(plugin: InstalledPlugin, now: Long = System.currentTimeMillis()) {
        val pluginId = plugin.id
        context.pluginShizukuDataStore.edit { prefs ->
            val current = decode(prefs[KEY]) ?: return@edit
            val next = current.toMutableMap()
            next[pluginId] = PluginShizukuGrant(
                grantedAt = now,
                archiveSha256 = plugin.record.archiveSha256,
                installRevision = plugin.record.installRevision
            )
            prefs[KEY] = json.encodeToString(next)
        }
    }

    suspend fun revoke(pluginId: String) {
        context.pluginShizukuDataStore.edit { prefs ->
            val current = decode(prefs[KEY]) ?: return@edit
            val next = current.toMutableMap()
            if (next.remove(pluginId) != null) prefs[KEY] = json.encodeToString(next)
        }
    }

    /** 授权必须与当前包摘要、安装代际一致；换包/重装后旧授权自动失效。 */
    suspend fun isGranted(plugin: InstalledPlugin): Boolean =
        grants.first()[plugin.id]?.matches(plugin) == true

    /** 键不存在视为空 Map；解析失败返回 null，写路径必须中止，否则会把旧授权覆盖掉。 */
    private fun decode(raw: String?): Map<String, PluginShizukuGrant>? {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, PluginShizukuGrant>>(raw)
        }.getOrElse {
            FileLogger.w(TAG, "Shizuku 授权记录解析失败", it)
            null
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("grants")
    }
}

/** Shizuku授权是否仍属于这个实际安装实例。 */
fun PluginShizukuGrant.matches(plugin: InstalledPlugin): Boolean =
    archiveSha256 != null && archiveSha256 == plugin.record.archiveSha256 &&
        installRevision == plugin.record.installRevision
