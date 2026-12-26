package com.hulicode.feature.credentials.domain.model

/** 通用凭据类型（非 Git 平台凭据，如服务器登录、API 密钥）。 */
enum class GenericCredentialType {
    PASSWORD,
    TOKEN,
    API_KEY,
    SSH_KEY,
    OTHER;

    companion object {
        fun fromName(name: String?): GenericCredentialType =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: PASSWORD
    }
}

/**
 * 一条通用凭据：名称 + 服务器地址 + 可选用户名 + 密码/密钥。
 * secret 落盘时整体加密（见 FileGenericCredentialRepository），界面与 AI 只见掩码/引用。
 */
data class GenericCredential(
    val id: String,
    val name: String,
    val server: String = "",
    val username: String = "",
    val secret: String = "",
    val note: String = "",
    val type: GenericCredentialType = GenericCredentialType.PASSWORD,
    val createdAt: Long = System.currentTimeMillis()
) {
    val maskedSecret: String
        get() = when {
            secret.isBlank() -> ""
            secret.length <= 4 -> "••••"
            else -> "••••${secret.takeLast(4)}"
        }

    /** 注入容器环境变量名：HULICODE_CRED_<名称大写下划线>，非法字符替换、纯中文名回退 ID。 */
    val envVarName: String
        get() = envVarNameFor(name, id)

    companion object {
        fun envVarNameFor(name: String, id: String): String {
            val cleaned = name.uppercase()
                .replace(Regex("[^A-Z0-9]+"), "_")
                .trim('_')
                .take(40)
            val suffix = cleaned.ifBlank {
                id.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_').take(16)
            }.ifBlank { "SECRET" }
            return "HULICODE_CRED_$suffix"
        }

        /** 表单校验：名称与密钥必填，服务器/用户名可选。返回错误键，null 表示通过。 */
        fun validate(name: String, secret: String): String? = when {
            name.isBlank() -> "name_required"
            secret.isBlank() -> "secret_required"
            else -> null
        }
    }
}
