package com.hulicode.feature.workspace.domain.remote.ftp

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.RemoteAuth
import com.hulicode.feature.workspace.domain.remote.RemoteFileInfo
import com.hulicode.feature.workspace.domain.remote.RemoteFileRejectedException
import com.hulicode.feature.workspace.domain.remote.RemoteSyncClient
import com.hulicode.feature.workspace.domain.remote.BoundedDownloadOutputStream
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
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPFileEntryParser
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.parser.DefaultFTPFileEntryParserFactory
import org.apache.commons.net.ftp.parser.UnixFTPEntryParser
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * FTPS 证书主机名与连接目标不匹配：任意域名有效证书冒充目标服务器。
 * 硬失败，绝不降级明文（哪怕局域网且用户确认过明文）。
 */
class FtpsHostnameMismatchException(host: String, certNames: List<String>) :
    IOException("FTPS 证书主机名不匹配：连接目标 $host，证书仅适用于 ${certNames.ifEmpty { listOf("(无 SAN/CN)") }.joinToString(", ")}；已拒绝连接，未发送口令")

/**
 * 局域网 FTP 服务器不支持 FTPS、需明文降级但用户尚未确认。
 * UI 捕获后弹确认框，用户明确同意并持久化后才允许明文连接。
 */
class FtpPlaintextConfirmationRequiredException(
    val host: String,
    val port: Int,
    val username: String
) : IOException("服务器 $host:$port 不支持 FTPS 加密，明文 FTP 会把账号 $username 的口令与文件内容裸奔在局域网上；请在连接配置页测试连通性并确认明文连接，或改用 SFTP/启用 FTPS")

