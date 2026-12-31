package com.hulicode.feature.credentials.di

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.Context
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.tool.credential.CredentialToolPort
import com.hulicode.feature.credentials.data.CredentialEnvFileManager
import com.hulicode.feature.credentials.data.CredentialPrivateDir
import com.hulicode.feature.credentials.data.GenericCredentialRequestManager
import com.hulicode.feature.credentials.data.repository.FileGenericCredentialRepository
import com.hulicode.feature.credentials.domain.CredentialInjectionRevoker
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 通用凭据 AI 工具端口实现：明文只在仓储与注入文件之间流转，不回传 AI。 */
@Singleton
class RepositoryCredentialToolPort @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: GenericCredentialRepository,
    private val requestManager: GenericCredentialRequestManager
) : CredentialToolPort, CredentialInjectionRevoker {

    // 最新凭据快照：env 到期定时清理时重写剩余未过期注入用。
    @Volatile
    private var latestCredentials: List<GenericCredential> = emptyList()

    // env 文件在容器绑定目录（批准后才写）；注入状态在宿主私有目录带 HMAC，容器不可伪造。
    private val envManager = CredentialEnvFileManager(
        envDir = File(context.filesDir, "hulicode"),
        stateDir = CredentialPrivateDir.dir(context),
        credentialsProvider = { latestCredentials }
    )

    init {
        // 凭据被重命名/删除/备份还原后，按最新值刷新已批准注入的环境文件；
        // secret 被修改则注入自动撤销（新明文不自动进绑定目录），需重新 use 批准；
        // env 文件已被 source 自删时 refresh 不复活明文。use 时始终读仓储最新值。
        CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler()).launch {
            repository.getAll().collect { all ->
                latestCredentials = all
                runCatching { envManager.refresh(all) }
                    .onFailure { FileLogger.w(TAG, "刷新凭据注入环境文件失败: ${it.message}") }
            }
        }
    }

    private fun GenericCredential.toMeta() = CredentialToolPort.CredentialMeta(
        id = id, name = name, server = server, username = username,
        type = type.name, maskedSecret = maskedSecret, note = note
    )

    override suspend fun list(): List<CredentialToolPort.CredentialMeta> =
        repository.getAll().first().map { it.toMeta() }

    override suspend fun add(
        name: String, server: String, username: String,
        secret: String, note: String, type: String
    ): CredentialToolPort.CredentialMeta {
        val credential = GenericCredential(
            id = UUID.randomUUID().toString(),
            name = name, server = server, username = username,
            secret = secret, note = note,
            type = GenericCredentialType.fromName(type)
        )
        repository.save(credential)
        return credential.toMeta()
    }

    override suspend fun requestAdd(
        name: String, server: String, username: String,
        note: String, type: String, reason: String, sessionId: String
    ): CredentialToolPort.RequestAddResult {
        return when (val outcome = requestManager.requestAdd(
            name, server, username, GenericCredentialType.fromName(type), note, reason, sessionId
        )) {
            is GenericCredentialRequestManager.AddOutcome.Added -> {
                repository.save(outcome.credential)
                CredentialToolPort.RequestAddResult.Added(outcome.credential.toMeta())
            }
            GenericCredentialRequestManager.AddOutcome.Cancelled ->
                CredentialToolPort.RequestAddResult.Failed(CredentialToolPort.Failure.USER_CANCELLED)
            GenericCredentialRequestManager.AddOutcome.Timeout ->
                CredentialToolPort.RequestAddResult.Failed(CredentialToolPort.Failure.TIMEOUT)
            GenericCredentialRequestManager.AddOutcome.Invalid ->
                CredentialToolPort.RequestAddResult.Failed(CredentialToolPort.Failure.INVALID_REQUEST)
        }
    }

    override suspend fun requestUse(
        idOrName: String, purpose: String, sessionId: String
    ): CredentialToolPort.RequestUseResult {
        val all = repository.getAll().first()
        val credential = all.firstOrNull { it.id == idOrName }
            ?: all.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }
            ?: return CredentialToolPort.RequestUseResult.Failed(CredentialToolPort.Failure.NOT_FOUND)
        when (requestManager.requestUse(credential, purpose, sessionId)) {
            GenericCredentialRequestManager.UseOutcome.APPROVED -> Unit
            GenericCredentialRequestManager.UseOutcome.REJECTED ->
                return CredentialToolPort.RequestUseResult.Failed(CredentialToolPort.Failure.USER_REJECTED)
            GenericCredentialRequestManager.UseOutcome.TIMEOUT ->
                return CredentialToolPort.RequestUseResult.Failed(CredentialToolPort.Failure.TIMEOUT)
            GenericCredentialRequestManager.UseOutcome.INVALID ->
                return CredentialToolPort.RequestUseResult.Failed(CredentialToolPort.Failure.INVALID_REQUEST)
        }
        // 批准只绑定弹窗里展示的那条凭据值：审批期间凭据被修改/删除
        // （另一会话或用户手动编辑）时绝不把未批准的新值注入，
        // 要求重新 use 审批。此前注入前重读最新值，改过的 secret
        // 会借旧批准直接进绑定目录。
        val latest = repository.findById(credential.id)
        if (latest == null || latest.secret != credential.secret ||
            latest.name != credential.name || latest.server != credential.server ||
            latest.username != credential.username
        ) {
            FileLogger.w(TAG, "凭据在审批期间被修改/删除，未注入 name=${credential.name}")
            return CredentialToolPort.RequestUseResult.Failed(
                CredentialToolPort.Failure.CREDENTIAL_CHANGED
            )
        }
        val latestAll = repository.getAll().first()
        val envVar = envManager.effectiveEnvVarName(latest, latestAll)
        // 按会话隔离注入文件：无会话归属时每次批准用独立作用域，
        // 不与其他批准共用同一 env 文件互相导出/自删作废。
        val scopeId = sessionId.ifBlank { UUID.randomUUID().toString() }
        envManager.inject(latest, latestAll, scopeId)
        FileLogger.i(TAG, "凭据已批准注入 name=${credential.name} env=$envVar")
        return CredentialToolPort.RequestUseResult.Approved(
            CredentialToolPort.UseResult(
                credentialId = latest.id,
                name = latest.name,
                envVarName = envVar,
                sourceCommand = envManager.sourceCommandFor(scopeId)
            )
        )
    }

    override suspend fun revokeUse(sessionId: String): Boolean =
        if (sessionId.isBlank()) envManager.revoke() else envManager.revoke(sessionId)

    override suspend fun revokeCredentialInjection(): Boolean = envManager.revoke()

    private companion object {
        const val TAG = "CredentialToolPort"
    }
}

@Module
@InstallIn(SingletonComponent::class)
object GenericCredentialsModule {

    @Provides
    @Singleton
    fun provideGenericCredentialRepository(
        impl: FileGenericCredentialRepository
    ): GenericCredentialRepository = impl

    @Provides
    @Singleton
    fun provideCredentialToolPort(impl: RepositoryCredentialToolPort): CredentialToolPort = impl

    @Provides
    @Singleton
    fun provideCredentialInjectionRevoker(
        impl: RepositoryCredentialToolPort
    ): CredentialInjectionRevoker = impl
}
