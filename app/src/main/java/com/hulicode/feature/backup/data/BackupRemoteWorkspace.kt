package com.hulicode.feature.backup.data

import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.GitIgnoreMatcher
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.ConflictPolicy
import com.hulicode.feature.backup.domain.RestoreStats
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteResourceFilter
import net.schmizz.sshj.sftp.RenameFlags
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.xfer.FilePermission
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Date
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * SSH 远程工作区的备份导出/还原（跨环境恢复核心）。
 *
 * 导出：经 SFTP 递归遍历远程工作区，忽略规则与本地一致（同步忽略清单 +
 * 根 .gitignore 锚定匹配；.git 强制包含但 hooks/gitdir 指针/凭据文件排除，
 * 符号链接跳过），流式写入与本地相同的 `workspaces/<name>/` 条目格式，
 * 因此 SSH 备份可还原到只有本地容器的新手机，反之亦然。
 *
 * 还原：目标为远程工作区时经 SFTP 上传，父链逐段 lstat 拒绝符号链接，
 * 先写同目录临时文件再原子 rename；覆盖前把原文件下载进回滚 journal。
 */

internal data class RemoteWorkspaceFile(
    val parts: List<String>,
    val remotePath: String,
    val size: Long,
    val mtimeSec: Long,
    val executable: Boolean
)

internal data class RemoteWorkspaceListing(
    val files: List<RemoteWorkspaceFile>,
    val emptyDirs: List<List<String>>,
    /** 跳过项回执（hardlink/.git/config 超限/检测失败），进 exportWarnings。 */
    val warnings: List<String> = emptyList()
)

private fun sftpLstat(client: SFTPClient, path: String): FileAttributes? = try {
    client.lstat(path)
} catch (e: SFTPException) {
    if (e.statusCode == StatusCode.NO_SUCH_FILE ||
        e.statusCode == StatusCode.NO_SUCH_PATH
    ) null else throw e
}

private fun joinRemote(base: String, parts: List<String>): String =
    base.trimEnd('/') + "/" + parts.joinToString("/")

/** SSH 远程工作区遍历深度上限（相对路径段数）；正常项目远达不到。 */
private const val MAX_REMOTE_WALK_DEPTH = 64

