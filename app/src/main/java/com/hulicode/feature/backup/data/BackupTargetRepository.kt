package com.hulicode.feature.backup.data

import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.backup.data.local.dao.BackupTargetDao
import com.hulicode.feature.backup.data.local.entity.BackupTargetEntity
import com.hulicode.feature.backup.data.remote.S3BackupStorage
import com.hulicode.feature.backup.data.remote.WebDavBackupStorage
import com.hulicode.feature.backup.domain.remote.BackupRemoteStorage
import com.hulicode.feature.backup.domain.remote.BackupTarget
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.remote.BackupTargetType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import okhttp3.OkHttpClient
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 网络备份目标的读写与远端存储构造。
 *
 * 敏感字段（WebDAV 密码、S3 AccessKey / SecretKey / SessionToken）
 * 经 KeystoreCipher 加解密，明文只在内存流转。旧版本明文保存的
 * AccessKey 读出后下次保存自动加密迁移。
 *
 * 解密失败严格抛错而非返回空串：把「解不出来」当「未填写」展示，
 * 用户再点保存就会用空值覆盖磁盘密文，密钥永久丢失。
 */
@Singleton
class BackupTargetRepository @Inject constructor(
    private val dao: BackupTargetDao,
    private val okHttpClient: OkHttpClient
) {
    val targets: Flow<List<BackupTarget>> = dao.getAll().map { list -> list.map { it.toModel() } }

    suspend fun getTarget(id: String): BackupTarget? = dao.getById(id)?.toModel()

    /** 新建或更新目标；[BackupTarget.id] 为空时分配新 id。 */
    suspend fun save(target: BackupTarget) {
        val endpointError = BackupSecurity.validateRemoteEndpoint(target.endpoint)
        require(
            BackupSecurity.isEndpointAllowed(
                target.endpoint,
                allowPrivateHttp = target.type == BackupTargetType.S3
            )
        ) {
            if (endpointError == "https_required") "backup_webdav_https_required" else "backup_endpoint_invalid"
        }
        require(BackupSecurity.isValidRemoteBasePath(target.basePath)) {
            "backup_endpoint_invalid"
        }
        val normalized = if (target.id.isBlank()) {
            target.copy(id = UUID.randomUUID().toString())
        } else {
            target
        }
        val existing = dao.getById(normalized.id)
        dao.upsert(normalized.toEntity(existing))
    }

    suspend fun delete(id: String) = dao.deleteById(id)

    /** 按目标类型构造对应的远端存储实现。 */
    fun storageFor(target: BackupTarget): BackupRemoteStorage = when (target.type) {
        BackupTargetType.WEBDAV -> WebDavBackupStorage(okHttpClient, target)
        BackupTargetType.S3 -> S3BackupStorage(okHttpClient, target)
    }

    private fun BackupTargetEntity.toModel() = BackupTarget(
        id = id,
        name = name,
        type = type,
        endpoint = endpoint,
        basePath = basePath,
        username = username,
        password = KeystoreCipher.decryptStringStrict(password),
        accessKey = KeystoreCipher.decryptStringStrict(accessKey),
        secretKey = KeystoreCipher.decryptStringStrict(secretKey),
        sessionToken = KeystoreCipher.decryptStringStrict(sessionToken),
        bucket = bucket,
        region = region,
        pathStyle = pathStyle,
        createdAt = createdAt
    )

    private fun BackupTarget.toEntity(existing: BackupTargetEntity?) = BackupTargetEntity(
        id = id,
        name = name,
        type = type,
        endpoint = endpoint,
        basePath = basePath,
        username = username,
        // 空白秘密不覆盖已有密文：解密失败/界面未回填时保存不得把
        // 磁盘上的密钥清掉。要更换密钥填新值，要清除请删除目标重建。
        password = encryptOrPreserve(password, existing?.password),
        accessKey = encryptOrPreserve(accessKey, existing?.accessKey),
        secretKey = encryptOrPreserve(secretKey, existing?.secretKey),
        sessionToken = encryptOrPreserve(sessionToken, existing?.sessionToken),
        bucket = bucket,
        region = region,
        pathStyle = pathStyle,
        createdAt = if (createdAt == 0L) System.currentTimeMillis() else createdAt
    )

    private fun encryptOrPreserve(plain: String, existingStored: String?): String =
        if (plain.isBlank() && !existingStored.isNullOrBlank()) {
            existingStored
        } else {
            KeystoreCipher.encryptStringStrict(plain)
        }
}
