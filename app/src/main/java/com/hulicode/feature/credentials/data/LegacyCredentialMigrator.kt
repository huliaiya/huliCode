package com.hulicode.feature.credentials.data

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.credentials.data.repository.FileCredentialRepository
import com.hulicode.feature.credentials.domain.model.GitCredential
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 一次性把旧 Room `git_credentials` 表迁移到凭据文件，然后删表。
 *
 * 背景：凭证真源从 Room 迁到 `git-credentials` 文件（每主机一条）。Room 实体从 [AgentDatabase] 移除后
 * 旧表仍残留在数据库文件里（Room 不会自动删未管理表），由本类在 App 启动时读取 → 写入文件 → DROP。
 * 表不存在或已迁移过时直接跳过（幂等）。
 *
 * 删表不可逆：任一行保存失败或保存后验证不到都保留旧表下次启动重试，
 * 绝不「迁移失败也删表」把 token 永久丢掉。
 */
@Singleton
class LegacyCredentialMigrator @Inject constructor(
    private val database: AgentDatabase,
    private val fileCredentialRepository: FileCredentialRepository
) {
    private companion object {
        const val TAG = "LegacyCredentialMigrator"
        const val TABLE = "git_credentials"
    }

    /** 读旧表全部行写入凭据文件并逐行验证，全部成功后才删表。可重复调用，表不存在/已删时幂等跳过。 */
    suspend fun migrateIfNeeded() = withContext(Dispatchers.IO) {
        try {
            val db = database.openHelper.writableDatabase
            // SupportSQLiteDatabase 无 rawQuery，用 query 执行原生 SQL；返回的 Cursor 非 AutoCloseable，手动 close。
            var hasTable = false
            val tableCursor = db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='$TABLE'", emptyArray()
            )
            try {
                hasTable = tableCursor.moveToFirst()
            } finally {
                tableCursor.close()
            }
            if (!hasTable) return@withContext
            val rowsCursor = db.query(
                "SELECT host, username, token, isDefault FROM $TABLE ORDER BY isDefault DESC", emptyArray()
            )
            val rows = mutableListOf<GitCredential>()
            try {
                while (rowsCursor.moveToNext()) {
                    val host = rowsCursor.getString(0)?.trim()?.lowercase() ?: continue
                    val username = rowsCursor.getString(1)?.trim() ?: continue
                    val token = rowsCursor.getString(2) ?: continue
                    if (host.isBlank() || username.isBlank()) continue
                    // 同 host 多账号全部迁移（按 host+username 去重，默认优先序保留）。
                    if (rows.any { it.host == host && it.username == username }) continue
                    rows.add(GitCredential(id = "$host#$username", host = host, username = username, token = token))
                }
            } finally {
                rowsCursor.close()
            }
            var failures = 0
            rows.forEach { row ->
                runCatching { fileCredentialRepository.save(row) }
                    .onFailure {
                        failures++
                        FileLogger.w(TAG, "迁移单条旧凭据失败 host=${row.host}: ${it.message}")
                    }
            }
            if (failures == 0 && rows.isNotEmpty()) {
                // 保存后回读验证：写接口没抛错不等于落盘，验证不到保留旧表重试。
                val saved = fileCredentialRepository.getAll().first()
                val missing = rows.filter { row ->
                    saved.none {
                        it.host == row.host && it.username == row.username && it.token == row.token
                    }
                }
                if (missing.isNotEmpty()) {
                    failures = missing.size
                    FileLogger.w(TAG, "旧凭据迁移验证失败 ${missing.size} 条，保留旧表下次重试")
                }
            }
            if (failures > 0) {
                FileLogger.w(TAG, "旧凭据迁移未全部成功（失败 $failures/${rows.size}），保留旧表 $TABLE 下次启动重试")
                return@withContext
            }
            if (rows.isNotEmpty()) {
                FileLogger.i(TAG, "已从旧表迁移 ${rows.size} 条 git 凭据到文件")
            }
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            FileLogger.i(TAG, "已删除旧表 $TABLE")
        } catch (e: Exception) {
            FileLogger.w(TAG, "迁移旧 git 凭据失败，保留旧表下次重试: ${e.message}")
        }
    }
}