/** 遍历远程工作区（一次 SFTP 租约）；连接不可用时抛错，绝不静默导出空工作区。 */
internal suspend fun BackupManagerImpl.listRemoteWorkspaceFiles(
    workspace: Workspace
): RemoteWorkspaceListing {
    val connection = remoteSshConnection
        ?: throw IllegalStateException("SSH 连接不可用，无法备份远程工作区 ${workspace.name}")
    val root = workspace.path.trimEnd('/')
    require(root.startsWith("/")) { "远程工作区路径不是绝对路径：${workspace.name}" }
    val customIgnores = syncSettingsRepository.ignoredPatterns.value
        .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    // SFTP 属性没有链接数，hardlink（可指向工作区外私有文件）只能
    // 经远程 find -links 检测；检测失败不静默放行，记入 warnings。
    val (hardlinkPaths, hardlinkWarning) =
        findRemoteHardlinks(connection, root, workspace.name)
    return connection.withSftpChannel { client ->
        val rootAttrs = sftpLstat(client, root)
        check(rootAttrs?.type == FileMode.Type.DIRECTORY) {
            "远程工作区不存在或不是目录：${workspace.name}"
        }
        val gitignorePatterns = readRemoteGitignore(client, root)
        val files = mutableListOf<RemoteWorkspaceFile>()
        val emptyDirs = mutableListOf<List<String>>()
        val warnings = mutableListOf<String>()
        hardlinkWarning?.let { warnings += it }
        var totalBytes = 0L
        var dirCount = 0

        fun walk(dirPath: String, relParts: List<String>) {
            // 深度上限：无上限递归在深嵌套目录上栈溢出，且空目录不计入
            // 条目上限时 emptyDirs 可无界增长。超限明确报错取消导出，
            // 不静默截断出一个缺文件的备份。
            if (relParts.size > MAX_REMOTE_WALK_DEPTH) {
                throw IllegalStateException(
                    "远程工作区 ${workspace.name} 目录嵌套超过 $MAX_REMOTE_WALK_DEPTH 层，已取消导出"
                )
            }
            if (++dirCount > BackupSecurity.MAX_ENTRY_COUNT) {
                throw IllegalStateException(
                    "远程工作区 ${workspace.name} 目录数超过备份上限" +
                        "（条目 ${BackupSecurity.MAX_ENTRY_COUNT}），已取消导出"
                )
            }
            // 边扫边计数封顶：单目录条目超过备份条目上限即中止，
            // 不把整个目录先物化再查（批次粒度残留见 SftpSyncClient）。
            var listed = 0
            val entries = client.ls(dirPath, RemoteResourceFilter {
                if (++listed > BackupSecurity.MAX_ENTRY_COUNT) {
                    throw IllegalStateException(
                        "远程工作区 ${workspace.name} 单目录条目数超过备份上限" +
                            "（条目 ${BackupSecurity.MAX_ENTRY_COUNT}），已取消导出"
                    )
                }
                true
            })
            var visibleChildren = 0
            for (info in entries) {
                val name = info.name
                if (name.isBlank() || name == "." || name == ".." ||
                    name.contains('/') || name.contains('\\')
                ) continue
                val parts = relParts + name
                val childPath = joinRemote(root, parts)
                val attrs = sftpLstat(client, childPath) ?: continue
                if (attrs.type == FileMode.Type.SYMLINK) continue
                if (BackupSecurity.isGitHooksPath(parts) ||
                    (attrs.type == FileMode.Type.REGULAR &&
                        BackupSecurity.isGitDirPointerPath(parts)) ||
                    name == ".git-credentials" || name == ".netrc"
                ) continue
                if (parts.first() != ".git" &&
                    (customIgnores.any { it in parts } ||
                        GitIgnoreMatcher.isIgnored(gitignorePatterns, parts, anchored = true))
                ) continue
                when (attrs.type) {
                    FileMode.Type.DIRECTORY -> {
                        visibleChildren++
                        walk(childPath, parts)
                    }
                    FileMode.Type.REGULAR -> {
                        visibleChildren++
                        if (parts in hardlinkPaths) {
                            warnings += "跳过文件 " +
                                BackupSecurity.redactIncidentalSecrets(
                                    "${workspace.name}/${parts.joinToString("/")}"
                                ) + "：hardlink"
                            continue
                        }
                        if (BackupSecurity.isGitConfigPath(parts) &&
                            attrs.size > 1024L * 1024
                        ) {
                            warnings += "跳过文件 " +
                                BackupSecurity.redactIncidentalSecrets(
                                    "${workspace.name}/${parts.joinToString("/")}"
                                ) + "：.git/config 超过 1MiB 上限"
                            continue
                        }
                        totalBytes += attrs.size.coerceAtLeast(0)
                        if (files.size + 1 > BackupSecurity.MAX_ENTRY_COUNT ||
                            totalBytes > BackupSecurity.MAX_TOTAL_BYTES
                        ) {
                            throw IllegalStateException(
                                "远程工作区 ${workspace.name} 超过备份上限" +
                                    "（条目 ${BackupSecurity.MAX_ENTRY_COUNT} / 总量 4GiB），已取消导出"
                            )
                        }
                        val perms = attrs.permissions
                        files += RemoteWorkspaceFile(
                            parts = parts,
                            remotePath = childPath,
                            size = attrs.size.coerceAtLeast(0),
                            mtimeSec = attrs.mtime,
                            executable = perms.contains(FilePermission.USR_X) ||
                                perms.contains(FilePermission.GRP_X) ||
                                perms.contains(FilePermission.OTH_X)
                        )
                    }
                    else -> Unit
                }
            }
            if (relParts.isNotEmpty() && visibleChildren == 0 &&
                relParts.first() != ".git"
            ) {
                emptyDirs += relParts
            }
        }
        walk(root, emptyList())
        RemoteWorkspaceListing(files, emptyDirs, warnings)
    }
}

private fun readRemoteGitignore(client: SFTPClient, root: String): List<String> {
    val path = "$root/.gitignore"
    val attrs = sftpLstat(client, path) ?: return emptyList()
    if (attrs.type != FileMode.Type.REGULAR || attrs.size > 1024L * 1024) {
        return emptyList()
    }
    val bytes = readRemoteFileCapped(client, path, 1024L * 1024) ?: return emptyList()
    return bytes.toString(Charsets.UTF_8).lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.trim().removeSuffix("/") }
}

