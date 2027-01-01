package com.hulicode.feature.backup.data

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.NetworkType
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.backup.domain.AutoBackupRecord
import com.hulicode.feature.backup.domain.AutoBackupSettings
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.TAG
import com.hulicode.feature.backup.domain.BackupOptions
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 自动备份文件名前缀与后缀，用于清理时识别本目录内的自动备份。 */
private const val AUTO_BACKUP_NAME_PREFIX = "hulicode-backup-"
private const val AUTO_BACKUP_NAME_SUFFIX = ".tar.gz"

/**
 * 把一次备份写入用户选择的 SAF 目录（文件名带日期），并按保留份数清理旧文件。
 * 自动备份不收集密钥，统一按剥离密钥导出；[password] 非空时加密，
 * 为空且用户未明确确认明文风险时拒绝——不再静默把含聊天/记忆的
 * 明文备份写进 SAF 目录。存量用户升级后需设置口令或确认明文，
 * 旧备份文件不受影响。
 */
internal suspend fun BackupManagerImpl.runAutoBackupToDirectory(
    settings: AutoBackupSettings,
    password: CharArray?,
    onProgress: (Int) -> Unit
): Result<AutoBackupRecord> {
    if (!settings.enabled) return Result.failure(IllegalStateException("自动备份未启用"))
    val pw = password?.takeIf { it.isNotEmpty() }
    if (pw == null && !settings.plaintextAcknowledged) {
        return Result.failure(
            IllegalStateException(
                "自动备份尚未设置口令：请在备份页设置自动备份口令加密，或明确确认明文备份风险后再运行"
            )
        )
    }
    val uri = settings.directoryUri?.let { android.net.Uri.parse(it) }
        ?: return Result.failure(IllegalStateException("未选择自动备份目录"))
    return withContext(Dispatchers.IO) {
        runCatchingNonFatal {
            val tree = DocumentFile.fromTreeUri(context, uri)
                ?: error("无法访问备份目录")
            val now = System.currentTimeMillis()
            val fileName = "${AUTO_BACKUP_NAME_PREFIX}${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))}-${java.util.UUID.randomUUID().toString().take(8)}$AUTO_BACKUP_NAME_SUFFIX"
            val target = tree.createFile("application/gzip", fileName)
                ?: error("无法在目录内创建备份文件")
            FileLogger.i(TAG, "自动备份开始：$fileName")
            val output: OutputStream = context.contentResolver.openOutputStream(target.uri)
                ?: run {
                    runCatching { target.delete() }
                    error("无法写入备份文件")
                }
            try {
                // 内部直调 exportToOutput：公开 export 会重复取全局互斥死锁。
                exportToOutput(
                    password = pw,
                    options = BackupOptions(
                        providers = true,
                        remoteConnections = true,
                        chatHistory = true,
                        mcpServers = true,
                        permissionRules = true,
                        appSettings = true,
                        workspaceFiles = false,
                        skills = true,
                        memory = true,
                        prompts = true,
                        plugins = true,
                        modelParameters = true,
                        includeSecrets = false,
                        groupChat = true,
                        appearanceAssets = true,
                        backupTargets = true,
                        sshKeys = true,
                        imBridge = true,
                        sessionAttachments = false,
                        backupSettings = true
                    ),
                    output = output,
                    pluginIds = emptySet(),
                    onProgress = onProgress
                )
            } catch (e: Throwable) {
                // 导出失败删掉半成品文件：残留的坏备份会被当成最新一份保留、
                // 还可能把好的旧备份挤出保留份数。
                runCatching { output.close() }
                runCatching { target.delete() }
                throw e
            }
            output.close()
            pruneAutoBackups(tree, settings.keepCount)
            val record = AutoBackupRecord(
                fileName = fileName, createdAt = now, encrypted = pw != null
            )
            FileLogger.i(TAG, "自动备份完成：$fileName")
            record
        }.fold({ record -> Result.success(record) }, { e ->
            FileLogger.e(TAG, "自动备份失败", e)
            Result.failure(e)
        })
    }
}

/** 保留最新的 [keepCount] 份自动备份，其余删除。 */
private fun BackupManagerImpl.pruneAutoBackups(tree: DocumentFile, keepCount: Int) {
    runCatching {
        val backups = tree.listFiles()
            .filter { it.name?.startsWith(AUTO_BACKUP_NAME_PREFIX) == true && it.name?.endsWith(AUTO_BACKUP_NAME_SUFFIX) == true }
            .sortedByDescending { it.name.orEmpty() }
        // keepCount 至少 1：0/负数不得把全部（含刚写完的）自动备份删光。
        backups.drop(keepCount.coerceIn(1, 30)).forEach { backup ->
            runCatching { backup.delete() }
                .onFailure { FileLogger.w(TAG, "删除旧自动备份失败：${backup.name}", it) }
        }
    }
}

/** 自动备份周期任务：读配置，未启用或无目录时静默跳过（保留调度，由设置页取消）。 */
object AutoBackupScheduler {
    fun schedule(context: Context, frequency: AutoBackupFrequency) {
        val interval = if (frequency == AutoBackupFrequency.DAILY) 1L else 7L
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(interval, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
    }

    private const val UNIQUE_NAME = "auto-backup"
}

@HiltWorker
class AutoBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val settingsRepository: AutoBackupSettingsRepository,
    private val backupManager: BackupManagerImpl
) : CoroutineWorker(context, workerParameters) {

    override suspend fun doWork(): Result {
        val settings = settingsRepository.settings.first()
        if (!settings.enabled || settings.directoryUri == null) return Result.success()
        val password = runCatchingNonFatal { settingsRepository.loadPassword() }.getOrElse { e ->
            FileLogger.e(TAG, "自动备份口令解密失败", e)
            return Result.failure()
        }
        try {
            // 走公开入口取全局互斥，与手动导入/导出不交错。
            return backupManager.runAutoBackup(settings, password, onProgress = {}).fold(
                { Result.success() },
                { e -> FileLogger.e(TAG, "自动备份任务失败", e); if (runAttemptCount >= 3) Result.failure() else Result.retry() }
            )
        } finally {
            password?.fill('\u0000')
        }
    }


}