class FtpSyncClient(
    /** 用户是否已明确确认对该 host:port+账号 明文降级（见 [FtpPlaintextConfirmationStore]）。 */
    private val allowPlaintextLan: Boolean = false
) : RemoteSyncClient {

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
        // （AUTH TLS + PROT P 数据通道加密）。降级口径严格区分：
        // - 只有服务器对 AUTH TLS 给出明确拒绝回复（4xx/5xx、无 TLS
        //   握手发生）才算「不支持 FTPS」，且仅回环/局域网 + 用户已确认
        //   才允许明文；
        // - 证书链校验失败、主机名不匹配、PBSZ/PROT 失败、握手/连接
        //   异常一律硬失败，绝不降级——否则中间人只要破坏 TLS 握手或
        //   递一张坏证书，就能把已确认的局域网连接静默打回明文窃口令。
        val tlsClient = FTPSClient(false)
        // commons-net 默认信任管理器可能全接受：显式用系统 CA 校验证书链；
        // 信任管理器绑定连接目标主机名，控制与数据通道每次握手都验
        // SAN/CN——只验链不验主机名时任意域名的有效证书都能中间人，
        // 只验控制通道时数据通道可被换证劫持窃听/篡改文件。
        val capturing = CapturingTrustManager(
            TrustManagerUtils.getValidateServerCertificateTrustManager(),
            expectedHost = host
        )
        tlsClient.setTrustManager(capturing)
        configureClient(tlsClient)
        var tlsEstablished = false
        var authExplicitlyRefused = false
        try {
            tlsClient.connect(host, port)
            if (!FTPReply.isPositiveCompletion(tlsClient.replyCode)) {
                throw IOException(
                    "FTP 服务器拒绝连接: reply=${tlsClient.replyCode} ${tlsClient.replyString.trim()}"
                )
            }
            val authReply = tlsClient.execAUTH("TLS")
            if (FTPReply.isPositiveCompletion(authReply)) {
                // 握手已完成且链+主机名已在信任管理器内校验；再复核叶子
                // 证书（会话复用等未走 checkServerTrusted 时兜底），必须在
                // PBSZ/PROT 与 login 之前，不匹配硬失败绝不降级。
                val leaf = capturing.leafCertificate
                if (leaf == null || !ftpsCertificateMatchesHost(host, leaf)) {
                    throw FtpsHostnameMismatchException(
                        host, leaf?.let { certificateNames(it) } ?: emptyList()
                    )
                }
                // 数据通道必须 PROT P 加密；PBSZ/PROT 任一步被拒或异常
                // 都硬失败，绝不带着明文数据通道继续、也不降级明文。
                // execPBSZ/execPROT 为 void：被拒时抛 SSLException，
                // 再以 replyCode 复核，双保险硬失败。
                tlsClient.execPBSZ(0)
                if (!FTPReply.isPositiveCompletion(tlsClient.replyCode)) {
                    throw IOException("FTPS PBSZ 被服务器拒绝 (reply=${tlsClient.replyCode})，已拒绝连接，未发送口令")
                }
                tlsClient.execPROT("P")
                if (!FTPReply.isPositiveCompletion(tlsClient.replyCode)) {
                    throw IOException("FTPS PROT P 被服务器拒绝 (reply=${tlsClient.replyCode})，数据通道无法加密，已拒绝连接，未发送口令")
                }
                tlsEstablished = true
            } else {
                // 明确拒绝 AUTH TLS：唯一可考虑明文降级的情形（见上）。
                authExplicitlyRefused = true
                FileLogger.w(TAG, "FTP 服务器明确拒绝 AUTH TLS: reply=$authReply $host:$port")
            }
        } catch (e: Exception) {
            // 校验失败/握手异常/PBSZ/PROT 失败/连接异常：硬失败不降级。
            runCatching { tlsClient.disconnect() }
            throw e
        }
        ftpClient = if (tlsEstablished) {
            tlsClient
        } else {
            check(authExplicitlyRefused) { "FTPS 未建立且非明确拒绝，拒绝降级" }
            runCatching { tlsClient.disconnect() }
            if (!isPrivateOrLoopbackHost(host)) {
                throw IllegalStateException(
                    "服务器不支持 FTPS 加密，拒绝向公网地址明文发送 FTP 口令；请改用 SFTP 或启用 FTPS"
                )
            }
            if (!allowPlaintextLan) {
                throw FtpPlaintextConfirmationRequiredException(host, port, username)
            }
            FileLogger.w(TAG, "FTP 服务器明确拒绝 FTPS，用户已确认局域网明文连接: $host:$port 账号 $username")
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
                listCapped(remotePath).map {
                    RemoteFileInfo(
                        name = it.name,
                        isDirectory = it.isDirectory,
                        size = it.size,
                        lastModified = it.timestamp?.timeInMillis ?: 0L,
                        isSymlink = it.isSymbolicLink
                    )
                }
            }
        }

    /**
     * 流式目录列表：边读边计数，超过单目录上限立即中止（断开连接，
     * 控制通道尚有未读完的 LIST 回复不可复用），不把整个列表先物化
     * 再查上限。commons-net 的 initiateListParsing 默认会把全部原始行
     * 读入内存，故经 [BoundedFtpListParser] 在 readNextEntry 阶段就
     * 封顶行数/总字符数，解析出的条目再分页计数复核精确上限。
     */
    private fun listCapped(remotePath: String): List<FTPFile> {
        val delegate = try {
            DefaultFTPFileEntryParserFactory()
                .createFileEntryParser(ftpClient.systemType)
        } catch (e: Exception) {
            throw IOException("无法确定 FTP 服务器系统类型以解析目录列表: ${e.message}", e)
        }
        BoundedFtpListParser.pending.set(
            BoundedFtpListParser.Pending(
                delegate, SyncLimits.MAX_ENTRIES_PER_DIR, remotePath
            )
        )
        val engine = try {
            ftpClient.initiateListParsing(
                BoundedFtpListParser::class.java.name, remotePath
            )
        } catch (e: SyncLimitExceededException) {
            // 超限中止时数据/控制通道回复未读完，连接不可复用。
            runCatching { ftpClient.disconnect() }
            isConnected = false
            throw e
        } finally {
            BoundedFtpListParser.pending.remove()
        }
        val result = ArrayList<FTPFile>()
        while (engine.hasNext()) {
            for (file in engine.getNext(256)) {
                if (file == null) continue
                if (result.size >= SyncLimits.MAX_ENTRIES_PER_DIR) {
                    throw SyncLimitExceededException(
                        "远程目录条目数超过单目录上限 " +
                            "${SyncLimits.MAX_ENTRIES_PER_DIR}，已中止: $remotePath"
                    )
                }
                result += file
            }
        }
        return result
    }

    override suspend fun downloadFile(remotePath: String, localPath: String, maxBytes: Long): Long =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val cap = minOf(maxBytes, SyncLimits.MAX_FILE_BYTES)
                if (cap < 0) throw SyncLimitExceededException("下载字节上限为负，已中止: $remotePath")
                val localFile = File(localPath)
                localFile.parentFile?.mkdirs()
                // 先下载到临时文件，成功后再替换目标：失败不会先截断/清空已有本地文件。
                if (java.nio.file.Files.isSymbolicLink(localFile.toPath())) throw IOException("Refusing to overwrite symlink: $localPath")
                val parent = localFile.parentFile ?: throw IOException("No parent: $localPath"); parent.mkdirs()
                val tmp = File.createTempFile(".hulicode-", ".part", parent)
                try {
                    var actualBytes = 0L
                    FileOutputStream(tmp).use { fos ->
                        // 按实际写入计数封顶：声明大小报小吐大也填不满磁盘。
                        val bounded = BoundedDownloadOutputStream(fos, cap, remotePath)
                        val success = try {
                            ftpClient.retrieveFile(remotePath, bounded)
                        } catch (e: SyncLimitExceededException) {
                            // 超限立即断开中止传输（控制通道回复已不可信），
                            // 不把剩余数据排空；半成品在外层删除。
                            runCatching { ftpClient.disconnect() }
                            isConnected = false
                            throw e
                        }
                        actualBytes = bounded.bytesWritten
                        if (!success) {
                            val detail = "FTP 下载失败: $remotePath, reply=${ftpClient.replyCode} ${ftpClient.replyString.trim()}"
                            if (FTPReply.isNegativePermanent(ftpClient.replyCode)) throw RemoteFileRejectedException(detail)
                            throw IOException(detail)
                        }
                    }
                    replaceDownloadedFile(tmp, localFile)
                    actualBytes
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
            }
        }

    override suspend fun uploadFile(localPath: String, remotePath: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val remoteDir = remotePath.substringBeforeLast("/", "")
                if (remoteDir.isNotEmpty() && remoteDir != remotePath) {
                    makeDirectories(remoteDir)
                }

                // NOFOLLOW 快照打开：检查后被换成 symlink/途中被追加都传不走
                // 链接目标与新增内容（上传 TOCTOU 缓解，见 openLocalUpload）。
                openLocalUpload(File(localPath)).use { snapshot ->
                    val fis = snapshot.stream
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
                val budget = SyncBudget()
                fun rmTree(path: String, depth: Int) {
                    val children = listCapped(path)
                    for (child in children) {
                        if (child.name == "." || child.name == "..") continue
                        if (!isSafeRemoteChildName(child.name)) {
                            throw IOException("Refusing to delete unsafe remote entry name: ${child.name}")
                        }
                        budget.chargeEntry(depth, child.name)
                        val cp = "$path/${child.name}"
                        if (child.isDirectory) rmTree(cp, depth + 1)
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
                val siblings = try {
                    listCapped(parent.ifBlank { "." })
                } catch (e: SyncLimitExceededException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                val entry = siblings?.firstOrNull { it.name == name }
                when {
                    entry == null && siblings != null -> Unit // 已不存在，视为删除完成
                    entry != null && entry.isDirectory -> rmTree(remotePath, 1)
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
 * 只认字面 IP 与 localhost、.local 后缀；公网域名即使解析到内网也不放行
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

/**
 * 包装系统 CA 信任管理器：链校验照旧，同时捕获叶子证书并校验主机名。
 * [expectedHost] 非空时每次 checkServerTrusted（控制通道与 PROT P 数据
 * 通道握手都会走同一信任管理器）都验 SAN/CN，不匹配抛
 * [CertificateException] 使握手硬失败；数据通道换证劫持同样被拒。
 * TLS 会话复用未触发校验时，身份由原会话绑定，不另行放行新证书。
 */
internal class CapturingTrustManager(
    private val delegate: X509TrustManager,
    private val expectedHost: String? = null
) : X509TrustManager {
    @Volatile
    var leafCertificate: X509Certificate? = null
        private set

    @Throws(CertificateException::class)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        delegate.checkClientTrusted(chain, authType)
    }

    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        delegate.checkServerTrusted(chain, authType)
        val leaf = chain?.firstOrNull()
            ?: throw CertificateException("FTPS 服务器未提供证书链")
        if (expectedHost != null && !ftpsCertificateMatchesHost(expectedHost, leaf)) {
            throw CertificateException(
                "FTPS 证书主机名不匹配：连接目标 $expectedHost，证书仅适用于 " +
                    certificateNames(leaf).ifEmpty { listOf("(无 SAN/CN)") }.joinToString(", ")
            )
        }
        leafCertificate = leaf
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
}

/** 证书上声明的全部名字（dNSName / iPAddress SAN + CN），供报错展示。 */
internal fun certificateNames(cert: X509Certificate): List<String> {
    val names = mutableListOf<String>()
    runCatching { cert.subjectAlternativeNames }.getOrNull()?.forEach { entry ->
        val type = entry.getOrNull(0) as? Int
        val value = entry.getOrNull(1) as? String
        if ((type == 2 || type == 7) && !value.isNullOrBlank()) names += value
    }
    commonNameOf(cert)?.let { names += it }
    return names.distinct()
}

internal fun ftpsCertificateMatchesHost(host: String, cert: X509Certificate): Boolean {
    val dnsSans = mutableListOf<String>()
    val ipSans = mutableListOf<String>()
    runCatching { cert.subjectAlternativeNames }.getOrNull()?.forEach { entry ->
        val type = entry.getOrNull(0) as? Int
        val value = entry.getOrNull(1) as? String ?: return@forEach
        when (type) {
            2 -> dnsSans += value
            7 -> ipSans += value
        }
    }
    return ftpsHostnameMatches(host, dnsSans, ipSans, commonNameOf(cert))
}

private fun commonNameOf(cert: X509Certificate): String? {
    // RFC2253 形态 CN=...,O=...；CN 内转义逗号极罕见，按未转义逗号切分足够。
    val dn = runCatching { cert.subjectX500Principal.getName("RFC2253") }.getOrNull() ?: return null
    return dn.split(Regex("(?<!\\\\),")).firstNotNullOfOrNull { part ->
        val trimmed = part.trim()
        if (trimmed.startsWith("CN=", ignoreCase = true)) {
            trimmed.substring(3).replace("\\,", ",").trim().takeIf { it.isNotEmpty() }
        } else null
    }
}

/**
 * FTPS 主机名校验（RFC 6125 口径）：
 * - 目标是 IP 字面量时只认 iPAddress SAN 精确匹配（IPv6 做规范化比较）；
 * - 目标是域名时认 dNSName SAN 精确或单层通配（*.example.com 只匹配一层）；
 * - 证书无任何 SAN（dNSName 与 iPAddress 皆无）时才回退 CN 且只认
 *   精确匹配（通配 CN 不认），有 SAN 时 CN 不算数；通配 SAN 的后缀
 *   至少两段（*.local 这类过宽通配不认）。
 */
internal fun ftpsHostnameMatches(
    host: String,
    dnsSans: List<String>,
    ipSans: List<String>,
    commonName: String?
): Boolean {
    val target = host.trim().lowercase().removeSurrounding("[", "]").removeSuffix(".")
    if (target.isEmpty()) return false
    if (isIpLiteral(target)) {
        val normalized = normalizeIp(target) ?: return false
        return ipSans.any { normalizeIp(it.trim().lowercase().removeSurrounding("[", "]")) == normalized }
    }
    if (dnsSans.isEmpty()) {
        // CN 回退收窄：无任何 SAN 才看 CN、只认精确名、通配 CN 拒绝。
        if (ipSans.isNotEmpty()) return false
        val cn = commonName?.trim()?.lowercase()?.removeSuffix(".") ?: return false
        return cn.isNotEmpty() && !cn.contains('*') && cn == target
    }
    return dnsSans.any { raw ->
        val pattern = raw.trim().lowercase().removeSuffix(".")
        when {
            pattern.isEmpty() -> false
            pattern.startsWith("*.") -> {
                val suffix = pattern.substring(1) // ".example.com"
                // 后缀至少两段域名，拒绝 *.local / *.com 过宽通配。
                suffix.removePrefix(".").contains('.') &&
                    target.endsWith(suffix) &&
                    target.removeSuffix(suffix).let { it.isNotEmpty() && !it.contains('.') }
            }
            pattern.contains('*') -> false
            else -> pattern == target
        }
    }
}

private fun isIpLiteral(host: String): Boolean {
    if (host.contains(':')) return true
    val parts = host.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() && part.all { it.isDigit() } && (part.toIntOrNull() ?: 256) in 0..255
    }
}

private fun normalizeIp(ip: String): String? = runCatching {
    // 只对字面量解析，不触发 DNS：InetAddress 对 IP 字面量不查 DNS。
    if (!isIpLiteral(ip)) null else java.net.InetAddress.getByName(ip).hostAddress?.lowercase()
}.getOrNull()

/**
 * 目录列表限流解析器：包装系统类型自动探测出的真实解析器，在
 * commons-net 读取原始列表行阶段（readNextEntry）就边读边计数，
 * 行数/单行长度/总字符数超限立即抛 [SyncLimitExceededException]
 * 中止读取，不让恶意服务器用无界列表行耗尽内存。
 *
 * commons-net 只能按类名反射实例化解析器（initiateListParsing 的
 * parserKey），故本类必须 public 且有 public 无参构造，真实解析器
 * 与上限经 [pending] 在同一线程同步传入（initiateListParsing 在
 * 调用线程内同步读完列表，调用方持有连接互斥锁）。R8 keep 规则
 * 见 app/proguard-rules.pro，改类名/包名须同步更新。
 */
class BoundedFtpListParser : FTPFileEntryParser {

    class Pending(
        val delegate: FTPFileEntryParser,
        val maxEntries: Int,
        val path: String
    )

    companion object {
        internal val pending = ThreadLocal<Pending>()
        /** 原始行数在条目上限之外的余量（total 行、表头、. / .. 等）。 */
        private const val RAW_LINE_SLACK = 256
        private const val MAX_LINE_CHARS = 8192
        private const val MAX_CHARS_PER_ENTRY = 1024L
    }

    private val delegate: FTPFileEntryParser
    private val maxRawLines: Int
    private val maxTotalChars: Long
    private val path: String
    private var rawLines = 0
    private var totalChars = 0L
    private var wrappedFor: BufferedReader? = null
    private var wrapped: BufferedReader? = null

    init {
        val p = pending.get()
        delegate = p?.delegate ?: UnixFTPEntryParser()
        val maxEntries = p?.maxEntries ?: SyncLimits.MAX_ENTRIES_PER_DIR
        maxRawLines = maxEntries + RAW_LINE_SLACK
        maxTotalChars = (maxEntries + RAW_LINE_SLACK) * MAX_CHARS_PER_ENTRY
        path = p?.path ?: ""
    }

    override fun parseFTPEntry(listEntry: String?): FTPFile? =
        delegate.parseFTPEntry(listEntry)

    override fun preParse(original: MutableList<String>?): MutableList<String>? =
        delegate.preParse(original)

    override fun readNextEntry(reader: BufferedReader?): String? {
        val source = reader ?: return null
        // 同一 reader 复用同一包装，避免重复包装丢弃已缓冲字符。
        val bounded = if (wrappedFor === source) {
            wrapped!!
        } else {
            BoundedLineReader(source).also {
                wrappedFor = source
                wrapped = it
            }
        }
        val entry = delegate.readNextEntry(bounded)
        if (entry != null && ++rawLines > maxRawLines) {
            throw SyncLimitExceededException(
                "远程目录条目数超过单目录上限，已中止读取列表: $path"
            )
        }
        return entry
    }

    /**
     * 逐行限长读取：单行与总字符数封顶，超限抛错中止。readLine
     * 自行逐字组装（底层 reader 自带缓冲），不让无换行的超长行
     * 先整行物化进内存才发现超限。
     */
    private inner class BoundedLineReader(
        private val source: BufferedReader
    ) : BufferedReader(source) {
        // read/readLine 都直达 source 并计数，避免混用时 BufferedReader
        // 内部缓冲与直读 source 之间丢字/乱序。
        override fun read(): Int {
            val c = source.read()
            if (c >= 0 && ++totalChars > maxTotalChars) {
                throw SyncLimitExceededException(
                    "远程目录列表字节数超过上限，已中止读取列表: $path"
                )
            }
            return c
        }

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            val n = source.read(cbuf, off, len)
            if (n > 0) {
                totalChars += n
                if (totalChars > maxTotalChars) {
                    throw SyncLimitExceededException(
                        "远程目录列表字节数超过上限，已中止读取列表: $path"
                    )
                }
            }
            return n
        }

        override fun readLine(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = source.read()
                if (c < 0) {
                    return if (sb.isEmpty()) null else finish(sb)
                }
                if (++totalChars > maxTotalChars) {
                    throw SyncLimitExceededException(
                        "远程目录列表字节数超过上限，已中止读取列表: $path"
                    )
                }
                when (c.toChar()) {
                    '\n' -> return finish(sb)
                    '\r' -> Unit // 与 BufferedReader 一致吞掉行尾 CR
                    else -> {
                        sb.append(c.toChar())
                        if (sb.length > MAX_LINE_CHARS) {
                            throw SyncLimitExceededException(
                                "远程目录列表单行超过 $MAX_LINE_CHARS 字符上限，" +
                                    "已中止读取列表: $path"
                            )
                        }
                    }
                }
            }
        }

        private fun finish(sb: StringBuilder): String = sb.toString()
    }
}