private fun readRemoteFileCapped(
    client: SFTPClient,
    path: String,
    maxBytes: Long
): ByteArray? {
    val out = ByteArrayOutputStream()
    client.open(path, EnumSet.of(OpenMode.READ)).use { file ->
        val buffer = ByteArray(32 * 1024)
        var offset = 0L
        while (true) {
            val n = file.read(offset, buffer, 0, buffer.size)
            if (n < 0) break
            if (n == 0) return null
            offset += n
            if (offset > maxBytes) return null
            out.write(buffer, 0, n)
        }
    }
    return out.toByteArray()
}

/**
 * 经远程 exec `find -links +1` 检测工作区内 hardlink 相对路径集合。
 * SFTP 属性无链接数，这是唯一能识别「指向工作区外私有文件的硬链接」
 * 的办法。输出限量、超时封顶；exec 不可用/失败/超时返回空集合 +
 * 警告回执（不静默假装检测过），调用方记入 exportWarnings。
 * 检测与后续打开之间仍有竞态窗口，打开后校验（见
 * [verifyRemoteFileUnchanged]）收窄但不完全消除。
 */
private suspend fun findRemoteHardlinks(
    connection: com.hulicode.feature.execution.domain.RemoteSshConnection,
    root: String,
    workspaceName: String
): Pair<Set<List<String>>, String?> = withContext(Dispatchers.IO) {
    val quoted = "'" + root.replace("'", "'\\''") + "'"
    val session = try {
        connection.startExecSession("find -- $quoted -type f -links +1 -print0")
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        return@withContext emptySet<List<String>>() to
            "远程工作区 $workspaceName hardlink 检测不可用（exec 失败：" +
            "${e.message}），hardlink 文件可能随备份带出"
    }
    try {
        val stdout = ByteArrayOutputStream()
        var overflow = false
        val stdoutReader = Thread {
            runCatching {
                session.inputStream.use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (stdout.size() + n > 32 * 1024 * 1024) {
                            overflow = true
                            break
                        }
                        stdout.write(buffer, 0, n)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val stderrReader = Thread {
            runCatching {
                session.errorStream.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    while (input.read(buffer) >= 0) Unit
                }
            }
        }.apply { isDaemon = true; start() }
        runCatching { session.join(60_000, TimeUnit.MILLISECONDS) }
        val finished = !session.isOpen
        stdoutReader.join(2_000)
        stderrReader.join(2_000)
        if (!finished || overflow) {
            return@withContext emptySet<List<String>>() to
                "远程工作区 $workspaceName hardlink 检测" +
                (if (overflow) "输出超过上限" else "超时") +
                "，hardlink 文件可能随备份带出"
        }
        val prefix = root.trimEnd('/') + "/"
        val paths = stdout.toByteArray().toString(Charsets.UTF_8)
            .split('\u0000')
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).split('/') }
            .filter { parts ->
                parts.isNotEmpty() &&
                    parts.none { it.isBlank() || it == "." || it == ".." }
            }
            .toSet()
        val exit = session.exitStatus
        val warning = if (exit != null && exit != 0) {
            "远程工作区 $workspaceName hardlink 检测不完整" +
                "（find 退出码 $exit，部分目录可能无权限）"
        } else {
            null
        }
        paths to warning
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        emptySet<List<String>>() to
            "远程工作区 $workspaceName hardlink 检测失败（${e.message}），" +
            "hardlink 文件可能随备份带出"
    } finally {
        runCatching { session.close() }
    }
}

/**
 * 打开远程文件前/后校验未被替换（TOCTOU 收窄）：遍历时记录的
 * size/mtime 与打开前 lstat、打开后 fstat（fetchAttributes）、
 * 打开后复查 lstat 必须一致且始终是普通文件（非符号链接）。
 * 不一致抛错取消整个导出，不把被换入的内容静默写进备份。
 */
