package com.hulicode.feature.credentials.data

import android.content.Context
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.feature.credentials.domain.model.OAuthAppConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 用户自有 OAuth 应用配置的本地保存（GitLab / Gitee 一键授权用）。
 *
 * client_id 是公开标识，明文存 SharedPreferences；client_secret（仅 Gitee 需要）经
 * [KeystoreCipher] 加密后保存，绝不写进代码仓库。未填写时回退到代码内默认常量
 * （GitLab/Gitee 均有内置自有应用 hulicode，Gitee 另需填该应用 Secret），界面据此引导注册后填入。
 */
@Singleton
class OAuthAppConfigStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        const val TAG = "OAuthAppConfigStore"
        const val PREFS = "oauth_app_config_prefs"

    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(platformId: String): OAuthAppConfig {
        val stored = prefs.getString("client_id_$platformId", null)?.trim().orEmpty()
        val clientId = when {
            stored.isNotBlank() -> stored
            else -> GitOAuth.defaultClientId(platformId)
        }
        val secretEnc = prefs.getString("client_secret_enc_$platformId", null).orEmpty()
        // 非密文不接受：明文 secret 被外部塞入时原样返回等于注入。
        val secret = if (secretEnc.isBlank() || !KeystoreCipher.isEncryptedString(secretEnc)) {
            ""
        } else {
            runCatching { KeystoreCipher.decryptString(secretEnc) }.getOrDefault("")
        }
        val storedProxy = prefs.getString("proxy_url_$platformId", null)?.trim().orEmpty()
        val proxyUrl = storedProxy.ifBlank {
            if (platformId == "gitee") GitOAuth.DEFAULT_GITEE_PROXY_URL else ""
        }
        return OAuthAppConfig(
            platformId = platformId, clientId = clientId,
            clientSecret = secret, proxyUrl = proxyUrl
        )
    }

    /** 保存配置；secret 加密失败时抛错，绝不明文落盘。 */
    fun save(config: OAuthAppConfig) {
        val editor = prefs.edit().putString("client_id_${config.platformId}", config.clientId.trim())
            .putString("proxy_url_${config.platformId}", config.proxyUrl.trim())
        if (config.clientSecret.isBlank()) {
            editor.remove("client_secret_enc_${config.platformId}")
        } else {
            val encrypted = runCatching { KeystoreCipher.encryptStringStrict(config.clientSecret.trim()) }
                .getOrElse { throw IllegalStateException("无法加密保存 client_secret", it) }
            editor.putString("client_secret_enc_${config.platformId}", encrypted)
        }
        check(editor.commit()) { "无法保存 OAuth 应用配置" }
        FileLogger.i(TAG, "已保存 OAuth 应用配置 platform=${config.platformId} hasSecret=${config.clientSecret.isNotBlank()}")
    }
}
