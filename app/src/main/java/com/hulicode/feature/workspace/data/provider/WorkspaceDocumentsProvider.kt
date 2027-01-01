package com.hulicode.feature.workspace.data.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.rethrowIfFatalOrCancellation
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.execution.domain.ContainerInstaller
import java.io.File
import java.io.FileNotFoundException
import java.util.LinkedList

/**
 * SAF DocumentsProvider，把 app 私有 `filesDir` 暴露为**单一根**到系统「文件」app 及其它 app 的
 * SAF 选择器，满足「对外可见」。根下只放出两个子目录：
 * - `projects`：工作区（各项目）；
 * - `hulicode`：AI 配置目录（skills/ 与 mcp.json，容器内即 `/root/.hulicode`）。
 *
 * 其余内部目录（rootfs、容器二进制、数据库、DataStore 等）刻意不在根下列出，避免对外泄露/误删。
 *
 * 工作区物理上在 app 私有 ext4（filesDir），换取 symlink 支持（npm/pnpm/yarn/git 零配置可用）；
 * emulated 存储虽天然可见但内核拒绝 symlink。可见性这里用官方 SAF API 在 API 层补回，与物理位置解耦。
 *
 * docId 直接用文件绝对路径（与 Termux 实现一致），简单且跨进程稳定。
 */
class WorkspaceDocumentsProvider : DocumentsProvider() {

    private companion object {
        const val TAG = "WorkspaceDocuments"
        const val ALL_MIME_TYPES = "*/*"
        const val MAX_SEARCH_RESULTS = 50

        val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES,
        )

