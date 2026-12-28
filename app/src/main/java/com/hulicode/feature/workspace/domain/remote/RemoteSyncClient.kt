package com.hulicode.feature.workspace.domain.remote

import com.hulicode.feature.execution.domain.RemoteAuth

class RemoteFileRejectedException(message: String) : Exception(message)

interface RemoteSyncClient {
    suspend fun connect(host: String, port: Int, username: String, auth: RemoteAuth)
    suspend fun disconnect()
    suspend fun listFiles(remotePath: String): List<RemoteFileInfo>
    /**
     * 下载到本地并返回实际落盘字节数。实现必须按实际读取计数封顶：
     * 超过 [maxBytes] 立即中止、删除半成品并抛 [SyncLimitExceededException]，
     * 绝不按服务端声明大小记账（恶意服务端可报小吐大填满磁盘）。
     */
    suspend fun downloadFile(
        remotePath: String,
        localPath: String,
        maxBytes: Long = SyncLimits.MAX_FILE_BYTES
    ): Long
    suspend fun uploadFile(localPath: String, remotePath: String)
    suspend fun createDirectory(remotePath: String)
    suspend fun delete(remotePath: String)
    suspend fun isConnected(): Boolean

    /** 原子重连：断开旧连接并重新建立。供同步引擎的探活/失败重连使用，
     *  避免 disconnect 与 connect 之间被其它协程插入到半连接状态上操作。 */
    suspend fun reconnect(host: String, port: Int, username: String, auth: RemoteAuth)

    /** 轻量探活：连接是否仍然可用。默认复用 isConnected 标志，网络协议可覆盖为真实往返（如 SFTP stat / FTP NOOP），
     *  以便发现 TCP 半开等 isConnected 检测不到的断连。 */
    suspend fun ping(): Boolean = isConnected()
}

data class RemoteFileInfo(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val isSymlink: Boolean = false
)


/**
 * 全量同步/递归删除的资源上限：恶意或被攻陷的远程服务端（或本地被预埋的
 * 深目录树）可返回无界条目/超大文件，递归遍历会耗尽内存、磁盘与连接。
 * 超限一律抛错中止本次同步，绝不静默截断后报成功。
 */
internal object SyncLimits {
    const val MAX_DEPTH = 32
    const val MAX_ENTRIES = 100_000

    /** 单目录列表物化上限：超限抛错中止，防恶意服务端无界条目耗内存。 */
    const val MAX_ENTRIES_PER_DIR = 10_000
    const val MAX_FILE_BYTES = 4L * 1024 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024
}

/** 同步资源上限超限：必须中止整次同步，不得当单文件失败继续下载。 */
internal class SyncLimitExceededException(message: String) : java.io.IOException(message)

/** 单目录列表条数封顶（列表已由协议库物化时至少阻断下游递归/内存放大）。 */
internal fun requireListingWithinCap(size: Int, path: String) {
    if (size > SyncLimits.MAX_ENTRIES_PER_DIR) {
        throw SyncLimitExceededException(
            "远程目录条目数 $size 超过单目录上限 ${SyncLimits.MAX_ENTRIES_PER_DIR}，已中止: $path"
        )
    }
}

/**
 * 下载落盘计数封顶流：实际写入超过 [maxBytes] 即抛
 * [SyncLimitExceededException]，且超限字节不落盘。
 */
internal class BoundedDownloadOutputStream(
    private val out: java.io.OutputStream,
    private val maxBytes: Long,
    private val name: String
) : java.io.OutputStream() {
    var bytesWritten: Long = 0
        private set

    private fun account(count: Int) {
        if (count <= 0) return
        if (bytesWritten + count > maxBytes) {
            throw SyncLimitExceededException(
                "下载实际字节数超过上限 $maxBytes 字节，已中止并删除半成品: $name"
            )
        }
        bytesWritten += count
    }

    override fun write(b: Int) {
        account(1)
        out.write(b)
    }

    override fun write(buf: ByteArray, off: Int, len: Int) {
        account(len)
        out.write(buf, off, len)
    }

    override fun flush() = out.flush()
    override fun close() = out.close()
}

