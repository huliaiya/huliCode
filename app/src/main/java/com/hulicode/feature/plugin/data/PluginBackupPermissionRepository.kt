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

private const val TAG = "PluginBackupPermissionRepository"

private val Context.pluginBackupDataStore by preferencesDataStore(
    name = "plugin_backup_permissions",
    corruptionHandler = preferencesCorruptionHandler
)

/** 使用者对某个插件接收备份 / 还原事件的授权。 */
@Serializable
data class PluginBackupGrant(
    val grantedAt: Long,
    /** 授权绑定的包摘要与安装代际；旧记录缺失时视为未授权（换包不继承）。 */
    val archiveSha256: String? = null,
    val installRevision: String? = null
)

/**
 * 插件级备份事件授权。
 *
 * 事件会带出完整备份文件，可能包含 API Key、SSH 凭据与会话记录，不能随插件启用自动生效，
 * 必须由使用者在插件详情里单独授权。撤销后不再派发，已下发到插件数据目录的副本由插件自行清理。
 */
@Singleton
class PluginBackupPermissionRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val json = Json { ignoreUnknownKeys = true }

    val grants: Flow<Map<String, PluginBackupGrant>> =
        context.pluginBackupDataStore.data.map { prefs -> decode(prefs[KEY]) ?: emptyMap() }

    suspend fun grant(plugin: InstalledPlugin, now: Long = System.currentTimeMillis()) {
        val pluginId = plugin.id
        context.pluginBackupDataStore.edit { prefs ->
            val current = decode(prefs[KEY]) ?: return@edit
            val next = current.toMutableMap()
            next[pluginId] = PluginBackupGrant(
                grantedAt = now,
                archiveSha256 = plugin.record.archiveSha256,
                installRevision = plugin.record.installRevision
            )
            prefs[KEY] = json.encodeToString(next)
        }
    }

    suspend fun revoke(pluginId: String) {
        context.pluginBackupDataStore.edit { prefs ->
            val current = decode(prefs[KEY]) ?: return@edit
            val next = current.toMutableMap()
            if (next.remove(pluginId) != null) prefs[KEY] = json.encodeToString(next)
        }
    }

    /** 授权必须与当前包摘要、安装代际一致；换包/重装后旧授权自动失效。 */
    suspend fun isGranted(plugin: InstalledPlugin): Boolean =
        grants.first()[plugin.id]?.matches(plugin) == true

    /** 键不存在视为空 Map；解析失败返回 null，写路径必须中止，否则会把旧授权覆盖掉。 */
    private fun decode(raw: String?): Map<String, PluginBackupGrant>? {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, PluginBackupGrant>>(raw)
        }.getOrElse {
            FileLogger.w(TAG, "备份事件授权记录解析失败", it)
            null
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("grants")
    }
}

/** 备份事件授权是否仍属于这个实际安装实例。 */
fun PluginBackupGrant.matches(plugin: InstalledPlugin): Boolean =
    archiveSha256 != null && archiveSha256 == plugin.record.archiveSha256 &&
        installRevision == plugin.record.installRevision
