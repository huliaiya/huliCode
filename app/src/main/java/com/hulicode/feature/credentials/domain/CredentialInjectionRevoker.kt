package com.hulicode.feature.credentials.domain

/**
 * 通用凭证容器 env 注入的撤销端口。
 *
 * 备份还原批量写入凭证前必须先撤销既有注入：注入批准是针对还原前的凭据值，
 * 若不撤销，仓储变更触发的自动刷新会把还原进来的新密钥直接写进容器
 * 绑定目录的 env 文件，等于未经批准就把新密钥暴露给容器内任意进程。
 * 还原后用户需重新批准 use 才会再次注入。
 */
interface CredentialInjectionRevoker {
    /** 撤销全部已批准注入（删 env 文件与注入状态）；返回此前是否存在注入。 */
    suspend fun revokeCredentialInjection(): Boolean
}

/** 无注入实现（测试/未装配时用）。 */
object NoopCredentialInjectionRevoker : CredentialInjectionRevoker {
    override suspend fun revokeCredentialInjection(): Boolean = false
}
