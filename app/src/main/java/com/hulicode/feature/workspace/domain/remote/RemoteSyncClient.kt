package com.hulicode.feature.workspace.domain.remote

import com.hulicode.feature.execution.domain.RemoteAuth

class RemoteFileRejectedException(message: String) : Exception(message)

interface RemoteSyncClient {
    suspend fun connect(host: String, port: Int, username: String, auth: RemoteAuth)
    suspend fun disconnect()
    suspend fun listFiles(remotePath: String): List<RemoteFileInfo>
    suspend fun downloadFile(remotePath: String, localPath: String)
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
    const val MAX_FILE_BYTES = 4L * 1024 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024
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
            throw java.io.IOException("同步目录深度超过 ${SyncLimits.MAX_DEPTH} 层上限，已中止: $name")
        }
        if (++entries > maxEntries) {
            throw java.io.IOException("同步条目数超过 $maxEntries 上限，已中止")
        }
    }

    fun chargeFile(size: Long, name: String) {
        // size < 0 表示服务端未报告大小（FTP 常见）：不按 0 误杀，
        // 条目/深度上限仍生效，总字节记账对此类文件不完整（残留）。
        if (size < 0) return
        if (size > maxFileBytes) {
            throw java.io.IOException("文件大小 $size 超过单文件上限 $maxFileBytes 字节，已中止: $name")
        }
        totalBytes += size
        if (totalBytes > maxTotalBytes) {
            throw java.io.IOException("同步总字节数超过 $maxTotalBytes 上限，已中止")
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
