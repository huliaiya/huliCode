package com.hulicode.feature.workspace.domain

import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.boundedLines
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemLoopException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject
import javax.inject.Singleton
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.core.workspace.FileEntry
import com.hulicode.core.workspace.FileReadTooLargeException
import com.hulicode.core.workspace.readBytesBounded
import com.hulicode.core.workspace.sha256Fingerprint
import com.hulicode.feature.execution.domain.WorkspacePathMapper

/**
 * [FileAccessProvider] 的本地实现：包一层 [WorkspacePathMapper]，走 java.io.File 直读。
 * 内容访问解析容器符号链接；删除与重命名保留末级链接本身。
 */
@Singleton
class LocalFileAccess @Inject constructor(
    private val pathMapper: WorkspacePathMapper
) : FileAccessProvider {

    private fun resolve(path: String, followFinalLink: Boolean = true): File =
        pathMapper.resolveFile(path, followFinalLink)

    private fun resolveEntry(file: File): File = try {
        pathMapper.resolveHostFile(file)
    } catch (_: FileSystemLoopException) {
        // 保留循环链接条目供删除或重命名，不让一个坏链接阻断整个目录的浏览。
        file
    }

    private fun entryExists(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun deleteTree(file: File) {
        if (!entryExists(file)) return
        // walkFileTree 默认不跟随链接，递归删除也不能进入链接指向的目录。
        Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(path)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun readFile(path: String): String {
        val file = resolve(path)
        if (!file.exists()) throw NoSuchFileException(file)
        if (file.length() > 64L * 1024 * 1024) throw FileReadTooLargeException(64L * 1024 * 1024)
        return file.inputStream().use { String(it.readBytesBounded(64L * 1024 * 1024), Charsets.UTF_8) }
    }

    override fun readLines(path: String): Sequence<String> {
        val file = resolve(path)
        if (!file.exists()) throw NoSuchFileException(file)
        // 惰性 Sequence：每次迭代才读下一行，大文件不整份载入；迭代结束后随 use 关闭 reader。
        // 单行封顶 64K 字符，避免单个超长行把内存顶爆。
        return boundedLines { file.bufferedReader() }
    }

    override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) {
        val file = resolve(path)
        if (file.exists() && !overwrite) throw FileAlreadyExistsException(file)
        writeAtomically(file, content.toByteArray(encoding), path)
    }

    override fun exists(path: String): Boolean = resolve(path).exists()

    override fun isDirectory(path: String): Boolean = resolve(path).isDirectory

    override fun isFile(path: String): Boolean = resolve(path).isFile

    override fun fileSize(path: String): Long = resolve(path).length()

    override fun lastModified(path: String): Long = resolve(path).lastModified()

    override fun fingerprint(path: String): String? {
        val file = resolve(path)
        // 目录等非普通文件没有「内容版本」可言，返回 null 让调用方放行。
        if (!file.isFile) return null
        return file.inputStream().use { sha256Fingerprint(it) }
    }

    override fun permissions(path: String): String {
        val file = resolve(path)
        val read = if (file.canRead()) "r" else "-"
        val write = if (file.canWrite()) "w" else "-"
        val execute = if (file.canExecute() || file.isDirectory) "x" else "-"
        return read + write + execute
    }

    override fun listFiles(path: String): List<FileEntry> {
        val dir = resolve(path)
        // 读失败必须抛错，不能伪装成空目录：文件树会把「无权限/已删除」画成
        // 空文件夹，用户据此新建/粘贴会误判同名冲突与内容丢失。
        if (!dir.exists()) throw NoSuchFileException(dir)
        if (!dir.isDirectory) throw java.nio.file.NotDirectoryException(dir.absolutePath)
        val children = dir.listFiles() ?: throw IOException("listFiles failed: $path")
        return children.map { entry ->
            val child = resolveEntry(entry)
            FileEntry(
                name = entry.name,
                isDirectory = child.isDirectory,
                size = child.length(),
                lastModified = child.lastModified(),
                localFile = entry,
                permissions = run {
                    val r = if (child.canRead()) "r" else "-"
                    val w = if (child.canWrite()) "w" else "-"
                    val x = if (child.canExecute() || child.isDirectory) "x" else "-"
                    r + w + x
                }
            )
        }
    }

    override fun readBytes(path: String): ByteArray {
        val file = resolve(path)
        if (!file.exists()) throw NoSuchFileException(file)
        if (file.length() > 256L * 1024 * 1024) throw FileReadTooLargeException(256L * 1024 * 1024)
        return file.inputStream().use { it.readBytesBounded(256L * 1024 * 1024) }
    }

    override fun readBytes(path: String, maxBytes: Long): ByteArray {
        val file = resolve(path)
        if (!file.exists()) throw NoSuchFileException(file)
        if (file.length() > maxBytes) throw FileReadTooLargeException(maxBytes)
        return file.inputStream().use { it.readBytesBounded(maxBytes) }
    }

    override fun readHead(path: String, maxBytes: Int): ByteArray {
        require(maxBytes >= 0)
        val file = resolve(path)
        if (!file.exists()) throw NoSuchFileException(file)
        val buffer = ByteArray(maxBytes)
        var total = 0
        file.inputStream().use { input ->
            while (total < maxBytes) {
                val read = input.read(buffer, total, maxBytes - total)
                if (read < 0) break
                if (read == 0) continue
                total += read
            }
        }
        return if (total == maxBytes) buffer else buffer.copyOf(total)
    }

    override fun resolvePath(path: String, followFinalLink: Boolean): String =
        resolve(path, followFinalLink).absolutePath

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> {
        val dir = resolve(path)
        if (!dir.isDirectory) return emptyList()
        val paths = mutableListOf<String>()
        fun visit(directory: File, prefix: String, depth: Int, ancestors: Set<String>) {
            if (depth >= maxDepth) return
            directory.listFiles().orEmpty().forEach { entry ->
                val child = resolveEntry(entry)
                val relative = prefix + entry.name
                if (child.isFile) paths.add(relative)
                if (child.isDirectory && child.canonicalPath !in ancestors) {
                    visit(child, "$relative/", depth + 1, ancestors + child.canonicalPath)
                }
            }
        }
        visit(dir, "", 0, setOf(dir.canonicalPath))
        return paths
    }

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) {
        val file = resolve(path)
        if (file.exists() && !overwrite) throw FileAlreadyExistsException(file)
        writeAtomically(file, bytes, path)
    }

    /**
     * 原子写：同目录临时文件 → 写入 → fsync → 回读长度校验 → 原子替换目标。
     *
     * 为什么不再直接写目标文件：
     * - **读侧一致性**：原地 TRUNC 写会让并发的读者看到半截内容（多会话/编辑器同时读同一文件时是真实现象）；
     * - **失败不留半个文件**：中途失败（ENOSPC、进程被杀）时目标文件保持原内容，而不是半个文件；
     * - 替换本身原子，目标要么是旧内容、要么是新内容，不存在中间态。
     *
     * 保留原有的 fsync + 长度回读校验：`writeText` 只写 page cache，延迟分配下的写回错误
     * （磁盘已满 ENOSPC、存储异常）不会报给调用方，会变成「工具返回 success 但文件没变」。
     * `fd.sync()` 把错误提前成 IOException，让工具报真实失败而不是静默丢掉改动。
     *
     * 临时文件必须与目标**同目录**（同一文件系统）才能原子替换；放系统临时目录会退化成跨设备复制。
     */
    private fun writeAtomically(file: File, bytes: ByteArray, displayPath: String) {
        val parent = file.parentFile
        parent?.mkdirs()

        val tmp = File.createTempFile(TMP_FILE_PREFIX, TMP_FILE_SUFFIX, parent)
        // 本函数所有退出路径都会显式清理或改名，不依赖 JVM 退出时的 deleteOnExit（却会累积路径）。
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val actual = tmp.length()
            if (actual != bytes.size.toLong()) {
                throw IOException("write verification failed: ${file.absolutePath} expected ${bytes.size} bytes, found $actual")
            }
            val wasExecutable = file.canExecute()
            replaceTarget(tmp, file)
            if (wasExecutable) file.setExecutable(true, false)
            FileLogger.i(TAG, "写入: '$displayPath' -> ${file.absolutePath} (${bytes.size} 字节)")
        } finally {
            // 替换成功后 tmp 已不存在，这里是失败路径与异常路径的兜底清理。
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * 用 [tmp] 替换 [file]。真正的替换逻辑在 [moveReplacing] 里，此处只负责提供
     * 文件系统操作与降级日志。
     */
    private fun replaceTarget(tmp: File, file: File) {
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: AtomicMoveNotSupportedException) {
            FileLogger.w(TAG, "文件系统不支持原子替换，退化为删除后改名: ${file.absolutePath}", e)
            moveReplacing(
                exists = { file.exists() },
                delete = { file.delete() },
                move = { from, to -> from.renameTo(to) },
                tmp = tmp,
                target = file
            )
        }
    }

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long {
        val file = resolve(path)
        if (file.exists() && !overwrite) throw FileAlreadyExistsException(file)
        val parent = file.parentFile
        parent?.mkdirs()
        // 与 writeAtomically 一样先写同目录临时文件再原子替换：
        // 中途失败时原目标文件保持不变（旧实现原地 TRUNC，失败还会 delete 原文件导致数据丢失）。
        val tmp = File.createTempFile(TMP_FILE_PREFIX, TMP_FILE_SUFFIX, parent)
        return try {
            var total = 0L
            FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    total += n
                }
                out.flush()
                out.fd.sync()
            }
            val wasExecutable = file.canExecute()
            replaceTarget(tmp, file)
            if (wasExecutable) file.setExecutable(true, false)
            total
        } catch (e: Exception) {
            if (tmp.exists()) tmp.delete()
            throw e
        }
    }

    override fun copyToLocal(path: String): File = resolve(path)

    override fun delete(path: String) {
        val f = resolve(path, followFinalLink = false)
        if (entryExists(f) && !f.delete()) throw IOException("delete failed: $path")
    }

    override fun deleteRecursively(path: String) {
        deleteTree(resolve(path, followFinalLink = false))
    }

    override fun rename(path: String, newPath: String) {
        val source = resolve(path, followFinalLink = false)
        val target = resolve(newPath, followFinalLink = false)
        if (!entryExists(source)) throw NoSuchFileException(source)
        if (entryExists(target)) throw FileAlreadyExistsException(target)
        target.parentFile?.mkdirs()
        if (!source.renameTo(target)) {
            throw IOException("rename failed: ${source.absolutePath} -> ${target.absolutePath}")
        }
    }

    override fun copy(path: String, newPath: String, overwrite: Boolean) {
        val source = resolve(path)
        val target = resolve(newPath, followFinalLink = false)
        if (!source.exists()) throw NoSuchFileException(source)
        val sourcePath = source.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        if (targetPath == sourcePath || (source.isDirectory && targetPath.startsWith(sourcePath))) {
            throw IOException("destination is the source or its descendant: $newPath")
        }
        if (entryExists(target) && !overwrite) throw FileAlreadyExistsException(target)
        target.parentFile?.mkdirs()
        val staging = File(target.parentFile, ".hulicode-copy-" + java.util.UUID.randomUUID())
        try {
            copyNoFollow(source, staging)
            if (entryExists(target)) deleteTree(target)
            if (!staging.renameTo(target)) {
                copyNoFollow(staging, target)
                deleteTree(staging)
            }
        } catch (e: Exception) {
            runCatching { deleteTree(staging) }
            throw e
        }
    }

    private fun copyNoFollow(source: File, target: File) {
        when {
            Files.isSymbolicLink(source.toPath()) ->
                Files.copy(source.toPath(), target.toPath(), LinkOption.NOFOLLOW_LINKS)
            source.isDirectory -> {
                if (!target.mkdirs() && !target.isDirectory) throw IOException("mkdir failed: $target")
                val children = source.listFiles()
                    ?: throw IOException("listFiles failed: ${source.absolutePath}")
                children.forEach { copyNoFollow(it, File(target, it.name)) }
            }
            else -> {
                source.copyTo(target, overwrite = false)
                if (source.canExecute()) target.setExecutable(true, false)
            }
        }
    }

    override fun move(path: String, newPath: String, overwrite: Boolean) {
        val source = resolve(path, followFinalLink = false)
        val target = resolve(newPath, followFinalLink = false)
        if (!entryExists(source)) throw NoSuchFileException(source)
        val sourcePath = source.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        if (targetPath == sourcePath || (source.isDirectory && targetPath.startsWith(sourcePath))) {
            throw IOException("destination is the source or its descendant: $newPath")
        }
        if (entryExists(target) && !overwrite) throw FileAlreadyExistsException(target)
        target.parentFile?.mkdirs()
        val backup = if (entryExists(target)) File(target.parentFile, ".hulicode-move-backup-" + java.util.UUID.randomUUID()) else null
        if (backup != null && !target.renameTo(backup)) throw IOException("cannot stage existing target: $newPath")
        val moved = try {
            source.renameTo(target)
        } catch (e: SecurityException) {
            false
        }
        if (moved) { backup?.let { runCatching { deleteTree(it) } }; return }
        // 跨文件系统移动链接时保留链接文本，不复制或删除它指向的内容。
        try {
            copyNoFollow(source, target)
        } catch (e: Exception) {
            runCatching { deleteTree(target) }
            if (backup != null && entryExists(backup)) backup.renameTo(target)
            throw e
        }
        deleteTree(source)
        backup?.let { runCatching { deleteTree(it) } }
    }

    override fun mkdirs(path: String) {
        val f = resolve(path)
        if (!f.isDirectory && !f.mkdirs() && !f.isDirectory) throw IOException("mkdirs failed: $path")
    }

    override fun parentPath(path: String): String? {
        val parent = pathMapper.toHostFile(path).parentFile ?: return null
        return pathMapper.toContainerPath(parent.absolutePath)
    }

    override fun toDisplayPath(path: String): String {
        return pathMapper.toContainerPath(pathMapper.toHostFile(path).absolutePath)
    }

    private companion object {
        const val TAG = "LocalFileAccess"

        /**
         * 原子写临时文件前缀。带 `.hulicode-` 前缀便于在异常残留时被用户与清理逻辑识别；
         * `File.createTempFile` 要求前缀至少 3 字符。
         */
        const val TMP_FILE_PREFIX = ".hulicode-tmp-"

        /** 临时文件后缀。与 [TMP_FILE_PREFIX] 一起把临时文件与正常文件区分开。 */
        const val TMP_FILE_SUFFIX = ".part"
    }
}

