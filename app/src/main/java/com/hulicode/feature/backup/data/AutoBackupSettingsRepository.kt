package com.hulicode.feature.backup.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.backup.domain.AutoBackupSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.autoBackupDataStore: DataStore<Preferences> by preferencesDataStore("auto_backup_prefs")

/** 自动备份配置持久化（开关、周期、保留份数、目标目录、是否含密钥）。 */
@Singleton
class AutoBackupSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    val settings: Flow<AutoBackupSettings> = context.autoBackupDataStore.data.map { prefs ->
        AutoBackupSettings(
            enabled = prefs[KEY_ENABLED] ?: false,
            frequency = prefs[KEY_FREQUENCY]
                ?.let { name -> AutoBackupFrequency.entries.firstOrNull { it.name == name } }
                ?: AutoBackupFrequency.DAILY,
            // 读侧也钳制：存量/损坏的 0 或负数会让清理把刚写的备份一并删掉。
            keepCount = (prefs[KEY_KEEP] ?: 7).coerceIn(1, 30),
            directoryUri = prefs[KEY_DIRECTORY],
            includeSecrets = prefs[KEY_INCLUDE_SECRETS] ?: false,
            lastBackupAt = prefs[KEY_LAST_AT] ?: 0L
        )
    }

    suspend fun save(settings: AutoBackupSettings) {
        context.autoBackupDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = settings.enabled
            prefs[KEY_FREQUENCY] = settings.frequency.name
            prefs[KEY_KEEP] = settings.keepCount.coerceIn(1, 30)
            settings.directoryUri?.let { prefs[KEY_DIRECTORY] = it } ?: prefs.remove(KEY_DIRECTORY)
            prefs[KEY_INCLUDE_SECRETS] = settings.includeSecrets
            prefs[KEY_LAST_AT] = settings.lastBackupAt
        }
    }

    companion object {
        private val KEY_ENABLED = booleanPreferencesKey("enabled")
        private val KEY_FREQUENCY = stringPreferencesKey("frequency")
        private val KEY_KEEP = intPreferencesKey("keep_count")
        private val KEY_DIRECTORY = stringPreferencesKey("directory_uri")
        private val KEY_INCLUDE_SECRETS = booleanPreferencesKey("include_secrets")
        private val KEY_LAST_AT = longPreferencesKey("last_backup_at_millis")
    }
}