        val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
        )
    }

    /** 暴露的单一根：app 私有 filesDir。 */
    private fun baseDir(): File =
        ctx().filesDir

    /**
     * 根下唯一对外可见的子目录名白名单：工作区 `projects` 与 AI 配置 `hulicode`（容器内 /root/.hulicode，
     * 含 skills/ 与 mcp.json）。两者首次访问即创建，其余 filesDir 内部目录不列出。
     */
    private fun exposedChildren(): List<File> {
        ContainerInstaller.extractDocs(ctx())
        return listOf(
            File(baseDir(), "projects").apply { mkdirs() },
            File(baseDir(), "hulicode").apply { mkdirs() },
        )
    }

    /** minSdk 26 上基类无 requireContext()，这里自取非空 context。 */
    private fun ctx() =
        context ?: throw IllegalStateException("Provider context unavailable")

    /**
     * 非协程系统回调隔离（DocumentsProvider 由系统进程经 Binder 调用，
     * 抛普通 Exception 会崩本进程）：[FileNotFoundException] 是 SAF 契约
     * 异常（不存在/越界）原样上抛；其余普通 Exception 记日志后走
     * fail-closed 兜底（空游标/拒绝/false，绝不放行越界访问）；
     * Error 与取消仍上抛（口径见 FatalErrorPolicy）。
     */
    private inline fun <T> isolatedQuery(label: String, fallback: () -> T, block: () -> T): T =
        try {
            block()
        } catch (e: FileNotFoundException) {
            throw e
        } catch (t: Throwable) {
            t.rethrowIfFatalOrCancellation()
            FileLogger.e(TAG, "$label 回调异常（已隔离）", t)
            fallback()
        }

    /** 同 [isolatedQuery]，但兜底是转成契约异常 [FileNotFoundException] 拒绝本次操作。 */
    private inline fun <T> isolatedDocument(label: String, block: () -> T): T =
        try {
            block()
        } catch (e: FileNotFoundException) {
            throw e
        } catch (t: Throwable) {
            t.rethrowIfFatalOrCancellation()
            FileLogger.e(TAG, "$label 回调异常（已隔离，转 FileNotFound 拒绝）", t)
            throw FileNotFoundException("$label failed").apply { initCause(t) }
        }

    override fun onCreate(): Boolean =
        isolatedQuery("DocumentsProvider onCreate", { false }) { true }

    override fun queryRoots(projection: Array<out String>?): Cursor =
        isolatedQuery(
            "DocumentsProvider queryRoots",
            { MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION) }
        ) { queryRootsInternal(projection) }

    private fun queryRootsInternal(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        addRoot(result, baseDir(), ctx().getString(R.string.app_name))
        return result
    }

    /** 往根游标追加一个 root：docId 用目录绝对路径，与 [docIdForFile] 一致。 */
    private fun addRoot(result: MatrixCursor, dir: File, title: String) {
        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, docIdForFile(dir))
            add(Root.COLUMN_DOCUMENT_ID, docIdForFile(dir))
            add(Root.COLUMN_SUMMARY, null)
            add(
                Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_SEARCH or Root.FLAG_SUPPORTS_IS_CHILD,
            )
            add(Root.COLUMN_TITLE, title)
            add(Root.COLUMN_MIME_TYPES, ALL_MIME_TYPES)
            add(Root.COLUMN_AVAILABLE_BYTES, dir.freeSpace)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        isolatedQuery(
            "DocumentsProvider queryDocument",
            { MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION) }
        ) { queryDocumentInternal(documentId, projection) }

    private fun queryDocumentInternal(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        includeFile(result, documentId, null)
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor = isolatedQuery(
        "DocumentsProvider queryChildDocuments",
        { MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION) }
    ) { queryChildDocumentsInternal(parentDocumentId, projection, sortOrder) }

    private fun queryChildDocumentsInternal(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val parent = fileForDocId(parentDocumentId)
        // 根目录（filesDir 本身）只放出白名单子目录，隐藏 rootfs/数据库等内部目录；
        // 其余层级照常列出全部内容。
        val children = if (parent.canonicalFile == baseDir().canonicalFile) {
            exposedChildren()
        } else {
            parent.listFiles()?.toList() ?: emptyList()
        }
        children.filter { isWithinExposedRoots(it) }.forEach { child -> includeFile(result, null, child) }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor = isolatedDocument("DocumentsProvider openDocument") {
        openDocumentInternal(documentId, mode, signal)
    }

    private fun openDocumentInternal(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val file = fileForDocId(documentId)
        val accessMode = ParcelFileDescriptor.parseMode(mode)
        val pfd = ParcelFileDescriptor.open(file, accessMode)
        if (!isWithinExposedRoots(file)) { pfd.close(); throw FileNotFoundException("outside exposed roots") }
        return pfd
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String = isolatedDocument("DocumentsProvider createDocument") {
        createDocumentInternal(parentDocumentId, mimeType, displayName)
    }

    private fun createDocumentInternal(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String {
        if (displayName.isEmpty() || displayName == "." || displayName == ".." ||
            '/' in displayName || '\u0000' in displayName
        ) {
            throw FileNotFoundException("Invalid document name")
        }
        val parent = fileForDocId(parentDocumentId)
        if (parent.canonicalFile == baseDir().canonicalFile) {
            throw FileNotFoundException("Cannot create documents in the root directory")
        }
        var newFile = File(parent, displayName)
        var conflictId = 2
        while (true) {
            if (!isWithinExposedRoots(newFile) || newFile.canonicalFile == baseDir().canonicalFile) {
                throw FileNotFoundException("${newFile.path} is outside exposed roots")
            }
            if (!newFile.exists() && !java.nio.file.Files.isSymbolicLink(newFile.toPath())) break
            newFile = File(parent, "$displayName ($conflictId)")
            conflictId++
        }
        val ok = try {
            if (Document.MIME_TYPE_DIR == mimeType) newFile.mkdir() else newFile.createNewFile()
        } catch (e: Exception) {
            throw FileNotFoundException("Failed to create document: ${newFile.path}")
        }
        if (!ok) throw FileNotFoundException("Failed to create document: ${newFile.path}")
        return docIdForFile(newFile)
    }

    override fun deleteDocument(documentId: String) {
        isolatedDocument("DocumentsProvider deleteDocument") { deleteDocumentInternal(documentId) }
    }

    private fun deleteDocumentInternal(documentId: String) {
        val file = fileForDocId(documentId)
        if (file.canonicalFile == baseDir().canonicalFile) {
            throw FileNotFoundException("Cannot delete the root directory")
        }
        val ok = runCatchingNonFatal { deleteTreeNoFollow(file) }.getOrDefault(false)
        if (!ok) {
            throw FileNotFoundException("Failed to delete document: $documentId")
        }
    }

    /** 递归删除但不跟随符号链接：File.deleteRecursively 会进入目录符号链接指向的外部目录。 */
    private fun deleteTreeNoFollow(file: File): Boolean {
        val path = file.toPath()
        val link = java.nio.file.LinkOption.NOFOLLOW_LINKS
        if (!java.nio.file.Files.exists(path, link)) return true
        if (java.nio.file.Files.isDirectory(path, link)) {
            java.nio.file.Files.newDirectoryStream(path).use { stream ->
                for (child in stream) {
                    if (!deleteTreeNoFollow(child.toFile())) return false
                }
            }
        }
        return java.nio.file.Files.deleteIfExists(path)
    }

    override fun getDocumentType(documentId: String): String =
        isolatedDocument("DocumentsProvider getDocumentType") {
            mimeType(fileForDocId(documentId))
        }

    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<out String>?,
    ): Cursor = isolatedQuery(
        "DocumentsProvider querySearchDocuments",
        { MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION) }
    ) { querySearchDocumentsInternal(rootId, query, projection) }

    private fun querySearchDocumentsInternal(
        rootId: String,
        query: String,
        projection: Array<out String>?,
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val root = fileForDocId(rootId)
        val rootCanonical = root.canonicalPath
        // 从根（filesDir）搜索时只下钻白名单子目录，避免扫到 rootfs 等内部目录；其余层级照常。
        val seeds = if (rootCanonical == baseDir().canonicalPath) exposedChildren() else listOf(root)
        val pending = LinkedList<File>().apply { addAll(seeds) }
        val visited = HashSet<String>()
        val needle = query.lowercase()

        while (pending.isNotEmpty() && result.count < MAX_SEARCH_RESULTS) {
            val file = pending.removeFirst()
            val canonical = runCatchingNonFatal { file.canonicalPath }.getOrNull() ?: continue
            if (!isWithinExposedRoots(file) ||
                (canonical != rootCanonical && !canonical.startsWith("$rootCanonical/")) ||
                !visited.add(canonical)
            ) continue
            if (file.isDirectory) {
                file.listFiles()?.let { pending.addAll(it) }
            } else if (file.name.lowercase().contains(needle)) {
                includeFile(result, null, file)
            }
        }
        return result
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        isolatedQuery("DocumentsProvider isChildDocument", { false }) {
            isChildDocumentInternal(parentDocumentId, documentId)
        }

    private fun isChildDocumentInternal(parentDocumentId: String, documentId: String): Boolean {
        val parent = runCatchingNonFatal { fileForDocId(parentDocumentId).canonicalPath }.getOrNull() ?: return false
        val child = runCatchingNonFatal { fileForDocId(documentId).canonicalPath }.getOrNull() ?: return false
        return child != parent && child.startsWith("$parent/") &&
            isWithinExposedRoots(File(child))
    }

    private fun docIdForFile(file: File): String = file.absolutePath

    /**
     * docId 直接用绝对路径（与 Termux 一致），故必须校验归属：仅根目录本身及其白名单子目录
     * （projects/hulicode）内的路径可访问，其余一律拒绝——否则获 root 授权的应用可构造 docId
     * 读写 databases、shared_prefs、git-credentials 等 filesDir 内部文件。
     */
    private fun fileForDocId(docId: String): File {
        val f = File(docId)
        if (!f.exists()) throw FileNotFoundException("${f.absolutePath} not found")
        if (!isWithinExposedRoots(f)) throw FileNotFoundException("$docId is outside exposed roots")
        return f
    }

    private fun isWithinExposedRoots(file: File): Boolean {
        val path = runCatchingNonFatal { file.canonicalPath }.getOrNull() ?: return false
        val base = runCatchingNonFatal { baseDir().canonicalPath }.getOrNull() ?: return false
        if (path == base) return true
        val inRoots = listOf("projects", "hulicode").any { name ->
            val root = File(base, name).path
            path == root || path.startsWith("$root/")
        }
        if (!inRoots) return false
        // 配置目录里的凭据类文件不对外暴露：mcp.json（含 headers 密钥）、
        // credential-env-*.sh（按会话隔离的明文注入凭据）等即使拿到 SAF 根授权也读不到、
        // 列不出、删不掉。工作区 projects 下的用户文件不受影响。
        val configRoot = File(base, "hulicode").path
        if (path.startsWith("$configRoot/")) {
            val rel = path.removePrefix("$configRoot/")
            val first = rel.substringBefore('/')
            // Only user-editable config areas are exposed; memory, plugins,
            // sync index and unknown config stay private.
            if (first !in setOf("skills", "prompts-custom", "agents", "docs")) return false
            if (isSensitiveConfigName(File(path).name)) return false
            if (rel.split('/').any { it in setOf(".ssh", ".gnupg", "credentials-private") }) return false
        }
        return true
    }

    private fun isSensitiveConfigName(name: String): Boolean {
        val lower = name.lowercase()
        return lower in setOf(
            "mcp.json", "credential-env.sh", "credential-env-state.json",
            "credential-env-hmac.key", ".env", "credentials.json",
            "git-credentials", ".git-credentials"
        ) || lower.startsWith(".env.") ||
            lower.contains("credential") && (lower.endsWith(".json") || lower.endsWith(".sh") || lower.endsWith(".key")) ||
            lower.endsWith(".pem") || lower.endsWith(".key")
    }

    private fun mimeType(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
    }

    private fun includeFile(result: MatrixCursor, docId: String?, file: File?) {
        val resolvedFile = file ?: docId?.let { fileForDocId(it) }
        ?: throw FileNotFoundException("docId and file both null")
        val resolvedDocId = docId ?: docIdForFile(resolvedFile)

        val isRoot = resolvedFile.canonicalFile == baseDir().canonicalFile
        var flags = 0
        if (resolvedFile.isDirectory) {
            if (!isRoot && resolvedFile.canWrite()) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (resolvedFile.canWrite()) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        if (!isRoot && resolvedFile.parentFile?.canWrite() == true) flags = flags or Document.FLAG_SUPPORTS_DELETE

        val mime = mimeType(resolvedFile)
        if (mime.startsWith("image/")) flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL

        result.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, resolvedDocId)
            add(Document.COLUMN_DISPLAY_NAME, resolvedFile.name)
            add(Document.COLUMN_SIZE, resolvedFile.length())
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_LAST_MODIFIED, resolvedFile.lastModified())
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_ICON, R.mipmap.ic_launcher)
        }
    }
}
