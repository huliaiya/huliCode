package com.hulicode.feature.imbridge.data

import android.content.Context
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.imbridge.domain.BridgeConfig
import com.hulicode.feature.imbridge.domain.PeerBinding
import com.hulicode.feature.imbridge.domain.WeixinCredential
import com.hulicode.feature.imbridge.domain.WecomCredential
import com.hulicode.feature.imbridge.domain.WhatsAppCloudConfig
import com.hulicode.feature.imbridge.domain.sanitized
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** 原生 QQ / 微信桥接的配置、绑定与加密凭据存储（SharedPreferences + KeystoreCipher）。 */
@Singleton
class ImBridgeStore @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences("im_bridge_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()

    private suspend fun <T> locked(block: () -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { block() } }

    suspend fun loadConfig(): BridgeConfig = locked {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return@locked BridgeConfig()
        runCatching { json.decodeFromString<BridgeConfig>(raw) }.getOrNull()?.sanitized() ?: BridgeConfig()
    }

    suspend fun saveConfig(config: BridgeConfig): BridgeConfig = locked {
        val clean = config.sanitized()
        prefs.edit().putString(KEY_CONFIG, json.encodeToString(clean)).apply()
        clean
    }

    suspend fun updateConfig(transform: (BridgeConfig) -> BridgeConfig): BridgeConfig = locked {
        val current = prefs.getString(KEY_CONFIG, null)
            ?.let { runCatching { json.decodeFromString<BridgeConfig>(it) }.getOrNull() }
            ?.sanitized() ?: BridgeConfig()
        val next = transform(current).sanitized()
        prefs.edit().putString(KEY_CONFIG, json.encodeToString(next)).apply()
        next
    }

    suspend fun loadBindings(): Map<String, PeerBinding> = locked {
        val raw = prefs.getString(KEY_BINDINGS, null) ?: return@locked emptyMap()
        runCatching { json.decodeFromString<Map<String, PeerBinding>>(raw) }.getOrNull() ?: emptyMap()
    }

    suspend fun saveBinding(binding: PeerBinding) {
        locked {
            val current = prefs.getString(KEY_BINDINGS, null)
                ?.let { runCatching { json.decodeFromString<Map<String, PeerBinding>>(it) }.getOrNull() }
                ?.toMutableMap() ?: mutableMapOf()
            current[binding.peerId] = binding
            prefs.edit().putString(KEY_BINDINGS, json.encodeToString(current.toMap())).apply()
        }
    }

    suspend fun removeBinding(peerId: String) {
        locked {
            val current = prefs.getString(KEY_BINDINGS, null)
                ?.let { runCatching { json.decodeFromString<Map<String, PeerBinding>>(it) }.getOrNull() }
                ?.toMutableMap() ?: return@locked
            if (current.remove(peerId) != null) {
                prefs.edit().putString(KEY_BINDINGS, json.encodeToString(current.toMap())).apply()
            }
        }
    }

    suspend fun removeBindingsByAccount(accountId: String) {
        locked {
            val current = prefs.getString(KEY_BINDINGS, null)
                ?.let { runCatching { json.decodeFromString<Map<String, PeerBinding>>(it) }.getOrNull() }
                ?.toMutableMap() ?: return@locked
            val before = current.size
            current.entries.removeAll { (key, _) ->
                com.hulicode.feature.imbridge.domain.parsePeerId(key)?.accountId == accountId
            }
            if (current.size != before) {
                prefs.edit().putString(KEY_BINDINGS, json.encodeToString(current.toMap())).apply()
            }
        }
    }

    suspend fun loadQqSecret(accountId: String): String = locked {
        val stored = prefs.getString("qq_secret:$accountId", null) ?: return@locked ""
        KeystoreCipher.decryptString(stored)
    }

    suspend fun saveQqSecret(accountId: String, secret: String) {
        locked {
            if (secret.isBlank()) prefs.edit().remove("qq_secret:$accountId").apply()
            else prefs.edit().putString("qq_secret:$accountId", KeystoreCipher.encryptString(secret)).apply()
        }
    }

    suspend fun loadWeixinCredential(accountId: String): WeixinCredential? = locked {
        val stored = prefs.getString("wx_cred:$accountId", null) ?: return@locked null
        val raw = KeystoreCipher.decryptString(stored)
        runCatching { json.decodeFromString<WeixinCredential>(raw) }.getOrNull()
            ?.takeIf { it.botToken.isNotBlank() && it.botId.isNotBlank() }
    }

    suspend fun saveWeixinCredential(accountId: String, credential: WeixinCredential) {
        locked {
            prefs.edit().putString(
                "wx_cred:$accountId",
                KeystoreCipher.encryptString(json.encodeToString(credential))
            ).apply()
        }
    }

    suspend fun clearWeixinCredential(accountId: String) {
        locked { prefs.edit().remove("wx_cred:$accountId").apply() }
    }

    suspend fun loadWecomCredential(accountId: String): WecomCredential? = locked {
        val stored = prefs.getString("wecom_cred:$accountId", null) ?: return@locked null
        val raw = KeystoreCipher.decryptString(stored)
        runCatching { json.decodeFromString<WecomCredential>(raw) }.getOrNull()
            ?.takeIf { it.isApp || it.isWebhook }
    }

    suspend fun saveWecomCredential(accountId: String, credential: WecomCredential) {
        locked {
            prefs.edit().putString(
                "wecom_cred:$accountId",
                KeystoreCipher.encryptString(json.encodeToString(credential))
            ).apply()
        }
    }

    suspend fun clearWecomCredential(accountId: String) {
        locked { prefs.edit().remove("wecom_cred:$accountId").apply() }
    }

    suspend fun loadTelegramToken(accountId: String): String = locked {
        val stored = prefs.getString("tg_token:$accountId", null) ?: return@locked ""
        KeystoreCipher.decryptString(stored)
    }

    suspend fun saveTelegramToken(accountId: String, token: String) {
        locked {
            if (token.isBlank()) prefs.edit().remove("tg_token:$accountId").apply()
            else prefs.edit().putString("tg_token:$accountId", KeystoreCipher.encryptString(token)).apply()
        }
    }

    suspend fun loadDiscordToken(accountId: String): String = locked {
        val stored = prefs.getString("dc_token:$accountId", null) ?: return@locked ""
        KeystoreCipher.decryptString(stored)
    }

    suspend fun saveDiscordToken(accountId: String, token: String) {
        locked {
            if (token.isBlank()) prefs.edit().remove("dc_token:$accountId").apply()
            else prefs.edit().putString("dc_token:$accountId", KeystoreCipher.encryptString(token)).apply()
        }
    }

    suspend fun loadSlackTokens(accountId: String): Pair<String, String> = locked {
        val app = prefs.getString("slack_app:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        val bot = prefs.getString("slack_bot:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        app to bot
    }

    suspend fun saveSlackTokens(accountId: String, appToken: String, botToken: String) {
        locked {
            prefs.edit()
                .remove("slack_app:$accountId")
                .remove("slack_bot:$accountId")
                .apply()
            if (appToken.isNotBlank()) prefs.edit().putString("slack_app:$accountId", KeystoreCipher.encryptString(appToken)).apply()
            if (botToken.isNotBlank()) prefs.edit().putString("slack_bot:$accountId", KeystoreCipher.encryptString(botToken)).apply()
        }
    }

    suspend fun loadDingTalk(accountId: String): Pair<String, String> = locked {
        val id = prefs.getString("dt_id:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        val secret = prefs.getString("dt_secret:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        id to secret
    }

    suspend fun saveDingTalk(accountId: String, clientId: String, clientSecret: String) {
        locked {
            prefs.edit().remove("dt_id:$accountId").remove("dt_secret:$accountId").apply()
            if (clientId.isNotBlank()) prefs.edit().putString("dt_id:$accountId", KeystoreCipher.encryptString(clientId)).apply()
            if (clientSecret.isNotBlank()) prefs.edit().putString("dt_secret:$accountId", KeystoreCipher.encryptString(clientSecret)).apply()
        }
    }

    suspend fun loadWecomBot(accountId: String): Pair<String, String> = locked {
        val id = prefs.getString("wb_id:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        val secret = prefs.getString("wb_secret:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        id to secret
    }

    suspend fun saveWecomBot(accountId: String, botId: String, secret: String) {
        locked {
            prefs.edit().remove("wb_id:$accountId").remove("wb_secret:$accountId").apply()
            if (botId.isNotBlank()) prefs.edit().putString("wb_id:$accountId", KeystoreCipher.encryptString(botId)).apply()
            if (secret.isNotBlank()) prefs.edit().putString("wb_secret:$accountId", KeystoreCipher.encryptString(secret)).apply()
        }
    }

    suspend fun loadMatrix(accountId: String): String = locked {
        val stored = prefs.getString("mx_cred:$accountId", null) ?: return@locked ""
        KeystoreCipher.decryptString(stored)
    }

    suspend fun loadFeishu(accountId: String): Pair<String, String> = locked {
        val id = prefs.getString("fs_id:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        val secret = prefs.getString("fs_secret:$accountId", null)?.let { KeystoreCipher.decryptString(it) }.orEmpty()
        id to secret
    }

    suspend fun loadWhatsApp(accountId: String): WhatsAppCloudConfig? = locked {
        val stored = prefs.getString("wa_cred:$accountId", null) ?: return@locked null
        val raw = KeystoreCipher.decryptString(stored)
        runCatching { json.decodeFromString<WhatsAppCloudConfig>(raw) }.getOrNull()
            ?.takeIf { it.phoneNumberId.isNotBlank() && it.accessToken.isNotBlank() }
    }

    suspend fun saveWhatsApp(accountId: String, config: WhatsAppCloudConfig) {
        locked {
            prefs.edit().putString("wa_cred:$accountId", KeystoreCipher.encryptString(json.encodeToString(config))).apply()
        }
    }

    suspend fun clearWhatsApp(accountId: String) {
        locked { prefs.edit().remove("wa_cred:$accountId").apply() }
    }

    suspend fun saveFeishu(accountId: String, appId: String, appSecret: String) {
        locked {
            prefs.edit().remove("fs_id:$accountId").remove("fs_secret:$accountId").apply()
            if (appId.isNotBlank()) prefs.edit().putString("fs_id:$accountId", KeystoreCipher.encryptString(appId)).apply()
            if (appSecret.isNotBlank()) prefs.edit().putString("fs_secret:$accountId", KeystoreCipher.encryptString(appSecret)).apply()
        }
    }

    suspend fun saveMatrix(accountId: String, homeserver: String, user: String, password: String, token: String) {
        locked {
            val json = JSONObject().put("homeserver", homeserver).put("user", user).put("password", password).put("token", token).toString()
            prefs.edit().putString("mx_cred:$accountId", KeystoreCipher.encryptString(json)).apply()
        }
    }

    private companion object {
        const val KEY_CONFIG = "config"
        const val KEY_BINDINGS = "bindings"
    }
}
