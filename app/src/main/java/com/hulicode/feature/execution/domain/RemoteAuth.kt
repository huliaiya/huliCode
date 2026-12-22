package com.hulicode.feature.execution.domain

/** 远程连接的认证方式：密码、私钥文件（可带口令），或 SSH token（如 InstaBox 的 ibssh_ token）。 */
sealed class RemoteAuth {
    data class Password(val password: String): RemoteAuth()
    data class PrivateKey(
        val privateKeyPath: String,
        val passphrase: String? = null,
        /** 连接表单里直接粘贴的私钥内容；测试连接时可免入库直接使用。 */
        val pemContent: String? = null
    ): RemoteAuth()

    /** 无密钥登录：SSH 用户名即 token（InstaBox SSH token 使用 none 认证）。 */
    data class None(val token: String): RemoteAuth()
}