private fun verifyRemoteFileUnchanged(
    client: SFTPClient,
    file: RemoteWorkspaceFile,
    entryName: String,
    openedAttrs: FileAttributes? = null
) {
    val lstat = sftpLstat(client, file.remotePath)
    val mismatch = lstat == null ||
        lstat.type != FileMode.Type.REGULAR ||
        lstat.size != file.size ||
        (file.mtimeSec > 0 && lstat.mtime != file.mtimeSec) ||
        (openedAttrs != null &&
            (openedAttrs.type != FileMode.Type.REGULAR ||
                openedAttrs.size != file.size ||
                (file.mtimeSec > 0 && openedAttrs.mtime != file.mtimeSec)))
    if (mismatch) {
        throw IllegalStateException(
            "远程文件在备份期间被替换或修改，已取消导出：$entryName"
        )
    }
}

/** 明文导出预检：远程工作区是否含秘密文件/内容。 */
internal suspend fun BackupManagerImpl.remoteWorkspaceSecretsPresent(
    workspace: Workspace,
    listing: RemoteWorkspaceListing
): Boolean {
    if (listing.files.any {
            BackupSecurity.isSensitiveWorkspacePath(it.parts) ||
                BackupSecurity.isGitHistoryPath(it.parts)
        }
    ) return true
    val connection = remoteSshConnection ?: return true
    return connection.withSftpChannel { client ->
        for (file in listing.files) {
            if (BackupSecurity.isGitConfigPath(file.parts)) continue
            // 预检打开前复查不是符号链接/已被替换，fail-closed。
            val attrs = sftpLstat(client, file.remotePath)
            if (attrs == null || attrs.type != FileMode.Type.REGULAR ||
                attrs.size != file.size
            ) return@withSftpChannel true
            val scanner = PlaintextSecretScanner()
            client.open(file.remotePath, EnumSet.of(OpenMode.READ)).use { remote ->
                val buffer = ByteArray(64 * 1024)
                var offset = 0L
                while (!scanner.found) {
                    val n = remote.read(offset, buffer, 0, buffer.size)
                    if (n < 0) break
                    if (n == 0) break
                    offset += n
                    scanner.feed(buffer, n)
                }
            }
            if (scanner.found) return@withSftpChannel true
        }
        false
    }
}

/** 把远程工作区文件流式写入 tar；返回写入文件数。 */
internal suspend fun BackupManagerImpl.writeRemoteWorkspaceEntries(
    tar: TarArchiveOutputStream,
    workspace: Workspace,
    listing: RemoteWorkspaceListing,
    plaintextExport: Boolean,
    onFileDone: () -> Unit = {}
): Int {
    val connection = remoteSshConnection
        ?: throw IllegalStateException("SSH 连接不可用，无法备份远程工作区 ${workspace.name}")
    listing.emptyDirs.forEach { parts ->
        tar.putArchiveEntry(
            TarArchiveEntry("workspaces/${workspace.name}/${parts.joinToString("/")}/")
        )
        tar.closeArchiveEntry()
    }
    var written = 0
    connection.withSftpChannel { client ->
        for (file in listing.files) {
            if (plaintextExport &&
                (BackupSecurity.isSensitiveWorkspacePath(file.parts) ||
                    BackupSecurity.isGitHistoryPath(file.parts))
            ) {
                throw IllegalArgumentException(
                    context.getString(R.string.backup_plaintext_export_secrets)
                )
            }
            val entryName =
                "workspaces/${workspace.name}/${file.parts.joinToString("/")}"
            if (BackupSecurity.isGitConfigPath(file.parts)) {
                verifyRemoteFileUnchanged(client, file, entryName)
                val bytes = readRemoteFileCapped(client, file.remotePath, 1024L * 1024)
                    ?: throw IllegalStateException(
                        ".git/config 超过 1MiB 上限或不可读，已取消导出：$entryName"
                    )
                verifyRemoteFileUnchanged(client, file, entryName)
                val sanitized =
                    BackupSecurity.sanitizeGitConfig(bytes.toString(Charsets.UTF_8))
                writeTarEntry(tar, entryName, sanitized.toByteArray(Charsets.UTF_8))
                written++
                onFileDone()
                continue
            }
            // 打开前校验未被换成符号链接/其它文件，打开后再以
            // fstat + 复查 lstat 收窄 TOCTOU；校验通过才写 tar 头。
            verifyRemoteFileUnchanged(client, file, entryName)
            val scanner = if (plaintextExport) PlaintextSecretScanner() else null
            var remaining = file.size
            client.open(file.remotePath, EnumSet.of(OpenMode.READ)).use { remote ->
                verifyRemoteFileUnchanged(
                    client, file, entryName,
                    openedAttrs = runCatching { remote.fetchAttributes() }
                        .getOrNull()
                        ?: throw IllegalStateException(
                            "远程文件打开后校验失败，已取消导出：$entryName"
                        )
                )
                val entry = TarArchiveEntry(entryName).apply {
                    size = file.size
                    if (file.mtimeSec > 0) modTime = Date(file.mtimeSec * 1000L)
                    if (file.executable) mode = 0b111101101
                }
                tar.putArchiveEntry(entry)
                val buffer = ByteArray(64 * 1024)
                var offset = 0L
                while (remaining > 0) {
                    val want = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = remote.read(offset, buffer, 0, want)
                    if (n <= 0) {
                        // 文件在备份期间被截断/删除：此前补零让归档结构完整，
                        // 但还原出来是静默损坏的文件。明确报错取消整个导出，
                        // 用户重试即可，不产出看似成功实则缺内容的备份。
                        throw IllegalStateException(
                            "远程文件在备份期间被截断，已取消导出：$entryName"
                        )
                    }
                    offset += n
                    scanner?.feed(buffer, n)
                    if (scanner?.found == true) {
                        throw IllegalArgumentException(
                            context.getString(R.string.backup_plaintext_export_secrets)
                        )
                    }
                    tar.write(buffer, 0, n)
                    remaining -= n
                }
            }
            tar.closeArchiveEntry()
            written++
            onFileDone()
        }
    }
    return written
}

