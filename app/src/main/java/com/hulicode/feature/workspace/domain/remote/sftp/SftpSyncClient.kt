package com.hulicode.feature.workspace.domain.remote.sftp

import com.hulicode.feature.execution.domain.SshHostKeyVerifier
import com.hulicode.feature.execution.domain.SshPrivateKeyStore
import com.hulicode.feature.execution.domain.RemoteAuth
import com.hulicode.feature.workspace.domain.remote.RemoteFileInfo
import com.hulicode.feature.workspace.domain.remote.RemoteSyncClient
import com.hulicode.feature.workspace.domain.remote.SyncBudget
import com.hulicode.feature.workspace.domain.remote.SyncLimitExceededException
import com.hulicode.feature.workspace.domain.remote.SyncLimits
import com.hulicode.feature.workspace.domain.remote.isSafeRemoteChildName
import com.hulicode.feature.workspace.domain.remote.openLocalUpload
import com.hulicode.feature.workspace.domain.remote.replaceDownloadedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.userauth.method.AuthNone
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteResourceFilter
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.File
import java.util.EnumSet

class SftpSyncClient(
    private val hostKeyVerifier: SshHostKeyVerifier,
    private val privateKeyStore: SshPrivateKeyStore
) : RemoteSyncClient {

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 15_000
    }

    /** 同一 SFTP 会话上的并发请求会让请求/响应错配，故所有操作串行化。 */
    private val mutex = Mutex()
    private var sshClient: SSHClient? = null
    private var sftpClient: SFTPClient? = null

    override suspend fun connect(host: String, port: Int, username: String, auth: RemoteAuth) =
        withContext(Dispatchers.IO) { mutex.withLock { doConnect(host, port, username, auth) } }

    override suspend fun disconnect() =
        withContext(Dispatchers.IO) { mutex.withLock { doDisconnect() } }

    override suspend fun reconnect(host: String, port: Int, username: String, auth: RemoteAuth) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                doDisconnect()
                doConnect(host, port, username, auth)
            }
        }

    private fun doConnect(host: String, port: Int, username: String, auth: RemoteAuth) {
        val client = SSHClient()
        try {
            client.setConnectTimeout(CONNECT_TIMEOUT_MS)
            client.setTimeout(READ_TIMEOUT_MS)
            client.addHostKeyVerifier(hostKeyVerifier)
            client.connect(host, port)
            when (auth) {
                is RemoteAuth.Password -> client.authPassword(username, auth.password)
                is RemoteAuth.PrivateKey -> {
                    val pem = auth.pemContent?.takeIf { it.isNotBlank() } ?: privateKeyStore.readPem(auth.privateKeyPath)
                    val passwordFinder = auth.passphrase?.let { PasswordUtils.createOneOff(it.toCharArray()) }
                    client.authPublickey(username, client.loadKeys(pem, null, passwordFinder))
                }
                is RemoteAuth.None -> client.auth(auth.token.ifBlank { username }, AuthNone())
            }
            sftpClient = client.newSFTPClient()
            sshClient = client
        } catch (e: Exception) {
            // 认证/建 SFTP 通道失败时已建立的 SSH 连接必须关闭，避免泄漏连接与线程
            runCatching { client.disconnect() }
            sftpClient = null
            sshClient = null
            throw e
        }
    }

    private fun doDisconnect() {
        runCatching { sftpClient?.close() }
        runCatching { sshClient?.disconnect() }
        sftpClient = null
        sshClient = null
    }

    override suspend fun listFiles(remotePath: String): List<RemoteFileInfo> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val sftp = sftpClient ?: throw IllegalStateException("SFTP Client is not connected")
                val entries = listCapped(sftp, remotePath)
                entries.map {
                    RemoteFileInfo(
                        name = it.name,
                        isDirectory = it.attributes.type == FileMode.Type.DIRECTORY,
                        size = it.attributes.size,
                        lastModified = it.attributes.mtime * 1000L, isSymlink = it.attributes.type == FileMode.Type.SYMLINK
                    )
                }
            }
        }

    /**
     * 流式目录列表：sshj 按 readdir 批次回调 filter，边扫边计数，
     * 超过单目录上限立即抛错中止扫描，不把整个目录先物化再查上限
     * （单批条目数由服务端决定，属协议批次粒度内的残留物化）。
     */
    private fun listCapped(sftp: SFTPClient, remotePath: String): List<RemoteResourceInfo> {
        var count = 0
        return sftp.ls(remotePath, RemoteResourceFilter {
            if (++count > SyncLimits.MAX_ENTRIES_PER_DIR) {
                throw SyncLimitExceededException(
                    "远程目录条目数超过单目录上限 " +
                        "${SyncLimits.MAX_ENTRIES_PER_DIR}，已中止: $remotePath"
                )
            }
            true
        })
    }

    override suspend fun downloadFile(remotePath: String, localPath: String, maxBytes: Long): Long =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val cap = minOf(maxBytes, SyncLimits.MAX_FILE_BYTES)
                if (cap < 0) throw SyncLimitExceededException("下载字节上限为负，已中止: $remotePath")
                val sftp = sftpClient ?: throw IllegalStateException("SFTP Client is not connected")
                val target = File(localPath)
                if (java.nio.file.Files.isSymbolicLink(target.toPath())) throw java.io.IOException("Refusing to overwrite symlink: $localPath")
                val parent = target.parentFile ?: throw java.io.IOException("No parent: $localPath")
                parent.mkdirs()
                val tmp = File.createTempFile(".hulicode-", ".part", parent)
                try {
                    // 流式按实际读取计数封顶（不用 sftp.get 整文件落盘）：
                    // 声明大小报小吐大时超限即中止、删半成品。
                    var total = 0L
                    sftp.open(remotePath).use { rf ->
                        java.io.FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(32 * 1024)
                            var offset = 0L
                            while (true) {
                                val n = rf.read(offset, buf, 0, buf.size)
                                if (n < 0) break
                                if (n == 0) continue
                                if (total + n > cap) {
                                    throw SyncLimitExceededException(
                                        "下载实际字节数超过上限 $cap 字节，已中止并删除半成品: $remotePath"
                                    )
                                }
                                out.write(buf, 0, n)
                                total += n
                                offset += n
                            }
                        }
                    }
                    replaceDownloadedFile(tmp, target)
                    total
                } catch (e: Exception) { tmp.delete(); throw e }
            }
        }

    override suspend fun uploadFile(localPath: String, remotePath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val sftp = sftpClient ?: throw IllegalStateException("SFTP Client is not connected")
                // NOFOLLOW 快照流式上传（不再 sftp.put 按路径重开）：检查后被
                // 换成 symlink/途中被追加都传不走链接目标与新增内容（TOCTOU）。
                val remoteDir = remotePath.substringBeforeLast("/", "")
                if (remoteDir.isNotEmpty() && remoteDir != remotePath) {
                    runCatching { sftp.mkdirs(remoteDir) }
                }
                openLocalUpload(File(localPath)).use { snapshot ->
                    sftp.open(
                        remotePath,
                        EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
                    ).use { rf ->
                        val buf = ByteArray(32 * 1024)
                        var offset = 0L
                        while (true) {
                            val n = snapshot.stream.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            rf.write(offset, buf, 0, n)
                            offset += n
                        }
                    }
                }
            }
        }

    override suspend fun createDirectory(remotePath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val sftp = sftpClient ?: throw IllegalStateException("SFTP Client is not connected")
                sftp.mkdirs(remotePath)
            }
        }

    override suspend fun delete(remotePath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val sftp = sftpClient ?: throw IllegalStateException("SFTP Client is not connected")
                val attrs = sftp.statExistence(remotePath)
                if (attrs != null) {
                    if (attrs.type == FileMode.Type.DIRECTORY) {
                        val budget = SyncBudget()
                        fun rmTree(path: String, depth: Int) {
                            val children = listCapped(sftp, path)
                            for (child in children) {
                                if (child.name == "." || child.name == "..") continue
                                // 服务端返回的名称必须单段校验：含 ../ 或绝对
                                // 路径的名称拼下去会越出挂载目录删远程其它路径。
                                if (!isSafeRemoteChildName(child.name)) {
                                    throw java.io.IOException(
                                        "Refusing to delete unsafe remote entry name: ${child.name}"
                                    )
                                }
                                budget.chargeEntry(depth, child.name)
                                val cp = "$path/${child.name}"
                                if (child.attributes.type == FileMode.Type.DIRECTORY) rmTree(cp, depth + 1) else sftp.rm(cp)
                            }
                            sftp.rmdir(path)
                        }
                        rmTree(remotePath, 1)
                    } else {
                        sftp.rm(remotePath)
                    }
                }
            }
        }

    override suspend fun isConnected(): Boolean =
        sshClient?.isConnected == true && sshClient?.isAuthenticated == true

    override suspend fun ping(): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val ssh = sshClient ?: return@withLock false
                val sftp = sftpClient ?: return@withLock false
                if (!ssh.isConnected || !ssh.isAuthenticated) return@withLock false
                try {
                    // 任何 SFTP 协议响应（含"路径不存在"等业务错误）都证明连接活着；仅传输/socket 异常才判断开
                    sftp.stat(".")
                    true
                } catch (e: SFTPException) {
                    true
                } catch (e: Exception) {
                    false
                }
            }
        }
}
