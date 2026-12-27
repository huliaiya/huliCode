package com.hulicode.feature.credentials.domain.model

import com.hulicode.feature.git.domain.model.GitPlatform

/** Git 凭据的鉴权方式。 */
enum class GitCredentialAuthType {
    /** 访问令牌 / 密码（HTTPS）。 */
    TOKEN,
    /** SSH 密钥对。 */
    SSH,
    /** 平台快捷授权（如 GitHub 设备码流）。 */
    OAUTH
}

/**
 * 一条 Git 平台凭据。同一平台 / 同一域名可存多个账号（按 username 区分）；
 * token 与 SSH 私钥在落盘时加密保存，界面只显示掩码。
 */
data class GitCredential(
    val id: String,
    val host: String,
    val username: String,
    val token: String = "",
    val platformId: String = GitPlatform.GENERIC.id,
    val port: Int? = null,
    val email: String = "",
    val authType: GitCredentialAuthType = GitCredentialAuthType.TOKEN,
    val sshPrivateKey: String = "",
    val sshPublicKey: String = "",
    val lastVerifiedAt: Long? = null,
    val lastVerifiedOk: Boolean? = null,
    val lastVerifiedMessage: String? = null,
    /** OAuth refresh token（加密保存）；一键授权的 access token 过期后用它刷新。 */
    val oauthRefreshToken: String = "",
    /** OAuth access token 过期时刻（毫秒）；null 表示不过期/未知。 */
    val oauthExpiresAt: Long? = null,
    /** 授权所用 OAuth 应用的 client_id（刷新时需要；不是密钥）。 */
    val oauthClientId: String = "",
    /**
     * 落盘密文与当前 Keystore 密钥不匹配、密钥字段解不出来（换机/密钥丢失）。
     * 界面据此提示并允许清除该条凭据，而不是静默显示为空令牌。
     */
    val secretUnreadable: Boolean = false
) {
    val platform: GitPlatform get() = GitPlatform.fromId(platformId)

    /** 主机键（含非默认端口），用于按远程地址匹配。 */
    val hostKey: String
        get() = if (port != null && port != 443 && port != 80) "${host.trim().lowercase()}:$port" else host.trim().lowercase()

    /** 掩码显示：只保留末尾 4 位。 */
    val maskedToken: String
        get() = when {
            token.isBlank() -> ""
            token.length <= 4 -> "••••"
            else -> "••••${token.takeLast(4)}"
        }

    /** 界面上展示的鉴权方式标签（本地化由 UI 层映射）。 */
    val authTypeLabelKey: String
        get() = when (authType) {
            GitCredentialAuthType.TOKEN -> "token"
            GitCredentialAuthType.SSH -> "ssh"
            GitCredentialAuthType.OAUTH -> "oauth"
        }
}