/**
 * 还原单个条目到远程工作区。目录条目只建目录（stats 0）；
 * 文件条目覆盖前记录 journal，MERGE 时已有文件跳过。
 */
internal suspend fun BackupManagerImpl.restoreRemoteWorkspaceEntry(
    tar: TarArchiveInputStream,
    workspace: Workspace,
    relParts: List<String>,
    isDirectory: Boolean,
    tarMode: Int,
    journal: RestoreJournal?,
    conflictPolicy: ConflictPolicy
): RestoreStats {
    val connection = remoteSshConnection ?: return RestoreStats(failures = 1)
    val root = workspace.path.trimEnd('/')
    if (!root.startsWith("/") || relParts.isEmpty() ||
        relParts.any { it.isBlank() || it == "." || it == ".." || it.contains('\\') }
    ) return RestoreStats(failures = 1)
    val target = joinRemote(root, relParts)
    return runCatching {
        connection.withSftpChannel { client ->
            // 父链逐段校验：任一段是符号链接/非目录一律拒绝，缺失则创建。
            var current = root
            val rootAttrs = sftpLstat(client, root)
            check(rootAttrs?.type == FileMode.Type.DIRECTORY) { "远程工作区不存在" }
            val parentParts = if (isDirectory) relParts else relParts.dropLast(1)
            for (part in parentParts) {
                current = "$current/$part"
                val attrs = sftpLstat(client, current)
                when {
                    attrs == null -> {
                        client.mkdir(current)
                        check(sftpLstat(client, current)?.type == FileMode.Type.DIRECTORY) {
                            "远程目录创建后校验失败"
                        }
                    }
                    attrs.type != FileMode.Type.DIRECTORY ->
                        throw IllegalStateException("远程路径父链不是目录：$current")
                }
            }
            if (isDirectory) return@withSftpChannel RestoreStats()
            val existing = sftpLstat(client, target)
            if (existing != null && existing.type != FileMode.Type.REGULAR) {
                return@withSftpChannel RestoreStats(failures = 1)
            }
            if (conflictPolicy == ConflictPolicy.MERGE && existing != null) {
                return@withSftpChannel RestoreStats()
            }
            if (journal != null &&
                !recordRemoteJournal(client, journal, target, existing)
            ) {
                return@withSftpChannel RestoreStats(failures = 1)
            }
            val parent = target.substringBeforeLast('/')
            val temporary = "$parent/.hulicode-restore-${UUID.randomUUID()}.tmp"
            try {
                client.open(
                    temporary,
                    EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
                ).use { remote ->
                    var offset = 0L
                    if (BackupSecurity.isGitConfigPath(relParts)) {
                        val bytes = readEntryCapped(tar, 1024L * 1024)
                        val sanitized = BackupSecurity
                            .sanitizeGitConfig(bytes.toString(Charsets.UTF_8))
                            .toByteArray(Charsets.UTF_8)
                        var written = 0
                        while (written < sanitized.size) {
                            val chunk = minOf(32 * 1024, sanitized.size - written)
                            remote.write(offset, sanitized, written, chunk)
                            offset += chunk
                            written += chunk
                        }
                    } else {
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = tar.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > BackupSecurity.MAX_TOTAL_BYTES) {
                                throw IllegalStateException("还原条目超过总量上限")
                            }
                            var written = 0
                            while (written < n) {
                                val chunk = minOf(32 * 1024, n - written)
                                remote.write(offset, buffer, written, chunk)
                                offset += chunk
                                written += chunk
                            }
                        }
                    }
                }
                val executable = tarMode and 0b001001001 != 0
                runCatching { client.chmod(temporary, if (executable) 493 else 420) }
                client.rename(
                    temporary, target,
                    EnumSet.of(RenameFlags.ATOMIC, RenameFlags.OVERWRITE)
                )
            } finally {
                runCatching { client.rm(temporary) }
            }
            FileLogger.i(
                BackupManagerImpl.TAG,
                "恢复远程工作区文件：${workspace.name}/${relParts.joinToString("/")}"
            )
            RestoreStats(workspaceFiles = 1)
        }
    }.getOrElse { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        FileLogger.w(
            BackupManagerImpl.TAG,
            "恢复远程工作区文件失败：${workspace.name}/${relParts.joinToString("/")}: ${e.message}"
        )
        RestoreStats(failures = 1)
    }
}

