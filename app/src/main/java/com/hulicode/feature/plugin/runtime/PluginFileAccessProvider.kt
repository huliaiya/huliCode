package com.hulicode.feature.plugin.runtime

import com.hulicode.core.util.FileLogger
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.core.workspace.FileEntry
import com.hulicode.core.workspace.FileReadTooLargeException
import com.hulicode.core.workspace.sha256Fingerprint
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 基于插件 `fs` handler 的 [FileAccessProvider] 实现。
 */
private const val FILE_STREAM_TIMEOUT_MS = 30 * 60_000L

/**
 * 插件后端流式落盘上限 256MiB，与远程 copyToLocal / 编辑器媒体预览同一口径。
 * 插件自报的 fileSize 不可信（可报小实际灌大），一律按实际收到的字节计数，
 * 超限立即中止流并删临时文件，防灌满磁盘。
 */
private const val MAX_PLUGIN_STREAM_BYTES = 256L * 1024 * 1024

internal class PluginFileAccessProvider(
    private val support: PluginBackendSupport
) : FileAccessProvider {

    private fun fsHandler(): String {
        if (!support.capabilities.filesystem) {
            throw IOException("当前执行后端不支持文件系统操作: ${support.id}")
        }
        return support.definition.handlers.fs
            ?: throw IOException("执行后端缺少 fs handler: ${support.id}")
    }

    private fun fsCall(
        op: String,
        path: String,
        payload: ByteArray = BinaryFrame.EMPTY_BYTES,
        extra: JsonObject = JsonObject(emptyMap()),
        maxBytesForError: Long? = null
    ): BinaryResult = runBlocking(Dispatchers.IO) {
        val handler = fsHandler()
        val args = buildJsonObject {
            put("backendId", support.id)
            put("op", op)
            put("path", path)
            extra.forEach { (k, v) -> put(k, v) }
        }
        try {
            support.callBinary(handler = handler, args = args, payload = payload)
        } catch (e: PluginProcessException) {
            throw mapFsError(path, e, maxBytesForError)
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w("PluginFileAccess", "插件文件调用失败: $op", e)
            throw IOException("插件文件调用失败: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun statMeta(path: String): JsonObject =
        support.unwrapMeta(fsCall(op = "stat", path = path))

    override fun readFile(path: String): String {
        val result = fsCall(op = "readFile", path = path)
        if (result.payload.isNotEmpty()) {
            return result.payload.toString(Charsets.UTF_8)
        }
        val meta = support.unwrapMeta(result)
        meta["content"]?.stringVal()?.let { return it }
        meta["base64"]?.stringVal()?.let { b64 ->
            return Base64.getDecoder().decode(b64).toString(Charsets.UTF_8)
        }
        return ""
    }

    override fun readLines(path: String): Sequence<String> = sequence {
        val temporary = File.createTempFile("hulicode_plugin_lines_", ".tmp").apply { deleteOnExit() }
        var streamedBytes = 0L
        try {
            runBlocking(Dispatchers.IO) {
                support.runtimeManager.openBinaryStream(
                    pluginId = support.definition.pluginId,
                    version = support.definition.pluginVersion,
                    runtime = support.definition.runtime,
                    handler = fsHandler(),
                    args = buildJsonObject {
                        put("backendId", support.id)
                        put("op", "readStream")
                        put("path", path)
                    },
                    method = BACKEND_INVOKE_METHOD,
                    timeoutMs = FILE_STREAM_TIMEOUT_MS
                ).collect { chunk ->
                    if (chunk.payload.isNotEmpty()) {
                        streamedBytes += chunk.payload.size
                        if (streamedBytes > MAX_PLUGIN_STREAM_BYTES) {
                            throw IOException("插件后端文件超过 256MiB")
                        }
                        temporary.appendBytes(chunk.payload)
                    }
                }
            }
            temporary.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    yield(line)
                }
            }
        } finally {
            runCatching { temporary.delete() }
                .onFailure { FileLogger.w("PluginFileAccess", "删除插件文件临时副本失败", it) }
        }
    }

    override fun writeFile(
        path: String,
        content: String,
        overwrite: Boolean,
        encoding: Charset
    ) {
        val bytes = content.toByteArray(encoding)
        fsCall(
            op = "writeFile",
            path = path,
            payload = bytes,
            extra = buildJsonObject {
                put("overwrite", overwrite)
                put("encoding", encoding.name())
            }
        )
    }

    override fun exists(path: String): Boolean =
        statMeta(path)["exists"]?.booleanVal() ?: false

    override fun isDirectory(path: String): Boolean {
        val meta = statMeta(path)
        val exists = meta["exists"]?.booleanVal() ?: true
        return exists && (meta["isDirectory"]?.booleanVal() ?: meta["isDir"]?.booleanVal() ?: false)
    }

    override fun isFile(path: String): Boolean {
        val meta = statMeta(path)
        val exists = meta["exists"]?.booleanVal() ?: true
        return exists && (meta["isFile"]?.booleanVal() ?: false)
    }

    override fun fileSize(path: String): Long =
        statMeta(path)["size"]?.longVal() ?: 0L

    override fun lastModified(path: String): Long =
        statMeta(path)["lastModified"]?.longVal()
            ?: statMeta(path)["mtime"]?.longVal()
            ?: 0L

    override fun fingerprint(path: String): String? {
        return try {
            val meta = support.unwrapMeta(fsCall(op = "fingerprint", path = path))
            if (meta["unsupported"]?.booleanVal() == true) {
                computeFingerprintFallback(path)
            } else {
                meta["fingerprint"]?.stringVal()?.takeIf { it.isNotBlank() }
                    ?: if (meta["exists"]?.booleanVal() == false) null else computeFingerprintFallback(path)
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (e: Throwable) {
            FileLogger.w("PluginFileAccess", "读取插件文件指纹失败，回退本地计算", e)
            runCatching { computeFingerprintFallback(path) }
                .onFailure { FileLogger.w("PluginFileAccess", "插件文件指纹回退计算失败", it) }
                .getOrNull()
        }
    }

    private fun computeFingerprintFallback(path: String): String? {
        if (!isFile(path)) return null
        val bytes = readBytes(path, BACKEND_MAX_FINGERPRINT_BYTES)
        return sha256Fingerprint(bytes)
    }

    override fun permissions(path: String): String =
        support.unwrapMeta(fsCall(op = "permissions", path = path))["permissions"]?.stringVal() ?: "---"

    override fun listFiles(path: String): List<FileEntry> {
        val meta = support.unwrapMeta(fsCall(op = "listFiles", path = path))
        val entries = meta["entries"] as? JsonArray ?: return emptyList()
        return entries.mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val name = item["name"]?.stringVal() ?: return@mapNotNull null
            FileEntry(
                name = name,
                isDirectory = item["isDirectory"]?.booleanVal() ?: item["isDir"]?.booleanVal() ?: false,
                size = item["size"]?.longVal() ?: 0L,
                lastModified = item["lastModified"]?.longVal() ?: item["mtime"]?.longVal() ?: 0L,
                localFile = null,
                permissions = item["permissions"]?.stringVal() ?: "---"
            )
        }
    }

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> {
        val result = runCatching {
            support.unwrapMeta(
                fsCall(
                    op = "listFilesRecursive",
                    path = path,
                    extra = buildJsonObject { put("maxDepth", maxDepth) }
                )
            )
        }.onFailure { FileLogger.w("PluginFileAccess", "递归列出插件文件失败，回退逐层遍历", it) }
            .getOrNull()
        val array = (result?.get("paths") ?: result?.get("files")) as? JsonArray
        if (array != null && result?.get("unsupported")?.booleanVal() != true) {
            return array.mapNotNull { it.stringVal() }
        }
        if (!isDirectory(path)) return emptyList()
        val collected = mutableListOf<String>()
        fun walk(dir: String, rel: String, depth: Int) {
            if (depth > maxDepth) return
            val entries = runCatching { listFiles(dir) }
                .onFailure { FileLogger.w("PluginFileAccess", "列出插件目录失败，跳过该目录", it) }
                .getOrDefault(emptyList())
            for (entry in entries) {
                val childRel = if (rel.isEmpty()) entry.name else "$rel/${entry.name}"
                val childPath = dir.trimEnd('/') + "/" + entry.name
                if (entry.isDirectory) {
                    if (depth < maxDepth) walk(childPath, childRel, depth + 1)
                } else {
                    collected += childRel
                }
            }
        }
        walk(path, "", 1)
        return collected
    }

    override fun readBytes(path: String): ByteArray {
        val result = fsCall(op = "readBytes", path = path)
        return support.extractBytes(result)
    }

    override fun readBytes(path: String, maxBytes: Long): ByteArray {
        val result = fsCall(
            op = "readBytes",
            path = path,
            extra = buildJsonObject { put("maxBytes", maxBytes) },
            maxBytesForError = maxBytes
        )
        val bytes = support.extractBytes(result)
        if (bytes.size.toLong() > maxBytes) {
            throw FileReadTooLargeException(maxBytes)
        }
        return bytes
    }

    override fun resolvePath(path: String, followFinalLink: Boolean): String {
        val meta = support.unwrapMeta(
            fsCall(
                op = "resolvePath",
                path = path,
                extra = buildJsonObject { put("followFinalLink", followFinalLink) }
            )
        )
        return meta["path"]?.stringVal() ?: path
    }

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) {
        fsCall(
            op = "writeBytes",
            path = path,
            payload = bytes,
            extra = buildJsonObject { put("overwrite", overwrite) }
        )
    }

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long {
        val bytes = input.asFlow()
        val result = runBlocking(Dispatchers.IO) {
            support.runtimeManager.uploadBinary(
                pluginId = support.definition.pluginId,
                version = support.definition.pluginVersion,
                runtime = support.definition.runtime,
                handler = fsHandler(),
                args = buildJsonObject {
                    put("backendId", support.id)
                    put("op", "writeStream")
                    put("path", path)
                    put("overwrite", overwrite)
                },
                payload = bytes,
                method = BACKEND_INVOKE_METHOD,
                timeoutMs = FILE_STREAM_TIMEOUT_MS
            )
        }
        val meta = support.unwrapMeta(result)
        return meta["bytesWritten"]?.longVal() ?: result.payload.size.toLong()
    }

    override fun readHead(path: String, maxBytes: Int): ByteArray {
        require(maxBytes >= 0)
        if (maxBytes == 0) return ByteArray(0)
        val head = ByteArray(maxBytes)
        var headBytes = 0
        var streamedBytes = 0L
        // 只留头 maxBytes，其余字节只计数不落盘；总量超 256MiB 仍中止，
        // 不让插件借嗅探无限灌流。拿到头后继续收完是为了不半路取消流
        // 把插件通道留在未知状态；超限中止走同一条取消路径。
        runBlocking(Dispatchers.IO) {
            support.runtimeManager.openBinaryStream(
                pluginId = support.definition.pluginId,
                version = support.definition.pluginVersion,
                runtime = support.definition.runtime,
                handler = fsHandler(),
                args = buildJsonObject {
                    put("backendId", support.id)
                    put("op", "readStream")
                    put("path", path)
                },
                method = BACKEND_INVOKE_METHOD,
                timeoutMs = FILE_STREAM_TIMEOUT_MS
            ).collect { chunk ->
                if (chunk.payload.isNotEmpty()) {
                    streamedBytes += chunk.payload.size
                    if (streamedBytes > MAX_PLUGIN_STREAM_BYTES) {
                        throw FileReadTooLargeException(MAX_PLUGIN_STREAM_BYTES)
                    }
                    if (headBytes < maxBytes) {
                        val take = minOf(maxBytes - headBytes, chunk.payload.size)
                        chunk.payload.copyInto(head, headBytes, 0, take)
                        headBytes += take
                    }
                }
            }
        }
        return if (headBytes == maxBytes) head else head.copyOf(headBytes)
    }

    override fun copyToLocal(path: String): File {
        val temporary = File.createTempFile("hulicode_plugin_", ".copy").apply { deleteOnExit() }
        try {
            var streamedBytes = 0L
            runBlocking(Dispatchers.IO) {
                support.runtimeManager.openBinaryStream(
                    pluginId = support.definition.pluginId,
                    version = support.definition.pluginVersion,
                    runtime = support.definition.runtime,
                    handler = fsHandler(),
                    args = buildJsonObject {
                        put("backendId", support.id)
                        put("op", "readStream")
                        put("path", path)
                    },
                    method = BACKEND_INVOKE_METHOD,
                    timeoutMs = FILE_STREAM_TIMEOUT_MS
                ).collect { chunk ->
                    if (chunk.payload.isNotEmpty()) {
                        // 不信自报 fileSize，按实际字节计数封顶。
                        streamedBytes += chunk.payload.size
                        if (streamedBytes > MAX_PLUGIN_STREAM_BYTES) {
                            throw IOException("插件后端文件超过 256MiB")
                        }
                        temporary.appendBytes(chunk.payload)
                    }
                }
            }
        } catch (e: Throwable) {
            runCatching { temporary.delete() }
                .onFailure { FileLogger.w("PluginFileAccess", "删除插件文件临时副本失败", it) }
            if (e is IOException) throw e
            FileLogger.w("PluginFileAccess", "复制插件文件到本地失败", e)
            throw IOException("复制插件文件失败: ${e.message ?: e.javaClass.simpleName}", e)
        }
        return temporary
    }

    private fun InputStream.asFlow(): Flow<ByteArray> = flow {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (count > 0) emit(buffer.copyOf(count))
        }
    }

    override fun delete(path: String) {
        fsCall(op = "delete", path = path)
    }

    override fun deleteRecursively(path: String) {
        fsCall(op = "deleteRecursively", path = path)
    }

    override fun rename(path: String, newPath: String) {
        fsCall(
            op = "rename",
            path = path,
            extra = buildJsonObject { put("newPath", newPath) }
        )
    }

    override fun copy(path: String, newPath: String, overwrite: Boolean) {
        fsCall(
            op = "copy",
            path = path,
            extra = buildJsonObject {
                put("newPath", newPath)
                put("overwrite", overwrite)
            }
        )
    }

    override fun move(path: String, newPath: String, overwrite: Boolean) {
        fsCall(
            op = "move",
            path = path,
            extra = buildJsonObject {
                put("newPath", newPath)
                put("overwrite", overwrite)
            }
        )
    }

    override fun mkdirs(path: String) {
        fsCall(op = "mkdirs", path = path)
    }

    override fun parentPath(path: String): String? {
        val trimmed = path.trim().trimEnd('/')
        if (trimmed.isEmpty() || trimmed == "/") return null
        val idx = trimmed.lastIndexOf('/')
        if (idx < 0) return null
        return if (idx == 0) "/" else trimmed.substring(0, idx)
    }

    override fun toDisplayPath(path: String): String = path

    private fun mapFsError(
        path: String,
        e: PluginProcessException,
        maxBytes: Long?
    ): IOException = when (e.code) {
        "NOT_FOUND", "ENOENT" -> NoSuchFileException(path)
        "FILE_EXISTS", "EEXIST" -> FileAlreadyExistsException(path)
        "TOO_LARGE" -> FileReadTooLargeException(maxBytes ?: Long.MAX_VALUE)
        else -> IOException(e.message, e)
    }
}
