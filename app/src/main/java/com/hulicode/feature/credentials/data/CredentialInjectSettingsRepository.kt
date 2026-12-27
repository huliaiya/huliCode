package com.hulicode.feature.credentials.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「自动注入 git 凭证到远程服务器」开关的持久化，按服务器（IP+端口）隔离。
 *
 * 每台远程服务器独立记忆：开关状态与「是否已询问过」互不影响，避免用户对 A 服务器开启后，
 * 连 B 服务器时被同一状态误伤，也保证首次询问每台服务器只弹一次。
 *
 * 服务器键用 SHA-256 全长：旧版 MD5 前 8 位（32 位）生日碰撞概率不低，
 * 两台服务器撞键会把 A 的「自动注入凭证」开关串到 B，凭证被注入未批准的
 * 服务器。旧键不迁移（无法判断旧键属于哪台服务器），升级后每台服务器
 * 重新确认一次，fail-closed。
 */
@Singleton
class CredentialInjectSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val PREFS = "credential_inject_prefs"
        private const val KEY_AUTO_INJECT = "auto_inject_cred_"
        private const val KEY_ASKED = "asked_auto_inject_"

        /**
         * 服务器标识：SHA-256("host:port:username") 全长十六进制，host 归一化
         * （小写/去尾点）。绑定登录账号：同 host 换账号不继承自动注入开关；
         * hostkey 变化由 SSH 层 TOFU 校验在连接阶段拦截，注入发生在连接后。
         * 旧键（无 username）不迁移，升级后重新确认一次，fail-closed。
         */
        internal fun serverKeyFor(host: String, port: Int, username: String = ""): String {
            val normalized = host.trim().lowercase().trimEnd('.')
            val user = username.trim()
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$normalized:$port:$user".toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun serverKey(host: String, port: Int, username: String = ""): String =
        serverKeyFor(host, port, username)

    fun isAutoInjectEnabled(serverKey: String): Boolean =
        prefs.getBoolean(KEY_AUTO_INJECT + serverKey, false)

    fun setAutoInject(serverKey: String, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_INJECT + serverKey, enabled).apply()
    }

    fun hasAsked(serverKey: String): Boolean =
        prefs.getBoolean(KEY_ASKED + serverKey, false)

    fun markAsked(serverKey: String) {
        prefs.edit().putBoolean(KEY_ASKED + serverKey, true).apply()
    }
}