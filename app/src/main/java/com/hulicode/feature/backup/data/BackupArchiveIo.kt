package com.hulicode.feature.backup.data

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.backup.domain.BackupCorruptedException
import com.hulicode.feature.backup.domain.BackupPasswordRequiredException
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
): Pair<File, Boolean> = withContext(Dispatchers.IO) {
    onProgress(0)
    cleanupStaleBackupTemps()
    val temp = createTempFile()
    try {
        val source = BufferedInputStream(input)
        // 按文件头自动识别明文/加密，不再只看用户填没填口令：
        // 明文备份填了口令曾被当旧格式解密而误报口令错误/损坏；
        // 加密备份留空口令曾被当明文解压而误报损坏。
        val kind = sniffKind(source)
        val pw = password?.takeIf { it.isNotEmpty() }
        val wasEncrypted = when (kind) {
            BackupCrypto.HeaderKind.PLAIN_GZIP -> false
            BackupCrypto.HeaderKind.ENCRYPTED -> {
                if (pw == null) throw BackupPasswordRequiredException()
                true
            }
            // 无 MAGIC：旧格式加密（salt+IV）或非备份文件；填了口令按旧格式解密，
            // 没填则原样物化，后续 tar 校验会以「不是有效备份」拒绝。
            BackupCrypto.HeaderKind.UNKNOWN -> pw != null
        }
        FileOutputStream(temp).buffered().use { output ->
            if (!wasEncrypted) {
                copyCapped(source, output, BackupSecurity.MAX_PREPARED_BYTES)
            } else {
                // 解密边写边限量：不能等写完才查长度，恶意包可先撑爆缓存。
                BackupCrypto.decryptStream(source, CappedOutputStream(output, BackupSecurity.MAX_PREPARED_BYTES), pw!!)
            }
        }
        onProgress(100)
        temp to wasEncrypted
    } catch (e: Throwable) {
        deleteTempSecurely(temp)
        throw e
    }
}

/** 窥探文件头分类并复位流；调用方须传可 mark 的 BufferedInputStream。 */
internal fun sniffKind(source: BufferedInputStream): BackupCrypto.HeaderKind {
    val prefix = ByteArray(11)
    source.mark(prefix.size)
    var read = 0
    while (read < prefix.size) {
        val n = source.read(prefix, read, prefix.size - read)
        if (n < 0) break
        read += n
    }
    source.reset()
    return BackupCrypto.sniffHeader(prefix.copyOf(read))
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

/** 打开 tar 流：按文件头自动识别明文/加密，加密时先解密到临时文件；调用方负责 [TarSource.close]。 */
internal fun BackupManagerImpl.openTar(input: InputStream, pw: CharArray?): TarSource {
    val source = BufferedInputStream(input)
    val kind = sniffKind(source)
    val password = pw?.takeIf { it.isNotEmpty() }
    val wasEncrypted = when (kind) {
        BackupCrypto.HeaderKind.PLAIN_GZIP -> false
        BackupCrypto.HeaderKind.ENCRYPTED -> {
            if (password == null) throw BackupPasswordRequiredException()
            true
        }
        BackupCrypto.HeaderKind.UNKNOWN -> password != null
    }
    if (!wasEncrypted) {
        FileLogger.i(TAG, "明文备份：直接解压 tar.gz")
        val gz = GzipCompressorInputStream(source)
        return TarSource(TarArchiveInputStream(gz), null, wasEncrypted = false)
    }
    FileLogger.i(TAG, "加密备份：先解密到临时文件")
    cleanupStaleBackupTemps()
    val temp = createTempFile()
    try {
        source.use { src ->
            FileOutputStream(temp).buffered().use { dst ->
                BackupCrypto.decryptStream(src, CappedOutputStream(dst, BackupSecurity.MAX_PREPARED_BYTES), password!!)
            }
        }
        val p = FileInputStream(temp).buffered()
        val gz = GzipCompressorInputStream(p)
        return TarSource(TarArchiveInputStream(gz), temp, wasEncrypted = true)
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
    private val temp: File?,
    /** 是否由加密备份解密而来（按文件头识别，不看口令填没填）。 */
    val wasEncrypted: Boolean = false
) : AutoCloseable {
    override fun close() {
        runCatching { tar.close() }
        temp?.let { secureDeleteTemp(it) }
    }
}

/**
 * tar 条目名规范化（重复判定用）：去掉空段与 `.` 段、词法解析 `..`，
 * 使 `a/b`、`a//b`、`./a/b`、`a/x/../b` 归一为同一键，防用等价路径
 * 绕过重复检测后在还原时互相覆盖。`..` 逃出根时保留 `..` 段，
 * 与正常条目永不相等（还原侧另行拒绝穿越）。
 */
internal fun normalizeTarEntryName(name: String): String {
    val parts = ArrayDeque<String>()
    for (segment in name.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty() && parts.last() != "..") {
                parts.removeLast()
            } else {
                parts.addLast(segment)
            }
            else -> parts.addLast(segment)
        }
    }
    return parts.joinToString("/")
}

/**
 * 重复 tar 条目追踪：同一规范化路径出现第二个普通文件条目即拒绝
 * （预览/扫描看到一份、还原后写覆盖先写是混淆攻击面，MERGE 下
 * 第二份还可能绕过「已有不覆盖」语义）。目录条目允许重复
 * （导出侧可能重复写目录），但文件与目录同路径冲突同样拒绝。
 */
internal class TarDuplicateTracker {
    private val fileNames = mutableSetOf<String>()
    private val dirNames = mutableSetOf<String>()

    /** 登记一条条目；重复/冲突抛 [BackupCorruptedException]。 */
    fun check(name: String, isDirectory: Boolean) {
        val key = normalizeTarEntryName(name)
        if (key.isEmpty()) {
            if (!isDirectory) throw BackupCorruptedException()
            return
        }
        if (isDirectory) {
            if (key in fileNames) throw BackupCorruptedException()
            dirNames += key
        } else {
            if (key in fileNames || key in dirNames) throw BackupCorruptedException()
            fileNames += key
        }
    }
}

/** 单个 tar 文件条目的还原结果：MERGE 跳过既有文件不算成功也不算失败。 */
internal enum class TarEntryRestoreOutcome { RESTORED, SKIPPED, FAILED }

/**
 * 第一遍扫描 tar 清单：统计条目数/总量（超限拒绝）、工作区与插件区段实际内容、
 * 聊天 jsonl 是否存在；[onMetadata] 收到 metadata/snapshot 原始字节供解析。
 * 不写任何数据。条目内容除 metadata 外只计数不保留。
 * 重复普通文件条目在此拒绝，保证预览与还原看到的是同一份内容。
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
    val duplicates = TarDuplicateTracker()
    var entry = tar.nextEntry
    while (entry != null) {
        entryCount++
        // 链接/设备/FIFO 条目一律拒绝：还原时跟随符号链接可覆盖宿主文件，
        // 硬链接可把私有文件带进工作区。正常备份只写普通文件与目录。
        if (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice ||
            entry.isBlockDevice || entry.isFIFO
        ) throw BackupCorruptedException()
        if (entry.size < 0) throw BackupCorruptedException()
        duplicates.check(entry.name, entry.isDirectory)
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
