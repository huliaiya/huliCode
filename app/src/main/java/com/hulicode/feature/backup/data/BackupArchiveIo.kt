package com.hulicode.feature.backup.data

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.backup.domain.BackupCorruptedException
import com.hulicode.feature.backup.domain.BackupCrypto
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.JsonlRowBudget
import com.hulicode.feature.backup.domain.BackupTarScan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_LEGACY_SNAPSHOT
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_MESSAGES
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_METADATA
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_SESSIONS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_TODOS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PLUGIN_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.GROUPCHAT_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.APPEARANCE_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.SSHKEYS_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.ATTACHMENTS_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.TAG
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.WORKSPACE_PREFIX

internal suspend fun BackupManagerImpl.prepareImportFile(
    input: InputStream,
    password: CharArray?,
    onProgress: (Int) -> Unit = {}
): File = withContext(Dispatchers.IO) {
    onProgress(0)
    cleanupStaleBackupTemps()
    val temp = createTempFile()
    try {
        FileOutputStream(temp).buffered().use { output ->
            val source = input.buffered()
            val pw = password?.takeIf { it.isNotEmpty() }
            if (pw == null) {
                copyCapped(source, output, BackupSecurity.MAX_PREPARED_BYTES)
            } else {
                // 解密边写边限量：不能等写完才查长度，恶意包可先撑爆缓存。
                BackupCrypto.decryptStream(source, CappedOutputStream(output, BackupSecurity.MAX_PREPARED_BYTES), pw)
            }
        }
        onProgress(100)
        temp
    } catch (e: Throwable) {
        deleteTempSecurely(temp)
        throw e
    }
}

/** 带总量上限的拷贝：超限抛 [BackupCorruptedException]，防超大文件撑爆缓存。 */
internal fun copyCapped(input: InputStream, output: OutputStream, maxBytes: Long): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > maxBytes) throw BackupCorruptedException()
        output.write(buffer, 0, n)
    }
    return total
}

/**
 * 清理缓存里残留的备份临时文件（解密后的明文 tar、网络备份/还原临时包、
 * 还原 journal 目录、分享日志副本）：进程被杀时来不及删，明文残留不得
 * 长期留在 cache。操作内清理只删超过 1 小时的（防误删预览与确认之间
 * 保留的解密包）；[force] 为启动/进入备份页清理（已持全局互斥、无备份
 * 操作在跑），不看年龄全部安全删除。
 */
internal fun BackupManagerImpl.cleanupStaleBackupTemps(force: Boolean = false) {
    runCatching {
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        context.cacheDir.listFiles { f ->
            (force || f.lastModified() < cutoff) &&
                com.hulicode.feature.backup.domain.BackupTempFiles.isBackupTempName(f.name)
        }?.forEach { deleteTempSecurely(it) }
        val sharedLogs = File(context.cacheDir, "shared-logs")
        sharedLogs.listFiles { f -> f.isFile && (force || f.lastModified() < cutoff) }
            ?.forEach { deleteTempSecurely(it) }
    }
}

/** 打开 tar 流：先按需解密到临时文件，再解压；调用方负责 [TarSource.close]。 */
internal fun BackupManagerImpl.openTar(input: InputStream, pw: CharArray?): TarSource {
    if (pw == null) {
        FileLogger.i(TAG, "明文备份：直接解压 tar.gz")
        val p = BufferedInputStream(input)
        val gz = GzipCompressorInputStream(p)
        return TarSource(TarArchiveInputStream(gz), null)
    }
    FileLogger.i(TAG, "加密备份：先解密到临时文件")
    cleanupStaleBackupTemps()
    val temp = createTempFile()
    try {
        BufferedInputStream(input).use { src ->
            FileOutputStream(temp).buffered().use { dst ->
                BackupCrypto.decryptStream(src, CappedOutputStream(dst, BackupSecurity.MAX_PREPARED_BYTES), pw)
            }
        }
        val p = FileInputStream(temp).buffered()
        val gz = GzipCompressorInputStream(p)
        return TarSource(TarArchiveInputStream(gz), temp)
    } catch (e: Throwable) {
        deleteTempSecurely(temp)
        throw e
    }
}

