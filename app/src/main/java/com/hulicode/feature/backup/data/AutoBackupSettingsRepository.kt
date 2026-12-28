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
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.backup.domain.AutoBackupSettings
import com.hulicode.feature.backup.domain.BackupSecurity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.autoBackupDataStore: DataStore<Preferences> by preferencesDataStore("auto_backup_prefs")

/**
 * 自动备份配置持久化（开关、周期、保留份数、目标目录；固定剥离密钥，
 * 无含密钥开关）。口令经 KeystoreCipher 加密保存，明文只在内存流转；
 * 解密失败抛错而非返回空——把「解不出来」当「未设置」会静默降级明文。
 */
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
            lastBackupAt = prefs[KEY_LAST_AT] ?: 0L,
            encrypted = !prefs[KEY_PASSWORD].isNullOrBlank(),
            plaintextAcknowledged = prefs[KEY_PLAINTEXT_ACK] ?: false
        )
    }

    suspend fun save(settings: AutoBackupSettings) {
        context.autoBackupDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = settings.enabled
            prefs[KEY_FREQUENCY] = settings.frequency.name
            prefs[KEY_KEEP] = settings.keepCount.coerceIn(1, 30)
            settings.directoryUri?.let { prefs[KEY_DIRECTORY] = it } ?: prefs.remove(KEY_DIRECTORY)
            // 清掉旧版本写入的死键，避免误以为自动备份含密钥。
            prefs.remove(KEY_INCLUDE_SECRETS)
            prefs[KEY_LAST_AT] = settings.lastBackupAt
            prefs[KEY_PLAINTEXT_ACK] = settings.plaintextAcknowledged
            // 口令键不在此读写：save 的调用方不持有口令，误清会让加密
            // 自动备份静默降级明文；口令只经 savePassword/clearPassword。
        }
    }

    /** 设置自动备份口令（须达导出口令强度）；设置后明文确认失效。 */
    suspend fun savePassword(password: CharArray) {
        require(BackupSecurity.isValidExportPassword(password)) {
            "backup_password_too_short"
        }
        val encrypted = KeystoreCipher.encryptStringStrict(String(password))
        context.autoBackupDataStore.edit { prefs ->
            prefs[KEY_PASSWORD] = encrypted
            prefs[KEY_PLAINTEXT_ACK] = false
        }
    }

    /** 清除自动备份口令；清除后须重新确认明文风险才能运行。 */
    suspend fun clearPassword() {
        context.autoBackupDataStore.edit { prefs ->
            prefs.remove(KEY_PASSWORD)
            prefs[KEY_PLAINTEXT_ACK] = false
        }
    }

    /** 读取自动备份口令；未设置返回 null，解密失败抛错（不降级明文）。 */
    suspend fun loadPassword(): CharArray? {
        val stored = context.autoBackupDataStore.data.first()[KEY_PASSWORD]
            ?.takeIf { it.isNotBlank() } ?: return null
        return KeystoreCipher.decryptStringStrict(stored).toCharArray()
    }

    companion object {
        private val KEY_ENABLED = booleanPreferencesKey("enabled")
        private val KEY_FREQUENCY = stringPreferencesKey("frequency")
        private val KEY_KEEP = intPreferencesKey("keep_count")
        private val KEY_DIRECTORY = stringPreferencesKey("directory_uri")
        private val KEY_INCLUDE_SECRETS = booleanPreferencesKey("include_secrets")
        private val KEY_LAST_AT = longPreferencesKey("last_backup_at_millis")
        private val KEY_PASSWORD = stringPreferencesKey("password_encrypted")
        private val KEY_PLAINTEXT_ACK = booleanPreferencesKey("plaintext_acknowledged")
    }
}
