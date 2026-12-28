package com.hulicode.feature.backup.domain

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/**
 * 备份临时文件（解密后的明文 tar、导出明文包、网络备份/还原临时包、
 * 还原 journal）的安全删除与残留识别。
 *
 * 普通 [File.delete] 只摘目录项，内容仍可被取证恢复；进程被杀时来不及
 * 删除的明文残留更会长期留在 cache。删除前先覆写一遍再删，启动/进入
 * 备份页时按命名规则清理残留（见 BackupManager.cleanupStaleTemps）。
 */
object BackupTempFiles {

    /** 覆写删除的上限：超大临时文件只删不覆写，避免清理本身卡死。 */
    const val MAX_SECURE_DELETE_BYTES: Long = 512L * 1024 * 1024

    /** cacheDir 下是否为备份流程的临时文件/目录（进程被杀残留清理的识别规则）。 */
    fun isBackupTempName(name: String): Boolean =
        (name.startsWith("backup") && name.endsWith(".tmp")) ||
            (name.startsWith("netbackup") && name.endsWith(".tar.gz")) ||
            (name.startsWith("netrestore") && name.endsWith(".tar.gz")) ||
            name.startsWith("restore-journal-")

    /** 覆写后删除文件或目录（递归）；符号链接只删链接本身，绝不跟随覆写目标。 */
    fun secureDelete(file: File?) {
        if (file == null) return
        runCatching {
            if (Files.isSymbolicLink(file.toPath()) || !file.exists()) {
                file.delete()
                return@runCatching
            }
            if (file.isDirectory) {
                file.listFiles()?.forEach { secureDelete(it) }
                file.delete()
                return@runCatching
            }
            val length = file.length()
            if (length in 1..MAX_SECURE_DELETE_BYTES) {
                RandomAccessFile(file, "rw").use { raf ->
                    val zeros = ByteArray(64 * 1024)
                    var remaining = length
                    raf.seek(0)
                    while (remaining > 0) {
                        val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                        raf.write(zeros, 0, chunk)
                        remaining -= chunk
                    }
                    raf.fd.sync()
                }
            }
            file.delete()
        }
    }
}
