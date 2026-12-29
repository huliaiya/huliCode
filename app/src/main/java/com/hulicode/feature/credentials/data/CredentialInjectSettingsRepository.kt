package com.hulicode.feature.credentials.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「自动注入 git 凭证到远程服务器」开关的持久化，按服务器（IP+端口+账号）隔离。
 *
 * 默认开启：远程 SSH 下 AI shell / 终端 / Git 操作开箱即可用已保存的 git 凭证，
 * 无需先到凭证页手动开开关或等首次询问弹窗。用户在凭证页关掉后按服务器持久化
 * 显式 false，之后连接/命令前都不再注入并清理远端残留；从未表态过的服务器
 * （含旧版只写过 asked、没写过开关的）按默认开处理。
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
        prefs.getBoolean(KEY_AUTO_INJECT + serverKey, true)

    fun setAutoInject(serverKey: String, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_INJECT + serverKey, enabled).apply()
    }

    fun hasAsked(serverKey: String): Boolean =
        prefs.getBoolean(KEY_ASKED + serverKey, false)

    fun markAsked(serverKey: String) {
        prefs.edit().putBoolean(KEY_ASKED + serverKey, true).apply()
    }
}