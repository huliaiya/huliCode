package com.hulicode.feature.agent.domain.memory

import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 单个编辑项，语义与 editFile 的 edits 一致。 */
data class MemoryEdit(
    val oldString: String,
    val newString: String,
    val replaceAll: Boolean
)

/** 记忆编辑操作的结果。 */
sealed interface MemoryEditResult {
    data object Success : MemoryEditResult
    data class NotFound(val name: String) : MemoryEditResult
    data class Error(val code: String, val message: String) : MemoryEditResult
}

/** 记忆写入（保存/改名/删除）结果；失败原因带稳定 code 供 UI 映射文案。 */
sealed interface MemoryWriteResult {
    data object Success : MemoryWriteResult
    data class NotFound(val name: String) : MemoryWriteResult

    /**
     * 失败。[changed] 表示失败前已部分落盘（如重复文件清理失败），
     * 调用方仍须刷新列表/失效缓存，不能当作什么都没发生。
     */
    data class Error(
        val code: String,
        val message: String,
        val changed: Boolean = false
    ) : MemoryWriteResult

    val isSuccess: Boolean get() = this is Success
    val hasChanged: Boolean get() = this is Success || (this is Error && changed)
}

/** 保存选项：管理页新增/编辑与 AI 全量覆盖共用同一落盘路径，靠选项区分语义。 */
data class MemorySaveOptions(
    /** 只允许新建：同名已存在（写入瞬间判定）即失败，不覆盖快照之外的记忆。 */
    val createOnly: Boolean = false,
    /** 编辑时打开的版本摘要；与当前文件不一致即冲突失败，不覆盖他人改动。 */
    val expectedRevision: String? = null,
    /** 允许修复重写 frontmatter 损坏的文件（仅管理页用户显式保存时）。 */
    val allowFrontmatterRepair: Boolean = false,
    /** 显式指定的保留字段；null 表示沿用现有文件的 extraFrontmatter。 */
    val extraFrontmatter: String? = null
)

/**
 * 一个记忆库的落盘描述：[root] 是 .md 文件所在目录，[trustedBase] 是其上
 * 可信根——trustedBase 以下任一组件是符号链接都拒绝读写（防仓库/容器预埋
 * `.hulicode/memory` 链接串到全局库或宿主其它目录）；trustedBase 本身
 * 不存在时禁止新增，避免已删工作区被 mkdirs 复活。
 */
class MemoryStore(
    val root: File,
    val trustedBase: File,
    val scope: MemoryScope
) {
    fun list(includeContent: Boolean = false): List<Memory> =
        MemorySource.listFrom(this, includeContent)

    fun issue(): MemoryStoreIssue? = MemorySource.storeIssue(this)

    fun load(name: String): Memory? = MemorySource.loadFrom(this, name)

    fun save(
        name: String,
        description: String,
        content: String,
        options: MemorySaveOptions = MemorySaveOptions()
    ): MemoryWriteResult = MemorySource.saveTo(this, name, description, content, options)

    fun rename(
        originalName: String,
        newName: String,
        description: String,
        content: String,
        options: MemorySaveOptions = MemorySaveOptions()
    ): MemoryWriteResult =
        MemorySource.renameIn(this, originalName, newName, description, content, options)

    fun edit(
        name: String,
        edits: List<MemoryEdit>,
        expectedRevision: String? = null
    ): MemoryEditResult = MemorySource.editIn(this, name, edits, expectedRevision)

    fun delete(name: String, expectedRevision: String? = null): MemoryWriteResult =
        MemorySource.deleteFrom(this, name, expectedRevision)

    fun deleteDuplicates(name: String, expectedRevision: String? = null): MemoryWriteResult =
        MemorySource.deleteDuplicatesFrom(this, name, expectedRevision)
}

/** 记忆数据源抽象接口，支持全局和项目级；实现只负责定位 [MemoryStore]。 */
interface MemorySource {
    val store: MemoryStore

    /** 摘要列表（不加载正文）：提示词清单与工具 list 用。 */
    fun listMemories(): List<Memory> = store.list(includeContent = false)

    /** 全文列表：管理页搜索/编辑用。 */
    fun listMemoriesWithContent(): List<Memory> = store.list(includeContent = true)

    fun storeIssue(): MemoryStoreIssue? = store.issue()

    /** 读取指定记忆全文；不存在返回 null，问题文件返回带 issue 的占位条目。 */
    fun loadMemory(name: String): Memory? = store.load(name)

    fun loadContent(name: String): String? =
        loadMemory(name)?.takeIf { !it.isContentBlocked }?.content

