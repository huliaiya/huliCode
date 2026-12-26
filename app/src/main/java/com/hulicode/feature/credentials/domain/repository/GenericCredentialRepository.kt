package com.hulicode.feature.credentials.domain.repository

import com.hulicode.feature.credentials.domain.model.GenericCredential
import kotlinx.coroutines.flow.Flow

/** 通用凭据仓储：加密落盘，不进 Git 注入文件、不进备份明文。 */
interface GenericCredentialRepository {
    fun getAll(): Flow<List<GenericCredential>>
    suspend fun findById(id: String): GenericCredential?
    suspend fun save(credential: GenericCredential)
    suspend fun delete(id: String)
}
