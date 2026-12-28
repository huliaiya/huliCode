package com.hulicode.feature.workspace.domain.remote.ftp

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.RemoteAuth
import com.hulicode.feature.workspace.domain.remote.RemoteFileInfo
import com.hulicode.feature.workspace.domain.remote.RemoteFileRejectedException
import com.hulicode.feature.workspace.domain.remote.RemoteSyncClient
import com.hulicode.feature.workspace.domain.remote.isSafeRemoteChildName
import com.hulicode.feature.workspace.domain.remote.replaceDownloadedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import org.apache.commons.net.ftp.FTPReply
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Duration

class FtpSyncClient : RemoteSyncClient {

    companion object {
        private const val TAG = "FtpSyncClient"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val CONTROL_READ_TIMEOUT_MS = 15_000
        private const val DATA_TIMEOUT_MS = 30_000
        // 内置 FTP 服务器实测空闲 ~30s 即关控制连接，保活间隔必须显著小于它。
        private const val CONTROL_KEEPALIVE_SECONDS = 15L
        private const val CONTROL_KEEPALIVE_REPLY_SECONDS = 10L
    }

    private var ftpClient: FTPClient = FTPClient()

    /** FTPClient 非线程安全：同一实例上的并发命令会让控制连接回复串台，故所有操作串行化。 */
    private val mutex = Mutex()
    private var isConnected = false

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
        if (auth !is RemoteAuth.Password) {
            throw IllegalArgumentException("FTP only supports Password authentication")
        }
        // 明文 FTP 会把口令与文件内容裸奔在网络上：优先显式 FTPS
        // （AUTH TLS + PROT P 数据通道加密）；服务器不支持 TLS 时仅允许
        // 回环/局域网地址明文回落，公网地址直接拒绝并提示改用 SFTP/FTPS。
        val tlsClient = FTPSClient(false)
        // commons-net 默认信任管理器可能全接受：显式用系统 CA 校验证书链，
        // 防中间人拿自签假 FTPS 骗口令（主机名校验 commons-net 未提供
        // 稳定 API，残留见回报）。
        tlsClient.setTrustManager(TrustManagerUtils.getValidateServerCertificateTrustManager())
        configureClient(tlsClient)
        var tlsEstablished = false
        try {
            tlsClient.connect(host, port)
            if (FTPReply.isPositiveCompletion(tlsClient.replyCode) &&
                runCatching { tlsClient.execAUTH("TLS") }.getOrDefault(false)
            ) {
                // 数据通道必须 PROT P 加密；任一步失败都不算 TLS 建立，
                // 绝不带着明文数据通道继续登录传文件。
                tlsEstablished = tlsClient.execPBSZ(0) && tlsClient.execPROT("P")
            }
        } catch (e: Exception) {
            runCatching { tlsClient.disconnect() }
            if (!isPrivateOrLoopbackHost(host)) throw e
        }
        ftpClient = if (tlsEstablished) {
            tlsClient
        } else {
            runCatching { tlsClient.disconnect() }
            if (!isPrivateOrLoopbackHost(host)) {
                throw IllegalStateException(
                    "服务器不支持 FTPS 加密，拒绝向公网地址明文发送 FTP 口令；请改用 SFTP 或启用 FTPS"
                )
            }
            FileLogger.w(TAG, "FTP 服务器不支持 FTPS，局域网地址明文回落: $host")
            FTPClient().also { plain ->
                configureClient(plain)
                plain.connect(host, port)
            }
        }
        val reply = ftpClient.replyCode
        if (!FTPReply.isPositiveCompletion(reply)) {
            ftpClient.disconnect()
            throw IllegalStateException("FTP server refused connection.")
        }
        if (!ftpClient.login(username, auth.password)) {
            ftpClient.disconnect()
            throw IllegalStateException("FTP login failed")
        }
        ftpClient.enterLocalPassiveMode()
        ftpClient.setFileType(FTP.BINARY_FILE_TYPE)
        FileLogger.i(TAG, "FTP 控制通道编码=${ftpClient.controlEncoding}, UTF8 特性=${ftpClient.hasFeature("UTF8")}, TLS=$tlsEstablished")
        isConnected = true
    }

    private fun configureClient(client: FTPClient) {
        // 编码须在 connect 前设置：影响控制命令与路径的编解码（非 ASCII 路径）。
        client.setControlEncoding(StandardCharsets.UTF_8.name())
        client.setAutodetectUTF8(true)
        client.setConnectTimeout(CONNECT_TIMEOUT_MS)
        client.setDefaultTimeout(CONTROL_READ_TIMEOUT_MS)
        client.setDataTimeout(Duration.ofMillis(DATA_TIMEOUT_MS.toLong()))
        // 传输期间数据连接忙、控制连接空闲，靠 NOOP 保活，避免被服务器/路由器按 idle 断开。
        client.setControlKeepAliveTimeout(Duration.ofSeconds(CONTROL_KEEPALIVE_SECONDS))
        client.setControlKeepAliveReplyTimeout(Duration.ofSeconds(CONTROL_KEEPALIVE_REPLY_SECONDS))
    }

    private fun doDisconnect() {
        if (ftpClient.isConnected) {
            // 连接可能已半开，logout/disconnect 本身也可能失败，忽略后继续。
            runCatching { ftpClient.logout() }
            runCatching { ftpClient.disconnect() }
        }
        isConnected = false
    }

    override suspend fun listFiles(remotePath: String): List<RemoteFileInfo> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val files = ftpClient.listFiles(remotePath) ?: emptyArray()
                files.map {
                    RemoteFileInfo(
                        name = it.name,
                        isDirectory = it.isDirectory,
                        size = it.size,
                        lastModified = it.timestamp.timeInMillis, isSymlink = it.isSymbolicLink
                    )
                }
            }
        }

    override suspend fun downloadFile(remotePath: String, localPath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val localFile = File(localPath)
                localFile.parentFile?.mkdirs()
                // 先下载到临时文件，成功后再替换目标：失败不会先截断/清空已有本地文件。
                if (java.nio.file.Files.isSymbolicLink(localFile.toPath())) throw IOException("Refusing to overwrite symlink: $localPath")
                val parent = localFile.parentFile ?: throw IOException("No parent: $localPath"); parent.mkdirs()
                val tmp = File.createTempFile(".hulicode-", ".part", parent)
                try {
                    FileOutputStream(tmp).use { fos ->
                        val success = ftpClient.retrieveFile(remotePath, fos)
                        if (!success) {
                            val detail = "FTP 下载失败: $remotePath, reply=${ftpClient.replyCode} ${ftpClient.replyString.trim()}"
                            if (FTPReply.isNegativePermanent(ftpClient.replyCode)) throw RemoteFileRejectedException(detail)
                            throw IOException(detail)
                        }
                    }
                    replaceDownloadedFile(tmp, localFile)
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
            }
        }

    override suspend fun uploadFile(localPath: String, remotePath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val localFile = File(localPath)
                if (!localFile.isFile || java.nio.file.Files.isSymbolicLink(localFile.toPath())) throw java.io.FileNotFoundException("Local file missing or symlink: $localPath")

                val remoteDir = remotePath.substringBeforeLast("/", "")
                if (remoteDir.isNotEmpty() && remoteDir != remotePath) {
                    makeDirectories(remoteDir)
                }

                FileInputStream(localFile).use { fis ->
                    val success = ftpClient.storeFile(remotePath, fis)
                    if (!success) {
                        val detail = "FTP 上传失败: $remotePath, reply=${ftpClient.replyCode} ${ftpClient.replyString.trim()}"
                        if (FTPReply.isNegativePermanent(ftpClient.replyCode)) throw RemoteFileRejectedException(detail)
                        throw IOException(detail)
                    }
                }
            }
        }

    override suspend fun createDirectory(remotePath: String) =
        withContext(Dispatchers.IO) { mutex.withLock { makeDirectories(remotePath) } }

    /** 逐级建目录（FTP 的 MKD 只建一级），已存在导致的失败忽略。 */
    private fun makeDirectories(path: String) {
        val absolute = path.startsWith("/")
        var current = ""
        for (part in path.split('/').filter { it.isNotEmpty() }) {
            current = when {
                current.isEmpty() -> if (absolute) "/$part" else part
                else -> "$current/$part"
            }
            runCatching { ftpClient.makeDirectory(current) }
        }
    }

    override suspend fun delete(remotePath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                // 递归删除目录树（与 SFTP 口径一致）；子项名单段校验，
                // 服务端返回 ../ 形态名称时拒绝，防越出挂载目录误删。
                fun rmTree(path: String) {
                    val children = ftpClient.listFiles(path) ?: emptyArray()
                    for (child in children) {
                        if (child.name == "." || child.name == "..") continue
                        if (!isSafeRemoteChildName(child.name)) {
                            throw IOException("Refusing to delete unsafe remote entry name: ${child.name}")
                        }
                        val cp = "$path/${child.name}"
                        if (child.isDirectory) rmTree(cp)
                        else if (!ftpClient.deleteFile(cp)) {
                            throw IOException("FTP delete failed: $cp reply=${ftpClient.replyCode}")
                        }
                    }
                    if (!ftpClient.removeDirectory(path)) {
                        throw IOException("FTP delete failed: $path reply=${ftpClient.replyCode}")
                    }
                }
                if (ftpClient.deleteFile(remotePath)) return@withLock
                // 文件删除失败可能是目录，也可能是真失败/不存在：以父目录
                // 列表核实目标是否还在，不再用「列目标为空」判假成功
                // （权限错误时列表同样为空，曾误报删除成功）。
                val parent = remotePath.substringBeforeLast('/', "")
                val name = remotePath.substringAfterLast('/')
                val siblings = runCatching {
                    ftpClient.listFiles(parent.ifBlank { "." })?.toList()
                }.getOrNull()
                val entry = siblings?.firstOrNull { it.name == name }
                when {
                    entry == null && siblings != null -> Unit // 已不存在，视为删除完成
                    entry != null && entry.isDirectory -> rmTree(remotePath)
                    else -> throw IOException(
                        "FTP delete failed: $remotePath reply=${ftpClient.replyCode}"
                    )
                }
            }
        }

    override suspend fun isConnected(): Boolean = isConnected && ftpClient.isConnected

    override suspend fun ping(): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!ftpClient.isConnected) {
                    FileLogger.w(TAG, "FTP 探活: ftpClient.isConnected=false")
                    return@withLock false
                }
                try {
                    val ok = ftpClient.sendNoOp()
                    if (!ok) FileLogger.w(TAG, "FTP 探活 NOOP 未获成功回复: reply=${ftpClient.replyCode}")
                    ok
                } catch (e: IOException) {
                    FileLogger.w(TAG, "FTP 探活失败: ${e.javaClass.simpleName}: ${e.message}")
                    false
                }
            }
        }
}


/**
 * 主机是否为回环/局域网地址（明文 FTP 回落的唯一允许范围）。
 * 只认字面 IP 与 localhost/*.local；公网域名即使解析到内网也不放行
 * （DNS 可被劫持指向任意地址时明文口令仍会外发）。
 */
internal fun isPrivateOrLoopbackHost(host: String): Boolean {
    val h = host.trim().lowercase().removeSurrounding("[", "]")
    if (h == "localhost" || h.endsWith(".local") || h == "::1") return true
    if (h.startsWith("fe80:") || h.startsWith("fc") && h.contains(':') ||
        h.startsWith("fd") && h.contains(':')
    ) return true
    val parts = h.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    return when {
        octets[0] == 127 -> true
        octets[0] == 10 -> true
        octets[0] == 192 && octets[1] == 168 -> true
        octets[0] == 172 && octets[1] in 16..31 -> true
        octets[0] == 169 && octets[1] == 254 -> true
        else -> false
    }
}