    fun saveMemory(
        name: String,
        description: String,
        content: String,
        options: MemorySaveOptions = MemorySaveOptions()
    ): MemoryWriteResult = store.save(name, description, content, options)

    fun renameMemory(
        originalName: String,
        newName: String,
        description: String,
        content: String,
        options: MemorySaveOptions = MemorySaveOptions()
    ): MemoryWriteResult = store.rename(originalName, newName, description, content, options)

    fun editMemory(
        name: String,
        edits: List<MemoryEdit>,
        expectedRevision: String? = null
    ): MemoryEditResult = store.edit(name, edits, expectedRevision)

    fun deleteMemory(name: String, expectedRevision: String? = null): MemoryWriteResult =
        store.delete(name, expectedRevision)

    fun deleteDuplicates(name: String, expectedRevision: String? = null): MemoryWriteResult =
        store.deleteDuplicates(name, expectedRevision)

    companion object {
        private const val TAG = "MemorySource"

        /** 单库最多列出的记忆文件数；超出按文件名序截断并记日志，防预埋海量文件拖垮扫描/提示词。 */
        const val MAX_FILES_PER_STORE: Int = 1000

        /** 全文列表缓存的正文总字符上限；超限不缓存全文（摘要缓存仍生效）。 */
        private const val MAX_CACHED_CONTENT_CHARS: Int = 4_000_000

        /** 同一库的进程内互斥锁：管理页/AI 工具/提示词扫描不得交错读写同一库。 */
        private val locks = ConcurrentHashMap<String, ReentrantLock>()

        private data class CachedStore(
            val fingerprint: String,
            val summaries: List<Memory>,
            val full: List<Memory>?
        )

        /** 列表缓存：目录指纹（文件名/大小/mtime/链接标记）不变时免重复读盘解析。 */
        private val cache = ConcurrentHashMap<String, CachedStore>()

        internal fun <T> withStoreLock(store: MemoryStore, block: () -> T): T {
            val key = store.root.absoluteFile.normalize().path
            val lock = locks.computeIfAbsent(key) { ReentrantLock() }
            return lock.withLock(block)
        }

        private fun invalidateCache(store: MemoryStore) {
            cache.remove(store.root.absoluteFile.normalize().path)
        }

        /**
         * 将记忆名归一化为安全文件名片段：只保留字母/数字/连字符/下划线，
         * 其余替换为 '-' 并去首尾连字符，不含路径分隔符。
         * 全非法字符时回退 "memory"（保存层另行拒绝无字母数字的名字）。
         */
        fun sanitizeName(raw: String): String {
            val cleaned = raw.map { ch ->
                if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '-'
            }.joinToString("").trim('-')
            return if (cleaned.isBlank()) "memory" else cleaned
        }

        /** 名字是否可新建：至少含一个字母/数字且 sanitize 后不超长。 */
        fun isUsableNewName(raw: String): Boolean =
            raw.any { it.isLetterOrDigit() } &&
                sanitizeName(raw.trim()).length <= MemoryParser.MAX_NAME_CHARS

        /** 记忆名匹配：按 sanitize 后结果比对，兼容含空格/标点的原名与大小写差异。 */
        fun matchesName(storedName: String, query: String): Boolean =
            sanitizeName(storedName).equals(sanitizeName(query), ignoreCase = true)

        fun resolveMemoryFile(root: File, name: String): File =
            File(root, "${sanitizeName(name)}.md")

        /**
         * 库目录问题判定：trustedBase 不存在、其下组件是链接、或路径被文件占用。
         * root 尚不存在但 trustedBase 正常时返回 null（首次保存时逐级创建）。
         */
        fun storeIssue(store: MemoryStore): MemoryStoreIssue? {
            val base = store.trustedBase.absoluteFile
            if (!base.isDirectory) return MemoryStoreIssue.BASE_MISSING
            val parts = relativeParts(base, store.root.absoluteFile) ?: return MemoryStoreIssue.BASE_MISSING
            var current = base
            for (part in parts) {
                current = File(current, part)
                if (Files.isSymbolicLink(current.toPath())) return MemoryStoreIssue.ROOT_SYMLINK
                if (current.exists() && !current.isDirectory) {
                    return MemoryStoreIssue.ROOT_NOT_DIRECTORY
                }
            }
            return null
        }

        private fun relativeParts(base: File, target: File): List<String>? {
            val rel = runCatching { target.relativeTo(base) }.getOrNull() ?: return null
            val parts = rel.path.split(File.separator).filter { it.isNotEmpty() && it != "." }
            return if (parts.any { it == ".." }) null else parts
        }

        /** 库内 .md 条目（含符号链接文件与同名目录，问题条目也要可见可删）。 */
        private fun entries(store: MemoryStore): List<File> {
            if (storeIssue(store) != null) return emptyList()
            val root = store.root
            if (!root.isDirectory) return emptyList()
            val files = root.listFiles { file ->
                file.extension.equals("md", ignoreCase = true) &&
                    (file.isFile || Files.isSymbolicLink(file.toPath()))
            }?.sortedBy { it.name.lowercase() } ?: return emptyList()
            if (files.size > MAX_FILES_PER_STORE) {
                FileLogger.w(TAG, "记忆库文件数 ${files.size} 超上限，只列前 $MAX_FILES_PER_STORE: ${root.path}")
            }
            return files.take(MAX_FILES_PER_STORE)
        }

        private fun fingerprint(files: List<File>): String = buildString {
            for (file in files) {
                append(file.name).append(':')
                    .append(file.length()).append(':')
                    .append(file.lastModified()).append(':')
                    .append(if (Files.isSymbolicLink(file.toPath())) 'L' else 'F')
                    .append('\n')
            }
        }

        /**
         * 扫描一个库：同名多文件只保留首选一条（有效文件优先、规范文件名优先），
         * 其余文件名记入 [Memory.duplicateFileNames]，不静默隐藏。
         * [useCache] 为 false 时绕过缓存全文重扫（写入前判定必须看最新状态）。
         */
        internal fun scan(
            store: MemoryStore,
            includeContent: Boolean,
            useCache: Boolean = true
        ): List<Memory> = withStoreLock(store) {
            val files = entries(store)
            val print = fingerprint(files)
            val cacheKey = store.root.absoluteFile.normalize().path
            if (useCache) {
                cache[cacheKey]?.takeIf { it.fingerprint == print }?.let { cached ->
                    if (!includeContent) return@withStoreLock cached.summaries
                    cached.full?.let { return@withStoreLock it }
                }
            }
            val parsed = files.mapNotNull {
                MemoryParser.parse(it, store.scope, store.root, includeContent)
            }
            val grouped = groupDuplicates(parsed)
            if (useCache) {
                val previous = cache[cacheKey]?.takeIf { it.fingerprint == print }
                val summaries = if (includeContent) {
                    previous?.summaries ?: grouped.map { it.copy(content = "", revision = "") }
                } else {
                    grouped
                }
                val full = when {
                    includeContent && grouped.sumOf { it.content.length } <= MAX_CACHED_CONTENT_CHARS ->
                        grouped
                    else -> previous?.full
                }
                if (cache.size > 128) cache.clear()
                cache[cacheKey] = CachedStore(print, summaries, full)
            }
            grouped
        }

        private fun groupDuplicates(parsed: List<Memory>): List<Memory> =
            parsed.groupBy { sanitizeName(it.name).lowercase() }
                .map { (_, group) ->
                    val preferred = group.sortedWith(
                        compareBy<Memory> { it.issue != null }
                            .thenBy {
                                !it.file?.name.equals(
                                    "${sanitizeName(it.name)}.md", ignoreCase = true
                                )
                            }
                            .thenBy { it.file?.name?.lowercase().orEmpty() }
                    ).first()
                    val duplicates = group.filter { it !== preferred }
                        .mapNotNull { it.file?.name }
                        .sortedBy { it.lowercase() }
                    preferred.copy(duplicateFileNames = duplicates)
                }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.file?.name?.lowercase().orEmpty() }))

        fun listFrom(store: MemoryStore, includeContent: Boolean = false): List<Memory> =
            scan(store, includeContent)

        /** 按名加载全文：先摘要定位首选文件，再单独全文解析该文件。 */
        fun loadFrom(store: MemoryStore, name: String): Memory? = withStoreLock(store) {
            val summary = scan(store, includeContent = false)
                .firstOrNull { matchesName(it.name, name) } ?: return@withStoreLock null
            val file = summary.file ?: return@withStoreLock summary
            val full = MemoryParser.parse(file, store.scope, store.root, includeContent = true)
                ?: return@withStoreLock null
            // 摘要与全文之间文件被外部改名：身份对不上则以最新扫描为准重找一次。
            if (!matchesName(full.name, name)) {
                invalidateCache(store)
                return@withStoreLock scan(store, includeContent = true, useCache = false)
                    .firstOrNull { matchesName(it.name, name) }
            }
            full.copy(duplicateFileNames = summary.duplicateFileNames)
        }

        /** 逐级创建库目录：只在 trustedBase 存在时创建其下组件，任一组件是链接/文件即拒绝。 */
        private fun ensureRoot(store: MemoryStore): MemoryWriteResult.Error? {
            storeIssue(store)?.let { issue ->
                return MemoryWriteResult.Error(
                    code = when (issue) {
                        MemoryStoreIssue.ROOT_SYMLINK -> "STORE_SYMLINK"
                        MemoryStoreIssue.ROOT_NOT_DIRECTORY -> "STORE_NOT_DIRECTORY"
                        MemoryStoreIssue.BASE_MISSING -> "STORE_BASE_MISSING"
                    },
                    message = when (issue) {
                        MemoryStoreIssue.ROOT_SYMLINK ->
                            "记忆库目录包含符号链接，已拒绝读写以免串到其它目录"
                        MemoryStoreIssue.ROOT_NOT_DIRECTORY ->
                            "记忆库路径被普通文件占用，无法保存"
                        MemoryStoreIssue.BASE_MISSING ->
                            "工作区或配置目录已不存在，已拒绝新增记忆（不会重建已删目录）"
                    }
                )
            }
            val base = store.trustedBase.absoluteFile
            val parts = relativeParts(base, store.root.absoluteFile)
                ?: return MemoryWriteResult.Error("STORE_BASE_MISSING", "记忆库路径无效")
            var current = base
            for (part in parts) {
                current = File(current, part)
                if (Files.isSymbolicLink(current.toPath())) {
                    return MemoryWriteResult.Error("STORE_SYMLINK", "记忆库目录包含符号链接，已拒绝写入")
                }
                if (!current.exists() && !current.mkdir()) {
                    return MemoryWriteResult.Error("STORE_CREATE_FAILED", "无法创建记忆库目录")
                }
                if (!current.isDirectory) {
                    return MemoryWriteResult.Error("STORE_NOT_DIRECTORY", "记忆库路径被普通文件占用")
                }
            }
            return null
        }

        /** 原子写单个记忆文件：随机临时文件 + rename，不跟随目标处预埋链接。 */
        private fun writeFile(store: MemoryStore, file: File, text: String): Boolean = try {
            SecureFileIo.writeAtomically(file, text.toByteArray(Charsets.UTF_8), store.root)
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "写入记忆文件失败: ${file.name}", e)
            false
        }

        /** 删除单个条目：符号链接只删链接本身，目录拒绝。 */
        private fun deleteEntry(file: File): Boolean = try {
            if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
                false
            } else {
                Files.deleteIfExists(file.toPath())
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "删除记忆文件失败: ${file.name}", e)
            false
        }

        private fun validatePayload(
            name: String,
            description: String,
            content: String,
            existing: Memory?
        ): MemoryWriteResult.Error? {
            if (name.isBlank()) {
                return MemoryWriteResult.Error("NAME_REQUIRED", "记忆名称不能为空")
            }
            if (existing == null && !isUsableNewName(name)) {
                return MemoryWriteResult.Error(
                    "NAME_INVALID",
                    "记忆名称需含字母或数字，且归一化后不超过 ${MemoryParser.MAX_NAME_CHARS} 个字符"
                )
            }
            if (description.length > MemoryParser.MAX_DESCRIPTION_CHARS) {
                return MemoryWriteResult.Error(
                    "DESCRIPTION_TOO_LONG",
                    "描述过长（上限 ${MemoryParser.MAX_DESCRIPTION_CHARS} 字符），请缩短后再保存"
                )
            }
            if (content.length > MemoryParser.MAX_CONTENT_CHARS) {
                return MemoryWriteResult.Error(
                    "CONTENT_TOO_LARGE",
                    "正文过长（上限 ${MemoryParser.MAX_CONTENT_CHARS} 字符），请拆分或缩短后再保存"
                )
            }
            return null
        }

        private fun formattedOrError(
            name: String,
            description: String,
            content: String,
            extra: String
        ): Pair<String?, MemoryWriteResult.Error?> {
            val text = MemoryParser.format(sanitizeName(name), description, content, extra)
            if (text.toByteArray(Charsets.UTF_8).size > MemoryParser.MAX_FILE_BYTES) {
                return null to MemoryWriteResult.Error(
                    "CONTENT_TOO_LARGE",
                    "记忆文件总大小超过 ${MemoryParser.MAX_FILE_BYTES / 1024}KB 上限，请缩短后再保存"
                )
            }
            return text to null
        }

        /**
         * 同名重复文件的处置判定：普通重复文件可在保存后整合删除；
         * 问题重复文件（链接/超限/损坏）必须先由用户在管理页清理，
         * 否则保存后旧条目仍可能在首选文件删除后复活。
         */
        private fun duplicateFiles(
            store: MemoryStore,
            preferred: Memory
        ): Pair<List<File>, List<File>> {
            val regular = mutableListOf<File>()
            val blocked = mutableListOf<File>()
            for (fileName in preferred.duplicateFileNames) {
                val file = File(store.root, fileName)
                val parsed = MemoryParser.parse(file, store.scope, store.root, includeContent = false)
                if (parsed?.issue == null) regular += file else blocked += file
            }
            return regular to blocked
        }

        private fun blockedDuplicateError(blocked: List<File>): MemoryWriteResult.Error =
            MemoryWriteResult.Error(
                "DUPLICATE_BLOCKED",
                "同名记忆存在问题重复文件（${blocked.joinToString("、") { it.name }}），" +
                    "请先在「设置 → 记忆管理」中清理重复文件后再保存"
            )

        private fun issueError(memory: Memory): MemoryWriteResult.Error =
            MemoryWriteResult.Error(
                code = when (memory.issue) {
                    MemoryIssue.SYMLINK -> "MEMORY_SYMLINK"
                    MemoryIssue.OVERSIZED -> "MEMORY_OVERSIZED"
                    MemoryIssue.INVALID_FRONTMATTER -> "MEMORY_INVALID_FRONTMATTER"
                    MemoryIssue.INVALID_ENCODING -> "MEMORY_INVALID_ENCODING"
                    MemoryIssue.UNREADABLE, null -> "MEMORY_UNREADABLE"
                },
                message = when (memory.issue) {
                    MemoryIssue.SYMLINK -> "记忆「${memory.name}」是符号链接，已拒绝跟随读写"
                    MemoryIssue.OVERSIZED -> "记忆「${memory.name}」文件过大，已拒绝覆盖"
                    MemoryIssue.INVALID_FRONTMATTER ->
                        "记忆「${memory.name}」的 frontmatter 已损坏，已拒绝静默覆盖，请在记忆管理中修复"
                    MemoryIssue.INVALID_ENCODING -> "记忆「${memory.name}」不是合法 UTF-8，已拒绝覆盖"
                    MemoryIssue.UNREADABLE, null -> "记忆「${memory.name}」不可读，已拒绝覆盖"
                }
            )

        /** 外部进程在本次操作期间改过目标文件时返回 true（写入前复核原始字节摘要）。 */
        private fun changedExternally(store: MemoryStore, memory: Memory): Boolean {
            val file = memory.file ?: return true
            if (memory.revision.isEmpty()) return false
            val bytes = SecureFileIo.readBytesNoFollow(store.root, file, MemoryParser.MAX_FILE_BYTES)
                ?: return true
            return MemoryParser.sha256Hex(bytes) != memory.revision
        }

        private fun conflictError(name: String): MemoryWriteResult.Error =
            MemoryWriteResult.Error(
                "CONFLICT",
                "记忆「$name」已被其它操作修改，请刷新后重新编辑，避免覆盖最新内容"
            )

        /**
         * 保存（新建或覆盖）一条记忆，全程持库锁、原子落盘：
         * - createOnly 时同名已存在即失败（重名判定在写入瞬间，不靠界面快照）；
         * - expectedRevision 不符即冲突失败；
         * - 问题文件拒绝覆盖（frontmatter 损坏仅管理页修复可写）；
         * - 普通同名重复文件在写后整合删除，问题重复文件先行拒绝；
         * - 保留现有文件的 extraFrontmatter（除非选项显式指定）。
         */
        fun saveTo(
            store: MemoryStore,
            name: String,
            description: String,
            content: String,
            options: MemorySaveOptions = MemorySaveOptions()
        ): MemoryWriteResult = withStoreLock(store) {
            ensureRoot(store)?.let { return@withStoreLock it }
            val existing = scan(store, includeContent = true, useCache = false)
                .firstOrNull { matchesName(it.name, name) }
            validatePayload(name, description, content, existing)?.let { return@withStoreLock it }
            if (existing != null) {
                if (options.createOnly) {
                    return@withStoreLock MemoryWriteResult.Error(
                        "DUPLICATE_NAME", "同名记忆「${existing.name}」已存在"
                    )
                }
                if (options.expectedRevision != null &&
                    existing.revision.isNotEmpty() &&
                    options.expectedRevision != existing.revision
                ) {
                    return@withStoreLock conflictError(existing.name)
                }
                if (existing.issue != null &&
                    !(existing.issue == MemoryIssue.INVALID_FRONTMATTER &&
                        options.allowFrontmatterRepair)
                ) {
                    return@withStoreLock issueError(existing)
                }
            } else if (options.expectedRevision != null) {
                return@withStoreLock MemoryWriteResult.NotFound(name)
            }

            val (regularDuplicates, blockedDuplicates) = if (existing != null) {
                duplicateFiles(store, existing)
            } else {
                emptyList<File>() to emptyList()
            }
            if (blockedDuplicates.isNotEmpty()) {
                return@withStoreLock blockedDuplicateError(blockedDuplicates)
            }

            val target = existing?.file ?: resolveMemoryFile(store.root, name)
            if (existing == null && Files.isSymbolicLink(target.toPath())) {
                return@withStoreLock MemoryWriteResult.Error(
                    "MEMORY_SYMLINK", "目标文件是符号链接，已拒绝跟随写入"
                )
            }
            if (existing == null && target.exists()) {
                // 规范文件名被另一条记忆（frontmatter 异名）占用：覆盖会静默毁掉它。
                return@withStoreLock MemoryWriteResult.Error(
                    "DUPLICATE_NAME", "目标文件 ${target.name} 已被其它记忆占用，已拒绝覆盖"
                )
            }
            if (existing == null && entries(store).size >= MAX_FILES_PER_STORE) {
                return@withStoreLock MemoryWriteResult.Error(
                    "STORE_FULL", "记忆库文件数已达上限 $MAX_FILES_PER_STORE，请先清理后再新增"
                )
            }
            val extra = options.extraFrontmatter ?: existing?.extraFrontmatter.orEmpty()
            val (text, formatError) = formattedOrError(name, description, content, extra)
            if (formatError != null) return@withStoreLock formatError
            if (existing != null && changedExternally(store, existing)) {
                invalidateCache(store)
                return@withStoreLock conflictError(existing.name)
            }
            if (!writeFile(store, target, text!!)) {
                return@withStoreLock MemoryWriteResult.Error("SAVE_FAILED", "保存记忆失败，请查看日志")
            }
            invalidateCache(store)
            val cleanupFailed = regularDuplicates.filter { !deleteEntry(it) }
            if (cleanupFailed.isNotEmpty()) {
                return@withStoreLock MemoryWriteResult.Error(
                    "DUPLICATE_CLEANUP_FAILED",
                    "记忆已保存，但同名重复文件清理失败：${cleanupFailed.joinToString("、") { it.name }}",
                    changed = true
                )
            }
            MemoryWriteResult.Success
        }

        /**
         * 改名（可同时改描述/正文）：同一把库锁内完成
         * 「校验目标不存在 → 原子写新文件 → 删旧文件与重复文件」，
         * 删旧失败时回滚删新文件，不再留下新旧两份还报成功。
         */
        fun renameIn(
            store: MemoryStore,
            originalName: String,
            newName: String,
            description: String,
            content: String,
            options: MemorySaveOptions = MemorySaveOptions()
        ): MemoryWriteResult = withStoreLock(store) {
            ensureRoot(store)?.let { return@withStoreLock it }
            val all = scan(store, includeContent = true, useCache = false)
            val existing = all.firstOrNull { matchesName(it.name, originalName) }
                ?: return@withStoreLock MemoryWriteResult.NotFound(originalName)
            validatePayload(newName, description, content, existing = null)?.let {
                return@withStoreLock it
            }
            if (options.expectedRevision != null && existing.revision.isNotEmpty() &&
                options.expectedRevision != existing.revision
            ) {
                return@withStoreLock conflictError(existing.name)
            }
            if (existing.issue != null &&
                !(existing.issue == MemoryIssue.INVALID_FRONTMATTER &&
                    options.allowFrontmatterRepair)
            ) {
                return@withStoreLock issueError(existing)
            }
            val targetExisting = all.firstOrNull {
                matchesName(it.name, newName) && !matchesName(it.name, originalName)
            }
            if (targetExisting != null) {
                return@withStoreLock MemoryWriteResult.Error(
                    "DUPLICATE_NAME", "同名记忆「${targetExisting.name}」已存在"
                )
            }
            val (regularDuplicates, blockedDuplicates) = duplicateFiles(store, existing)
            if (blockedDuplicates.isNotEmpty()) {
                return@withStoreLock blockedDuplicateError(blockedDuplicates)
            }
            val oldFile = existing.file
                ?: return@withStoreLock MemoryWriteResult.NotFound(originalName)
            val newFile = resolveMemoryFile(store.root, newName)
            if (newFile.absoluteFile.normalize() == oldFile.absoluteFile.normalize()) {
                // 手工文件名恰为新规范名：原地原子覆盖即可，无两步问题。
                return@withStoreLock saveTo(
                    store, newName, description, content,
                    options.copy(createOnly = false)
                )
            }
            if (Files.isSymbolicLink(newFile.toPath()) || newFile.exists()) {
                return@withStoreLock MemoryWriteResult.Error(
                    "DUPLICATE_NAME", "目标文件 ${newFile.name} 已存在，已拒绝覆盖"
                )
            }
            val extra = options.extraFrontmatter ?: existing.extraFrontmatter
            val (text, formatError) = formattedOrError(newName, description, content, extra)
            if (formatError != null) return@withStoreLock formatError
            if (changedExternally(store, existing)) {
                invalidateCache(store)
                return@withStoreLock conflictError(existing.name)
            }
            if (!writeFile(store, newFile, text!!)) {
                return@withStoreLock MemoryWriteResult.Error("SAVE_FAILED", "保存记忆失败，请查看日志")
            }
            invalidateCache(store)
            val oldDeleted = deleteEntry(oldFile)
            val duplicateCleanupFailed = regularDuplicates.filter { !deleteEntry(it) }
            if (!oldDeleted) {
                // 回滚新文件，避免新旧两份并存；回滚也失败则如实报告已变更。
                val rolledBack = deleteEntry(newFile)
                invalidateCache(store)
                return@withStoreLock MemoryWriteResult.Error(
                    "RENAME_FAILED",
                    if (rolledBack) {
                        "改名失败：旧文件无法删除，已回滚新文件"
                    } else {
                        "改名失败：旧文件无法删除且新文件回滚失败，新旧两份并存，请手动清理"
                    },
                    changed = !rolledBack
                )
            }
            if (duplicateCleanupFailed.isNotEmpty()) {
                return@withStoreLock MemoryWriteResult.Error(
                    "DUPLICATE_CLEANUP_FAILED",
                    "记忆已改名，但同名重复文件清理失败：" +
                        duplicateCleanupFailed.joinToString("、") { it.name },
                    changed = true
                )
            }
            MemoryWriteResult.Success
        }

        /**
         * 局部编辑正文：持库锁重读最新文件后按序应用编辑，任一校验失败整批不写；
         * 写前复核文件未被外部进程改动；原 name/description/extraFrontmatter 保真保留。
         */
        fun editIn(
            store: MemoryStore,
            name: String,
            edits: List<MemoryEdit>,
            expectedRevision: String? = null
        ): MemoryEditResult = withStoreLock(store) {
            ensureRoot(store)?.let {
                return@withStoreLock MemoryEditResult.Error(it.code, it.message)
            }
            val memory = scan(store, includeContent = true, useCache = false)
                .firstOrNull { matchesName(it.name, name) }
                ?: return@withStoreLock MemoryEditResult.NotFound(name)
            if (expectedRevision != null && memory.revision.isNotEmpty() &&
                expectedRevision != memory.revision
            ) {
                return@withStoreLock MemoryEditResult.Error(
                    "CONFLICT", "记忆「${memory.name}」已被其它操作修改，请重新读取后再编辑"
                )
            }
            if (memory.issue != null) {
                val error = issueError(memory)
                return@withStoreLock MemoryEditResult.Error(error.code, error.message)
            }
            if (edits.isEmpty()) {
                return@withStoreLock MemoryEditResult.Error(
                    "EMPTY_EDITS", "edits 不能为空，请至少提供一个 {old_string,new_string} 编辑"
                )
            }
            val (regularDuplicates, blockedDuplicates) = duplicateFiles(store, memory)
            if (blockedDuplicates.isNotEmpty()) {
                val error = blockedDuplicateError(blockedDuplicates)
                return@withStoreLock MemoryEditResult.Error(error.code, error.message)
            }

            var content = memory.content
            edits.forEachIndexed { i, edit ->
                if (edit.oldString.isEmpty()) {
                    return@withStoreLock MemoryEditResult.Error(
                        "EMPTY_OLD_STRING", "第 ${i + 1} 个编辑的 old_string 不能为空"
                    )
                }
                if (edit.oldString == edit.newString) {
                    return@withStoreLock MemoryEditResult.Error(
                        "NO_OP", "第 ${i + 1} 个编辑的 old_string 与 new_string 相同，无需修改"
                    )
                }
                val occurrences = content.split(edit.oldString).size - 1
                if (occurrences == 0) {
                    return@withStoreLock MemoryEditResult.Error(
                        "NO_MATCH",
                        "第 ${i + 1} 个编辑未在记忆「${memory.name}」正文中找到 old_string，" +
                            "请确认内容与 read 返回的正文完全一致（含缩进/换行）"
                    )
                }
                if (occurrences > 1 && !edit.replaceAll) {
                    return@withStoreLock MemoryEditResult.Error(
                        "MULTIPLE_MATCHES",
                        "第 ${i + 1} 个编辑的 old_string 在正文中匹配到 $occurrences 处，" +
                            "请提供更长的唯一上下文，或对该编辑设置 replace_all=true"
                    )
                }
                content = if (edit.replaceAll) {
                    content.replace(edit.oldString, edit.newString)
                } else {
                    content.replaceFirst(edit.oldString, edit.newString)
                }
            }
            if (content.length > MemoryParser.MAX_CONTENT_CHARS) {
                return@withStoreLock MemoryEditResult.Error(
                    "CONTENT_TOO_LARGE",
                    "编辑后正文过长（上限 ${MemoryParser.MAX_CONTENT_CHARS} 字符）"
                )
            }
            val (text, formatError) =
                formattedOrError(memory.name, memory.description, content, memory.extraFrontmatter)
            if (formatError != null) {
                return@withStoreLock MemoryEditResult.Error(formatError.code, formatError.message)
            }
            val file = memory.file ?: return@withStoreLock MemoryEditResult.NotFound(name)
            if (changedExternally(store, memory)) {
                invalidateCache(store)
                return@withStoreLock MemoryEditResult.Error(
                    "CONFLICT", "记忆「${memory.name}」已被其它操作修改，请重新读取后再编辑"
                )
            }
            if (!writeFile(store, file, text!!)) {
                return@withStoreLock MemoryEditResult.Error("EDIT_WRITE_FAILED", "写入记忆文件失败，请查看日志")
            }
            invalidateCache(store)
            val cleanupFailed = regularDuplicates.filter { !deleteEntry(it) }
            if (cleanupFailed.isNotEmpty()) {
                return@withStoreLock MemoryEditResult.Error(
                    "DUPLICATE_CLEANUP_FAILED",
                    "记忆已编辑，但同名重复文件清理失败：" +
                        cleanupFailed.joinToString("、") { it.name }
                )
            }
            MemoryEditResult.Success
        }

        /**
         * 删除一条记忆的全部同名文件（含问题重复文件；符号链接只删链接本身）。
         * [expectedRevision] 不符时拒绝，避免删掉确认之后被改过的新版本。
         */
        fun deleteFrom(
            store: MemoryStore,
            name: String,
            expectedRevision: String? = null
        ): MemoryWriteResult = withStoreLock(store) {
            if (storeIssue(store) != null) {
                return@withStoreLock MemoryWriteResult.Error(
                    "STORE_UNAVAILABLE", "记忆库目录不可用，已拒绝删除"
                )
            }
            val memory = scan(store, includeContent = true, useCache = false)
                .firstOrNull { matchesName(it.name, name) }
                ?: return@withStoreLock MemoryWriteResult.NotFound(name)
            if (expectedRevision != null && memory.revision.isNotEmpty() &&
                expectedRevision != memory.revision
            ) {
                return@withStoreLock conflictError(memory.name)
            }
            val targets = listOfNotNull(memory.file) +
                memory.duplicateFileNames.map { File(store.root, it) }
            val failed = targets.filter { !deleteEntry(it) }
            invalidateCache(store)
            if (failed.isNotEmpty()) {
                return@withStoreLock MemoryWriteResult.Error(
                    "DELETE_FAILED",
                    "删除失败：${failed.joinToString("、") { it.name }}",
                    changed = failed.size < targets.size
                )
            }
            MemoryWriteResult.Success
        }

        /** 只删同名重复文件，保留首选文件（管理页清理重复用）。 */
        fun deleteDuplicatesFrom(
            store: MemoryStore,
            name: String,
            expectedRevision: String? = null
        ): MemoryWriteResult = withStoreLock(store) {
            if (storeIssue(store) != null) {
                return@withStoreLock MemoryWriteResult.Error(
                    "STORE_UNAVAILABLE", "记忆库目录不可用，已拒绝删除"
                )
            }
            val memory = scan(store, includeContent = true, useCache = false)
                .firstOrNull { matchesName(it.name, name) }
                ?: return@withStoreLock MemoryWriteResult.NotFound(name)
            if (expectedRevision != null && memory.revision.isNotEmpty() &&
                expectedRevision != memory.revision
            ) {
                return@withStoreLock conflictError(memory.name)
            }
            if (memory.duplicateFileNames.isEmpty()) return@withStoreLock MemoryWriteResult.Success
            val targets = memory.duplicateFileNames.map { File(store.root, it) }
            val failed = targets.filter { !deleteEntry(it) }
            invalidateCache(store)
            if (failed.isNotEmpty()) {
                return@withStoreLock MemoryWriteResult.Error(
                    "DELETE_FAILED",
                    "重复文件清理失败：${failed.joinToString("、") { it.name }}",
                    changed = failed.size < targets.size
                )
            }
            MemoryWriteResult.Success
        }
    }
}
