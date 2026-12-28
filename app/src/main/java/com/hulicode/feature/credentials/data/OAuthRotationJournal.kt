package com.hulicode.feature.credentials.data

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import java.io.File
import java.security.MessageDigest

/**
 * OAuth refresh token 轮换的写前日志（WAL）。
 *
 * 服务端轮换后旧 refresh token 立即失效：刷新响应拿到新令牌、但回写仓储
 * 失败或进程在此刻被杀，新 refresh token 就永久丢失，用户只能重新授权。
 * 故拿到新令牌后先把（access, refresh, expiresAt）加密写入私有目录
 * journal，再回写仓储；回写成功删 journal，失败/被杀后下次刷新先从
 * journal 恢复落盘，绝不拿已失效的旧 refresh token 再去刷新。
 */
class OAuthRotationJournal(private val context: Context) {

    data class Entry(
        val host: String,
        val username: String,
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long?,
        /** 绑定凭据 ID 与 OAuth client：同 ID 重建/换 client 时旧 journal 不得复活。 */
        val credentialId: String = "",
        val oauthClientId: String = ""
    )

    private fun journalFile(credentialId: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(credentialId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(CredentialPrivateDir.dir(context), "oauth-rotation-$digest.enc")
    }

    /** 写入 journal；失败返回 false（调用方靠内存保留兜底）。 */
    fun write(credentialId: String, entry: Entry): Boolean = runCatching {
        val json = JsonObject().apply {
            addProperty("host", entry.host)
            addProperty("username", entry.username)
            addProperty("accessToken", entry.accessToken)
            addProperty("refreshToken", entry.refreshToken)
            addProperty("credentialId", entry.credentialId)
            addProperty("oauthClientId", entry.oauthClientId)
            entry.expiresAt?.let { addProperty("expiresAt", it) }
        }
        val encrypted = KeystoreCipher.encryptStringStrict(json.toString())
        SecureFileIo.writeAtomically(journalFile(credentialId), encrypted)
        true
    }.onFailure {
        FileLogger.w(TAG, "OAuth 轮换 journal 写入失败: ${it.message}")
    }.getOrDefault(false)

    /** 读取 journal；不存在/损坏/解密失败返回 null。 */
    fun read(credentialId: String): Entry? = runCatching {
        val file = journalFile(credentialId)
        if (!file.isFile) return null
        val plain = KeystoreCipher.decryptStringStrict(file.readText())
        val obj = JsonParser.parseString(plain).asJsonObject
        fun str(key: String) = obj.get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val access = str("accessToken")
        val refresh = str("refreshToken")
        if (access.isBlank() || refresh.isBlank()) return null
        Entry(
            host = str("host"),
            username = str("username"),
            accessToken = access,
            refreshToken = refresh,
            expiresAt = obj.get("expiresAt")?.takeIf { !it.isJsonNull }?.asLong,
            credentialId = str("credentialId"),
            oauthClientId = str("oauthClientId")
        )
    }.onFailure {
        FileLogger.w(TAG, "OAuth 轮换 journal 读取失败: ${it.message}")
    }.getOrNull()

    fun clear(credentialId: String) {
        runCatching { journalFile(credentialId).delete() }
    }

    private companion object {
        const val TAG = "OAuthRotationJournal"
    }
}
