package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.core.security.KeystoreCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.pushNotificationDataStore by preferencesDataStore(
    name = "push_notification_settings",
    corruptionHandler = preferencesCorruptionHandler
)

enum class PushWebhookType { WECOM, DINGTALK, FEISHU, GENERIC }

enum class PushEmailSecurity { SSL, STARTTLS, NONE }

data class PushNotificationConfig(
    val enabled: Boolean = false,
    val notifyOnComplete: Boolean = true,
    val notifyOnFailure: Boolean = true,
    val notifyOnApproval: Boolean = true,
    val webhookEnabled: Boolean = false,
    val webhookType: PushWebhookType = PushWebhookType.WECOM,
    val webhookUrl: String = "",
    val emailEnabled: Boolean = false,
    val smtpHost: String = "",
    val smtpPort: Int = 465,
    val smtpUsername: String = "",
    val smtpPassword: String = "",
    val smtpFrom: String = "",
    val smtpTo: String = "",
    val smtpSecurity: PushEmailSecurity = PushEmailSecurity.SSL
)

@Singleton
class PushNotificationSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    val config: Flow<PushNotificationConfig> = context.pushNotificationDataStore.data.map { prefs ->
        PushNotificationConfig(
            enabled = prefs[KEY_ENABLED] ?: false,
            notifyOnComplete = prefs[KEY_ON_COMPLETE] ?: true,
            notifyOnFailure = prefs[KEY_ON_FAILURE] ?: true,
            notifyOnApproval = prefs[KEY_ON_APPROVAL] ?: true,
            webhookEnabled = prefs[KEY_WEBHOOK_ENABLED] ?: false,
            webhookType = prefs[KEY_WEBHOOK_TYPE]
                ?.let { runCatching { PushWebhookType.valueOf(it) }.getOrNull() }
                ?: PushWebhookType.WECOM,
            webhookUrl = KeystoreCipher.decryptString(prefs[KEY_WEBHOOK_URL].orEmpty()),
            emailEnabled = prefs[KEY_EMAIL_ENABLED] ?: false,
            smtpHost = prefs[KEY_SMTP_HOST].orEmpty(),
            smtpPort = prefs[KEY_SMTP_PORT] ?: 465,
            smtpUsername = prefs[KEY_SMTP_USERNAME].orEmpty(),
            smtpPassword = KeystoreCipher.decryptString(prefs[KEY_SMTP_PASSWORD].orEmpty()),
            smtpFrom = prefs[KEY_SMTP_FROM].orEmpty(),
            smtpTo = prefs[KEY_SMTP_TO].orEmpty(),
            smtpSecurity = prefs[KEY_SMTP_SECURITY]
                ?.let { runCatching { PushEmailSecurity.valueOf(it) }.getOrNull() }
                ?: PushEmailSecurity.SSL
        )
    }

    suspend fun snapshot(): PushNotificationConfig = config.first()

    /** 把存量明文 webhook URL / SMTP 密码加密回写（幂等，启动迁移用）。 */
    suspend fun migratePlaintextSecrets() {
        val prefs = context.pushNotificationDataStore.data.first()
        val webhook = prefs[KEY_WEBHOOK_URL].orEmpty()
        val smtp = prefs[KEY_SMTP_PASSWORD].orEmpty()
        if ((webhook.isBlank() || KeystoreCipher.isEncryptedString(webhook)) &&
            (smtp.isBlank() || KeystoreCipher.isEncryptedString(smtp))
        ) {
            return
        }
        updatePrefs {
            if (webhook.isNotBlank() && !KeystoreCipher.isEncryptedString(webhook)) {
                it[KEY_WEBHOOK_URL] = KeystoreCipher.encryptStringStrict(webhook)
            }
            if (smtp.isNotBlank() && !KeystoreCipher.isEncryptedString(smtp)) {
                it[KEY_SMTP_PASSWORD] = KeystoreCipher.encryptStringStrict(smtp)
            }
        }
    }

    suspend fun setEnabled(enabled: Boolean) = updatePrefs { it[KEY_ENABLED] = enabled }
    suspend fun setNotifyOnComplete(enabled: Boolean) = updatePrefs { it[KEY_ON_COMPLETE] = enabled }
    suspend fun setNotifyOnFailure(enabled: Boolean) = updatePrefs { it[KEY_ON_FAILURE] = enabled }
    suspend fun setNotifyOnApproval(enabled: Boolean) = updatePrefs { it[KEY_ON_APPROVAL] = enabled }
    suspend fun setWebhookEnabled(enabled: Boolean) = updatePrefs { it[KEY_WEBHOOK_ENABLED] = enabled }
    suspend fun setWebhookType(type: PushWebhookType) = updatePrefs { it[KEY_WEBHOOK_TYPE] = type.name }
    suspend fun setWebhookUrl(url: String) = updatePrefs {
        // webhook URL 路径段本身常就是令牌，加密落盘（旧明文读时兼容）。
        it[KEY_WEBHOOK_URL] = KeystoreCipher.encryptStringStrict(url.trim())
    }
    suspend fun setEmailEnabled(enabled: Boolean) = updatePrefs { it[KEY_EMAIL_ENABLED] = enabled }
    suspend fun setSmtpHost(host: String) = updatePrefs { it[KEY_SMTP_HOST] = host.trim() }
    suspend fun setSmtpPort(port: Int) = updatePrefs { it[KEY_SMTP_PORT] = port }
    suspend fun setSmtpUsername(username: String) = updatePrefs { it[KEY_SMTP_USERNAME] = username.trim() }
    suspend fun setSmtpPassword(password: String) = updatePrefs {
        it[KEY_SMTP_PASSWORD] = KeystoreCipher.encryptString(password)
    }
    suspend fun setSmtpFrom(from: String) = updatePrefs { it[KEY_SMTP_FROM] = from.trim() }
    suspend fun setSmtpTo(to: String) = updatePrefs { it[KEY_SMTP_TO] = to.trim() }
    suspend fun setSmtpSecurity(security: PushEmailSecurity) = updatePrefs { it[KEY_SMTP_SECURITY] = security.name }

    private suspend fun updatePrefs(block: suspend (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.pushNotificationDataStore.edit(block)
    }

    private companion object {
        val KEY_ENABLED = booleanPreferencesKey("enabled")
        val KEY_ON_COMPLETE = booleanPreferencesKey("notify_on_complete")
        val KEY_ON_FAILURE = booleanPreferencesKey("notify_on_failure")
        val KEY_ON_APPROVAL = booleanPreferencesKey("notify_on_approval")
        val KEY_WEBHOOK_ENABLED = booleanPreferencesKey("webhook_enabled")
        val KEY_WEBHOOK_TYPE = stringPreferencesKey("webhook_type")
        val KEY_WEBHOOK_URL = stringPreferencesKey("webhook_url")
        val KEY_EMAIL_ENABLED = booleanPreferencesKey("email_enabled")
        val KEY_SMTP_HOST = stringPreferencesKey("smtp_host")
        val KEY_SMTP_PORT = intPreferencesKey("smtp_port")
        val KEY_SMTP_USERNAME = stringPreferencesKey("smtp_username")
        val KEY_SMTP_PASSWORD = stringPreferencesKey("smtp_password")
        val KEY_SMTP_FROM = stringPreferencesKey("smtp_from")
        val KEY_SMTP_TO = stringPreferencesKey("smtp_to")
        val KEY_SMTP_SECURITY = stringPreferencesKey("smtp_security")
    }
}