internal fun BackupManagerImpl.writeTarEntry(tar: TarArchiveOutputStream, name: String, content: ByteArray) {
    val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
    tar.putArchiveEntry(entry)
    tar.write(content)
    tar.closeArchiveEntry()
}

/** 打开的 tar 流封装：加密导入时附带解密用的临时文件，关闭时一并清理。 */
internal class TarSource(
    val tar: TarArchiveInputStream,
    private val temp: File?
) : AutoCloseable {
    override fun close() {
        runCatching { tar.close() }
        temp?.let { secureDeleteTemp(it) }
    }
}

/**
 * 第一遍扫描 tar 清单：统计条目数/总量（超限拒绝）、工作区与插件区段实际内容、
 * 聊天 jsonl 是否存在；[onMetadata] 收到 metadata/snapshot 原始字节供解析。
 * 不写任何数据。条目内容除 metadata 外只计数不保留。
 */
internal fun scanTarEntries(
    tar: TarArchiveInputStream,
    countJsonlLines: Boolean = false,
    onMetadata: (name: String, bytes: ByteArray) -> Unit = { _, _ -> }
): Pair<BackupTarScan, Map<String, Int>> {
    var entryCount = 0
    var totalBytes = 0L
    val workspaceFiles = mutableMapOf<String, Int>()
    val pluginIds = mutableSetOf<String>()
    var hasSessions = false
    var hasMessages = false
    var hasTodos = false
    var hasLegacy = false
    var unknown = 0
    var sensitiveWorkspaceFiles = 0
    var groupChatFiles = 0
    var appearanceAssets = 0
    var sshKeyFiles = 0
    var sessionAttachments = 0
    val lineCounts = mutableMapOf<String, Int>()
    val jsonlBudget = JsonlRowBudget()
    var metadataSeen = false
    var entry = tar.nextEntry
    while (entry != null) {
        entryCount++
        // 链接/设备/FIFO 条目一律拒绝：还原时跟随符号链接可覆盖宿主文件，
        // 硬链接可把私有文件带进工作区。正常备份只写普通文件与目录。
        if (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice ||
            entry.isBlockDevice || entry.isFIFO
        ) throw BackupCorruptedException()
        if (entry.size < 0) throw BackupCorruptedException()
        val size = entry.size
        totalBytes += size
        BackupSecurity.checkTarBudget(entryCount, totalBytes)
        when {
            entry.name == FILE_METADATA || entry.name == FILE_LEGACY_SNAPSHOT -> {
                if (size > BackupSecurity.MAX_METADATA_BYTES) throw BackupCorruptedException()
                // 重复 metadata：预览看一份、还原用另一份的混淆攻击，直接拒绝。
                if (metadataSeen) throw BackupCorruptedException()
                metadataSeen = true
                if (entry.name == FILE_LEGACY_SNAPSHOT) hasLegacy = true
                onMetadata(entry.name, readEntryCapped(tar, BackupSecurity.MAX_METADATA_BYTES))
            }
            entry.name == FILE_SESSIONS -> {
                hasSessions = true
                if (countJsonlLines) lineCounts[FILE_SESSIONS] = countJsonlLinesCapped(tar, jsonlBudget)
            }
            entry.name == FILE_MESSAGES -> {
                hasMessages = true
                if (countJsonlLines) lineCounts[FILE_MESSAGES] = countJsonlLinesCapped(tar, jsonlBudget)
            }
            entry.name == FILE_TODOS -> {
                hasTodos = true
                if (countJsonlLines) lineCounts[FILE_TODOS] = countJsonlLinesCapped(tar, jsonlBudget)
            }
            entry.name.startsWith(WORKSPACE_PREFIX) -> {
                val segments = entry.name.split("/", limit = 3)
                if (segments.size == 3 && !entry.isDirectory) {
                    workspaceFiles[segments[1]] = (workspaceFiles[segments[1]] ?: 0) + 1
                    // 明文导入扫描：工作区里的秘密文件按名计数，内容不读
                    // （大文件/二进制同样按名拦截，与导出侧同一规则）。
                    val relParts = segments[2].split('/').filter { it.isNotEmpty() }
                    if (BackupSecurity.isSensitiveWorkspacePath(relParts)) {
                        sensitiveWorkspaceFiles++
                    }
                }
            }
            entry.name.startsWith(PLUGIN_PREFIX) -> {
                val segments = entry.name.split("/", limit = 3)
                if (segments.size == 3 && !entry.isDirectory) pluginIds += segments[1]
            }
            entry.name.startsWith(GROUPCHAT_PREFIX) -> {
                if (!entry.isDirectory) groupChatFiles++
            }
            entry.name.startsWith(APPEARANCE_PREFIX) -> {
                if (!entry.isDirectory) appearanceAssets++
            }
            entry.name.startsWith(SSHKEYS_PREFIX) -> {
                if (!entry.isDirectory) sshKeyFiles++
            }
            entry.name.startsWith(ATTACHMENTS_PREFIX) -> {
                if (!entry.isDirectory) sessionAttachments++
            }
            entry.isDirectory -> Unit
            else -> unknown++
        }
        entry = tar.nextEntry
    }
    return BackupTarScan(
        entryCount = entryCount,
        totalBytes = totalBytes,
        workspaceFiles = workspaceFiles,
        pluginIds = pluginIds,
        hasSessions = hasSessions,
        hasMessages = hasMessages,
        hasTodos = hasTodos,
        hasLegacySnapshot = hasLegacy,
        unknownEntries = unknown,
        sensitiveWorkspaceFiles = sensitiveWorkspaceFiles,
        groupChatFiles = groupChatFiles,
        appearanceAssets = appearanceAssets,
        sshKeyFiles = sshKeyFiles,
        sessionAttachments = sessionAttachments
    ) to lineCounts
}