private fun recordRemoteJournal(
    client: SFTPClient,
    journal: RestoreJournal,
    target: String,
    existing: FileAttributes?
): Boolean {
    if (target in journal.remoteWorkspaceFiles) return true
    if (existing == null) {
        journal.remoteWorkspaceFiles[target] = null
        return true
    }
    val copy = File(journal.dir, "remote-ws-${journal.remoteWorkspaceFiles.size}")
    return runCatching {
        client.open(target, EnumSet.of(OpenMode.READ)).use { remote ->
            FileOutputStream(copy).use { out ->
                val buffer = ByteArray(64 * 1024)
                var offset = 0L
                while (true) {
                    val n = remote.read(offset, buffer, 0, buffer.size)
                    if (n < 0) break
                    if (n == 0) break
                    offset += n
                    out.write(buffer, 0, n)
                }
            }
        }
        journal.remoteWorkspaceFiles[target] = copy
        true
    }.getOrElse {
        secureDeleteTemp(copy)
        false
    }
}

/** 回滚远程工作区文件：删还原新增、写回原内容；返回失败数。 */
internal suspend fun BackupManagerImpl.rollbackRemoteWorkspaceFiles(
    journal: RestoreJournal
): Int {
    if (journal.remoteWorkspaceFiles.isEmpty()) return 0
    val connection = remoteSshConnection ?: return journal.remoteWorkspaceFiles.size
    var failures = 0
    runCatching {
        connection.withSftpChannel { client ->
            journal.remoteWorkspaceFiles.forEach { (target, backup) ->
                runCatching {
                    if (backup == null) {
                        val attrs = sftpLstat(client, target)
                        if (attrs?.type == FileMode.Type.REGULAR) client.rm(target)
                    } else if (backup.isFile) {
                        val parent = target.substringBeforeLast('/')
                        val temporary =
                            "$parent/.hulicode-rollback-${UUID.randomUUID()}.tmp"
                        try {
                            client.open(
                                temporary,
                                EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
                            ).use { remote ->
                                backup.inputStream().buffered().use { input ->
                                    val buffer = ByteArray(64 * 1024)
                                    var offset = 0L
                                    while (true) {
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        var written = 0
                                        while (written < n) {
                                            val chunk = minOf(32 * 1024, n - written)
                                            remote.write(offset, buffer, written, chunk)
                                            offset += chunk
                                            written += chunk
                                        }
                                    }
                                }
                            }
                            client.rename(
                                temporary, target,
                                EnumSet.of(RenameFlags.ATOMIC, RenameFlags.OVERWRITE)
                            )
                        } finally {
                            runCatching { client.rm(temporary) }
                        }
                    } else {
                        failures++
                    }
                }.onFailure { failures++ }
            }
        }
    }.onFailure { failures += journal.remoteWorkspaceFiles.size }
    return failures
}