/** 一次全量同步的条目/字节预算记账（非线程安全：同步递归为单协程顺序遍历）。 */
internal class SyncBudget(
    private val maxEntries: Int = SyncLimits.MAX_ENTRIES,
    private val maxFileBytes: Long = SyncLimits.MAX_FILE_BYTES,
    private val maxTotalBytes: Long = SyncLimits.MAX_TOTAL_BYTES
) {
    private var entries = 0
    private var totalBytes = 0L

    fun chargeEntry(depth: Int, name: String) {
        if (depth > SyncLimits.MAX_DEPTH) {
            throw SyncLimitExceededException("同步目录深度超过 ${SyncLimits.MAX_DEPTH} 层上限，已中止: $name")
        }
        if (++entries > maxEntries) {
            throw SyncLimitExceededException("同步条目数超过 $maxEntries 上限，已中止")
        }
    }

    fun chargeFile(size: Long, name: String) {
        if (size < 0) return
        if (size > maxFileBytes) {
            throw SyncLimitExceededException("文件大小 $size 超过单文件上限 $maxFileBytes 字节，已中止: $name")
        }
        totalBytes += size
        if (totalBytes > maxTotalBytes) {
            throw SyncLimitExceededException("同步总字节数超过 $maxTotalBytes 上限，已中止")
        }
    }

    /**
     * 下载前按声明大小预检并返回本文件实际可下载的字节额度
     * （单文件上限与总预算剩余取小）。声明大小只作预检、不记账：
     * 恶意服务端报小吐大时由下载流按实际计数封顶到此额度，
     * 下载成功后以 [chargeActualBytes] 按实际字节记账，避免双重计数。
     */
    fun downloadAllowance(declaredSize: Long, name: String): Long {
        if (declaredSize > maxFileBytes) {
            throw SyncLimitExceededException(
                "文件声明大小 $declaredSize 超过单文件上限 $maxFileBytes 字节，已中止: $name"
            )
        }
        val remaining = maxTotalBytes - totalBytes
        if (remaining <= 0) {
            throw SyncLimitExceededException("同步总字节数超过 $maxTotalBytes 上限，已中止")
        }
        if (declaredSize > remaining) {
            throw SyncLimitExceededException("同步总字节数超过 $maxTotalBytes 上限，已中止: $name")
        }
        return minOf(maxFileBytes, remaining)
    }

    /** 下载成功后按实际落盘字节记账（与声明大小无关）。 */
    fun chargeActualBytes(actualBytes: Long, name: String) {
        if (actualBytes < 0 || actualBytes > maxFileBytes) {
            throw SyncLimitExceededException(
                "下载实际字节数 $actualBytes 超过单文件上限 $maxFileBytes 字节，已中止: $name"
            )
        }
        totalBytes += actualBytes
        if (totalBytes > maxTotalBytes) {
            throw SyncLimitExceededException("同步总字节数超过 $maxTotalBytes 上限，已中止")
        }
    }
}

/**
 * 上传源文件快照：以 NOFOLLOW 打开并锁定打开时的大小，流只产出快照大小的
 * 字节。缓解上传 TOCTOU——检查后路径被换成 symlink/外部文件、或文件在
 * 上传途中被追加时，不会把链接目标或新增内容一并传走；途中被截短则抛错，
 * 不把半截文件当成功上传。
 */
internal class LocalUploadSnapshot(val stream: java.io.InputStream, val size: Long) : java.io.Closeable {
    override fun close() = stream.close()
}

internal fun openLocalUpload(file: java.io.File): LocalUploadSnapshot {
    val path = file.toPath()
    val attrs = try {
        java.nio.file.Files.readAttributes(
            path, java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS
        )
    } catch (e: java.io.IOException) {
        throw java.io.FileNotFoundException("Local file missing: ${file.path}")
    }
    if (!attrs.isRegularFile || attrs.isSymbolicLink) {
        throw java.io.FileNotFoundException("Local file missing or symlink: ${file.path}")
    }
    val channel = java.nio.channels.FileChannel.open(
        path, java.nio.file.StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS
    )
    val size = channel.size()
    val raw = java.nio.channels.Channels.newInputStream(channel)
    return LocalUploadSnapshot(BoundedUploadInputStream(raw, size, file.path), size)
}

/** 只读出快照大小字节；底层提前 EOF（文件被截短）抛错而非静默截断。 */
internal class BoundedUploadInputStream(
    private val raw: java.io.InputStream,
    private val size: Long,
    private val name: String
) : java.io.InputStream() {
    private var remaining = size

    override fun read(): Int {
        if (remaining <= 0L) return -1
        val b = raw.read()
        if (b < 0) throw java.io.IOException("上传源文件在读取途中被截短: $name")
        remaining--
        return b
    }

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0L) return -1
        val n = raw.read(buf, off, minOf(len.toLong(), remaining).toInt())
        if (n < 0) throw java.io.IOException("上传源文件在读取途中被截短: $name")
        remaining -= n
        return n
    }

    override fun close() = raw.close()
}
