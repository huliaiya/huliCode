package com.hulicode.feature.backup.data.remote

import com.hulicode.feature.backup.domain.remote.BackupRemoteStorage
import com.hulicode.feature.backup.domain.remote.BackupTarget
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.remote.RemoteBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * WebDAV 备份存储：PUT 上传、GET 下载、DELETE 删除、PROPFIND(Depth:1) 列目录，Basic 认证。
 *
 * [BackupTarget.endpoint] 是基础 URL（可含路径），[BackupTarget.basePath] 是远端子目录。
 */
class WebDavBackupStorage(
    baseClient: OkHttpClient,
    private val target: BackupTarget
) : BackupRemoteStorage {

    // 禁止重定向：https->http 降级会明文外发 Basic 密码/签名头与备份内容，
    // 跨主机重定向也会把凭据带到第三方。3xx 一律按失败处理。
    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val baseUrl: String = target.endpoint.trim().trimEnd('/')
    private val dir: String = target.basePath.trim().trim('/', ' ')
    private val auth: String = Credentials.basic(target.username, target.password)

    init {
        require(BackupSecurity.isValidRemoteBasePath(target.basePath)) {
            "backup_endpoint_invalid"
        }
        // Basic 密码与备份内容不得明文传输：http 一律拒绝（本机回环除外）。
        when (BackupSecurity.validateRemoteEndpoint(baseUrl)) {
            "https_required" -> throw IllegalArgumentException("backup_webdav_https_required")
            "invalid" -> throw IllegalArgumentException("backup_endpoint_invalid")
        }
    }

    private fun encodeSegment(segment: String): String =
        java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private fun dirPath(): String =
        dir.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/") { encodeSegment(it) }

    private fun objectUrl(name: String): String {
        require(BackupSecurity.isValidRemoteObjectName(name)) { "invalid remote object name" }
        val d = dirPath()
        return if (d.isEmpty()) "$baseUrl/${encodeSegment(name)}" else "$baseUrl/$d/${encodeSegment(name)}"
    }

    private fun dirUrl(): String {
        val d = dirPath()
        return if (d.isEmpty()) "$baseUrl/" else "$baseUrl/$d/"
    }

    private fun Request.Builder.auth(): Request.Builder = header("Authorization", auth)

    override suspend fun testConnection(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // Depth:0 仅探测目标目录本身是否存在且可访问
            val request = Request.Builder()
                .url(dirUrl())
                .auth()
                .header("Depth", "0")
                .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 207) {
                    error("WebDAV 连接失败：HTTP ${response.code}")
                }
            }
            Unit
        }
    }

    override suspend fun upload(name: String, source: File): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(objectUrl(name))
                .auth()
                .put(source.asRequestBody(OCTET_STREAM))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("上传失败：HTTP ${response.code}")
            }
            val headReq = Request.Builder().url(objectUrl(name)).auth().head().build()
            client.newCall(headReq).execute().use { response ->
                if (!response.isSuccessful) error("上传校验失败：HTTP ${response.code}")
                val len = response.header("Content-Length")?.toLongOrNull()
                if (len != null && len != source.length()) error("上传校验失败：大小不一致")
            }
            Unit
        }
    }

    override suspend fun list(): Result<List<RemoteBackup>> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(dirUrl())
                .auth()
                .header("Depth", "1")
                .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
                .build()
            val body = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 207) {
                    error("读取远端备份列表失败：HTTP ${response.code}")
                }
                response.body?.byteStream()?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > 8L * 1024 * 1024) error("远端备份列表过大")
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                } ?: ByteArray(0)
            }
            parseMultiStatus(body)
                .filter { it.name.endsWith(SUFFIX) }
                .sortedByDescending { it.lastModified }
        }
    }

    override suspend fun download(name: String, target: File): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(objectUrl(name)).auth().get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("下载失败：HTTP ${response.code}")
                val body = response.body ?: error("下载失败：响应为空")
                target.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > BackupSecurity.MAX_PREPARED_BYTES) error("远端备份文件过大")
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            Unit
        }
    }

    override suspend fun delete(name: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(objectUrl(name)).auth().delete().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("删除失败：HTTP ${response.code}")
            }
            Unit
        }
    }

    /** 解析 207 Multi-Status，取每个非集合资源的文件名、大小与修改时间。 */
    private fun parseMultiStatus(xml: ByteArray): List<RemoteBackup> {
        val parser = android.util.Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(xml.inputStream(), null)

        val result = mutableListOf<RemoteBackup>()
        var href: String? = null
        var length: Long? = null
        var modified: Long? = null
        var isCollection = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "response" -> {
                        href = null; length = null; modified = null; isCollection = false
                    }
                    "href" -> href = parser.nextText()
                    "getcontentlength" -> length = parser.nextText().trim().toLongOrNull()
                    "getlastmodified" -> modified = parseHttpDate(parser.nextText())
                    "collection" -> isCollection = true
                }
            } else if (event == XmlPullParser.END_TAG && parser.name == "response") {
                val path = href
                if (!isCollection && path != null) {
                    // href 是百分号编码的路径：必须解码成真实文件名，
                    // 否则下载/删除时再编码一次（%20 → %2520）必然 404。
                    // 同时校验 href 确属目标目录/主机：列表混入其它目录
                    // 条目时，下载/删除会操作到目标目录下的同名文件。
                    val name = BackupSecurity.remoteObjectNameFromWebDavHref(
                        href = path,
                        endpoint = baseUrl,
                        basePath = dir,
                        decodeSegment = ::decodeHrefSegment
                    )
                    if (name != null) {
                        result += RemoteBackup(name, length ?: 0L, modified ?: 0L)
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseHttpDate(value: String): Long = runCatching {
        ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private companion object {
        const val SUFFIX = ".tar.gz"
        val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()
        val OCTET_STREAM = "application/octet-stream".toMediaType()
        const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?>
                <d:propfind xmlns:d="DAV:">
                  <d:prop>
                    <d:getcontentlength/>
                    <d:getlastmodified/>
                    <d:resourcetype/>
                  </d:prop>
                </d:propfind>"""
    }
}

/**
 * 解码 WebDAV href 的单个路径段：只处理 %XX（UTF-8），`+` 是字面加号不转空格
 * （URLDecoder 的表单语义在这里是错的）。非法 % 序列原样保留。
 */
internal fun decodeHrefSegment(segment: String): String {
    if ('%' !in segment) return segment
    val bytes = java.io.ByteArrayOutputStream(segment.length)
    var i = 0
    while (i < segment.length) {
        val c = segment[i]
        if (c == '%' && i + 2 < segment.length) {
            val hex = segment.substring(i + 1, i + 3)
            val value = hex.toIntOrNull(16)
            if (value != null) {
                bytes.write(value)
                i += 3
                continue
            }
        }
        bytes.write(c.toString().toByteArray(Charsets.UTF_8))
        i++
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}
