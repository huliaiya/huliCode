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

private const val TAG = "PluginOverlayPermissionRepository"

private val Context.pluginOverlayDataStore by preferencesDataStore(
    name = "plugin_overlay_permissions",
    corruptionHandler = preferencesCorruptionHandler
)

/** 使用者对某个插件的系统悬浮窗授权。 */
@Serializable
data class PluginOverlayGrant(
    val grantedAt: Long,
    /** 授权绑定的包摘要与安装代际；旧记录缺失时视为未授权（换包不继承）。 */
    val archiveSha256: String? = null,
    val installRevision: String? = null
)

/**
 * 插件级悬浮窗授权。
 *
 * 悬浮窗能覆盖其他应用，必须与插件启用分开授权；系统级
 * [android.provider.Settings.canDrawOverlays] 仍由使用者单独开启。
 */
@Singleton
class PluginOverlayPermissionRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val json = Json { ignoreUnknownKeys = true }

    val grants: Flow<Map<String, PluginOverlayGrant>> =
        context.pluginOverlayDataStore.data.map { prefs -> decode(prefs[KEY]) ?: emptyMap() }

    suspend fun grant(plugin: InstalledPlugin, now: Long = System.currentTimeMillis()) {
        val pluginId = plugin.id
        context.pluginOverlayDataStore.edit { prefs ->
            val current = decode(prefs[KEY]) ?: return@edit
            val next = current.toMutableMap()
            next[pluginId] = PluginOverlayGrant(
                grantedAt = now,
                archiveSha256 = plugin.record.archiveSha256,
                installRevision = plugin.record.installRevision
            )
            prefs[KEY] = json.encodeToString(next)
        }
    }

    suspend fun revoke(pluginId: String) {
        context.pluginOverlayDataStore.edit { prefs ->
            val current = decode(prefs[KEY]) ?: return@edit
            val next = current.toMutableMap()
            if (next.remove(pluginId) != null) prefs[KEY] = json.encodeToString(next)
        }
    }

    /** 授权必须与当前包摘要、安装代际一致；换包/重装后旧授权自动失效。 */
    suspend fun isGranted(plugin: InstalledPlugin): Boolean =
        grants.first()[plugin.id]?.matches(plugin) == true

    /** 键不存在视为空 Map；解析失败返回 null，写路径必须中止，否则会把旧授权覆盖掉。 */
    private fun decode(raw: String?): Map<String, PluginOverlayGrant>? {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, PluginOverlayGrant>>(raw)
        }.getOrElse {
            FileLogger.w(TAG, "悬浮窗授权记录解析失败", it)
            null
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("grants")
    }
}

/** 悬浮窗授权是否仍属于这个实际安装实例。 */
fun PluginOverlayGrant.matches(plugin: InstalledPlugin): Boolean =
    archiveSha256 != null && archiveSha256 == plugin.record.archiveSha256 &&
        installRevision == plugin.record.installRevision
