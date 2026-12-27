package com.hulicode.core.db

import com.hulicode.core.util.FileLogger
import java.io.File

/**
 * 数据库打开/迁移失败的防崩溃循环守卫（审查 P0-12）。
 *
 * 此前迁移 SQL 失败、降级无路径或文件损坏时，Room 在每次启动首次访问都抛同一异常，
 * App 永久打不开且无任何自救。策略：
 * 1. 升级前把现有库（含 -wal/-shm）复制一份版本化备份，迁移出问题可人工找回；
 * 2. 打开/迁移仍失败时，把原库隔离改名保留（不删除），再以空库重建，
 *    至少能进 App；隔离文件留在 databases 目录供导出/排查。
 */
object DatabaseOpenGuard {
    private const val TAG = "DatabaseOpenGuard"
    private val SIDECARS = listOf("", "-wal", "-shm", "-journal")

    /** 升级/降级前备份；同一版本对只备一次，避免每次启动复制大文件。 */
    fun backupBeforeVersionChange(dbFile: File, fromVersion: Int, toVersion: Int) {
        if (!dbFile.isFile || fromVersion == toVersion || fromVersion <= 0) return
        val backup = File(dbFile.parentFile, "${dbFile.name}.bak-v$fromVersion-to-v$toVersion")
        if (backup.exists()) return
        runCatching {
            dbFile.copyTo(backup, overwrite = false)
            for (suffix in SIDECARS.drop(1)) {
                val sidecar = File(dbFile.path + suffix)
                if (sidecar.isFile) sidecar.copyTo(File(backup.path + suffix), overwrite = false)
            }
            FileLogger.i(TAG, "数据库版本 $fromVersion → $toVersion，已备份到 ${backup.name}")
        }.onFailure { FileLogger.w(TAG, "数据库升级前备份失败", it) }
    }

    /**
     * 把打开失败的库文件隔离改名（保留数据），返回隔离后的主文件；无文件可隔离返回 null。
     * 时间戳后缀保证多次失败不互相覆盖。
     */
    fun quarantine(dbFile: File, timestampMs: Long = System.currentTimeMillis()): File? {
        if (!dbFile.exists()) return null
        val quarantined = File(dbFile.parentFile, "${dbFile.name}.corrupt-$timestampMs")
        var movedMain: File? = null
        for (suffix in SIDECARS) {
            val source = File(dbFile.path + suffix)
            if (!source.exists()) continue
            val target = File(quarantined.path + suffix)
            val ok = runCatching { source.renameTo(target) }.getOrDefault(false) ||
                runCatching {
                    source.copyTo(target, overwrite = true)
                    source.delete()
                }.getOrDefault(false)
            if (ok && suffix.isEmpty()) movedMain = target
            if (!ok) FileLogger.w(TAG, "隔离数据库文件失败: ${source.name}")
        }
        if (movedMain != null) {
            FileLogger.e(TAG, "数据库打开/迁移失败，原库已隔离到 ${movedMain.name}，将以空库重建")
        }
        return movedMain
    }
}
