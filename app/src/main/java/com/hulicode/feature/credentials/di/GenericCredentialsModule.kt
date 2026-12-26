package com.hulicode.feature.credentials.di

import android.content.Context
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.tool.credential.CredentialToolPort
import com.hulicode.feature.credentials.data.GenericCredentialRequestManager
import com.hulicode.feature.credentials.data.repository.FileGenericCredentialRepository
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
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
) : CredentialToolPort {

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
        note: String, type: String, reason: String
    ): CredentialToolPort.CredentialMeta? {
        val credential = requestManager.requestAdd(
            name, server, username, GenericCredentialType.fromName(type), note, reason
        ) ?: return null
        repository.save(credential)
        return credential.toMeta()
    }

    override suspend fun requestUse(
        idOrName: String, purpose: String
    ): CredentialToolPort.UseResult? {
        val all = repository.getAll().first()
        val credential = all.firstOrNull { it.id == idOrName }
            ?: all.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }
            ?: return null
        if (!requestManager.requestUse(credential, purpose)) return null
        val envVar = credential.envVarName
        writeEnvFile(credential, envVar)
        FileLogger.i(TAG, "凭据已批准注入 name=${credential.name} env=$envVar")
        return CredentialToolPort.UseResult(
            credentialId = credential.id,
            name = credential.name,
            envVarName = envVar,
            sourceCommand = "source ~/.hulicode/credential-env.sh"
        )
    }

    override suspend fun revokeUse(): Boolean {
        val file = envFile()
        val existed = file.exists()
        if (existed) file.delete()
        return existed
    }

    private fun envFile(): File = File(File(context.filesDir, "hulicode"), "credential-env.sh")

    /** 写入容器可 source 的环境文件（宿主 filesDir/hulicode 即容器 ~/.hulicode）。值单引号转义。 */
    private fun writeEnvFile(credential: GenericCredential, envVar: String) {
        fun quoted(value: String) = "'" + value.replace("'", "'\\''") + "'"
        val content = buildString {
            appendLine("# 由 HuliCode 凭据审批注入，请勿打印或提交此文件")
            appendLine("export $envVar=${quoted(credential.secret)}")
            appendLine("export ${envVar}_USERNAME=${quoted(credential.username)}")
            appendLine("export ${envVar}_SERVER=${quoted(credential.server)}")
        }
        val file = envFile()
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "credential-env.sh.tmp")
        tmp.writeText(content)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
        runCatching { file.setReadable(true, true); file.setWritable(true, true) }
    }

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
}