/** 统计 jsonl 行数并校验单行长度上限；[budget] 在三表间共享总量上限。 */
internal fun countJsonlLinesCapped(
    tar: TarArchiveInputStream,
    budget: JsonlRowBudget = JsonlRowBudget()
): Int {
    val buffer = ByteArray(64 * 1024)
    var count = 0
    var lineBytes = 0
    while (true) {
        val n = tar.read(buffer)
        if (n < 0) break
        for (i in 0 until n) {
            if (buffer[i] == '\n'.code.toByte()) {
                count++
                budget.addRow()
                lineBytes = 0
            } else {
                lineBytes++
                if (lineBytes > BackupSecurity.MAX_JSONL_LINE_BYTES) throw BackupCorruptedException()
            }
        }
    }
    return count
}

/** 带总量上限的输出流：超限抛 [BackupCorruptedException]。 */
internal class CappedOutputStream(
    private val delegate: OutputStream,
    private val maxBytes: Long
) : OutputStream() {
    private var total = 0L
    override fun write(b: Int) {
        if (++total > maxBytes) throw BackupCorruptedException()
        delegate.write(b)
    }
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        total += length
        if (total > maxBytes) throw BackupCorruptedException()
        delegate.write(bytes, offset, length)
    }
    override fun flush() = delegate.flush()
    override fun close() = delegate.close()
}

/** 限量读取当前 tar 条目内容（不信任声明 size，实际读取同样封顶）。 */
internal fun readEntryCapped(tar: TarArchiveInputStream, maxBytes: Long): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = tar.read(buffer)
        if (n < 0) break
        total += n
        if (total > maxBytes) throw BackupCorruptedException()
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/** 覆写后删除临时文件（TarSource 关闭解密临时文件用）。 */
internal fun secureDeleteTemp(file: File) {
    com.hulicode.feature.backup.domain.BackupTempFiles.secureDelete(file)
}
