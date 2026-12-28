package com.hulicode.feature.backup.data.remote

import com.hulicode.feature.backup.domain.remote.BackupRemoteStorage
import com.hulicode.feature.backup.domain.remote.BackupTarget
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.remote.RemoteBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.time.Instant

/**
 * S3 兼容对象存储：PUT/GET/DELETE + ListObjectsV2，SigV4 签名。
 *
 * [BackupTarget.endpoint] 是服务地址（如 `https://s3.us-east-1.amazonaws.com`、`https://<id>.r2.cloudflarestorage.com`、
 * `http://minio.local:9000`）；[BackupTarget.pathStyle] 为 true 时用路径风格 `endpoint/bucket/key`，
 * 否则用虚拟主机风格 `bucket.endpoint/key`；[BackupTarget.basePath] 作为对象前缀。
 */
class S3BackupStorage(
    baseClient: OkHttpClient,
    private val target: BackupTarget
) : BackupRemoteStorage {

    // 禁止重定向：https->http 降级会明文外发 Basic 密码/签名头与备份内容，
    // 跨主机重定向也会把凭据带到第三方。3xx 一律按失败处理。
    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val endpointUrl: HttpUrl =
        target.endpoint.trim().trimEnd('/').toHttpUrlOrNull()
            ?: error("无效的 S3 Endpoint：${target.endpoint}")

    private val bucket: String = target.bucket.trim()
    private val region: String = target.region.trim().ifEmpty { "us-east-1" }
    private val prefix: String = target.basePath.trim().trim('/')

    init {
        require(BackupSecurity.isValidRemoteBasePath(target.basePath)) {
            "backup_endpoint_invalid"
        }
        require(bucket.isNotEmpty()) { "S3 存储桶不能为空" }
        // bucket 会拼进虚拟主机名，严格校验防 host 注入；endpoint 拒绝 userinfo/无主机名。
        require(BUCKET_REGEX.matches(bucket)) { "S3 存储桶名称无效" }
        require(endpointUrl.username.isEmpty() && endpointUrl.password.isEmpty()) { "S3 Endpoint 无效" }
        require(BackupSecurity.isEndpointAllowed(target.endpoint, allowPrivateHttp = true)) { "S3 Endpoint 无效或公网地址必须使用 https" }
    }


    private fun listPrefix(): String = if (prefix.isEmpty()) "" else "$prefix/"

    private fun objectKey(name: String): List<String> =
        (if (prefix.isEmpty()) name else "$prefix/$name").split('/').filter { it.isNotEmpty() }

    /** 构造对象 URL（含 bucket 路径或虚拟主机前缀，不含 query）。 */
    private fun buildUrl(segments: List<String>): HttpUrl {
        val builder = endpointUrl.newBuilder().query(null).fragment(null)
        if (target.pathStyle) {
            builder.addPathSegment(bucket)
        } else {
            builder.host("$bucket.${endpointUrl.host}")
        }
        segments.forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    private fun signHeaders(
        method: String,
        url: HttpUrl,
        canonicalQuery: String,
        payloadHash: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Map<String, String> = S3SigV4.sign(
        method = method,
        url = url,
        canonicalQuery = canonicalQuery,
        region = region,
        accessKey = target.accessKey,
        secretKey = target.secretKey,
        sessionToken = target.sessionToken.ifEmpty { null },
        payloadHash = payloadHash,
        extraHeaders = extraHeaders
    )

    override suspend fun testConnection(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // max-keys=0：仅校验凭据与桶可达，不拉取列表内容
            val (url, query) = listUrl("", maxKeys = 0)
            val request = Request.Builder()
                .url(url)
                .apply { signHeaders("GET", url, query, S3SigV4.emptyPayloadHash()).forEach { (k, v) -> header(k, v) } }
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("S3 连接失败：HTTP ${response.code}")
            }
            Unit
        }
    }

    override suspend fun upload(name: String, source: File): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(BackupSecurity.isValidRemoteObjectName(name)) { "invalid remote object name" }
            val url = buildUrl(objectKey(name))
            val payloadHash = S3SigV4.sha256Hex(source)
            // 上传带 Content-Type，必须一并签名：部分实现（如 Ceph RGW）会拒绝「存在却未签名」的 Content-Type
            val contentType = OCTET_STREAM_VALUE
            val request = Request.Builder()
                .url(url)
                .apply {
                    signHeaders("PUT", url, "", payloadHash, mapOf("Content-Type" to contentType))
                        .forEach { (k, v) -> header(k, v) }
                    header("Content-Type", contentType)
                }
                .put(source.asRequestBody(OCTET_STREAM))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("上传失败：HTTP ${response.code}")
            }
            val headReq = Request.Builder().url(url)
                .apply { signHeaders("HEAD", url, "", S3SigV4.emptyPayloadHash()).forEach { (k, v) -> header(k, v) } }
                .head().build()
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
            // ListObjectsV2 单页上限 1000：按 IsTruncated/NextContinuationToken
            // 分页拉完，否则备份多于一页时旧备份在列表里消失、清理也漏删。
            val all = mutableListOf<RemoteBackup>()
            var continuationToken: String? = null
            var pages = 0
            while (true) {
                if (++pages > MAX_LIST_PAGES) error("远端备份列表页数过多")
                val (url, query) = listUrl(listPrefix(), maxKeys = null, continuationToken)
                val request = Request.Builder()
                    .url(url)
                    .apply { signHeaders("GET", url, query, S3SigV4.emptyPayloadHash()).forEach { (k, v) -> header(k, v) } }
                    .get()
                    .build()
                val body = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("读取远端备份列表失败：HTTP ${response.code}")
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
                val page = parseListResult(body)
                all += page.items
                if (!page.isTruncated) break
                continuationToken = page.nextContinuationToken?.takeIf { it.isNotEmpty() }
                    ?: error("远端备份列表分页标记缺失")
            }
            all.filter { it.name.endsWith(SUFFIX) }
                .sortedByDescending { it.lastModified }
        }
    }

    override suspend fun download(name: String, target: File): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(BackupSecurity.isValidRemoteObjectName(name)) { "invalid remote object name" }
            val url = buildUrl(objectKey(name))
            val request = Request.Builder()
                .url(url)
                .apply { signHeaders("GET", url, "", S3SigV4.emptyPayloadHash()).forEach { (k, v) -> header(k, v) } }
                .get()
                .build()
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
            require(BackupSecurity.isValidRemoteObjectName(name)) { "invalid remote object name" }
            val url = buildUrl(objectKey(name))
            val request = Request.Builder()
                .url(url)
                .apply { signHeaders("DELETE", url, "", S3SigV4.emptyPayloadHash()).forEach { (k, v) -> header(k, v) } }
                .delete()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("删除失败：HTTP ${response.code}")
            }
            Unit
        }
    }

    /** 构造 ListObjectsV2 请求 URL：canonical query 与最终 URL 用同一份编码串。 */
    private fun listUrl(
        prefix: String,
        maxKeys: Int?,
        continuationToken: String? = null
    ): Pair<HttpUrl, String> {
        val params = buildList {
            add("list-type" to "2")
            if (prefix.isNotEmpty()) add("prefix" to prefix)
            if (maxKeys != null) add("max-keys" to maxKeys.toString())
            if (!continuationToken.isNullOrEmpty()) {
                add("continuation-token" to continuationToken)
            }
        }.sortedBy { it.first }

        val canonicalQuery = params.joinToString("&") {
            "${S3SigV4.uriEncode(it.first)}=${S3SigV4.uriEncode(it.second)}"
        }
        val url = buildUrl(emptyList()).newBuilder().encodedQuery(canonicalQuery).build()
        return url to canonicalQuery
    }

    private data class ListPage(
        val items: List<RemoteBackup>,
        val isTruncated: Boolean,
        val nextContinuationToken: String?
    )

    private fun parseListResult(xml: ByteArray): ListPage {
        val parser = android.util.Xml.newPullParser()
        parser.setInput(xml.inputStream(), null)

        val result = mutableListOf<RemoteBackup>()
        var key: String? = null
        var size = 0L
        var modified = 0L
        var isTruncated = false
        var nextToken: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when {
                event == XmlPullParser.START_TAG && parser.name == "Contents" -> {
                    key = null; size = 0L; modified = 0L
                }
                event == XmlPullParser.START_TAG && parser.name == "Key" -> key = parser.nextText()
                event == XmlPullParser.START_TAG && parser.name == "Size" -> size = parser.nextText().trim().toLongOrNull() ?: 0L
                event == XmlPullParser.START_TAG && parser.name == "LastModified" -> modified = parseIso(parser.nextText())
                event == XmlPullParser.START_TAG && parser.name == "IsTruncated" ->
                    isTruncated = parser.nextText().trim().equals("true", ignoreCase = true)
                event == XmlPullParser.START_TAG && parser.name == "NextContinuationToken" ->
                    nextToken = parser.nextText()
                event == XmlPullParser.END_TAG && parser.name == "Contents" -> {
                    val fullKey = key
                    if (fullKey != null) {
                        // 只认目标前缀下的单段文件名：不带前缀的 Key 列出来
                        // 后下载/删除会拼上前缀操作到另一个对象，子目录里的
                        // 对象也不是本应用的备份。
                        val name = BackupSecurity.remoteObjectNameFromS3Key(fullKey, prefix)
                        if (name != null) {
                            result += RemoteBackup(name, size, modified)
                        }
                    }
                }
            }
            event = parser.next()
        }
        return ListPage(result, isTruncated, nextToken)
    }

    private fun parseIso(value: String): Long = runCatching {
        Instant.parse(value.trim()).toEpochMilli()
    }.getOrDefault(0L)

    private companion object {
        const val MAX_LIST_PAGES = 100
        val BUCKET_REGEX = Regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")
        const val SUFFIX = ".tar.gz"
        const val OCTET_STREAM_VALUE = "application/octet-stream"
        val OCTET_STREAM = OCTET_STREAM_VALUE.toMediaType()
    }
}
