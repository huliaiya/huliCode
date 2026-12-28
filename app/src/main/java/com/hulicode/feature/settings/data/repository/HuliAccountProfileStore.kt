package com.hulicode.feature.settings.data.repository

import android.content.Context
import android.net.Uri
import com.hulicode.feature.settings.domain.service.HuliGatewayAccount
import com.hulicode.feature.settings.domain.service.HuliGatewayClient
import com.hulicode.feature.settings.domain.service.HuliGatewayQuota
import java.io.File
import java.security.MessageDigest

/** 本机缓存的公益站账号资料：只用于设置页顶部入口与登录弹层展示，不含令牌。 */
data class HuliAccountProfile(
    val accountId: String = "",
    val displayName: String = "",
    val email: String = "",
    val avatarUrl: String = "",
    val provider: String = "",
    val quota: HuliGatewayQuota? = null,
    val githubBound: Boolean = provider.equals("github", ignoreCase = true),
    val emailBound: Boolean = provider.equals("email", ignoreCase = true) || email.isNotBlank()
) {
    val label: String get() = displayName.ifBlank { email.ifBlank { accountId } }
    val isGitHub: Boolean get() = provider.equals("github", ignoreCase = true)
}

/**
 * 公益站账号资料的本机存储。
 *
 * 账号令牌仍只存在公益站供应商配置里（Keystore 加密），这里只缓存展示资料与
 * 邮箱登录用户上传的头像文件。资料与头像都不进应用备份：备份是选择性导出，
 * 本存储不在导出清单内；导入备份后需重新登录，头像也不会随备份迁移。
 */
class HuliAccountProfileStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(token: String? = null): HuliAccountProfile? {
        if (token != null) {
            val stored = prefs.getString(KEY_TOKEN_HASH, "").orEmpty()
            // 旧版本 profile 没有 token hash：此前空串直接放行，换账号后
            // 旧资料/额度仍被当作当前账号展示。带 token 读取时 hash
            // 缺失或不一致一律不信任，等下一次 save(带 token) 重建。
            if (stored.isEmpty() || stored != tokenHash(token)) return null
        }
        val accountId = prefs.getString(KEY_ACCOUNT_ID, "").orEmpty()
        val email = prefs.getString(KEY_EMAIL, "").orEmpty()
        if (accountId.isBlank() && email.isBlank()) return null
        val dailyLimit = prefs.getInt(KEY_QUOTA_LIMIT, -1)
        return HuliAccountProfile(
            accountId = accountId,
            displayName = prefs.getString(KEY_DISPLAY_NAME, "").orEmpty(),
            email = email,
            // 存量缓存的污染头像同样过白名单，不可信则不下载。
            avatarUrl = HuliGatewayClient.sanitizeAvatarUrl(
                prefs.getString(KEY_AVATAR_URL, "").orEmpty()
            ),
            provider = prefs.getString(KEY_PROVIDER, "").orEmpty(),
            githubBound = prefs.getBoolean(
                KEY_GITHUB_BOUND,
                prefs.getString(KEY_PROVIDER, "").equals("github", ignoreCase = true)
            ),
            emailBound = prefs.getBoolean(
                KEY_EMAIL_BOUND,
                prefs.getString(KEY_PROVIDER, "").equals("email", ignoreCase = true) ||
                    email.isNotBlank()
            ),
            quota = if (dailyLimit >= 0) {
                HuliGatewayQuota(
                    dailyLimit = dailyLimit,
                    usedToday = prefs.getInt(KEY_QUOTA_USED, 0),
                    remaining = prefs.getInt(KEY_QUOTA_REMAINING, 0),
                    resetAt = prefs.getString(KEY_QUOTA_RESET, "").orEmpty(),
                    dailyTokenLimit = prefs.getLong(KEY_QUOTA_TOKEN_LIMIT, 0L),
                    tokensUsedToday = prefs.getLong(KEY_QUOTA_TOKENS_USED, 0L),
                    tokensRemaining = prefs.getLong(KEY_QUOTA_TOKENS_REMAINING, 0L)
                )
            } else {
                null
            }
        )
    }

    fun save(account: HuliGatewayAccount, quota: HuliGatewayQuota?, token: String? = null) {
        val sameAccount = prefs.getString(KEY_ACCOUNT_ID, "") == account.id && account.id.isNotBlank()
        prefs.edit()
            .putString(KEY_ACCOUNT_ID, account.id)
            .putString(KEY_DISPLAY_NAME, account.displayName)
            .putString(KEY_EMAIL, account.email)
            .putString(
                KEY_AVATAR_URL,
                HuliGatewayClient.sanitizeAvatarUrl(account.avatarUrl)
            )
            .putString(KEY_PROVIDER, account.provider)
            .putBoolean(KEY_GITHUB_BOUND, account.githubBound)
            .putBoolean(KEY_EMAIL_BOUND, account.emailBound)
            .apply {
                if (token != null) putString(KEY_TOKEN_HASH, tokenHash(token))
                if (quota == null && !sameAccount) {
                    remove(KEY_QUOTA_LIMIT); remove(KEY_QUOTA_USED); remove(KEY_QUOTA_REMAINING)
                    remove(KEY_QUOTA_RESET); remove(KEY_QUOTA_TOKEN_LIMIT)
                    remove(KEY_QUOTA_TOKENS_USED); remove(KEY_QUOTA_TOKENS_REMAINING)
                }
                if (quota != null) {
                    putInt(KEY_QUOTA_LIMIT, quota.dailyLimit)
                    putInt(KEY_QUOTA_USED, quota.usedToday)
                    putInt(KEY_QUOTA_REMAINING, quota.remaining)
                    putString(KEY_QUOTA_RESET, quota.resetAt)
                    putLong(KEY_QUOTA_TOKEN_LIMIT, quota.dailyTokenLimit)
                    putLong(KEY_QUOTA_TOKENS_USED, quota.tokensUsedToday)
                    putLong(KEY_QUOTA_TOKENS_REMAINING, quota.tokensRemaining)
                }
            }
            .apply()
    }

    /** 退出登录清展示资料；头像文件按账号保留在本机，同一账号再登录仍可显示。 */
    fun clear() {
        prefs.edit().clear().apply()
    }

    /** 邮箱登录头像文件（按账号隔离，避免换账号串头像）。 */
    fun localAvatarFile(profile: HuliAccountProfile): File =
        File(avatarDir(), avatarFileName(profile.accountId, profile.email))

    fun hasLocalAvatar(profile: HuliAccountProfile): Boolean =
        localAvatarFile(profile).let { it.isFile && it.length() > 0 }

    /** 把用户选的图片复制进本机头像目录；过大或读不到时返回 false。 */
    fun saveLocalAvatar(profile: HuliAccountProfile, uri: Uri): Boolean {
        val target = localAvatarFile(profile)
        avatarDir().mkdirs()
        val temp = File.createTempFile("avatar-", ".tmp", avatarDir())
        return runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_AVATAR_BYTES) { "avatar_too_large" }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: return false
            if (temp.length() == 0L) return false
            val head = temp.inputStream().use { it.readNBytes(12) }
            val isImage = head.size >= 3 && ((head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) ||
                (head.size >= 8 && head[0] == 0x89.toByte() && head[1] == 0x50.toByte()) ||
                (head.size >= 6 && String(head, 0, 6, Charsets.US_ASCII).startsWith("GIF8")) ||
                (head.size >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF"))
            if (!isImage) { temp.delete(); return false }
            java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrElse {
            temp.delete()
            false
        }
    }

    fun deleteLocalAvatar(profile: HuliAccountProfile): Boolean =
        localAvatarFile(profile).delete()

    private fun avatarDir(): File = File(appContext.filesDir, AVATAR_DIR)

    companion object {
        private const val PREFS_NAME = "huli_account_profile"
        private const val AVATAR_DIR = "account-avatar"
        private const val MAX_AVATAR_BYTES = 8L * 1024 * 1024
        private const val KEY_ACCOUNT_ID = "account_id"
        private const val KEY_TOKEN_HASH = "token_hash"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_EMAIL = "email"
        private const val KEY_AVATAR_URL = "avatar_url"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_GITHUB_BOUND = "github_bound"
        private const val KEY_EMAIL_BOUND = "email_bound"
        private const val KEY_QUOTA_LIMIT = "quota_limit"
        private const val KEY_QUOTA_USED = "quota_used"
        private const val KEY_QUOTA_REMAINING = "quota_remaining"
        private const val KEY_QUOTA_RESET = "quota_reset"
        private const val KEY_QUOTA_TOKEN_LIMIT = "quota_token_limit"
        private const val KEY_QUOTA_TOKENS_USED = "quota_tokens_used"
        private const val KEY_QUOTA_TOKENS_REMAINING = "quota_tokens_remaining"

        fun tokenHash(token: String): String = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /** 头像文件名：账号标识的哈希，不把邮箱明文写进文件名。 */
        fun avatarFileName(accountId: String, email: String): String {
            val key = accountId.ifBlank { email.trim().lowercase() }.ifBlank { "unknown" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return "avatar-$digest.img"
        }
    }
}