/**
 * 原子替换的**降级路径**：文件系统不支持 `ATOMIC_MOVE` 时，先删目标再改名。
 *
 * 抽成顶层函数并让文件操作以参数传入，是为了让「目标删不掉」与「改名失败」这两条异常路径
 * 能被单测直接覆盖——它们用真实文件系统很难稳定触发（尤其在 Windows 上）。调用方负责日志。
 *
 * 语义要点：
 * - 目标不存在时直接改名，不做多余的删除；
 * - **删不掉目标就抛错，绝不继续改名**：继续改会在目标仍存在时失败，反而把"目标完好"
 *   这个较好的结果弄坏；
 * - 改名失败时把 [tmp] 删掉，不给用户留下垃圾文件。
 *
 * @param exists 目标是否存在
 * @param delete 删除目标，成功返回 true
 * @param move 把 [tmp] 改名到 [target]，成功返回 true
 * @throws IOException 目标删不掉或改名失败
 */
internal fun moveReplacing(
    exists: () -> Boolean,
    delete: () -> Boolean,
    move: (from: File, to: File) -> Boolean,
    tmp: File,
    target: File
) {
    if (exists() && !delete()) {
        tmp.delete()
        throw IOException("atomic replace failed to clear target: ${target.absolutePath}")
    }
    if (!move(tmp, target)) {
        tmp.delete()
        throw IOException("atomic replace failed: ${tmp.absolutePath} -> ${target.absolutePath}")
    }
}
