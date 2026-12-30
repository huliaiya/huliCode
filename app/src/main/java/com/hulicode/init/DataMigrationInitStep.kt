package com.hulicode.init

import com.hulicode.AIEditorApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 执行旧凭据与敏感字段的启动时迁移。 */
class DataMigrationInitStep(private val appScope: CoroutineScope) : AppInitStep {
    override fun execute(app: AIEditorApp) {
        // 启动即把旧 Room git 凭据一次性迁移到 git-credentials 文件（真源已迁到文件，删表由迁移器完成）。
        appScope.launch {
            app.legacyCredentialMigrator.migrateIfNeeded()
        }
        // 启动即把历史明文的敏感字段（API Key、密码、私钥文件）加密回写。
        appScope.launch {
            app.secretEncryptionMigrator.migrateIfNeeded()
        }
        // 启动即清理 git token base64 派生文件残留（令牌只存加密元数据）。
        appScope.launch {
            app.fileCredentialRepository.purgeDerivedFile()
        }
        // 启动即把旧的两处 GitHub 镜像设置合并为偏好设置里的唯一配置，并在自动模式下测速选最快节点。
        // 启动即清理账号体系删除后的孤儿存储（旧账号 PII/头像/排程的
        // SharedPreferences/DataStore 文件与 general_prefs 孤儿键，幂等）。
        appScope.launch {
            LegacyAccountOrphanCleanup.purge(app)
            app.generalSettingsRepository.purgeLegacyAccountKeys()
        }
        appScope.launch {
            app.githubMirrorSettingsRepository.migrateLegacyIfNeeded()
            app.githubMirrorSettingsRepository.refreshAutoMirrorOnStartup()
        }
    }
}
