package com.hulicode.feature.credentials.domain.repository

import com.hulicode.feature.credentials.domain.model.GenericCredential
import kotlinx.coroutines.flow.Flow

/** 通用凭据仓储：加密落盘，不进 Git 注入文件；仅勾选「包含凭证」的加密备份才带走，绝不明文进备份。 */
interface GenericCredentialRepository {
    fun getAll(): Flow<List<GenericCredential>>
    suspend fun findById(id: String): GenericCredential?
    suspend fun save(credential: GenericCredential)
    suspend fun delete(id: String)
}
